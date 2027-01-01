package mcp.server.zap.core.service.queue;

import mcp.server.zap.core.model.ScanEngineObservation;
import mcp.server.zap.core.model.ScanJob;
import mcp.server.zap.core.model.ScanJobStatus;
import mcp.server.zap.core.model.ScanJobType;
import mcp.server.zap.core.service.jobstore.ScanJobStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

public class ScanJobResultApplier {
    private static final Logger log = LoggerFactory.getLogger(ScanJobResultApplier.class);

    private final ScanJobStore scanJobStore;
    private final String workerNodeId;
    private final ScanJobClaimManager claimManager;
    private final ScanJobRetryPolicy activeRetryPolicy;
    private final ScanJobRetryPolicy spiderRetryPolicy;
    private final Duration engineBusyMaxWait;

    public ScanJobResultApplier(ScanJobStore scanJobStore,
                                String workerNodeId,
                                ScanJobClaimManager claimManager,
                                ScanJobRetryPolicy activeRetryPolicy,
                                ScanJobRetryPolicy spiderRetryPolicy) {
        this(scanJobStore, workerNodeId, claimManager, activeRetryPolicy, spiderRetryPolicy, Duration.ofMinutes(3));
    }

    public ScanJobResultApplier(ScanJobStore scanJobStore,
                                String workerNodeId,
                                ScanJobClaimManager claimManager,
                                ScanJobRetryPolicy activeRetryPolicy,
                                ScanJobRetryPolicy spiderRetryPolicy,
                                Duration engineBusyMaxWait) {
        this.scanJobStore = scanJobStore;
        this.workerNodeId = workerNodeId;
        this.claimManager = claimManager;
        this.activeRetryPolicy = activeRetryPolicy;
        this.spiderRetryPolicy = spiderRetryPolicy;
        if (engineBusyMaxWait.isNegative()) {
            throw new IllegalArgumentException("engineBusyMaxWait must not be negative");
        }
        this.engineBusyMaxWait = engineBusyMaxWait;
    }

    /** Read the exact run and the database clock only after locking and fencing the claimed job. */
    public void applyObservation(ScanJobPollTarget target, Instant claimUntil) {
        Instant appliedAt = Instant.now();
        var updated = scanJobStore.updateClaimedJob(target.jobId(), target.claimToken(), appliedAt, job -> {
            if (job.getStatus() != ScanJobStatus.RUNNING || job.getType() != target.type()
                    || target.scanId() == null || !target.scanId().equals(job.getZapScanId())
                    || !Objects.equals(target.origin(), job.acceptanceOrigin())) {
                return job;
            }
            if (!job.hasObservationRun()) {
                if (!job.isCancellationPending()) ScanJobLaunchSafety.holdUnverifiedRun(job);
                return job;
            }
            var read = scanJobStore.readForReconciliation(job);
            ScanEngineObservation sample = read.sample();
            Instant now = read.readAt();
            if (!job.hasLiveClaim(now)) return job;
            if (job.applyCompanionObservation(sample, now)) return job;
            // A queued AJAX stop still owns its serialized delivery and confirmation.
            if (!job.isCancellationPending()) {
                if (job.applyObservedEnd(sample, now)) return job;
                if (ScanJobLaunchSafety.lostObservation(job, sample, now)) {
                    ScanJobLaunchSafety.holdUnverifiedRun(job);
                    return job;
                }
                if (!job.isCancellationRequested() && sample != null && sample.progressPercent() != null
                        && sample.isCurrentRunningFor(job, now, ScanEngineObservation.DEFAULT_STALE_AFTER)) {
                    job.updateProgress(Math.max(job.getLastKnownProgress(), sample.progressPercent()));
                }
            }
            renewClaimWithoutShortening(job, now, claimUntil);
            return job;
        });
        if (updated.isEmpty()) {
            claimManager.recordClaimConflict(1);
            log.debug("Skipping observation for job {} because this worker no longer owns the claim", target.jobId());
        }
    }

    public void applyStartResult(ScanJobStartResult result) {
        // The gateway committed the native receipt before returning success.
        if (result.success()) return;
        Instant appliedAt = Instant.now();
        scanJobStore.updateClaimedJob(result.jobId(), result.claimToken(), appliedAt, job -> {
            if (job.getStatus() != ScanJobStatus.QUEUED) return job;

            if (result.routingRefused()) {
                if (job.isCancellationRequested()) job.markCancelled();
                else job.markFailed(result.error());
                return job;
            }
            if (result.engineBusy()) {
                if (job.isCancellationRequested()) {
                    // Explicitly rejected before execution: there is no owned crawl to stop.
                    job.markCancelled();
                } else {
                    deferBusyEngine(job, result.error(), appliedAt);
                }
                return job;
            }
            // Only a failure before beforeDispatch can still be QUEUED here.
            // Possible native execution is already STARTING/UNKNOWN and is excluded.
            job.incrementAttempts();
            if (job.isCancellationRequested()) {
                job.markCancelled();
            } else if (scheduleStartRetryIfAllowed(job, result.error())) {
                log.info("Scheduled retry for scan job {} after preparation error", job.getId());
            } else {
                log.error("Failed to prepare scan job {}: {}", job.getId(), result.error());
            }
            return job;
        });
    }

    void release(ScanJobPollTarget target) {
        claimManager.releasePollTarget(target.jobId());
    }

    void release(ScanJobStartTarget target) {
        claimManager.releaseStartTarget(target.jobId());
    }

    private void deferBusyEngine(ScanJob job, String reason, Instant now) {
        Instant waitingSince = job.getBusyWaitStartedAt() == null ? now : job.getBusyWaitStartedAt();
        Instant deadline = waitingSince.plus(engineBusyMaxWait);
        if (!now.isBefore(deadline)) {
            job.markFailed("Engine busy wait timed out after " + engineBusyMaxWait.toMillis() + " ms: " + reason);
            return;
        }
        long delayMs = policyFor(job.getType()).computeDelayMs(job.getBusyWaitCount() + 1);
        Instant retryAt = now.plusMillis(delayMs);
        job.markWaitingForEngine(now, retryAt.isAfter(deadline) ? deadline : retryAt, reason);
        log.info("Scan job {} is waiting for the engine; next check at {}", job.getId(), job.getNextAttemptAt());
    }

    private void renewClaimWithoutShortening(ScanJob job, Instant heartbeatAt, Instant claimUntil) {
        Instant currentClaimUntil = job.getClaimExpiresAt();
        Instant effectiveClaimUntil = claimUntil;
        if (currentClaimUntil != null && (effectiveClaimUntil == null || currentClaimUntil.isAfter(effectiveClaimUntil))) {
            effectiveClaimUntil = currentClaimUntil;
        }
        job.claim(workerNodeId, heartbeatAt, effectiveClaimUntil);
    }

    private boolean scheduleStartRetryIfAllowed(ScanJob job, String reason) {
        ScanJobRetryPolicy retryPolicy = policyFor(job.getType());
        if (job.getAttempts() >= retryPolicy.maxAttempts()) {
            job.markFailed(reason);
            return false;
        }

        long delayMs = retryPolicy.computeDelayMs(job.getAttempts());
        Instant retryAt = Instant.now().plusMillis(delayMs);
        job.markQueuedForRetry(retryAt, reason);
        return true;
    }

    private ScanJobRetryPolicy policyFor(ScanJobType type) {
        if (type.isActiveFamily()) {
            return activeRetryPolicy;
        }
        return spiderRetryPolicy;
    }

}
