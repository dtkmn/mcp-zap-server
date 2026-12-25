package mcp.server.zap.core.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Column;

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

    /** A receipt fence for one native start, independent of the renewable worker lease. */
    @JsonIgnoreProperties("engineIncarnation")
    public record LaunchAttempt(String id, String controllerId, Instant dispatchedAt, long resolutionVersion,
                                StopConfirmation stopConfirmation,
                                @JsonInclude(JsonInclude.Include.NON_NULL) ReportBinding report,
                                @JsonInclude(JsonInclude.Include.NON_NULL) AcceptanceOrigin acceptanceOrigin) {
        public LaunchAttempt(String id, String controllerId, Instant dispatchedAt, long resolutionVersion,
                             StopConfirmation stopConfirmation, ReportBinding report) {
            this(id, controllerId, dispatchedAt, resolutionVersion, stopConfirmation, report, null);
        }

        public LaunchAttempt(String id, String controllerId, Instant dispatchedAt, long resolutionVersion,
                             StopConfirmation stopConfirmation) {
            this(id, controllerId, dispatchedAt, resolutionVersion, stopConfirmation, null);
        }

        public LaunchAttempt withReport(ReportBinding binding) {
            return new LaunchAttempt(id, controllerId, dispatchedAt, resolutionVersion, stopConfirmation, binding, acceptanceOrigin);
        }

        public LaunchAttempt withAcceptanceOrigin(AcceptanceOrigin origin) {
            if (acceptanceOrigin != null && !acceptanceOrigin.equals(origin)) {
                throw new IllegalStateException("The accepting instance and session are immutable");
            }
            return new LaunchAttempt(id, controllerId, dispatchedAt, resolutionVersion, stopConfirmation, report, origin);
        }

        public LaunchAttempt(String id, String controllerId, Instant dispatchedAt, long resolutionVersion) {
            this(id, controllerId, dispatchedAt, resolutionVersion, null);
        }

        public LaunchAttempt {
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
            java.util.Objects.requireNonNull(instanceId, "instanceId");
            java.util.Objects.requireNonNull(sessionId, "sessionId");
        }
    }

    /** Null on older receipts. Pin the content hash once, on the first successful export. */
    public record ReportBinding(UUID sessionId, String workspaceId, String sha256, Instant publishedAt,
                                @JsonInclude(JsonInclude.Include.NON_NULL) UUID instanceId) {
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
            if (sessionId == null || workspaceId == null || workspaceId.isBlank()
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

    public StopConfirmation stopConfirmation() {
        return launchAttempt != null ? launchAttempt.stopConfirmation() : null;
    }

    public boolean trackingWasLost() {
        return status == ScanJobStatus.TRACKING_LOST || stopConfirmation() != null;
    }

    /** Restore launch metadata without treating an incomplete launch as retryable work. */
    public ScanJob restoreLaunchAttempt(LaunchAttempt launchAttempt) {
        this.launchAttempt = launchAttempt;
        return this;
    }

    public void beginLaunch(LaunchAttempt attempt) {
        if (status != ScanJobStatus.QUEUED || launchAttempt != null || isCancellationRequested()) {
            throw new IllegalStateException("Only an uncancelled queued job can begin a native launch");
        }
        launchAttempt = java.util.Objects.requireNonNull(attempt);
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

    /** Retire the held receipt after explicit operator confirmation, preserving its original controller and progress. */
    public void confirmTrackingLostStopped(StopConfirmation confirmation) {
        if (status != ScanJobStatus.TRACKING_LOST || launchAttempt == null) {
            throw new IllegalStateException("Only a TRACKING_LOST job with a saved launch attempt can be confirmed stopped");
        }
        launchAttempt = new LaunchAttempt(launchAttempt.id(), launchAttempt.controllerId(), launchAttempt.dispatchedAt(),
                launchAttempt.resolutionVersion() + 1, java.util.Objects.requireNonNull(confirmation),
                launchAttempt.report(), launchAttempt.acceptanceOrigin());
        markCancelled();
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
                0,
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
                    int lastKnownProgress,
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
        this.lastKnownProgress = lastKnownProgress;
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
                                  int lastKnownProgress,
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
                                  int lastKnownProgress,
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
                                  int lastKnownProgress,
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
                                  int lastKnownProgress,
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
                                  int lastKnownProgress,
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

    /**
     * Return latest observed progress percentage.
     */
    public int getLastKnownProgress() {
        return lastKnownProgress;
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
        if (isCancellationPending()) {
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
        this.lastKnownProgress = Math.max(0, Math.min(progress, 100));
        this.lastError = null;
    }

    /**
     * Record a recoverable runtime error without changing scan ownership.
     */
    public void recordTransientError(String errorMessage) {
        this.lastError = errorMessage;
    }

    /**
     * Transition to SUCCEEDED and mark completion metadata.
     */
    public void markSucceeded(int progress) {
        this.status = ScanJobStatus.SUCCEEDED;
        this.lastKnownProgress = Math.max(100, progress);
        this.lastError = null;
        this.completedAt = Instant.now();
        this.nextAttemptAt = null;
        this.queuePosition = 0;
        clearClaim();
    }

    /**
     * Transition to STOPPED when the native engine confirms the scan is no longer running
     * without proving natural completion, timeout, or external cancellation.
     */
    public void markStopped(int progress) {
        this.status = ScanJobStatus.STOPPED;
        this.lastKnownProgress = Math.max(0, Math.min(progress, 100));
        this.lastError = null;
        this.completedAt = Instant.now();
        this.nextAttemptAt = null;
        this.queuePosition = 0;
        clearClaim();
    }

    /**
     * Transition to FAILED and persist failure details.
     */
    public void markFailed(String errorMessage) {
        this.status = ScanJobStatus.FAILED;
        this.lastError = errorMessage;
        this.completedAt = Instant.now();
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
        this.completedAt = Instant.now();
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
        this.lastKnownProgress = 0;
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
