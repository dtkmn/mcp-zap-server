package mcp.server.zap.core.service.queue;

import jakarta.annotation.PreDestroy;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Consumer;
import lombok.extern.slf4j.Slf4j;
import mcp.server.zap.core.gateway.EngineReportAccess;
import mcp.server.zap.core.gateway.EngineScanExecution;
import mcp.server.zap.core.gateway.NativeScanLaunch;
import mcp.server.zap.core.model.ScanEngineObservation;
import mcp.server.zap.core.model.ScanJob;
import mcp.server.zap.core.model.ScanJobStatus;
import mcp.server.zap.core.model.ScanJobType;
import mcp.server.zap.core.service.PostgresRetainedReports;
import mcp.server.zap.core.service.jobstore.PostgresScanJobStore;
import mcp.server.zap.core.service.jobstore.ScanJobStore;
import mcp.server.zap.core.service.protection.ClientWorkspaceResolver;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/** Write-ahead launch ownership. A renewable claim never substitutes for an external-effect receipt. */
@Service
@Slf4j
public class ScanJobLaunchSafety implements AutoCloseable {
    private final ScanJobStore store;
    private final ScanJobRouting routing;
    private ObservedCrawlStop observedCrawlStop;
    private EngineReportAccess reports;
    private ClientWorkspaceResolver workspaces;
    private PostgresRetainedReports databaseReports;

    @Autowired(required = false)
    void configureDatabaseReports(PostgresRetainedReports databaseReports) {
        this.databaseReports = databaseReports;
    }

    @Autowired(required = false)
    void configureReports(EngineReportAccess reports, ClientWorkspaceResolver workspaces,
                          @Value("${zap.report.retained-enabled:false}") boolean enabled) {
        // Acceptance checks still apply if the operator has disabled report retention.
        this.reports = reports;
        this.workspaces = enabled ? workspaces : null;
    }

    private boolean closed;
    private final String controllerId = UUID.randomUUID().toString();
    private String workerId = controllerId;
    private long claimLeaseMs = 15000L;
    private final ConcurrentMap<String, StartAttempt> inFlight = new ConcurrentHashMap<>();
    private final Set<String> legacyAtStartup = new HashSet<>();
    private boolean recovered;

    public ScanJobLaunchSafety(ScanJobStore store, ScanJobRouting routing) {
        this.store = store;
        this.routing = Objects.requireNonNull(routing);
    }

    @Autowired
    public void configureCrawlStops(EngineScanExecution engine) {
        observedCrawlStop = new ObservedCrawlStop(store, engine);
    }

    public void processObservedCrawlStop(ScanJob job) {
        if (observedCrawlStop != null && isEligibleForCompanionSettlement(job)) {
            observedCrawlStop.process(job, controllerId, workerId);
        }
    }

    public ScanJob.RoutingIntent resolveRouting(ScanJob job, String workspace, String authSessionId) {
        return routing.resolve(job, workspace, authSessionId);
    }

    public synchronized void recover() {
        if (recovered) return;
        store.validateStoredStatuses();
        List<ScanJob> unfinished = fenceOrphanedReceipts(true);
        settleObservedJobs(unfinished, Instant.now());
        recovered = true;
    }

    public synchronized void configureWorker(String workerId, long claimLeaseMs) {
        if (recovered) throw new IllegalStateException("Launch ownership must be configured before recovery");
        this.workerId = Objects.requireNonNull(workerId);
        this.claimLeaseMs = claimLeaseMs;
    }

    public synchronized void refreshHolds() {
        recover();
        List<ScanJob> unfinished = fenceOrphanedReceipts(false);
        settleObservedJobs(unfinished, Instant.now());
    }

    /** Settle held jobs and pending companion stops even when nobody is reading status. */
    private void settleObservedJobs(List<ScanJob> unfinished, Instant now) {
        for (ScanJob job : unfinished) {
            // An ordinary running job consumes terminal evidence under its existing poll lock.
            if (job.getStatus() == ScanJobStatus.RUNNING && !job.isCancellationRequested()) continue;
            if (!isEligibleForCompanionSettlement(job)) {
                continue;
            }
            if (job.getStatus() == ScanJobStatus.RUNNING && job.isCancellationPending()) {
                try {
                    if (job.getType() == ScanJobType.AJAX_SPIDER) {
                        // A singleton stop owns this gate through delivery and its committed result.
                        store.tryWithAjaxLifecycleLock(ignored -> reviewPendingStop(job));
                    } else {
                        reviewPendingStop(job);
                    }
                } catch (RuntimeException unavailable) {
                    log.warn("Pending cancellation observation unavailable for job {}", job.getId());
                }
                continue;
            }
            Optional<ScanEngineObservation> observationOpt = store.loadEngineObservation(job);
            if (observationOpt.isPresent()) {
                trySettleFromObservation(job, observationOpt.get(), now);
            }
        }
    }

    /** Pending stops skip ordinary claims. Use the same freshness window even for a longer delivery deadline. */
    private boolean reviewPendingStop(ScanJob candidate) {
        var attempt = candidate.getLaunchAttempt();
        return store.reconcileLaunchAttempt(candidate.getId(), attempt.id(), attempt.resolutionVersion(), locked -> {
            if (locked.getStatus() != ScanJobStatus.RUNNING || !locked.isCancellationPending()
                    || !attempt.equals(locked.getLaunchAttempt())
                    || !Objects.equals(candidate.getCancelRequestedAt(), locked.getCancelRequestedAt())
                    || !ScanJobClaimToken.from(candidate).matches(locked)) return false;
            var read = store.readForReconciliation(locked);
            var sample = read.sample();
            if (locked.applyCompanionObservation(sample, read.readAt())
                    || locked.applyObservedEnd(sample, read.readAt())) return true;
            if (!lostObservation(locked, sample, read.readAt())) return false;

            Instant scheduled = locked.getCancelNextAttemptAt();
            holdUnverifiedRun(locked);
            // A numeric stop that has not yet been reserved can still follow a fresh sample.
            // Keep the original reservation and deadline to fence any in-flight delivery.
            locked.deferCancellationAttempt(locked.hasBoundRunForStop() && attempt.crawlStop() == null ? scheduled : null);
            return true;
        }).isPresent();
    }

    static boolean lostObservation(ScanJob job, ScanEngineObservation sample, Instant now) {
        if (sample == null) {
            // markRunning records acceptance. Time in the queue or waiting for dispatch does not count.
            return job.getStartedAt() != null
                    && !now.isBefore(job.getStartedAt().plus(ScanEngineObservation.DEFAULT_STALE_AFTER));
        }
        if (!sample.matches(job) || sample.hasFutureTimestamp(now)) return false;
        return (sample.engineState() == ScanEngineObservation.EngineState.MISSING && job.followsCrawlStop(sample))
                || (sample.engineState() == ScanEngineObservation.EngineState.RUNNING
                    && !sample.isCurrentRunning(now, ScanEngineObservation.DEFAULT_STALE_AFTER));
    }

    private boolean isEligibleForCompanionSettlement(ScanJob job) {
        if (job == null || !job.awaitsCompanionSettlement()) {
            return false;
        }
        ScanJob.LaunchAttempt attempt = job.getLaunchAttempt();
        if (attempt == null || inFlight.containsKey(attempt.id())) {
            return false;
        }
        ScanJob.AcceptanceOrigin origin = attempt.acceptanceOrigin();
        return origin != null && origin.observationRunId() != null
                && ScanEngineObservation.expectedComponent(job.getType()) != null;
    }

    /** Commit verified termination or an explicit loss of tracking under the receipt lock. */
    public synchronized Optional<ScanJob> trySettleFromObservation(ScanJob candidate,
                                                                 ScanEngineObservation observation,
                                                                 Instant now) {
        if (!isEligibleForCompanionSettlement(candidate) || observation == null) {
            return Optional.empty();
        }
        if (!candidate.canSettleFromCompanion(observation)
                && !candidate.canApplyCompanionObservation(observation, now)) {
            return Optional.empty();
        }
        ScanJob.LaunchAttempt attempt = candidate.getLaunchAttempt();
        Optional<ScanJob> committed;
        try {
            committed = store.reconcileLaunchAttempt(candidate.getId(), attempt.id(), attempt.resolutionVersion(), locked -> {
                // The first read is only a hint. A stop or a new sample can race the receipt lock.
                var read = store.readForReconciliation(locked);
                return locked.applyCompanionObservation(read.sample(), read.readAt());
            });
        } catch (RuntimeException failure) {
            log.warn("Auto-settlement of job {} from companion observation deferred: {}",
                    candidate.getId(), failure.getMessage());
            return Optional.empty();
        }
        committed.ifPresent(settled -> log.info("Updated job {} ({}) to {} from verified ZAP companion observation",
                settled.getId(), settled.getType(), settled.getStatus()));
        return committed;
    }

    private static boolean possiblyDispatchedWithoutReceipt(ScanJob job) {
        // A bound claim cannot dispatch without first recording the launch attempt.
        return job.getLaunchAttempt() == null && (job.getStatus() == ScanJobStatus.RUNNING
                || (job.getStatus() == ScanJobStatus.QUEUED && job.getClaimOwnerId() != null
                    && job.getRoutingIntent() == null));
    }

    private List<ScanJob> fenceOrphanedReceipts(boolean initialRecovery) {
        Instant now = Instant.now();
        return store.updateUnfinished(jobs -> {
            // Before v0.18, a separate cleanup job prevented retries of its original request.
            if (initialRecovery && store instanceof PostgresScanJobStore
                    && jobs.stream().anyMatch(job -> job.getParameters().containsKey("cleanupOfJobId"))) {
                throw new IllegalStateException("PostgreSQL has unfinished legacy cleanup jobs. "
                        + "Queue recovery stopped to prevent duplicate scans. Check the original ZAP instance.");
            }
            for (ScanJob job : jobs) {
                if (initialRecovery && possiblyDispatchedWithoutReceipt(job)) {
                    legacyAtStartup.add(job.getId());
                }
                if (job.getStatus().isTerminal() || liveSiblingOwns(job, now)) continue;
                // Older workers may already have attempted a native stop. Never replay it
                // or let a percentage release the slot for an unverifiable run.
                if (job.requiresCompanionStop() && job.isCancellationRequested() && !job.hasBoundRunForStop()
                        && job.getZapScanId() != null && !job.getZapScanId().isBlank()
                        && (job.getStatus() == ScanJobStatus.RUNNING || job.isReconcilableHold())) {
                    if (job.getStatus() == ScanJobStatus.RUNNING && job.getLaunchAttempt() != null) {
                        job.markTrackingLost();
                    }
                    if (job.getStatus() == ScanJobStatus.TRACKING_LOST || job.isCancellationPending()) {
                        job.recordCancellationFailure("Stop unconfirmed. No verified companion run. Capacity remains held.");
                    }
                }
                if (job.getStatus() == ScanJobStatus.TRACKING_LOST) continue;
                if (legacyAtStartup.contains(job.getId()) && possiblyDispatchedWithoutReceipt(job)) {
                    holdUnverifiedRun(job);
                }
                if (job.getLaunchAttempt() != null || job.getClaimOwnerId() == null) legacyAtStartup.remove(job.getId());
                if (isForeignLaunch(job) && job.getStatus() != ScanJobStatus.START_OUTCOME_UNKNOWN) {
                    job.markLaunchUnknown("Launch owner is no longer live; ownership of its native scan ID is unknown");
                }
                if ((job.getStatus() == ScanJobStatus.START_OUTCOME_UNKNOWN || job.awaitingCompanionStop())
                        && job.isCancellationPending()
                        && !job.hasBoundRunForStop()
                        && !now.isBefore(job.getCancelDeadlineAt())) {
                    job.recordCancellationFailure("Stop unconfirmed. No verified, individually addressable run.");
                }
            }
            return jobs;
        });
    }

    private boolean liveSiblingOwns(ScanJob job, Instant now) {
        return job.hasLiveClaim(now) && !workerId.equals(job.getClaimOwnerId());
    }

    public synchronized void requireAdmissionSafe() {
        if (admissionFenced()) throw new IllegalStateException("Native starts are fenced while launch ownership is unresolved or the controller is closed");
    }

    public synchronized boolean admissionFenced() {
        recover();
        return closed;
    }

    public StartAttempt newAttempt(ScanJobStartTarget target) {
        StartAttempt start = new StartAttempt(target, new ScanJob.LaunchAttempt(UUID.randomUUID().toString(), controllerId,
                Instant.now(), 0));
        inFlight.put(start.attempt.id(), start);
        return start;
    }

    private synchronized void begin(StartAttempt start) {
        requireAdmissionSafe();
        ScanJob saved = store.updateClaimedJob(start.target.jobId(), start.target.claimToken(), Instant.now(), job -> {
            if (!Objects.equals(start.target.routingIntent(), job.getRoutingIntent())) {
                throw new IllegalStateException("The recorded job destination changed before dispatch");
            }
            job.beginLaunch(start.attempt);
            return job;
        }).orElseThrow(() -> new IllegalStateException("Launch intent was not committed; native start refused"));
        if (!start.attempt.equals(saved.getLaunchAttempt()) || saved.getStatus() != ScanJobStatus.STARTING) {
            throw new IllegalStateException("Native launch requires its committed start receipt");
        }
        start.dispatched = true;
    }

    private synchronized void accept(StartAttempt start, String scanId, ScanJob.AcceptanceOrigin origin) {
        if (scanId == null || !scanId.matches("[A-Za-z0-9_.:-]{1,128}")) {
            throw new IllegalArgumentException("A native scan receipt requires a bounded scan ID");
        }
        if (!start.dispatched) throw new IllegalStateException("Native scan returned without a persisted launch intent");
        var intended = start.target.routingIntent();
        if (intended != null && (origin == null || !intended.instanceId().equals(origin.instanceId())
                || !intended.sessionId().equals(origin.sessionId()))) {
            throw new IllegalStateException("Unconfirmed acknowledgement for the recorded job destination");
        }
        if (origin == null && reports != null && reports.requiresAcceptedOrigin()) {
            throw new IllegalStateException("Cannot attribute this launch without an acknowledged ZAP instance and session");
        }
        store.updateLaunchAttempt(start.target.jobId(), start.attempt.id(), start.attempt.resolutionVersion(), job -> {
            if (job.getZapScanId() != null) {
                if (!scanId.equals(job.getZapScanId())
                        || !Objects.equals(job.getLaunchAttempt().acceptanceOrigin(), origin)) {
                    throw new IllegalStateException("Launch already has a different acceptance receipt");
                }
                return job;
            }
            if (job.getStatus().isTerminal() || job.getStatus() == ScanJobStatus.TRACKING_LOST) {
                throw new IllegalStateException("A resolved or tracking-lost launch cannot accept a late receipt");
            }
            if (origin != null) {
                job.restoreLaunchAttempt(job.getLaunchAttempt().withAcceptanceOrigin(origin, start.reportSkipReason));
            }
            if (start.databaseReport && intended != null && origin != null) {
                // Bind the storage choice to the same acknowledgement as the native execution.
                job.restoreLaunchAttempt(job.getLaunchAttempt().withReport(new ScanJob.ReportBinding(
                        origin.sessionId(), intended.workspaceId(), null, null, origin.instanceId(),
                        ScanJob.ReportStorage.POSTGRESQL)));
            } else if (start.target.type().isActiveFamily() && reports != null && workspaces != null) {
                // Prefer the atomic acceptance origin returned by companion scanStart so multi-ZAP
                // active scans always bind retained reports to the exact accepting ZAP instance/session.
                UUID reportSessionId = origin != null ? origin.sessionId()
                        : (start.context != null ? start.context.sessionId() : null);
                UUID reportInstanceId = origin != null ? origin.instanceId()
                        : (start.context != null ? start.context.instanceId() : null);
                if (reportSessionId != null) {
                    var workspace = intended == null
                            ? workspaces.resolveWorkspaceId(job.getRequesterId()) : intended.workspaceId();
                    job.restoreLaunchAttempt(job.getLaunchAttempt().withReport(
                            new ScanJob.ReportBinding(reportSessionId, workspace, reportInstanceId)));
                }
            }
            job.markRunning(scanId);
            // ZAP has already accepted this work. A missing observation binding is not a
            // pre-dispatch failure and must never authorize a retry or native-only completion.
            if (intended != null && !job.hasObservationRun()) {
                holdUnverifiedRun(job);
                return job;
            }
            Instant now = Instant.now();
            job.claim(workerId, now, now.plusMillis(claimLeaseMs));
            return job;
        }).orElseThrow(() -> new IllegalStateException("Launch ownership changed; late native receipt was not adopted"));
    }

    private synchronized void failedStart(StartAttempt start, boolean withheld) {
        if (!start.dispatched) return;
        store.updateLaunchAttempt(start.target.jobId(), start.attempt.id(), start.attempt.resolutionVersion(), job -> {
            // A held job may already have a receipt. A late failure cannot release that capacity.
            if (job.hasUnresolvedLaunch() && job.getZapScanId() == null) {
                if (!withheld) {
                    job.markLaunchUnknown("Native start outcome is unknown; automatic relaunch is disabled");
                } else if (job.isCancellationRequested()) {
                    job.markCancelled();
                } else {
                    // The final identity check refused this start after the intent was persisted.
                    job.markFailed("ZAP identity could not be verified. No start request was sent.");
                }
            }
            return job;
        });
    }

    private synchronized void rejected(StartAttempt start) {
        if (!start.dispatched) return;
        store.updateLaunchAttempt(start.target.jobId(), start.attempt.id(), start.attempt.resolutionVersion(), job -> {
            if (!job.hasUnresolvedLaunch() || job.getZapScanId() != null) throw new IllegalStateException("Launch rejection has stale ownership");
            job.markRejectedLaunch();
            if (job.isCancellationRequested()) job.markCancelled();
            return job;
        }).orElseThrow(() -> new IllegalStateException("Launch rejection could not release its exact receipt"));
    }

    /** Called under the original receipt or claimed-row lock. A missing run never releases capacity. */
    static void holdUnverifiedRun(ScanJob job) {
        if (job.getLaunchAttempt() == null) {
            job.restoreLaunchAttempt(new ScanJob.LaunchAttempt(UUID.randomUUID().toString(),
                    "legacy-unverified", job.getCreatedAt(), 0));
            job.markLaunchUnknown("Legacy job may have dispatched without a launch receipt; capacity remains reserved");
        } else if (job.getType() == ScanJobType.AJAX_SPIDER) {
            job.markLaunchUnknown(job.hasObservationRun()
                    ? "The accepted AJAX run has no current observation. Capacity remains held."
                    : "ZAP accepted the crawl without a companion run ID. Capacity remains held.");
            job.clearClaim();
        } else {
            job.markTrackingLost();
        }
    }

    /** Apply the workspace, observation, and state checks to the same locked receipt that releases capacity. */
    public synchronized ScanJob confirmTrackingLostStopped(String jobId, String attemptId, long expectedVersion,
            ScanJob.StopConfirmation confirmation, Consumer<ScanJob> requireVisible) {
        if (inFlight.containsKey(attemptId)) {
            throw new IllegalStateException("The originating controller still has an in-flight start");
        }
        return store.reconcileLaunchAttempt(jobId, attemptId, expectedVersion, job -> {
            requireVisible.accept(job);
            // Both kinds of hold can outlive their controller. Read after locking the receipt
            // so an observation committed while waiting for the lock can veto the release.
            if (job.isReconcilableHold() && job.hasObservationRun()) {
                var read = store.readForReconciliation(job);
                ScanEngineObservation sample = read.sample();
                Instant now = read.readAt();
                if (sample != null && sample.blocksStopConfirmation(job, now)) {
                    throw new IllegalStateException(
                            "Cannot confirm stopped while ZAP companion observation shows this scan is still RUNNING");
                }
                // Independent confirmation must never replace a verified outcome or claim credit for it.
                if ((job.getStatus() == ScanJobStatus.TRACKING_LOST || (sample != null
                        && sample.engineState() == ScanEngineObservation.EngineState.INTERRUPTED))
                        && job.applyCompanionObservation(sample, now)) {
                    return true;
                }
                if (sample != null && !sample.hasFutureTimestamp(now) && job.canSettleFromCompanion(sample)) {
                    throw new IllegalStateException(
                            "ZAP companion observation already recorded a terminal outcome for this job; "
                                    + "check status to auto-settle it instead of reconciling as cancelled");
                }
                var delivery = job.getLaunchAttempt().crawlStop();
                // A delivery authorized just before the deadline can still be on the wire.
                // This grace period restricts manual clearance only. It never permits a resend.
                if (delivery != null && !delivery.acknowledged() && (job.getCancelDeadlineAt() == null
                        || now.minusMillis(EngineScanExecution.COMPANION_STOP_TIMEOUT_MS).isBefore(job.getCancelDeadlineAt()))) {
                    throw new IllegalStateException("Stop delivery may still be in flight. Check the original operation again.");
                }
            }
            job.confirmTrackingLostStopped(confirmation);
            return true;
        }).orElseThrow(() -> new IllegalStateException("Launch attempt or reconciliation version changed; refresh status"));
    }

    /** A lease can expire during a queue sweep. Reclaiming it never transfers launch authority. */
    public boolean isForeignLaunch(ScanJob job) {
        return job.getLaunchAttempt() != null && !controllerId.equals(job.getLaunchAttempt().controllerId());
    }

    /** Native stop is restricted to the separately serialized singleton AJAX lifecycle. */
    public void executeOwnedStop(ScanJobStopRequest request, Runnable stopAndConfirm) {
        if (request.jobId() == null || request.launchAttemptId() == null) {
            throw new IllegalStateException("Native stop requires exact durable launch ownership");
        }
        store.updateLaunchAttempt(request.jobId(), request.launchAttemptId(), request.resolutionVersion(), job -> {
            if (job.getStatus() != ScanJobStatus.RUNNING || isForeignLaunch(job) || job.requiresCompanionStop()
                    || job.getType() != request.type()
                    || !Objects.equals(job.getZapScanId(), request.scanId())
                    || !Objects.equals(job.acceptanceOrigin(), request.origin()) || !job.isCancellationRequested()) {
                throw new IllegalStateException("Native stop ownership is held, stale or not cancellation-authorized");
            }
            // The store holds its transaction/row lock until this bounded native action returns.
            // The stored receipt cannot change between the ownership check and the stop.
            stopAndConfirm.run();
            return job;
        }).orElseThrow(() -> new IllegalStateException("Native stop receipt changed before dispatch"));
    }

    public final class StartAttempt implements NativeScanLaunch {
        private final ScanJobStartTarget target;
        private final ScanJob.LaunchAttempt attempt;
        private EngineReportAccess.ReportContext context;
        private boolean databaseReport;
        private ScanJob.ReportSkipReason reportSkipReason;
        private boolean dispatched;

        private StartAttempt(ScanJobStartTarget target, ScanJob.LaunchAttempt attempt) {
            this.target = target;
            this.attempt = attempt;
        }

        // Never hold the queue monitor or a database lock while asking the companion for its identity.
        private EngineReportAccess.ReportContext reportContext() {
            // A primary-only snapshot cannot establish which configured instance accepted the job.
            if (reports == null || workspaces == null || !target.type().isActiveFamily()
                    || reports.requiresAcceptedOrigin()) return null;
            try {
                return reports.reportContext();
            } catch (RuntimeException _) {
                log.warn("Report companion unavailable. Per-run reporting disabled for job {}", target.jobId());
                return null;
            }
        }

        void verifyBeforePreparation() {
            routing.verifyBeforePreparation(target);
        }

        @Override public EngineReportAccess.ReportContext expectedContext() {
            var intent = target.routingIntent();
            return intent == null ? null : new EngineReportAccess.ReportContext(intent.instanceId(), intent.sessionId());
        }

        @Override public boolean preserveReport() {
            return databaseReport;
        }

        @Override public void beforeDispatch() {
            if (target.type().isActiveFamily() && target.routingIntent() != null && databaseReports != null) {
                var restriction = databaseReports.savingRestriction();
                databaseReport = restriction.isEmpty();
                reportSkipReason = restriction.orElse(null);
            }
            if (target.routingIntent() == null) context = reportContext();
            else routing.verifyBeforeDispatch(target);
            begin(this);
        }
        @Override public void accepted(String scanId) { accepted(scanId, null); }
        @Override public void accepted(String scanId, ScanJob.AcceptanceOrigin origin) {
            persistCompletion(() -> accept(this, scanId, origin));
        }
        public void rejected() { persistCompletion(() -> ScanJobLaunchSafety.this.rejected(this)); }
        public void failed() { persistCompletion(() -> failedStart(this, false)); }
        void withheld() { persistCompletion(() -> failedStart(this, true)); }
        public void finished() { inFlight.remove(attempt.id(), this); }
    }

    static void persistCompletion(Runnable completion) {
        // A transport can finish during shutdown with the interrupt flag set. Save the observation first.
        boolean interrupted = Thread.interrupted();
        try { completion.run(); }
        finally { if (interrupted) Thread.currentThread().interrupt(); }
    }

    @Override
    @PreDestroy
    public synchronized void close() {
        closed = true;
    }
}
