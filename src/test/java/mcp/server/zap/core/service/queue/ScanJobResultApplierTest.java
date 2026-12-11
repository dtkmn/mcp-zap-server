package mcp.server.zap.core.service.queue;

import mcp.server.zap.core.model.ScanJob;
import mcp.server.zap.core.model.ScanJobStatus;
import mcp.server.zap.core.model.ScanJobType;
import mcp.server.zap.core.service.jobstore.SqliteScanJobStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.assertj.core.api.Assertions.assertThat;

class ScanJobResultApplierTest {

    @Test
    void marksRunningJobSucceededWhenPollCompletes() {
        SqliteScanJobStore store = SqliteScanJobStore.inMemory();
        ScanJob job = runningJob("job-complete", ScanJobType.ACTIVE_SCAN, 3, "active-1");
        store.upsertAll(List.of(job));

        ScanJobResultApplier applier = resultApplier(store, "node-a", 3, 2);

        applier.applyPollResult(ScanJobPollResult.success(pollTarget(job), 100), Instant.now().plusSeconds(30));

        ScanJob completedJob = store.load("job-complete").orElseThrow();
        assertEquals(ScanJobStatus.SUCCEEDED, completedJob.getStatus());
        assertEquals(100, completedJob.getLastKnownProgress());
        assertNull(completedJob.getClaimOwnerId());
    }

    @Test
    void keepsRunningJobClaimedWhenPollFails() {
        SqliteScanJobStore store = SqliteScanJobStore.inMemory();
        ScanJob job = runningJob("job-retry", ScanJobType.ACTIVE_SCAN, 3, "7");
        job.updateProgress(42);
        Instant originalClaimExpiresAt = job.getClaimExpiresAt();
        store.upsertAll(List.of(job));

        ScanJobResultApplier applier = resultApplier(store, "node-a", 3, 2);

        applier.applyPollResult(ScanJobPollResult.failure(pollTarget(job), "Runtime status check failed: read timed out"), Instant.now().plusSeconds(30));

        ScanJob preservedJob = store.load("job-retry").orElseThrow();
        assertEquals(ScanJobStatus.RUNNING, preservedJob.getStatus());
        assertEquals("7", preservedJob.getZapScanId());
        assertEquals("Runtime status check failed: read timed out", preservedJob.getLastError());
        assertNull(preservedJob.getNextAttemptAt());
        assertEquals(42, preservedJob.getLastKnownProgress());
        assertEquals("node-a", preservedJob.getClaimOwnerId());
        assertEquals(originalClaimExpiresAt, preservedJob.getClaimExpiresAt());
    }

    @Test
    void clearsTransientPollErrorWhenRunningPollRecovers() {
        SqliteScanJobStore store = SqliteScanJobStore.inMemory();
        ScanJob job = runningJob("job-recovered", ScanJobType.ACTIVE_SCAN, 3, "active-1");
        store.upsertAll(List.of(job));

        ScanJobResultApplier applier = resultApplier(store, "node-a", 3, 2);

        applier.applyPollResult(ScanJobPollResult.failure(pollTarget(job), "status failed"), Instant.now().plusSeconds(30));

        ScanJob failedPollJob = store.load("job-recovered").orElseThrow();
        assertEquals("status failed", failedPollJob.getLastError());

        applier.applyPollResult(ScanJobPollResult.success(pollTarget(failedPollJob), 42), Instant.now().plusSeconds(30));

        ScanJob recoveredJob = store.load("job-recovered").orElseThrow();
        assertEquals(ScanJobStatus.RUNNING, recoveredJob.getStatus());
        assertEquals(42, recoveredJob.getLastKnownProgress());
        assertNull(recoveredJob.getLastError());
    }

    @Test
    void clearsTransientPollErrorWhenPollCompletes() {
        SqliteScanJobStore store = SqliteScanJobStore.inMemory();
        ScanJob job = runningJob("job-completed-after-error", ScanJobType.ACTIVE_SCAN, 3, "active-1");
        store.upsertAll(List.of(job));

        ScanJobResultApplier applier = resultApplier(store, "node-a", 3, 2);

        applier.applyPollResult(ScanJobPollResult.failure(pollTarget(job), "status failed"), Instant.now().plusSeconds(30));

        ScanJob failedPollJob = store.load("job-completed-after-error").orElseThrow();
        assertEquals("status failed", failedPollJob.getLastError());

        applier.applyPollResult(ScanJobPollResult.success(pollTarget(failedPollJob), 100), Instant.now().plusSeconds(30));

        ScanJob completedJob = store.load("job-completed-after-error").orElseThrow();
        assertEquals(ScanJobStatus.SUCCEEDED, completedJob.getStatus());
        assertNull(completedJob.getLastError());
        assertNull(completedJob.getClaimOwnerId());
    }

    @Test
    void ignoresStalePollResultAfterSameWorkerReclaimedRunningJob() {
        SqliteScanJobStore store = SqliteScanJobStore.inMemory();
        ScanJob job = runningJob("job-stale-poll", ScanJobType.ACTIVE_SCAN, 3, "active-1");
        Instant firstClaimAt = Instant.now().minusSeconds(90);
        job.claim("node-a", firstClaimAt, firstClaimAt.plusSeconds(30));
        ScanJobPollTarget staleTarget = pollTarget(job);
        Instant reclaimedAt = Instant.now().minusSeconds(5);
        job.claim("node-a", reclaimedAt, reclaimedAt.plusSeconds(60));
        store.upsertAll(List.of(job));

        ScanJobResultApplier applier = resultApplier(store, "node-a", 3, 2);

        applier.applyPollResult(ScanJobPollResult.success(staleTarget, 100), Instant.now().plusSeconds(30));

        ScanJob unchangedJob = store.load("job-stale-poll").orElseThrow();
        assertEquals(ScanJobStatus.RUNNING, unchangedJob.getStatus());
        assertEquals(0, unchangedJob.getLastKnownProgress());
        assertEquals(reclaimedAt, unchangedJob.getClaimHeartbeatAt());
    }

    @Test
    void successfulStartPreservesPreviouslySavedReceiptAndClaim() {
        SqliteScanJobStore store = SqliteScanJobStore.inMemory();
        ScanJob job = queuedClaimedJob("job-start", ScanJobType.SPIDER_SCAN, 2, "node-a");
        Instant claimUntil = job.getClaimExpiresAt().plusSeconds(30);
        recordReceipt(job, "spider-1");
        job.claim("node-a", Instant.now(), claimUntil);
        store.upsertAll(List.of(job));
        ScanJobResultApplier applier = resultApplier(store, "node-a", 3, 2);

        applier.applyStartResult(new ScanJobStartResult(
                "job-start",
                ScanJobType.SPIDER_SCAN,
                ScanJobClaimToken.from(job),
                true,
                "spider-1",
                null
        ));

        ScanJob runningJob = store.load("job-start").orElseThrow();
        assertEquals(ScanJobStatus.RUNNING, runningJob.getStatus());
        assertEquals(1, runningJob.getAttempts());
        assertEquals("spider-1", runningJob.getZapScanId());
        assertEquals("node-a", runningJob.getClaimOwnerId());
        assertEquals(claimUntil, runningJob.getClaimExpiresAt());
    }

    @Test
    void lateStartResultDoesNotStopWorkAfterClaimMoved() {
        SqliteScanJobStore store = SqliteScanJobStore.inMemory();
        ScanJob job = queuedClaimedJob("job-late", ScanJobType.ACTIVE_SCAN, 3, "node-b");
        store.upsertAll(List.of(job));

        ScanJobResultApplier applier = resultApplier(store, "node-a", 3, 2);

        applier.applyStartResult(new ScanJobStartResult(
                "job-late",
                ScanJobType.ACTIVE_SCAN,
                new ScanJobClaimToken(
                        "node-a",
                        "stale-fence"
                ),
                true,
                "active-late",
                null
        ));

        ScanJob unchangedJob = store.load("job-late").orElseThrow();
        assertEquals(ScanJobStatus.QUEUED, unchangedJob.getStatus());
        assertEquals("node-b", unchangedJob.getClaimOwnerId());
    }

    @ParameterizedTest
    @EnumSource(ScanJobType.class)
    void alreadyPersistedStartDoesNotRequestCleanupAfterClaimMoved(ScanJobType type) {
        SqliteScanJobStore store = SqliteScanJobStore.inMemory();
        ScanJob job = runningJob("adopted-before-result", type, 2, "scan-adopted");
        ScanJobStartResult lateResult = ScanJobStartResult.success(startTarget(job), "scan-adopted");
        Instant now = Instant.now();
        job.claim("node-b", now, now.plusSeconds(60));
        store.upsertAll(List.of(job));

        resultApplier(store, "node-a", 3, 2).applyStartResult(lateResult);

        ScanJob preserved = store.load(job.getId()).orElseThrow();
        assertEquals(ScanJobStatus.RUNNING, preserved.getStatus());
        assertEquals("scan-adopted", preserved.getZapScanId());
        assertEquals("node-b", preserved.getClaimOwnerId());
        assertEquals(1, preserved.getAttempts());
    }

    @ParameterizedTest
    @EnumSource(ScanJobType.class)
    void staleStartResultCannotAdoptOrStopWork(ScanJobType type) {
        SqliteScanJobStore store = SqliteScanJobStore.inMemory();
        ScanJob job = queuedClaimedJob("unadopted-job", type, 2, "node-b");
        store.upsertAll(List.of(job));
        ScanJobStartTarget staleTarget = new ScanJobStartTarget(job.getId(), job.getType(), job.getParameters(),
                new ScanJobClaimToken("node-a", "stale-fence"));

        resultApplier(store, "node-a", 3, 2).applyStartResult(ScanJobStartResult.success(staleTarget, "scan-unadopted"));

        ScanJob preserved = store.load(job.getId()).orElseThrow();
        assertEquals(ScanJobStatus.QUEUED, preserved.getStatus());
        assertEquals("node-b", preserved.getClaimOwnerId());
        assertEquals(0, preserved.getAttempts());
    }

    @ParameterizedTest
    @EnumSource(ScanJobType.class)
    void successfulStartDoesNotPerformOwnershipLookupOrRewriteLaterReceipts(ScanJobType type) {
        IllegalStateException lookupFailure = new IllegalStateException("ownership lookup unavailable");
        SqliteScanJobStore store = new SqliteScanJobStore() {
            @Override
            public Optional<ScanJob> load(String jobId) {
                if ("ownership-lookup-fails".equals(jobId)) {
                    throw lookupFailure;
                }
                return super.load(jobId);
            }
        };
        ScanJob earlier = queuedClaimedJob("active-earlier", ScanJobType.ACTIVE_SCAN, 3, "node-b");
        ScanJob abandoned = queuedClaimedJob("ownership-lookup-fails", type, 2, "node-b");
        ScanJob later = queuedClaimedJob("spider-later", ScanJobType.SPIDER_SCAN, 2, "node-a");
        recordReceipt(later, "spider-started");
        store.upsertAll(List.of(earlier, abandoned, later));
        ScanJobClaimToken staleToken = new ScanJobClaimToken("node-a", "stale-fence");

        ScanJobResultApplier applier = resultApplier(store, "node-a", 3, 2);
        applier.applyStartResult(ScanJobStartResult.success(new ScanJobStartTarget(earlier.getId(), earlier.getType(),
                earlier.getParameters(), staleToken), "active-orphan"));
        applier.applyStartResult(ScanJobStartResult.success(new ScanJobStartTarget(abandoned.getId(), abandoned.getType(),
                abandoned.getParameters(), staleToken), "scan-orphan"));
        applier.applyStartResult(ScanJobStartResult.success(startTarget(later), "spider-started"));

        ScanJob started = store.load(later.getId()).orElseThrow();
        assertEquals(ScanJobStatus.RUNNING, started.getStatus());
        assertEquals("spider-started", started.getZapScanId());
        assertEquals(1, started.getAttempts());
    }

    @ParameterizedTest
    @EnumSource(value = ScanJobType.class, names = "AJAX_SPIDER", mode = EnumSource.Mode.EXCLUDE)
    void lateStartResultKeepsNewerRunningScanAndClaimUntouched(ScanJobType type) {
        SqliteScanJobStore store = SqliteScanJobStore.inMemory();
        ScanJob job = runningJob("job-with-newer-attempt", type, 3, "scan-newer");
        Instant claimedAt = Instant.now();
        job.claim("node-b", claimedAt, claimedAt.plusSeconds(60));
        ScanJobClaimToken newerClaim = ScanJobClaimToken.from(job);
        store.upsertAll(List.of(job));
        ScanJobStartTarget lateTarget = new ScanJobStartTarget(job.getId(), type, job.getParameters(),
                new ScanJobClaimToken("node-a", "old-fence"));

        resultApplier(store, "node-a", 3, 2).applyStartResult(ScanJobStartResult.success(lateTarget, "scan-old"));

        ScanJob preserved = store.load(job.getId()).orElseThrow();
        assertEquals(ScanJobStatus.RUNNING, preserved.getStatus());
        assertEquals("scan-newer", preserved.getZapScanId());
        assertEquals(newerClaim, ScanJobClaimToken.from(preserved));
        assertEquals(1, preserved.getAttempts());
        assertFalse(preserved.isCancellationRequested());
    }

    @Test
    void savedReceiptDoesNotNeedAnotherPersistenceWrite() {
        FailingUpdateScanJobStore store = new FailingUpdateScanJobStore();
        ScanJob job = queuedClaimedJob("job-write-fails", ScanJobType.ACTIVE_SCAN, 3, "node-a");
        recordReceipt(job, "active-orphan");
        store.upsertAll(List.of(job));
        ScanJobResultApplier applier = resultApplier(store, "node-a", 3, 2);

        applier.applyStartResult(new ScanJobStartResult(
                "job-write-fails",
                ScanJobType.ACTIVE_SCAN,
                ScanJobClaimToken.from(job),
                true,
                "active-orphan",
                null
        ));

        ScanJob unchangedJob = store.load("job-write-fails").orElseThrow();
        assertEquals(ScanJobStatus.RUNNING, unchangedJob.getStatus());
        assertEquals("node-a", unchangedJob.getClaimOwnerId());
    }

    @Test
    void pollPersistenceFailureDoesNotStopOrOverwriteAlreadySavedReceipt() {
        FailingUpdateScanJobStore store = new FailingUpdateScanJobStore();
        ScanJob runningJob = runningJob("job-poll-write-fails", ScanJobType.ACTIVE_SCAN, 3, "active-1");
        ScanJob queuedJob = queuedClaimedJob("job-start-after-poll-failure", ScanJobType.SPIDER_SCAN, 2, "node-a");
        recordReceipt(queuedJob, "spider-orphan");
        store.upsertAll(List.of(runningJob, queuedJob));
        ScanJobResultApplier applier = resultApplier(store, "node-a", 3, 2);

        assertThrows(IllegalStateException.class, () ->
                applier.applyPollResult(ScanJobPollResult.success(pollTarget(runningJob), 100), Instant.now().plusSeconds(30)));
        applier.applyStartResult(new ScanJobStartResult(
                "job-start-after-poll-failure",
                ScanJobType.SPIDER_SCAN,
                ScanJobClaimToken.from(queuedJob),
                true,
                "spider-orphan",
                null
        ));

        assertEquals(ScanJobStatus.RUNNING, store.load("job-start-after-poll-failure").orElseThrow().getStatus());
    }

    @Test
    void acceptsResultAfterLeaseRenewalPreservesClaimFence() {
        SqliteScanJobStore store = SqliteScanJobStore.inMemory();
        ScanJob job = runningJob("job-renewed-result", ScanJobType.ACTIVE_SCAN, 3, "active-1");
        ScanJobPollTarget dispatchedTarget = pollTarget(job);
        store.upsertAll(List.of(job));
        Instant renewedAt = Instant.now();
        Instant renewedUntil = renewedAt.plusSeconds(90);
        store.renewClaims(
                "node-a",
                List.of("job-renewed-result"),
                renewedAt,
                renewedUntil
        );

        ScanJob renewedJob = store.load("job-renewed-result").orElseThrow();
        assertEquals(dispatchedTarget.claimToken(), ScanJobClaimToken.from(renewedJob));

        ScanJobResultApplier applier = resultApplier(store, "node-a", 3, 2);

        applier.applyPollResult(ScanJobPollResult.success(dispatchedTarget, 42), renewedAt.plusSeconds(30));

        ScanJob completedJob = store.load("job-renewed-result").orElseThrow();
        assertEquals(ScanJobStatus.RUNNING, completedJob.getStatus());
        assertEquals(42, completedJob.getLastKnownProgress());
        assertEquals(renewedUntil, completedJob.getClaimExpiresAt());
    }

    @Test
    void acceptsStartResultAfterLeaseRenewalPreservesClaimFence() {
        SqliteScanJobStore store = SqliteScanJobStore.inMemory();
        ScanJob job = queuedClaimedJob("job-renewed-start", ScanJobType.ACTIVE_SCAN, 3, "node-a");
        ScanJobClaimToken dispatchedToken = ScanJobClaimToken.from(job);
        store.upsertAll(List.of(job));
        Instant renewedAt = Instant.now();
        Instant renewedUntil = renewedAt.plusSeconds(90);
        store.renewClaims(
                "node-a",
                List.of("job-renewed-start"),
                renewedAt,
                renewedUntil
        );

        ScanJob renewedJob = store.load("job-renewed-start").orElseThrow();
        assertEquals(dispatchedToken, ScanJobClaimToken.from(renewedJob));

        recordReceipt(renewedJob, "active-renewed");
        store.upsertAll(List.of(renewedJob));
        ScanJobResultApplier applier = resultApplier(store, "node-a", 3, 2);

        applier.applyStartResult(new ScanJobStartResult(
                "job-renewed-start",
                ScanJobType.ACTIVE_SCAN,
                dispatchedToken,
                true,
                "active-renewed",
                null
        ));

        ScanJob runningJob = store.load("job-renewed-start").orElseThrow();
        assertEquals(ScanJobStatus.RUNNING, runningJob.getStatus());
        assertEquals("active-renewed", runningJob.getZapScanId());
        assertEquals(renewedUntil, runningJob.getClaimExpiresAt());
    }

    @Test
    void staleStartResultLeavesReclaimedJobUntouched() {
        SqliteScanJobStore store = SqliteScanJobStore.inMemory();
        ScanJob job = queuedClaimedJob("job-stale", ScanJobType.ACTIVE_SCAN, 3, "node-a");
        Instant firstClaimAt = Instant.now().minusSeconds(90);
        job.claim("node-a", firstClaimAt, firstClaimAt.plusSeconds(30));
        ScanJobClaimToken staleToken = ScanJobClaimToken.from(job);
        Instant reclaimedAt = Instant.now().minusSeconds(5);
        job.claim("node-a", reclaimedAt, reclaimedAt.plusSeconds(60));
        store.upsertAll(List.of(job));

        ScanJobResultApplier applier = resultApplier(store, "node-a", 3, 2);

        applier.applyStartResult(new ScanJobStartResult(
                "job-stale",
                ScanJobType.ACTIVE_SCAN,
                staleToken,
                true,
                "active-stale",
                null
        ));

        ScanJob unchangedJob = store.load("job-stale").orElseThrow();
        assertEquals(ScanJobStatus.QUEUED, unchangedJob.getStatus());
        assertEquals("node-a", unchangedJob.getClaimOwnerId());
        assertEquals(reclaimedAt, unchangedJob.getClaimHeartbeatAt());
    }

    @ParameterizedTest
    @EnumSource(ScanJobType.class)
    void busyDeferralsPreserveAttemptsAndFirstWaitTimeWhileUsingFamilyBackoff(ScanJobType type) {
        SqliteScanJobStore store = SqliteScanJobStore.inMemory();
        ScanJob job = queuedClaimedJob("job-busy", type, 3, "node-a");
        job.incrementAttempts();
        store.upsertAll(List.of(job));
        ScanJobResultApplier applier = busyResultApplier(store, Duration.ofMinutes(3));
        long initialBackoffMs = type.isActiveFamily() ? 2000 : 1000;

        applier.applyStartResult(ScanJobStartResult.busy(startTarget(job), "Engine is busy"));

        ScanJob waitingJob = store.load(job.getId()).orElseThrow();
        Instant firstWaitAt = waitingJob.getBusyWaitStartedAt();
        assertEquals(ScanJobStatus.QUEUED, waitingJob.getStatus());
        assertEquals(1, waitingJob.getAttempts());
        assertEquals(1, waitingJob.getBusyWaitCount());
        assertNotNull(firstWaitAt);
        assertEquals(firstWaitAt.plusMillis(initialBackoffMs), waitingJob.getNextAttemptAt());
        assertEquals("Engine is busy", waitingJob.getLastError());
        assertNull(waitingJob.getClaimOwnerId());
        assertNull(waitingJob.getClaimFenceId());

        Instant beforeSecondResult = Instant.now();
        waitingJob.claim("node-a", beforeSecondResult, beforeSecondResult.plusSeconds(30));
        store.upsertAll(List.of(waitingJob));
        applier.applyStartResult(ScanJobStartResult.busy(startTarget(waitingJob), "Engine is still busy"));
        Instant afterSecondResult = Instant.now();

        ScanJob stillWaitingJob = store.load(job.getId()).orElseThrow();
        assertEquals(1, stillWaitingJob.getAttempts());
        assertEquals(2, stillWaitingJob.getBusyWaitCount());
        assertEquals(firstWaitAt, stillWaitingJob.getBusyWaitStartedAt());
        assertThat(stillWaitingJob.getNextAttemptAt()).isBetween(
                beforeSecondResult.plusMillis(initialBackoffMs * 2),
                afterSecondResult.plusMillis(initialBackoffMs * 2));
        assertNull(stillWaitingJob.getClaimOwnerId());
    }

    @Test
    void startAfterBusyDeferralConsumesOnlyTheRealAttemptAndClearsWaitingState() {
        SqliteScanJobStore store = SqliteScanJobStore.inMemory();
        ScanJob job = queuedClaimedJob("job-ready", ScanJobType.AJAX_SPIDER, 2, "node-a");
        store.upsertAll(List.of(job));
        ScanJobResultApplier applier = busyResultApplier(store, Duration.ofMinutes(3));
        applier.applyStartResult(ScanJobStartResult.busy(startTarget(job), "Engine is busy"));

        ScanJob waitingJob = store.load(job.getId()).orElseThrow();
        assertEquals(0, waitingJob.getAttempts());
        Instant now = Instant.now();
        waitingJob.claim("node-a", now, now.plusSeconds(30));
        recordReceipt(waitingJob, "ajax-spider:1");
        store.upsertAll(List.of(waitingJob));
        applier.applyStartResult(ScanJobStartResult.success(startTarget(waitingJob), "ajax-spider:1"));

        ScanJob startedJob = store.load(job.getId()).orElseThrow();
        assertEquals(ScanJobStatus.RUNNING, startedJob.getStatus());
        assertEquals(1, startedJob.getAttempts());
        assertEquals("ajax-spider:1", startedJob.getZapScanId());
        assertNull(startedJob.getBusyWaitStartedAt());
        assertEquals(0, startedJob.getBusyWaitCount());
        assertNull(startedJob.getNextAttemptAt());
        assertNull(startedJob.getLastError());
        assertEquals("node-a", startedJob.getClaimOwnerId());
    }

    @ParameterizedTest
    @ValueSource(longs = {0, 3000})
    void busyTimeoutFailsWithoutConsumingStartupAttempts(long maximumWaitMs) {
        SqliteScanJobStore store = SqliteScanJobStore.inMemory();
        ScanJob job = queuedClaimedJob("job-timeout", ScanJobType.AJAX_SPIDER, 2, "node-a");
        job.incrementAttempts();
        if (maximumWaitMs > 0) {
            Instant now = Instant.now();
            job.markWaitingForEngine(now.minusSeconds(10), now, "Engine is busy");
            job.claim("node-a", now, now.plusSeconds(30));
        }
        store.upsertAll(List.of(job));
        ScanJobResultApplier applier = busyResultApplier(store, Duration.ofMillis(maximumWaitMs));

        applier.applyStartResult(ScanJobStartResult.busy(startTarget(job), "Engine is still busy"));

        ScanJob failedJob = store.load(job.getId()).orElseThrow();
        assertEquals(ScanJobStatus.FAILED, failedJob.getStatus());
        assertEquals(1, failedJob.getAttempts());
        assertThat(failedJob.getLastError()).contains("Engine busy wait timed out after " + maximumWaitMs + " ms",
                "Engine is still busy");
        assertNull(failedJob.getNextAttemptAt());
        assertNull(failedJob.getClaimOwnerId());
    }

    @Test
    void lateBusyResultDoesNotReviveCancelledJob() {
        SqliteScanJobStore store = SqliteScanJobStore.inMemory();
        ScanJob job = queuedClaimedJob("job-cancelled", ScanJobType.AJAX_SPIDER, 2, "node-a");
        ScanJobStartResult lateResult = ScanJobStartResult.busy(startTarget(job), "Engine is busy");
        job.markCancelled();
        store.upsertAll(List.of(job));

        busyResultApplier(store, Duration.ofMinutes(3)).applyStartResult(lateResult);

        ScanJob cancelledJob = store.load(job.getId()).orElseThrow();
        assertEquals(ScanJobStatus.CANCELLED, cancelledJob.getStatus());
        assertEquals(0, cancelledJob.getAttempts());
        assertNull(cancelledJob.getBusyWaitStartedAt());
        assertNull(cancelledJob.getNextAttemptAt());
    }

    @Test
    void pollDispatchedBeforeCancellationCannotCompletePendingCancellation() {
        SqliteScanJobStore store = SqliteScanJobStore.inMemory();
        ScanJob job = runningJob("ajax-pending-poll", ScanJobType.AJAX_SPIDER, 2, "ajax-spider:1");
        ScanJobPollResult stalePoll = ScanJobPollResult.success(pollTarget(job), 100);
        Instant now = Instant.now();
        job.requestCancellation(now, now.plusSeconds(30));
        job.scheduleCancellationRetry(now.plusSeconds(1), "Stop not yet accepted");
        store.upsertAll(List.of(job));

        resultApplier(store, "node-a", 3, 2).applyPollResult(stalePoll, now.plusSeconds(60));

        ScanJob preserved = store.load(job.getId()).orElseThrow();
        assertEquals(ScanJobStatus.RUNNING, preserved.getStatus());
        assertTrue(preserved.isCancellationPending());
        assertEquals(now.plusSeconds(30), preserved.getCancelDeadlineAt());
        assertEquals("Stop not yet accepted", preserved.getLastError());
        assertEquals(0, preserved.getLastKnownProgress());
        assertEquals("node-a", preserved.getClaimOwnerId());
    }

    @Test
    void successfulLaunchKeepsCancellationRequestedDuringStartup() {
        SqliteScanJobStore store = SqliteScanJobStore.inMemory();
        ScanJob job = queuedClaimedJob("ajax-cancel-start", ScanJobType.AJAX_SPIDER, 2, "node-a");
        ScanJobStartResult startResult = ScanJobStartResult.success(startTarget(job), "ajax-spider:1");
        Instant now = Instant.now();
        recordReceipt(job, "ajax-spider:1");
        job.requestCancellation(now, now.plusSeconds(30));
        store.upsertAll(List.of(job));

        resultApplier(store, "node-a", 3, 2).applyStartResult(startResult);

        ScanJob started = store.load(job.getId()).orElseThrow();
        assertEquals(ScanJobStatus.RUNNING, started.getStatus());
        assertEquals("ajax-spider:1", started.getZapScanId());
        assertEquals(1, started.getAttempts());
        assertTrue(started.isCancellationPending());
        assertEquals(now, started.getCancelRequestedAt());
        assertEquals(now.plusSeconds(30), started.getCancelDeadlineAt());
        assertEquals(now, started.getCancelNextAttemptAt());
    }

    @Test
    void duplicateStartResultDoesNotCleanUpAlreadyAdoptedScan() {
        SqliteScanJobStore store = SqliteScanJobStore.inMemory();
        ScanJob job = runningJob("ajax-already-adopted", ScanJobType.AJAX_SPIDER, 2, "ajax-spider:1");
        store.upsertAll(List.of(job));

        resultApplier(store, "node-a", 3, 2).applyStartResult(ScanJobStartResult.success(startTarget(job), "ajax-spider:1"));

        assertEquals(ScanJobStatus.RUNNING, store.load(job.getId()).orElseThrow().getStatus());
        assertEquals(1, job.getAttempts());
    }

    @Test
    void cancellationAfterAdoptionDoesNotTriggerCleanupOfSuccessfulAjaxStart() {
        SqliteScanJobStore store = new SqliteScanJobStore() {
            @Override
            public Optional<ScanJob> updateClaimedJob(String jobId, ScanJobClaimToken claimToken,
                                                       Instant now, UnaryOperator<ScanJob> updater) {
                Optional<ScanJob> adopted = super.updateClaimedJob(jobId, claimToken, now, updater);
                // A concurrent cancel can mutate the shared row before the caller receives it.
                adopted.ifPresent(ScanJob::markCancelled);
                return adopted;
            }
        };
        ScanJob job = queuedClaimedJob("ajax-cancel-after-adoption", ScanJobType.AJAX_SPIDER, 2, "node-a");
        recordReceipt(job, "ajax-spider:1");
        job.markCancelled();
        store.upsertAll(List.of(job));

        resultApplier(store, "node-a", 3, 2).applyStartResult(ScanJobStartResult.success(startTarget(job), "ajax-spider:1"));

        assertEquals(ScanJobStatus.CANCELLED, store.load(job.getId()).orElseThrow().getStatus());
        assertEquals(1, job.getAttempts());
    }

    @Test
    void explicitBusyLaunchConfirmsCancellationWithoutSendingGlobalStop() {
        SqliteScanJobStore store = SqliteScanJobStore.inMemory();
        ScanJob job = queuedClaimedJob("ajax-cancel-rejected", ScanJobType.AJAX_SPIDER, 2, "node-a");
        ScanJobStartResult rejected = ScanJobStartResult.busy(startTarget(job), "scan_in_progress");
        Instant now = Instant.now();
        job.requestCancellation(now, now.plusSeconds(30));
        store.upsertAll(List.of(job));

        resultApplier(store, "node-a", 3, 2).applyStartResult(rejected);

        ScanJob cancelled = store.load(job.getId()).orElseThrow();
        assertEquals(ScanJobStatus.CANCELLED, cancelled.getStatus());
        assertFalse(cancelled.isCancellationRequested());
        assertEquals(0, cancelled.getAttempts());
        assertNull(cancelled.getClaimOwnerId());
        assertNull(cancelled.getCancelNextAttemptAt());
    }

    @Test
    void ambiguousLaunchFailurePreservesCancellationAndAjaxReservation() {
        SqliteScanJobStore store = SqliteScanJobStore.inMemory();
        ScanJob job = queuedClaimedJob("ajax-cancel-ambiguous", ScanJobType.AJAX_SPIDER, 2, "node-a");
        ScanJobStartResult failed = ScanJobStartResult.failure(startTarget(job), "dispatch timed out");
        Instant now = Instant.now();
        job.beginLaunch(new ScanJob.LaunchAttempt("unknown-attempt", "controller", now, 0));
        job.markLaunchUnknown("dispatch timed out");
        job.requestCancellation(now, now.plusSeconds(30));
        ScanJob next = new ScanJob("ajax-next", ScanJobType.AJAX_SPIDER, Map.of(), now, 2);
        store.upsertAll(List.of(job, next));

        resultApplier(store, "node-a", 3, 2).applyStartResult(failed);

        ScanJob preserved = store.load(job.getId()).orElseThrow();
        assertEquals(ScanJobStatus.START_OUTCOME_UNKNOWN, preserved.getStatus());
        assertTrue(preserved.isCancellationPending());
        assertEquals(now.plusSeconds(30), preserved.getCancelDeadlineAt());
        assertEquals(1, preserved.getAttempts());
        assertEquals("node-a", preserved.getClaimOwnerId());
        assertNull(preserved.getNextAttemptAt());
        assertThat(preserved.getLastError()).contains("dispatch timed out");
        assertTrue(store.claimQueuedJobs("node-b", now.plusSeconds(1), now.plusSeconds(60), 1, 3).isEmpty());
    }

    @Test
    void unconfirmedCancellationSurvivesPollingErrorsUntilStoppedIsObserved() {
        SqliteScanJobStore store = SqliteScanJobStore.inMemory();
        ScanJob job = runningJob("ajax-unconfirmed", ScanJobType.AJAX_SPIDER, 2, "ajax-spider:1");
        Instant now = Instant.now();
        job.requestCancellation(now.minusSeconds(40), now.minusSeconds(10));
        job.scheduleCancellationRetry(null, "Unable to confirm cancellation; scan may still be running");
        store.upsertAll(List.of(job));
        ScanJobResultApplier applier = resultApplier(store, "node-a", 3, 2);
        ScanJobPollTarget poll = pollTarget(job);

        applier.applyPollResult(ScanJobPollResult.failure(poll, "status unavailable"), now.plusSeconds(60));

        ScanJob unconfirmed = store.load(job.getId()).orElseThrow();
        assertEquals(ScanJobStatus.RUNNING, unconfirmed.getStatus());
        assertTrue(unconfirmed.isCancellationRequested());
        assertFalse(unconfirmed.isCancellationPending());
        assertEquals("Unable to confirm cancellation; scan may still be running", unconfirmed.getLastError());
        assertEquals(1, unconfirmed.getCancelAttemptCount());

        applier.applyPollResult(ScanJobPollResult.success(poll, 100), now.plusSeconds(60));

        ScanJob cancelled = store.load(job.getId()).orElseThrow();
        assertEquals(ScanJobStatus.CANCELLED, cancelled.getStatus());
        assertFalse(cancelled.isCancellationRequested());
        assertNull(cancelled.getLastError());
        assertNull(cancelled.getClaimOwnerId());
    }

    private void recordReceipt(ScanJob job, String scanId) {
        job.beginLaunch(new ScanJob.LaunchAttempt("attempt-" + job.getId(), "controller", Instant.now(), 0));
        job.markRunning(scanId);
    }

    private ScanJobPollTarget pollTarget(ScanJob job) {
        return new ScanJobPollTarget(job.getId(), job.getType(), job.getZapScanId(), ScanJobClaimToken.from(job));
    }

    private ScanJobStartTarget startTarget(ScanJob job) {
        return new ScanJobStartTarget(job.getId(), job.getType(), job.getParameters(), ScanJobClaimToken.from(job));
    }

    private ScanJobResultApplier busyResultApplier(SqliteScanJobStore store, Duration maximumWait) {
        return new ScanJobResultApplier(store, "node-a",
                new ScanJobClaimManager(store, "node-a", ScanJobClaimMetrics.noop()),
                new ScanJobRetryPolicy(3, 2000, 8000, 2),
                new ScanJobRetryPolicy(2, 1000, 4000, 2), maximumWait);
    }

    private ScanJobResultApplier resultApplier(
            SqliteScanJobStore store,
            String workerNodeId,
            int activeMaxAttempts,
            int spiderMaxAttempts
    ) {
        ScanJobClaimManager claimManager = new ScanJobClaimManager(store, workerNodeId, ScanJobClaimMetrics.noop());
        return new ScanJobResultApplier(
                store,
                workerNodeId,
                claimManager,
                new ScanJobRetryPolicy(activeMaxAttempts, 0, 0, 1.0),
                new ScanJobRetryPolicy(spiderMaxAttempts, 0, 0, 1.0)
        );
    }

    private ScanJob runningJob(String id, ScanJobType type, int maxAttempts, String scanId) {
        Instant claimAt = Instant.now().minusSeconds(5);
        ScanJob job = new ScanJob(
                id,
                type,
                Map.of(ScanJobParameterNames.TARGET_URL, "https://example.com"),
                Instant.parse("2026-05-06T00:00:00Z"),
                maxAttempts
        );
        job.incrementAttempts();
        job.markRunning(scanId);
        job.claim("node-a", claimAt, claimAt.plusSeconds(60));
        return job;
    }

    private ScanJob queuedClaimedJob(String id, ScanJobType type, int maxAttempts, String workerNodeId) {
        Instant claimAt = Instant.now().minusSeconds(5);
        ScanJob job = new ScanJob(
                id,
                type,
                Map.of(ScanJobParameterNames.TARGET_URL, "https://example.com"),
                Instant.parse("2026-05-06T00:00:00Z"),
                maxAttempts
        );
        job.claim(workerNodeId, claimAt, claimAt.plusSeconds(60));
        return job;
    }

    private static class FailingUpdateScanJobStore extends SqliteScanJobStore {
        @Override
        public Optional<ScanJob> updateClaimedJob(
                String jobId,
                ScanJobClaimToken claimToken,
                Instant now,
                UnaryOperator<ScanJob> updater
        ) {
            throw new IllegalStateException("durable write failed");
        }
    }
}
