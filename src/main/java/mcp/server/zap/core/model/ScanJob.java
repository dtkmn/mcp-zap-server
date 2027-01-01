package mcp.server.zap.core.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.relational.core.mapping.InsertOnlyProperty;

/**
 * Mutable queue job state used by scan orchestration and persistence.
 */
public class ScanJob {
    public static final String TRACKING_LOST_MESSAGE = "Tracking lost. Final scan result unknown.";

    @Id
    @Column("job_id")
    private String id;
    @Column("job_type")
    private ScanJobType type;
    @Column("parameters_json")
    private Map<String, String> parameters;
    private Instant createdAt;
    private int maxAttempts;
    private String requesterId;
    private String idempotencyKey;
    @InsertOnlyProperty
    @Column("routing_intent_json")
    private RoutingIntent routingIntent;

    private ScanJobStatus status;
    @Column("attempt_count")
    private int attempts;
    private String zapScanId;
    private String lastError;
    private Instant startedAt;
    private Instant completedAt;
    private Instant nextAttemptAt;
    private Instant busyWaitStartedAt;
    private int busyWaitCount;
    private Instant cancelRequestedAt;
    private Instant cancelDeadlineAt;
    private Instant cancelNextAttemptAt;
    private int cancelAttemptCount;
    private int lastKnownProgress;
    // Before V17 zero meant either "no measurement" or a real 0%. Nonzero values are unambiguous.
    private boolean zeroProgressMeasured;
    private int queuePosition;
    private String claimOwnerId;
    private String claimFenceId;
    private Instant claimHeartbeatAt;
    private Instant claimExpiresAt;
    @Column("launch_attempt_json")
    private LaunchAttempt launchAttempt;
    private Instant updatedAt;

    public void touchStoredTimestamp() {
        this.updatedAt = Instant.now();
    }

    @JsonIgnore
    public Instant getUpdatedAt() {
        return updatedAt;
    }

    /** The verified destination at admission. Only an acknowledgement establishes acceptance. */
    public record RoutingIntent(UUID instanceId, UUID sessionId, UUID authSessionId, String workspaceId) {
        public RoutingIntent {
            if (instanceId == null || sessionId == null || workspaceId == null || workspaceId.isBlank()) {
                throw new IllegalArgumentException("Routing requires a ZAP instance, session and workspace");
            }
        }
    }

    @JsonIgnore
    public RoutingIntent getRoutingIntent() {
        return routingIntent;
    }

    /** Copy a job's original intent, including null on rows admitted before routing was recorded. */
    public ScanJob restoreRoutingIntent(RoutingIntent intent) {
        if (routingIntent != null && !routingIntent.equals(intent)) {
            throw new IllegalStateException("The queued job's routing intent is immutable");
        }
        routingIntent = intent;
        return this;
    }

    /** Delivery acknowledgement is separate from the later terminal observation. */
    public record CrawlStop(long afterSeq, boolean acknowledged) {
        public CrawlStop {
            if (afterSeq <= 0) throw new IllegalArgumentException("A stop requires a running observation");
        }
    }

    /** Why automatic saving was skipped at dispatch. A missing reason says nothing about older attempts. */
    public enum ReportSkipReason { DISABLED, POLICY_LOOKUP_FAILED }

    /** A receipt fence for one native start, independent of the renewable worker lease. */
    @JsonIgnoreProperties("engineIncarnation")
    public record LaunchAttempt(String id, String controllerId, Instant dispatchedAt, long resolutionVersion,
                                StopConfirmation stopConfirmation,
                                @JsonInclude(JsonInclude.Include.NON_NULL) ReportBinding report,
                                @JsonInclude(JsonInclude.Include.NON_NULL) AcceptanceOrigin acceptanceOrigin,
                                @JsonInclude(JsonInclude.Include.NON_NULL) CrawlStop crawlStop,
                                @JsonInclude(JsonInclude.Include.NON_NULL) ReportSkipReason reportSkipReason) {
        public LaunchAttempt(String id, String controllerId, Instant dispatchedAt, long resolutionVersion,
                             StopConfirmation stopConfirmation, ReportBinding report, AcceptanceOrigin acceptanceOrigin,
                             CrawlStop crawlStop) {
            this(id, controllerId, dispatchedAt, resolutionVersion, stopConfirmation, report, acceptanceOrigin,
                    crawlStop, null);
        }

        public LaunchAttempt(String id, String controllerId, Instant dispatchedAt, long resolutionVersion,
                             StopConfirmation stopConfirmation, ReportBinding report, AcceptanceOrigin acceptanceOrigin) {
            this(id, controllerId, dispatchedAt, resolutionVersion, stopConfirmation, report, acceptanceOrigin, null);
        }

        public LaunchAttempt(String id, String controllerId, Instant dispatchedAt, long resolutionVersion,
                             StopConfirmation stopConfirmation, ReportBinding report) {
            this(id, controllerId, dispatchedAt, resolutionVersion, stopConfirmation, report, null);
        }

        public LaunchAttempt(String id, String controllerId, Instant dispatchedAt, long resolutionVersion,
                             StopConfirmation stopConfirmation) {
            this(id, controllerId, dispatchedAt, resolutionVersion, stopConfirmation, null);
        }

        public LaunchAttempt withReport(ReportBinding binding) {
            return new LaunchAttempt(id, controllerId, dispatchedAt, resolutionVersion, stopConfirmation,
                    binding, acceptanceOrigin, crawlStop, reportSkipReason);
        }

        public LaunchAttempt withAcceptanceOrigin(AcceptanceOrigin origin) {
            return withAcceptanceOrigin(origin, reportSkipReason);
        }

        public LaunchAttempt withAcceptanceOrigin(AcceptanceOrigin origin, ReportSkipReason skipReason) {
            if (acceptanceOrigin != null && (!acceptanceOrigin.equals(origin) || reportSkipReason != skipReason)) {
                throw new IllegalStateException("The accepting instance, session and report decision are immutable");
            }
            return new LaunchAttempt(id, controllerId, dispatchedAt, resolutionVersion, stopConfirmation,
                    report, origin, crawlStop, skipReason);
        }

        private LaunchAttempt withResolution(long version, StopConfirmation confirmation, CrawlStop stop) {
            return new LaunchAttempt(id, controllerId, dispatchedAt, version, confirmation,
                    report, acceptanceOrigin, stop, reportSkipReason);
        }

        public LaunchAttempt(String id, String controllerId, Instant dispatchedAt, long resolutionVersion) {
            this(id, controllerId, dispatchedAt, resolutionVersion, null);
        }

        public LaunchAttempt {
            if (reportSkipReason != null && (acceptanceOrigin == null
                    || (report != null && report.storage() == ReportStorage.POSTGRESQL))) {
                throw new IllegalArgumentException("A skipped automatic save requires acceptance without a PostgreSQL report");
            }
            if (crawlStop != null && (acceptanceOrigin == null
                    || acceptanceOrigin.observationRunId() == null)) {
                throw new IllegalArgumentException("A crawl stop reservation requires a bound observation");
            }
            if (id == null || id.isBlank() || controllerId == null || controllerId.isBlank()
                    || dispatchedAt == null || resolutionVersion < 0) {
                throw new IllegalArgumentException("A launch attempt requires its immutable identity and dispatch time");
            }
        }
    }

    /** Source identifiers returned in the acknowledgement that accepted this crawl. */
    public record AcceptanceOrigin(
            UUID instanceId,
            UUID sessionId,
            @JsonInclude(JsonInclude.Include.NON_NULL) UUID observationRunId
    ) {
        public AcceptanceOrigin(UUID instanceId, UUID sessionId) {
            this(instanceId, sessionId, null);
        }

        public AcceptanceOrigin {
            Objects.requireNonNull(instanceId, "instanceId");
            Objects.requireNonNull(sessionId, "sessionId");
        }
    }

    /** A missing storage field identifies a historical file receipt. Never reinterpret it on upgrade. */
    public enum ReportStorage { FILE, POSTGRESQL }

    public boolean hasDatabaseReport() {
        return launchAttempt != null && launchAttempt.report() != null
                && launchAttempt.report().storage() == ReportStorage.POSTGRESQL;
    }

    public record ReportBinding(UUID sessionId, String workspaceId, String sha256, Instant publishedAt,
                                @JsonInclude(JsonInclude.Include.NON_NULL) UUID instanceId,
                                ReportStorage storage) {
        public ReportBinding(UUID sessionId, String workspaceId, String sha256, Instant publishedAt, UUID instanceId) {
            this(sessionId, workspaceId, sha256, publishedAt, instanceId, ReportStorage.FILE);
        }

        public ReportBinding(UUID sessionId, String workspaceId) {
            this(sessionId, workspaceId, null, null, null);
        }

        public ReportBinding(UUID sessionId, String workspaceId, UUID instanceId) {
            this(sessionId, workspaceId, null, null, instanceId);
        }

        public ReportBinding(UUID sessionId, String workspaceId, String sha256, Instant publishedAt) {
            this(sessionId, workspaceId, sha256, publishedAt, null);
        }

        public ReportBinding {
            if (storage == null) storage = ReportStorage.FILE;
            if (sessionId == null || workspaceId == null || workspaceId.isBlank()
                    || (storage == ReportStorage.POSTGRESQL && instanceId == null)
                    || (sha256 == null) != (publishedAt == null)
                    || (sha256 != null && !sha256.matches("[0-9a-f]{64}"))) {
                throw new IllegalArgumentException("Invalid retained report binding");
            }
        }
    }

    /** The operator's account of why this exact native execution can no longer be running. */
    public record StopConfirmation(String operatorId, String reason) {
        public StopConfirmation {
            if (operatorId == null || operatorId.isBlank()) {
                throw new IllegalArgumentException("An authenticated operator is required");
            }
            if (reason == null || reason.isBlank() || reason.length() > 512
                    || reason.codePoints().anyMatch(c -> Character.isISOControl(c) || c == 0x2028 || c == 0x2029)) {
                throw new IllegalArgumentException("Provide a single-line confirmation reason of up to 512 characters");
            }
            reason = reason.strip();
        }
    }

    public LaunchAttempt getLaunchAttempt() {
        return launchAttempt;
    }

    /** Keep the accepting instance, session and observation run together on every follow-up. */
    public AcceptanceOrigin acceptanceOrigin() {
        return launchAttempt == null ? null : launchAttempt.acceptanceOrigin();
    }

    public StopConfirmation stopConfirmation() {
        return launchAttempt != null ? launchAttempt.stopConfirmation() : null;
    }

    public boolean trackingWasLost() {
        return status == ScanJobStatus.TRACKING_LOST || stopConfirmation() != null;
    }

    /** True when this job is held in an ambiguous state eligible for operator stop reconciliation. */
    public boolean isReconcilableHold() {
        return (status == ScanJobStatus.TRACKING_LOST || status == ScanJobStatus.START_OUTCOME_UNKNOWN)
                && launchAttempt != null;
    }

    /** Restore launch metadata without treating an incomplete launch as retryable work. */
    public ScanJob restoreLaunchAttempt(LaunchAttempt launchAttempt) {
        this.launchAttempt = launchAttempt;
        return this;
    }

    public boolean hasObservationRun() {
        return launchAttempt != null && launchAttempt.acceptanceOrigin() != null
                && launchAttempt.acceptanceOrigin().observationRunId() != null;
    }

    /** Only the deprecated, singleton AJAX lifecycle has a separate native stop. */
    public boolean requiresCompanionStop() {
        return type != ScanJobType.AJAX_SPIDER;
    }

    public boolean awaitingCompanionStop() {
        return status == ScanJobStatus.RUNNING && requiresCompanionStop() && isCancellationRequested();
    }

    /** Only an acknowledged, individually addressable run supports a guarded stop. */
    public boolean hasBoundRunForStop() {
        return type != ScanJobType.AJAX_SPIDER && hasVerifiedNativeRun();
    }

    public boolean hasVerifiedNativeRun() {
        if (!hasVerifiedOrigin()) return false;
        try {
            int nativeId = Integer.parseInt(zapScanId);
            return nativeId >= 0 && Integer.toString(nativeId).equals(zapScanId);
        } catch (NumberFormatException _) {
            return false;
        }
    }

    private boolean hasVerifiedOrigin() {
        if (!hasObservationRun() || "legacy-unverified".equals(launchAttempt.controllerId())) return false;
        AcceptanceOrigin origin = acceptanceOrigin();
        return routingIntent == null || (routingIntent.instanceId().equals(origin.instanceId())
                && routingIntent.sessionId().equals(origin.sessionId()));
    }

    /** Apply a terminal sample from this exact receipt while the running row is locked. */
    public boolean applyObservedEnd(ScanEngineObservation sample, Instant now) {
        if (status != ScanJobStatus.RUNNING || awaitingCompanionStop() || sample == null || !sample.matches(this)
                || !followsCrawlStop(sample) || sample.hasFutureTimestamp(now)) return false;
        if (sample.engineState() == ScanEngineObservation.EngineState.INTERRUPTED) {
            return applyCompanionObservation(sample, now);
        }
        if (sample.engineState() == ScanEngineObservation.EngineState.STOPPED_OUTCOME_UNKNOWN) {
            markStopped(sample.progressPercent());
            return true;
        }
        if (sample.engineState() == ScanEngineObservation.EngineState.FINISHED && !type.hasUnconfirmedNativeStop()) {
            markSucceeded(100);
            return true;
        }
        return false;
    }

    public boolean needsStopCorrection(ScanEngineObservation sample, Instant now) {
        return sample != null && sample.isVerifiedStopFor(this, now) && followsCrawlStop(sample)
                && (status == ScanJobStatus.SUCCEEDED || (status == ScanJobStatus.STOPPED
                && !Objects.equals(getLastKnownProgressPercent(), sample.progressPercent())));
    }

    /** Correct only a terminal result. Preserve its position in history, launch receipt and pinned bytes. */
    public ScanJob correctObservedStop(ScanEngineObservation sample, Instant now) {
        if (needsStopCorrection(sample, now)) {
            status = ScanJobStatus.STOPPED;
            recordProgress(sample.progressPercent());
        }
        return this;
    }

    public void beginLaunch(LaunchAttempt attempt) {
        if (status != ScanJobStatus.QUEUED || launchAttempt != null || isCancellationRequested()) {
            throw new IllegalStateException("Only an uncancelled queued job can begin a native launch");
        }
        launchAttempt = Objects.requireNonNull(attempt);
        status = ScanJobStatus.STARTING;
        attempts += 1;
        startedAt = attempt.dispatchedAt();
        nextAttemptAt = null;
        queuePosition = 0;
        lastError = null;
    }

    public void markLaunchUnknown(String reason) {
        if (status.isTerminal()) {
            return;
        }
        status = ScanJobStatus.START_OUTCOME_UNKNOWN;
        lastError = reason;
        nextAttemptAt = null;
        completedAt = null;
        queuePosition = 0;
    }

    public boolean hasUnresolvedLaunch() {
        return status == ScanJobStatus.STARTING || status == ScanJobStatus.START_OUTCOME_UNKNOWN;
    }

    /** Check the saved evidence for a TRACKING_LOST job or journal receipt. */
    public static void validateTrackingLoss(ScanJobType type, String scanId, int lastKnownProgress) {
        if (scanId == null || scanId.isBlank()) {
            throw new IllegalArgumentException("Tracking loss requires a saved scan ID");
        }
        if (type == ScanJobType.AJAX_SPIDER) {
            throw new IllegalArgumentException("AJAX Spider cannot record tracking loss");
        }
        if (lastKnownProgress < 0 || lastKnownProgress > 100) {
            throw new IllegalArgumentException("Last-known progress must be between 0 and 100");
        }
    }

    /** Hold the last confirmed receipt and progress; a missing scan does not prove termination. */
    public void markTrackingLost() {
        if (status != ScanJobStatus.RUNNING) {
            throw new IllegalStateException("Only a running job can lose tracking");
        }
        try {
            validateTrackingLoss(type, zapScanId, lastKnownProgress);
        } catch (IllegalArgumentException invalidState) {
            throw new IllegalStateException(invalidState.getMessage(), invalidState);
        }
        status = ScanJobStatus.TRACKING_LOST;
        lastError = TRACKING_LOST_MESSAGE;
        cancelNextAttemptAt = null;
        clearClaim();
    }

    /** Retire a held TRACKING_LOST or START_OUTCOME_UNKNOWN receipt after explicit operator confirmation. */
    public void confirmTrackingLostStopped(StopConfirmation confirmation) {
        if (!isReconcilableHold()) {
            throw new IllegalStateException(
                    "Only a TRACKING_LOST or START_OUTCOME_UNKNOWN job with a saved launch attempt can be confirmed stopped");
        }
        launchAttempt = launchAttempt.withResolution(launchAttempt.resolutionVersion() + 1,
                Objects.requireNonNull(confirmation), launchAttempt.crawlStop());
        markCancelled();
    }

    /** A delayed start without a scan number still records cancellation intent. */
    public boolean needsObservedStop() {
        return status == ScanJobStatus.TRACKING_LOST
                || (status == ScanJobStatus.START_OUTCOME_UNKNOWN && zapScanId != null && !zapScanId.isBlank())
                || (status == ScanJobStatus.RUNNING && requiresCompanionStop());
    }

    public boolean usesObservedStop() {
        return needsObservedStop() && hasBoundRunForStop();
    }

    public boolean hasPendingCrawlStop() {
        return isCancellationPending() && usesObservedStop();
    }

    public boolean matchesPendingCrawlStop(ScanJob expected) {
        return hasPendingCrawlStop() && expected.hasPendingCrawlStop() && status == expected.status
                && Objects.equals(claimOwnerId, expected.claimOwnerId) && Objects.equals(claimFenceId, expected.claimFenceId)
                && id.equals(expected.id) && type == expected.type && Objects.equals(requesterId, expected.requesterId)
                && Objects.equals(routingIntent, expected.routingIntent) && launchAttempt.equals(expected.launchAttempt)
                && zapScanId.equals(expected.zapScanId) && cancelRequestedAt.equals(expected.cancelRequestedAt)
                && cancelDeadlineAt.equals(expected.cancelDeadlineAt) && cancelNextAttemptAt.equals(expected.cancelNextAttemptAt);
    }

    /** The original controller needs its live lease. A held receipt needs the opposite. */
    public boolean permitsCrawlStop(String controllerId, String workerId, Instant now) {
        if (!hasPendingCrawlStop()) return false;
        if (isReconcilableHold()) return !hasLiveClaim(now);
        return launchAttempt.controllerId().equals(controllerId) && isClaimedBy(workerId)
                && claimFenceId != null && hasLiveClaim(now);
    }

    /** Fence other deliveries and stale operator decisions before sending one bound stop. */
    public void reserveCrawlStop(ScanEngineObservation running, String controllerId, String workerId, Instant now) {
        if (!permitsCrawlStop(controllerId, workerId, now)
                || launchAttempt.crawlStop() != null
                || now.isBefore(cancelNextAttemptAt) || !now.isBefore(cancelDeadlineAt)
                || !running.isCurrentRunningFor(this, now, ScanEngineObservation.DEFAULT_STALE_AFTER)) {
            throw new IllegalStateException("A stop requires a current run with no prior delivery");
        }
        launchAttempt = launchAttempt.withResolution(launchAttempt.resolutionVersion() + 1, null,
                new CrawlStop(running.observedSeq(), false));
        deferCancellationAttempt(cancelDeadlineAt);
    }

    /** Undo only a proven pre-dispatch skip, never an unacknowledged network attempt. */
    public ScanJob withdrawUnsentCrawlStop(LaunchAttempt reserved) {
        if (usesObservedStop() && isCancellationRequested() && launchAttempt.equals(reserved)
                && reserved.crawlStop() != null && !reserved.crawlStop().acknowledged()) {
            launchAttempt = reserved.withResolution(reserved.resolutionVersion() + 1, null, null);
            if (isCancellationPending()) deferCancellationAttempt(cancelRequestedAt);
        }
        return this;
    }

    public void acknowledgeCrawlStop() {
        if (!hasPendingCrawlStop() || launchAttempt.crawlStop() == null) {
            throw new IllegalStateException("The stop has no matching reservation");
        }
        launchAttempt = launchAttempt.withResolution(launchAttempt.resolutionVersion(), null,
                new CrawlStop(launchAttempt.crawlStop().afterSeq(), true));
    }

    /** A terminal observation must follow the running sample used to reserve a stop. */
    public boolean followsCrawlStop(ScanEngineObservation observation) {
        return launchAttempt == null || launchAttempt.crawlStop() == null
                || observation.observedSeq() > launchAttempt.crawlStop().afterSeq();
    }

    public boolean awaitsCompanionSettlement() {
        return status == ScanJobStatus.START_OUTCOME_UNKNOWN
                || (status == ScanJobStatus.TRACKING_LOST && hasObservationRun())
                || (status == ScanJobStatus.RUNNING && hasObservationRun());
    }

    /** An explicit MISSING from the bound observer permits reconciliation, never a slot release. */
    public boolean canApplyCompanionObservation(ScanEngineObservation observation, Instant now) {
        if (observation == null || observation.hasFutureTimestamp(now)) return false;
        if (observation.engineState() == ScanEngineObservation.EngineState.MISSING) {
            return awaitingCompanionStop() && hasBoundRunForStop() && observation.matches(this)
                    && followsCrawlStop(observation);
        }
        return canSettleFromCompanion(observation);
    }

    public boolean applyCompanionObservation(ScanEngineObservation observation, Instant now) {
        if (!canApplyCompanionObservation(observation, now)) return false;
        if (observation.engineState() == ScanEngineObservation.EngineState.MISSING) {
            markTrackingLost();
        } else {
            settleFromCompanionObservation(observation);
        }
        return true;
    }

    /** Only terminal evidence for this receipt can release capacity. A missing run proves nothing. */
    public boolean canSettleFromCompanion(ScanEngineObservation observation) {
        if (!awaitsCompanionSettlement() || observation == null || !observation.matches(this)
                || !followsCrawlStop(observation)) {
            return false;
        }
        // Only the companion's protected previous-boot transition can attest interruption.
        // Ordinary RUNNING polls still own all other results unless a stop is pending.
        boolean settleNormally = status != ScanJobStatus.RUNNING || (awaitingCompanionStop() && hasBoundRunForStop());
        return switch (observation.engineState()) {
            case INTERRUPTED -> type == ScanJobType.AJAX_SPIDER ? hasVerifiedOrigin() : hasVerifiedNativeRun();
            case FINISHED -> settleNormally && !type.hasUnconfirmedNativeStop();
            case STOPPED_OUTCOME_UNKNOWN -> settleNormally;
            case CANCELLED -> settleNormally && hasBoundRunForStop() && isCancellationRequested()
                    && launchAttempt.crawlStop() != null;
            case RUNNING, MISSING -> false;
        };
    }

    public void settleFromCompanionObservation(ScanEngineObservation observation) {
        if (!awaitsCompanionSettlement() || launchAttempt == null) {
            throw new IllegalStateException("Only an accepted run or a held launch can auto-settle");
        }
        if (!canSettleFromCompanion(observation)) {
            throw new IllegalArgumentException("Companion observation cannot settle this job's accepted receipt");
        }
        launchAttempt = launchAttempt.withResolution(launchAttempt.resolutionVersion() + 1,
                launchAttempt.stopConfirmation(), launchAttempt.crawlStop());
        switch (observation.engineState()) {
            case FINISHED -> markSucceeded(100);
            case STOPPED_OUTCOME_UNKNOWN -> markStopped(observation.progressPercent());
            case INTERRUPTED -> endUnconfirmed(ScanJobStatus.INTERRUPTED,
                    observation.progressPercent() != null ? observation.progressPercent() : getLastKnownProgressPercent());
            case CANCELLED -> {
                recordProgress(observation.progressPercent());
                markCancelled();
            }
            default -> throw new IllegalStateException("Expected a terminal companion observation");
        }
    }

    /** An authoritative rejection proves that this particular native start was not accepted. */
    public void markRejectedLaunch() {
        if (!hasUnresolvedLaunch() || zapScanId != null) throw new IllegalStateException("Only an unaccepted launch can be rejected");
        attempts = Math.max(0, attempts - 1);
        status = ScanJobStatus.QUEUED;
        launchAttempt = null;
        startedAt = null;
        nextAttemptAt = null;
    }

    // Spring Data JDBC hydrates the mapped fields before the store invokes validateAfterLoad().
    private ScanJob() {}

    /**
     * Create a new queued job with zero attempts.
     */
    public ScanJob(String id, ScanJobType type, Map<String, String> parameters, Instant createdAt, int maxAttempts) {
        this(id, type, parameters, createdAt, maxAttempts, null, null);
    }

    /**
     * Create a new queued job with optional requester-scoped idempotency metadata.
     */
    public ScanJob(String id,
                   ScanJobType type,
                   Map<String, String> parameters,
                   Instant createdAt,
                   int maxAttempts,
                   String requesterId,
                   String idempotencyKey) {
        this(
                id,
                type,
                parameters,
                createdAt,
                maxAttempts,
                requesterId,
                idempotencyKey,
                ScanJobStatus.QUEUED,
                0,
                null,
                null,
                null,
                null,
                null,
                null,
                0,
                null,
                null,
                null,
                null
        );
    }

    private ScanJob(String id,
                    ScanJobType type,
                    Map<String, String> parameters,
                    Instant createdAt,
                    int maxAttempts,
                    String requesterId,
                    String idempotencyKey,
                    ScanJobStatus status,
                    int attempts,
                    String zapScanId,
                    String lastError,
                    Instant startedAt,
                    Instant completedAt,
                    Instant nextAttemptAt,
                    Integer lastKnownProgress,
                    int queuePosition,
                    String claimOwnerId,
                    String claimFenceId,
                    Instant claimHeartbeatAt,
                    Instant claimExpiresAt) {
        this.id = id;
        this.type = type;
        this.parameters = parameters;
        this.createdAt = createdAt;
        this.maxAttempts = maxAttempts;
        this.requesterId = requesterId;
        this.idempotencyKey = idempotencyKey;
        this.status = status;
        this.attempts = attempts;
        this.zapScanId = zapScanId;
        this.lastError = lastError;
        this.startedAt = startedAt;
        this.completedAt = completedAt;
        this.nextAttemptAt = nextAttemptAt;
        recordProgress(lastKnownProgress);
        this.queuePosition = queuePosition;
        this.claimOwnerId = claimOwnerId;
        this.claimFenceId = claimFenceId;
        this.claimHeartbeatAt = claimHeartbeatAt;
        this.claimExpiresAt = claimExpiresAt;
        validateAfterLoad();
    }

    /** Apply the same invariants to jobs restored through the ORM and through the snapshot constructor. */
    public final void validateAfterLoad() {
        if (status == ScanJobStatus.TRACKING_LOST) {
            validateTrackingLoss(type, zapScanId, lastKnownProgress);
        }
        parameters = Map.copyOf(parameters);
        requesterId = normalizeRequesterId(requesterId);
        idempotencyKey = normalizeIdempotencyKey(idempotencyKey);
        queuePosition = Math.max(queuePosition, 0);
        claimOwnerId = normalizeClaimOwnerId(claimOwnerId);
        claimFenceId = normalizeClaimFenceId(claimFenceId);
    }

    /**
     * Restore a job from persisted snapshot state.
     */
    public static ScanJob restore(String id,
                                  ScanJobType type,
                                  Map<String, String> parameters,
                                  Instant createdAt,
                                  int maxAttempts,
                                  String requesterId,
                                  String idempotencyKey,
                                  ScanJobStatus status,
                                  int attempts,
                                  String zapScanId,
                                  String lastError,
                                  Instant startedAt,
                                  Instant completedAt,
                                  Instant nextAttemptAt,
                                  Integer lastKnownProgress,
                                  int queuePosition,
                                  String claimOwnerId,
                                  String claimFenceId,
                                  Instant claimHeartbeatAt,
                                  Instant claimExpiresAt) {
        return new ScanJob(
                id,
                type,
                parameters,
                createdAt,
                maxAttempts,
                requesterId,
                idempotencyKey,
                status,
                attempts,
                zapScanId,
                lastError,
                startedAt,
                completedAt,
                nextAttemptAt,
                lastKnownProgress,
                queuePosition,
                claimOwnerId,
                claimFenceId,
                claimHeartbeatAt,
                claimExpiresAt
        );
    }

    /** Restore a job including durable engine-busy waiting state. */
    public static ScanJob restore(String id,
                                  ScanJobType type,
                                  Map<String, String> parameters,
                                  Instant createdAt,
                                  int maxAttempts,
                                  String requesterId,
                                  String idempotencyKey,
                                  ScanJobStatus status,
                                  int attempts,
                                  String zapScanId,
                                  String lastError,
                                  Instant startedAt,
                                  Instant completedAt,
                                  Instant nextAttemptAt,
                                  Integer lastKnownProgress,
                                  int queuePosition,
                                  String claimOwnerId,
                                  String claimFenceId,
                                  Instant claimHeartbeatAt,
                                  Instant claimExpiresAt,
                                  Instant busyWaitStartedAt,
                                  int busyWaitCount) {
        ScanJob job = restore(id, type, parameters, createdAt, maxAttempts, requesterId, idempotencyKey,
                status, attempts, zapScanId, lastError, startedAt, completedAt, nextAttemptAt,
                lastKnownProgress, queuePosition, claimOwnerId, claimFenceId, claimHeartbeatAt, claimExpiresAt);
        job.busyWaitStartedAt = busyWaitStartedAt;
        job.busyWaitCount = busyWaitCount;
        return job;
    }

    /** Restore a job including durable cancellation intent and retry state. */
    public static ScanJob restore(String id,
                                  ScanJobType type,
                                  Map<String, String> parameters,
                                  Instant createdAt,
                                  int maxAttempts,
                                  String requesterId,
                                  String idempotencyKey,
                                  ScanJobStatus status,
                                  int attempts,
                                  String zapScanId,
                                  String lastError,
                                  Instant startedAt,
                                  Instant completedAt,
                                  Instant nextAttemptAt,
                                  Integer lastKnownProgress,
                                  int queuePosition,
                                  String claimOwnerId,
                                  String claimFenceId,
                                  Instant claimHeartbeatAt,
                                  Instant claimExpiresAt,
                                  Instant busyWaitStartedAt,
                                  int busyWaitCount,
                                  Instant cancelRequestedAt,
                                  Instant cancelDeadlineAt,
                                  Instant cancelNextAttemptAt,
                                  int cancelAttemptCount) {
        ScanJob job = restore(id, type, parameters, createdAt, maxAttempts, requesterId, idempotencyKey,
                status, attempts, zapScanId, lastError, startedAt, completedAt, nextAttemptAt,
                lastKnownProgress, queuePosition, claimOwnerId, claimFenceId, claimHeartbeatAt, claimExpiresAt,
                busyWaitStartedAt, busyWaitCount);
        job.cancelRequestedAt = cancelRequestedAt;
        job.cancelDeadlineAt = cancelDeadlineAt;
        job.cancelNextAttemptAt = cancelNextAttemptAt;
        job.cancelAttemptCount = cancelAttemptCount;
        return job;
    }

    /**
     * Restore a job from persisted snapshot state without stable claim fence metadata.
     */
    public static ScanJob restore(String id,
                                  ScanJobType type,
                                  Map<String, String> parameters,
                                  Instant createdAt,
                                  int maxAttempts,
                                  String requesterId,
                                  String idempotencyKey,
                                  ScanJobStatus status,
                                  int attempts,
                                  String zapScanId,
                                  String lastError,
                                  Instant startedAt,
                                  Instant completedAt,
                                  Instant nextAttemptAt,
                                  Integer lastKnownProgress,
                                  int queuePosition,
                                  String claimOwnerId,
                                  Instant claimHeartbeatAt,
                                  Instant claimExpiresAt) {
        return restore(
                id,
                type,
                parameters,
                createdAt,
                maxAttempts,
                requesterId,
                idempotencyKey,
                status,
                attempts,
                zapScanId,
                lastError,
                startedAt,
                completedAt,
                nextAttemptAt,
                lastKnownProgress,
                queuePosition,
                claimOwnerId,
                null,
                claimHeartbeatAt,
                claimExpiresAt
        );
    }

    /**
     * Restore a job from persisted state without idempotency metadata.
     */
    public static ScanJob restore(String id,
                                  ScanJobType type,
                                  Map<String, String> parameters,
                                  Instant createdAt,
                                  int maxAttempts,
                                  ScanJobStatus status,
                                  int attempts,
                                  String zapScanId,
                                  String lastError,
                                  Instant startedAt,
                                  Instant completedAt,
                                  Instant nextAttemptAt,
                                  Integer lastKnownProgress,
                                  int queuePosition) {
        return restore(
                id,
                type,
                parameters,
                createdAt,
                maxAttempts,
                null,
                null,
                status,
                attempts,
                zapScanId,
                lastError,
                startedAt,
                completedAt,
                nextAttemptAt,
                lastKnownProgress,
                queuePosition,
                null,
                null,
                null,
                null
        );
    }

    /**
     * Return the immutable job identifier.
     */
    public String getId() {
        return id;
    }

    /**
     * Return the scan job type.
     */
    public ScanJobType getType() {
        return type;
    }

    /**
     * Return immutable scan parameters.
     */
    public Map<String, String> getParameters() {
        return parameters;
    }

    /**
     * Return creation timestamp.
     */
    public Instant getCreatedAt() {
        return createdAt;
    }

    /**
     * Return maximum allowed attempts for this job.
     */
    public int getMaxAttempts() {
        return maxAttempts;
    }

    /**
     * Return the authenticated requester/client identity, when known.
     */
    public String getRequesterId() {
        return requesterId;
    }

    /**
     * Return optional requester-scoped idempotency key.
     */
    public String getIdempotencyKey() {
        return idempotencyKey;
    }

    /**
     * Return current lifecycle status.
     */
    public ScanJobStatus getStatus() {
        return status;
    }

    /**
     * Return attempts already consumed.
     */
    public int getAttempts() {
        return attempts;
    }

    /**
     * Return linked ZAP scan ID when running.
     */
    public String getZapScanId() {
        return zapScanId;
    }

    /**
     * Return last known error message.
     */
    public String getLastError() {
        return lastError;
    }

    /**
     * Return timestamp when execution started.
     */
    public Instant getStartedAt() {
        return startedAt;
    }

    /**
     * Return timestamp when job finished.
     */
    public Instant getCompletedAt() {
        return completedAt;
    }

    /** Numeric baseline for queue arithmetic. Use the nullable percentage for display and snapshots. */
    @JsonIgnore
    public int getLastKnownProgress() {
        return lastKnownProgress;
    }

    @JsonProperty("lastKnownProgress")
    public Integer getLastKnownProgressPercent() {
        return lastKnownProgress != 0 || zeroProgressMeasured ? lastKnownProgress : null;
    }

    /**
     * Return 1-based queue position when queued, or 0 otherwise.
     */
    public int getQueuePosition() {
        return queuePosition;
    }

    /**
     * Return retry-not-before timestamp for queued retries.
     */
    public Instant getNextAttemptAt() {
        return nextAttemptAt;
    }

    public Instant getBusyWaitStartedAt() {
        return busyWaitStartedAt;
    }

    public int getBusyWaitCount() {
        return busyWaitCount;
    }

    public Instant getCancelRequestedAt() {
        return cancelRequestedAt;
    }

    public Instant getCancelDeadlineAt() {
        return cancelDeadlineAt;
    }

    public Instant getCancelNextAttemptAt() {
        return cancelNextAttemptAt;
    }

    public int getCancelAttemptCount() {
        return cancelAttemptCount;
    }

    public boolean isCancellationRequested() {
        return cancelRequestedAt != null && !status.isTerminal();
    }

    public boolean isCancellationPending() {
        return isCancellationRequested() && cancelNextAttemptAt != null;
    }

    /** Preserve an existing pending request; an explicit retry opens a new window after failure. */
    public void requestCancellation(Instant now, Instant deadline) {
        if (isCancellationPending() || (launchAttempt != null && launchAttempt.crawlStop() != null)) {
            // Even after the deadline, replaying a possibly delivered stop cannot confirm cleanup.
            return;
        }
        this.cancelRequestedAt = now;
        this.cancelDeadlineAt = deadline;
        this.cancelNextAttemptAt = now;
        this.cancelAttemptCount = 0;
    }

    public void scheduleCancellationRetry(Instant retryAt, String reason) {
        this.cancelAttemptCount += 1;
        this.cancelNextAttemptAt = retryAt;
        this.lastError = reason;
    }

    /** Reserve a stop attempt without counting it as a completed failure. */
    public void deferCancellationAttempt(Instant nextAttemptAt) {
        this.cancelNextAttemptAt = nextAttemptAt;
    }

    /** Stop automatic retries while retaining intent until cancellation can be confirmed. */
    public void recordCancellationFailure(String reason) {
        this.cancelNextAttemptAt = null;
        this.lastError = reason;
    }

    /**
     * Return claim owner node ID when a replica currently owns this job.
     */
    public String getClaimOwnerId() {
        return claimOwnerId;
    }

    /**
     * Return the stable claim fence ID for the current ownership lease.
     */
    public String getClaimFenceId() {
        return claimFenceId;
    }

    /**
     * Return the last claim heartbeat timestamp.
     */
    public Instant getClaimHeartbeatAt() {
        return claimHeartbeatAt;
    }

    /**
     * Return the claim expiry timestamp.
     */
    public Instant getClaimExpiresAt() {
        return claimExpiresAt;
    }

    /**
     * Increment attempt counter before dispatching work.
     */
    public void incrementAttempts() {
        attempts += 1;
    }

    /**
     * Transition to RUNNING with the assigned scan ID.
     */
    public void markRunning(String scanId) {
        this.status = ScanJobStatus.RUNNING;
        this.zapScanId = scanId;
        this.lastError = null;
        this.startedAt = Instant.now();
        this.completedAt = null;
        this.nextAttemptAt = null;
        this.busyWaitStartedAt = null;
        this.busyWaitCount = 0;
        this.queuePosition = 0;
    }

    /**
     * Update progress while preserving bounds [0,100].
     */
    public void updateProgress(int progress) {
        recordProgress(Math.clamp(progress, 0, 100));
        this.lastError = null;
    }

    private void recordProgress(Integer progress) {
        lastKnownProgress = progress == null ? 0 : progress;
        zeroProgressMeasured = progress != null && progress == 0;
    }

    /**
     * Record a recoverable runtime error without changing scan ownership.
     */
    public void recordTransientError(String errorMessage) {
        this.lastError = errorMessage;
    }

    // The first status response and PostgreSQL history must expose the same inclusive cutoff.
    private static Instant completionTime() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS);
    }

    /**
     * Transition to SUCCEEDED and mark completion metadata.
     */
    public void markSucceeded(int progress) {
        this.status = ScanJobStatus.SUCCEEDED;
        recordProgress(Math.max(100, progress));
        this.lastError = null;
        this.completedAt = completionTime();
        this.nextAttemptAt = null;
        this.cancelNextAttemptAt = null;
        this.queuePosition = 0;
        clearClaim();
    }

    /**
     * Transition to STOPPED when the native engine confirms the scan is no longer running
     * without proving natural completion, timeout, or external cancellation.
     */
    public void markStopped(Integer progress) {
        endUnconfirmed(ScanJobStatus.STOPPED, progress);
    }

    private void endUnconfirmed(ScanJobStatus terminal, Integer progress) {
        this.status = terminal;
        recordProgress(progress == null ? null : Math.clamp(progress, 0, 100));
        this.lastError = null;
        this.completedAt = completionTime();
        this.nextAttemptAt = null;
        this.cancelNextAttemptAt = null;
        this.queuePosition = 0;
        clearClaim();
    }

    /**
     * Transition to FAILED and persist failure details.
     */
    public void markFailed(String errorMessage) {
        this.status = ScanJobStatus.FAILED;
        this.lastError = errorMessage;
        this.completedAt = completionTime();
        this.nextAttemptAt = null;
        this.queuePosition = 0;
        clearClaim();
    }

    /**
     * Transition to CANCELLED and mark completion metadata.
     */
    public void markCancelled() {
        this.status = ScanJobStatus.CANCELLED;
        this.cancelNextAttemptAt = null;
        this.lastError = null;
        this.completedAt = completionTime();
        this.nextAttemptAt = null;
        this.queuePosition = 0;
        clearClaim();
    }

    /**
     * Reset runtime state and queue job for a future retry window.
     */
    public void markQueuedForRetry(Instant retryAt, String reason) {
        this.status = ScanJobStatus.QUEUED;
        this.launchAttempt = null;
        this.zapScanId = null;
        this.lastError = reason;
        this.startedAt = null;
        this.completedAt = null;
        this.nextAttemptAt = retryAt;
        recordProgress(null);
        this.queuePosition = 0;
        this.busyWaitStartedAt = null;
        this.busyWaitCount = 0;
        this.cancelRequestedAt = null;
        this.cancelDeadlineAt = null;
        this.cancelNextAttemptAt = null;
        this.cancelAttemptCount = 0;
        clearClaim();
    }

    /** Defer a rejected start without consuming the normal startup retry budget. */
    public void markWaitingForEngine(Instant now, Instant retryAt, String reason) {
        Instant waitingSince = busyWaitStartedAt == null ? now : busyWaitStartedAt;
        int waitingCount = busyWaitCount + 1;
        markQueuedForRetry(retryAt, reason);
        busyWaitStartedAt = waitingSince;
        busyWaitCount = waitingCount;
    }

    /**
     * Assign current 1-based queue position for durable read paths.
     */
    public void assignQueuePosition(int queuePosition) {
        this.queuePosition = Math.max(queuePosition, 0);
    }

    /**
     * Claim ownership of this job for a replica until the supplied expiry time.
     */
    public void claim(String claimOwnerId, Instant heartbeatAt, Instant claimExpiresAt) {
        String normalizedOwnerId = normalizeClaimOwnerId(claimOwnerId);
        if (normalizedOwnerId == null) {
            clearClaim();
            return;
        }
        if (requiresNewClaimFence(normalizedOwnerId, heartbeatAt)) {
            this.claimFenceId = UUID.randomUUID().toString();
        }
        this.claimOwnerId = normalizedOwnerId;
        this.claimHeartbeatAt = heartbeatAt;
        this.claimExpiresAt = claimExpiresAt;
    }

    /**
     * Return true when this job is currently claimed by the given replica.
     */
    public boolean isClaimedBy(String workerId) {
        String normalizedWorkerId = normalizeClaimOwnerId(workerId);
        return normalizedWorkerId != null && normalizedWorkerId.equals(claimOwnerId);
    }

    /**
     * Return true when a replica claim exists and has not yet expired.
     */
    public boolean hasLiveClaim(Instant now) {
        return claimOwnerId != null
                && claimExpiresAt != null
                && now != null
                && claimExpiresAt.isAfter(now);
    }

    /**
     * Return true when claim metadata exists but the lease has already expired.
     */
    public boolean claimExpiredAt(Instant now) {
        return claimOwnerId != null
                && claimExpiresAt != null
                && now != null
                && !claimExpiresAt.isAfter(now);
    }

    /**
     * Remove any current claim metadata.
     */
    public void clearClaim() {
        this.claimOwnerId = null;
        this.claimFenceId = null;
        this.claimHeartbeatAt = null;
        this.claimExpiresAt = null;
    }

    private boolean requiresNewClaimFence(String normalizedOwnerId, Instant heartbeatAt) {
        return normalizedOwnerId == null
                || claimFenceId == null
                || !normalizedOwnerId.equals(claimOwnerId)
                || claimExpiredAt(heartbeatAt);
    }

    private String normalizeRequesterId(String value) {
        if (value == null || value.trim().isEmpty()) {
            return "anonymous";
        }
        return value.trim();
    }

    private String normalizeIdempotencyKey(String value) {
        if (value == null || value.trim().isEmpty()) {
            return null;
        }
        return value.trim();
    }

    private String normalizeClaimOwnerId(String value) {
        if (value == null || value.trim().isEmpty()) {
            return null;
        }
        return value.trim();
    }

    private String normalizeClaimFenceId(String value) {
        if (value == null || value.trim().isEmpty()) {
            return null;
        }
        return value.trim();
    }
}
