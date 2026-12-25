package mcp.server.zap.core.service.queue;

import jakarta.annotation.PreDestroy;
import java.time.Instant;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Consumer;
import lombok.extern.slf4j.Slf4j;
import mcp.server.zap.core.gateway.EngineReportAccess;
import mcp.server.zap.core.gateway.NativeScanLaunch;
import mcp.server.zap.core.gateway.ScanTrackingLostException;
import mcp.server.zap.core.model.ScanJob;
import mcp.server.zap.core.model.ScanJobStatus;
import mcp.server.zap.core.model.ScanJobType;
import mcp.server.zap.core.service.jobstore.PostgresScanJobStore;
import mcp.server.zap.core.service.jobstore.ScanJobStore;
import mcp.server.zap.core.service.jobstore.SqliteScanJobStore;
import mcp.server.zap.core.service.protection.ClientWorkspaceResolver;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/** Write-ahead launch ownership. A renewable claim never substitutes for an external-effect receipt. */
@Service
@Slf4j
public class ScanJobLaunchSafety implements AutoCloseable {
    private final ScanJobStore store;
    private EngineReportAccess reports;
    private ClientWorkspaceResolver workspaces;

    @Autowired(required = false)
    void configureReports(EngineReportAccess reports, ClientWorkspaceResolver workspaces,
                          @Value("${zap.report.retained-enabled:false}") boolean enabled) {
        if (enabled) {
            this.reports = reports;
            this.workspaces = workspaces;
        }
    }

    private final boolean singleController;
    private final Set<String> recoveredHolds = new HashSet<>();
    private boolean closed;
    private final String controllerId = UUID.randomUUID().toString();
    private String workerId = controllerId;
    private long claimLeaseMs = 15000L;
    private final ConcurrentMap<String, StartAttempt> inFlight = new ConcurrentHashMap<>();
    private final Set<String> legacyAtStartup = new HashSet<>();
    private boolean recovered;

    public ScanJobLaunchSafety(ScanJobStore store) {
        this.store = store;
        singleController = store instanceof SqliteScanJobStore sqlite && sqlite.isFileBacked();
    }

    public synchronized void recover() {
        if (recovered) return;
        store.validateStoredStatuses();
        if (singleController) recoverLocalJobs();
        else fenceOrphanedReceipts(true);
        recovered = true;
    }

    /** The exclusive local database lock proves that no previous local controller can still own a claim. */
    private void recoverLocalJobs() {
        var committed = store.updateUnfinished(jobs -> {
            for (ScanJob job : jobs) {
                // A worker may have claimed this row. Native dispatch requires a committed launch attempt.
                if (job.getStatus() == ScanJobStatus.QUEUED && job.getLaunchAttempt() == null
                        && job.getZapScanId() == null) {
                    if (job.isCancellationRequested()) job.markCancelled();
                    else job.markFailed("Controller restarted before dispatch; submit a new job to run this request");
                    continue;
                }
                if (job.getLaunchAttempt() == null) {
                    job.restoreLaunchAttempt(new ScanJob.LaunchAttempt(UUID.randomUUID().toString(),
                            "legacy-unverified", job.getCreatedAt(), 0));
                }
                job.clearClaim();
                if (job.getStatus() != ScanJobStatus.TRACKING_LOST && job.getStatus() != ScanJobStatus.START_OUTCOME_UNKNOWN) {
                    job.markLaunchUnknown("Controller restarted with an outstanding native launch; capacity remains reserved");
                }
            }
            return jobs;
        });
        for (ScanJob job : committed) {
            recoveredHolds.add(job.getId());
        }
    }

    public synchronized void configureWorker(String workerId, long claimLeaseMs) {
        if (recovered) throw new IllegalStateException("Launch ownership must be configured before recovery");
        this.workerId = Objects.requireNonNull(workerId);
        this.claimLeaseMs = claimLeaseMs;
    }

    public synchronized void refreshHolds() {
        recover();
        if (!singleController) fenceOrphanedReceipts(false);
    }

    private void fenceOrphanedReceipts(boolean initialRecovery) {
        Instant now = Instant.now();
        store.updateUnfinished(jobs -> {
            // Before v0.18, a separate cleanup job prevented retries of its original request.
            if (initialRecovery && store instanceof PostgresScanJobStore
                    && jobs.stream().anyMatch(job -> job.getParameters().containsKey("cleanupOfJobId"))) {
                throw new IllegalStateException("PostgreSQL has unfinished legacy cleanup jobs. "
                        + "Queue recovery stopped to prevent duplicate scans. Check the original ZAP instance.");
            }
            for (ScanJob job : jobs) {
                if (initialRecovery && job.getLaunchAttempt() == null && !job.getStatus().isTerminal()
                        && (job.getStatus() == ScanJobStatus.RUNNING
                        || (job.getStatus() == ScanJobStatus.QUEUED && job.getClaimOwnerId() != null))) {
                    legacyAtStartup.add(job.getId());
                }
                if (job.getStatus().isTerminal() || job.getStatus() == ScanJobStatus.TRACKING_LOST || liveSiblingOwns(job, now)) continue;
                if (legacyAtStartup.contains(job.getId()) && job.getLaunchAttempt() == null
                        && (job.getStatus() == ScanJobStatus.RUNNING
                        || (job.getStatus() == ScanJobStatus.QUEUED && job.getClaimOwnerId() != null))) {
                    job.restoreLaunchAttempt(new ScanJob.LaunchAttempt(UUID.randomUUID().toString(),
                            "legacy-unverified", job.getCreatedAt(), 0));
                    job.markLaunchUnknown("Legacy job may have dispatched without a launch receipt; capacity remains reserved");
                }
                if (job.getLaunchAttempt() != null || job.getClaimOwnerId() == null) legacyAtStartup.remove(job.getId());
                ScanJob.LaunchAttempt attempt = job.getLaunchAttempt();
                if (attempt != null && !controllerId.equals(attempt.controllerId())
                        && job.getStatus() != ScanJobStatus.START_OUTCOME_UNKNOWN) {
                    job.markLaunchUnknown("Launch owner is no longer live; ownership of its native scan ID is unknown");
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
        return closed || !recoveredHolds.isEmpty();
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
                job.restoreLaunchAttempt(job.getLaunchAttempt().withAcceptanceOrigin(origin));
            }
            if (start.context != null) {
                var workspace = workspaces.resolveWorkspaceId(job.getRequesterId());
                job.restoreLaunchAttempt(job.getLaunchAttempt().withReport(
                        new ScanJob.ReportBinding(start.context.sessionId(), workspace, start.context.instanceId())));
            }
            job.markRunning(scanId);
            Instant now = Instant.now();
            job.claim(workerId, now, now.plusMillis(claimLeaseMs));
            return job;
        }).orElseThrow(() -> new IllegalStateException("Launch ownership changed; late native receipt was not adopted"));
    }

    private synchronized void unknown(StartAttempt start, String reason) {
        if (!start.dispatched) return;
        store.updateLaunchAttempt(start.target.jobId(), start.attempt.id(), start.attempt.resolutionVersion(), job -> {
            // An accepted receipt remains pollable even if its caller never received a reply.
            if (job.hasUnresolvedLaunch()) {
                job.markLaunchUnknown(reason);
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

    /** Called with the job store lock held after comparing the polled ID and claim or stop receipt. */
    void holdTrackingLost(ScanJob job) {
        job.markTrackingLost();
    }

    /** Apply the workspace and state checks to the same locked receipt that releases capacity. */
    public synchronized ScanJob confirmTrackingLostStopped(String jobId, String attemptId, long expectedVersion,
            ScanJob.StopConfirmation confirmation, Consumer<ScanJob> requireVisible) {
        if (inFlight.containsKey(attemptId)) {
            throw new IllegalStateException("The originating controller still has an in-flight start");
        }
        ScanJob committed = store.updateLaunchAttempt(jobId, attemptId, expectedVersion, job -> {
            requireVisible.accept(job);
            job.confirmTrackingLostStopped(confirmation);
            return job;
        }).orElseThrow(() -> new IllegalStateException("Launch attempt or reconciliation version changed; refresh status"));
        recoveredHolds.remove(jobId);
        return committed;
    }

    /** Serialize a bounded stop with operator resolution using the same durable attempt/version lock. */
    public void executeOwnedStop(ScanJobStopRequest request, Runnable stopAndConfirm) {
        if (request.jobId() == null || request.launchAttemptId() == null) {
            throw new IllegalStateException("Native stop requires exact durable launch ownership");
        }
        store.updateLaunchAttempt(request.jobId(), request.launchAttemptId(), request.resolutionVersion(), job -> {
            if (job.getStatus() != ScanJobStatus.RUNNING || job.getType() != request.type()
                    || !Objects.equals(job.getZapScanId(), request.scanId()) || !job.isCancellationRequested()) {
                throw new IllegalStateException("Native stop ownership is held, stale or not cancellation-authorized");
            }
            // The store holds its transaction/row lock until this bounded native action returns.
            // The stored receipt cannot change between the ownership check and the stop.
            try {
                stopAndConfirm.run();
            } catch (ScanTrackingLostException loss) {
                if (job.getType() == ScanJobType.AJAX_SPIDER || !loss.scanId().equals(job.getZapScanId())) throw loss;
                holdTrackingLost(job);
            }
            return job;
        }).orElseThrow(() -> new IllegalStateException("Native stop receipt changed before dispatch"));
    }

    public final class StartAttempt implements NativeScanLaunch {
        private final ScanJobStartTarget target;
        private final ScanJob.LaunchAttempt attempt;
        private EngineReportAccess.ReportContext context;
        private boolean dispatched;

        private StartAttempt(ScanJobStartTarget target, ScanJob.LaunchAttempt attempt) {
            this.target = target;
            this.attempt = attempt;
        }

        // Never hold the queue monitor or a database lock while asking the companion for its identity.
        private EngineReportAccess.ReportContext reportContext() {
            if (reports == null || !target.type().isActiveFamily()) return null;
            try {
                return reports.reportContext();
            } catch (RuntimeException _) {
                log.warn("Report companion unavailable. Per-run reporting disabled for job {}", target.jobId());
                return null;
            }
        }

        @Override public void beforeDispatch() {
            context = reportContext();
            begin(this);
        }
        @Override public void accepted(String scanId) { accepted(scanId, null); }
        @Override public void accepted(String scanId, ScanJob.AcceptanceOrigin origin) {
            persistCompletion(() -> accept(this, scanId, origin));
        }
        public void rejected() { persistCompletion(() -> ScanJobLaunchSafety.this.rejected(this)); }
        public void failed() { persistCompletion(() -> unknown(this, "Native start outcome is unknown; automatic relaunch is disabled")); }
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
