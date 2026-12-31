package mcp.server.zap.core.service.jobstore;

import mcp.server.zap.core.history.ScanHistoryStore;
import mcp.server.zap.core.model.ScanEngineObservation;
import mcp.server.zap.core.model.ScanJob;
import mcp.server.zap.core.model.ScanJobStatus;
import mcp.server.zap.core.service.queue.ScanJobClaimToken;

import java.util.Collection;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.UnaryOperator;

public interface ScanJobStore {

    /** The history ledger backed by this job database. */
    ScanHistoryStore historyStore();

    /** Verify and consume a fresh, single-use proof from this job database. */
    boolean consumeObservationProbe(UUID instanceId, UUID sessionId, UUID challenge);

    /**
     * Serialize AJAX start/stop side effects across workers sharing this store.
     * Returns empty if another lifecycle action owns the lock. The callback receives
     * a strict snapshot of unfinished jobs without holding row or queue-state locks and runs at most once.
     */
    <T> Optional<T> tryWithAjaxLifecycleLock(Function<List<ScanJob>, T> action);

    ScanJob admitQueuedJob(ScanJob candidate);

    void upsertAll(Collection<ScanJob> jobs);

    Optional<ScanJob> load(String jobId);

    /** Distinguish an absent record from a storage failure when reporting job status. */
    default Optional<ScanJob> loadStrict(String jobId) { return load(jobId); }

    /** Refuse recovery when this controller cannot interpret all persisted status values. */
    void validateStoredStatuses();

    Optional<ScanJob> loadByRequesterAndIdempotencyKey(String requesterId, String idempotencyKey);

    List<ScanJob> claimRunningJobs(String workerId, Instant now, Instant claimUntil);

    List<ScanJob> claimQueuedJobs(
            String workerId,
            Instant now,
            Instant claimUntil,
            int maxConcurrentActiveScans,
            int maxConcurrentSpiderScans
    );

    int renewClaims(String workerId, Collection<String> jobIds, Instant now, Instant claimUntil);

    Optional<ScanJob> updateClaimedJob(
            String jobId,
            ScanJobClaimToken claimToken,
            Instant now,
            UnaryOperator<ScanJob> updater
    );

    /** Strict compare-and-set for one launch receipt; worker lease expiry cannot authorize a new launch. */
    Optional<ScanJob> updateLaunchAttempt(String jobId, String attemptId, long resolutionVersion,
                                        UnaryOperator<ScanJob> updater);

    @FunctionalInterface
    interface ReceiptReconciliation {
        /** Return false to leave the stored receipt, timestamps and history unchanged. */
        boolean apply(ScanJob locked);
    }

    /** Compare the receipt version and reconcile against evidence committed up to the locked read. */
    Optional<ScanJob> reconcileLaunchAttempt(String jobId, String attemptId, long resolutionVersion,
                                            ReceiptReconciliation reconciliation);

    /** Compare one pending stop receipt without retries. Delivery itself runs outside the transaction. */
    Optional<ScanJob> updateObservedCrawlStop(ScanJob expected, Consumer<ScanJob> update);

    List<ScanJob> list();

    /** Unfinished work, including held jobs. A failed read must not look like an idle queue. */
    List<ScanJob> listUnfinished();

    long countByStatus(ScanJobStatus status);

    /**
     * Update existing unfinished jobs atomically and return the rows that are still unfinished.
     * Omitted jobs are preserved. A callback cannot create jobs or overwrite retained history.
     */
    List<ScanJob> updateUnfinished(UnaryOperator<List<ScanJob>> updater);

    /** A safety decision must never treat a failed read as an empty engine/job view. */
    default List<ScanJob> listStrict() { return list(); }

    /** Resolve an authorized history page without loading one observation per row. */
    Map<String, ScanEngineObservation> loadTerminalObservations(Collection<ScanJob> jobs);

    /** A cancellation decision must distinguish a missing sample from a failed read. */
    Optional<ScanEngineObservation> loadEngineObservationStrict(ScanJob job);

    /** One database snapshot. Only an authorized read with no published sample may return a null sample. */
    record ObservationRead(ScanEngineObservation sample, Instant readAt) {}

    /** Read the bound run and the database clock after locking the held job's launch receipt. */
    ObservationRead readForReconciliation(ScanJob job);

    /** Read-only engine progress observation published independently by the companion add-on. */
    default Optional<ScanEngineObservation> loadEngineObservation(ScanJob job) {
        return Optional.empty();
    }

    /**
     * Atomically update durable job state and return the committed rows.
     */
    List<ScanJob> updateAndGet(UnaryOperator<List<ScanJob>> updater);
}
