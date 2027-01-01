package mcp.server.zap.core.service.queue;

import mcp.server.zap.core.model.ResolvedScanStatus;
import mcp.server.zap.core.model.ScanEngineObservation.EngineState;
import mcp.server.zap.core.model.ScanJob;
import mcp.server.zap.core.model.ScanJobStatus;
import mcp.server.zap.core.model.ScanJobType;
import mcp.server.zap.core.service.jobstore.ScanJobStore;
import mcp.server.zap.core.service.jobstore.PostgresScanJobStore;
import mcp.server.zap.core.service.jobstore.TestPostgresJobStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class ScanJobResultApplierTest {

    @ParameterizedTest
    @EnumSource(ScanJobType.class)
    void observedStopSurvivesDelayedPublicationAndStoreReopen(ScanJobType type) {
        PostgresScanJobStore store = TestPostgresJobStore.freshStore();
        ScanJobResultApplier applier = resultApplier(store);
        Integer pct = type == ScanJobType.AJAX_SPIDER ? null : 35;
        for (boolean delayed : List.of(false, true)) {
            ScanJob job = observedJob("stop-" + delayed, type);
            store.upsertAll(List.of(job));
            var target = pollTarget(job);
            if (delayed) {
                applier.applyObservation(target, Instant.now().plusSeconds(30));
                var pending = store.loadStrict(job.getId()).orElseThrow();
                assertThat(pending.getStatus()).isEqualTo(ScanJobStatus.RUNNING);
                assertThat(pending.getClaimOwnerId()).isEqualTo("node-a");
                assertThat(pending.getLastKnownProgress()).isLessThan(100);
            }
            TestPostgresJobStore.saveObservation(job, EngineState.STOPPED_OUTCOME_UNKNOWN, pct);
            applier.applyObservation(target, Instant.now().plusSeconds(30));
            var reader = TestPostgresJobStore.sameDatabaseStore();
            ScanJob stored = reader.loadStrict(job.getId()).orElseThrow();
            assertThat(stored.getStatus()).isEqualTo(ScanJobStatus.STOPPED);
            assertThat(stored.getClaimOwnerId()).isNull();
            assertThat(stored.getLastKnownProgress()).isEqualTo(pct == null ? 0 : pct);
            assertThat(stored.getLastKnownProgressPercent()).isEqualTo(pct);
            assertThat(ResolvedScanStatus.resolve(stored, null, Instant.now()).progressPercent()).isEqualTo(pct);
            var view = ResolvedScanStatus.resolve(stored, reader.loadEngineObservation(stored).orElseThrow(), Instant.now());
            assertThat(view.outcome()).isEqualTo(ResolvedScanStatus.Outcome.UNCONFIRMED);
            assertThat(view.progressPercent()).isEqualTo(pct);
        }
    }

    @ParameterizedTest
    @CsvSource({"ACTIVE_SCAN,RUNNING,RUNNING", "ACTIVE_SCAN,FINISHED,SUCCEEDED",
            "ACTIVE_SCAN,MISSING,TRACKING_LOST", "SPIDER_SCAN,CANCELLED,RUNNING",
            "SPIDER_SCAN,INTERRUPTED,INTERRUPTED"})
    void onlyAffirmativeCompletionCanConfirmAnObservedRun(
            ScanJobType type, EngineState state, ScanJobStatus expected) {
        var store = TestPostgresJobStore.freshStore();
        var job = observedJob("terminal", type);
        store.upsertAll(List.of(job));
        TestPostgresJobStore.saveObservation(job, state, state == EngineState.FINISHED ? 100 : 42);
        resultApplier(store).applyObservation(pollTarget(job), Instant.now().plusSeconds(30));
        var result = store.loadStrict(job.getId()).orElseThrow();
        assertThat(result.getStatus()).isEqualTo(expected);
        if (expected == ScanJobStatus.SUCCEEDED) {
            assertThat(result.getLastKnownProgress()).isEqualTo(100);
        } else {
            assertThat(result.getLastKnownProgress()).isLessThan(100);
        }
        if (expected == ScanJobStatus.RUNNING) {
            assertThat(result.getClaimOwnerId()).isEqualTo("node-a");
            assertThat(result.getClaimFenceId()).isEqualTo(job.getClaimFenceId());
        }
    }

    @Test
    void inFlightObservationCannotReplaceAStopRequestWithCancellationOrTrackingLoss() {
        var store = TestPostgresJobStore.freshStore();
        var job = observedJob("pending-client", ScanJobType.CLIENT_SPIDER);
        var target = pollTarget(job);
        Instant now = Instant.now();
        job.requestCancellation(now, now.plusSeconds(30));
        store.upsertAll(List.of(job));
        TestPostgresJobStore.saveObservation(job, EngineState.RUNNING, 35);
        new JdbcTemplate(TestPostgresJobStore.dataSource()).update(
                "UPDATE scan_engine_observations SET source_observed_at = CURRENT_TIMESTAMP - interval '1 minute'");
        resultApplier(store).applyObservation(target, now.plusSeconds(30));

        var pending = store.loadStrict(job.getId()).orElseThrow();
        assertEquals(ScanJobStatus.RUNNING, pending.getStatus());
        assertTrue(pending.isCancellationPending());
        assertThat(pending.getLastKnownProgress()).isLessThan(100);
        assertEquals(job.getClaimFenceId(), pending.getClaimFenceId());
    }

    @Test
    void aStopAfterUnconfirmedCancellationDoesNotProveTheRequestSucceeded() {
        var store = TestPostgresJobStore.freshStore();
        var job = observedJob("unconfirmed-stop", ScanJobType.CLIENT_SPIDER);
        job.requestCancellation(Instant.now().minusSeconds(60), Instant.now().minusSeconds(30));
        job.scheduleCancellationRetry(null, "Cancellation unconfirmed");
        store.upsertAll(List.of(job));
        TestPostgresJobStore.saveObservation(job, EngineState.STOPPED_OUTCOME_UNKNOWN, 35);
        resultApplier(store).applyObservation(pollTarget(job), Instant.now().plusSeconds(30));
        var stopped = store.loadStrict(job.getId()).orElseThrow();
        assertThat(stopped.getStatus()).isEqualTo(ScanJobStatus.STOPPED);
        assertThat(stopped.getLastKnownProgress()).isEqualTo(35);
    }

    private ScanJob observedJob(String id, ScanJobType type) {
        var job = runningJob(id, type, 3, type == ScanJobType.AJAX_SPIDER ? "ajax-spider:1" : "7");
        return job.restoreLaunchAttempt(new ScanJob.LaunchAttempt("attempt-" + id, "node-a", Instant.now(), 0)
                .withAcceptanceOrigin(TestPostgresJobStore.newOrigin()));
    }

    @Test
    void aClaimAndNativeNumberCannotAuthorizeAPollForADifferentOrigin() {
        var store = TestPostgresJobStore.freshStore();
        var job = observedJob("job-7", ScanJobType.ACTIVE_SCAN);
        store.upsertAll(List.of(job));
        TestPostgresJobStore.saveObservation(job, EngineState.FINISHED, 100);
        var applier = resultApplier(store);
        var origin = job.acceptanceOrigin();
        for (var stale : new ScanJob.AcceptanceOrigin[] {
                null,
                new ScanJob.AcceptanceOrigin(UUID.randomUUID(), origin.sessionId(), origin.observationRunId()),
                new ScanJob.AcceptanceOrigin(origin.instanceId(), UUID.randomUUID(), origin.observationRunId()),
                new ScanJob.AcceptanceOrigin(origin.instanceId(), origin.sessionId(), UUID.randomUUID())}) {
            var other = new ScanJobPollTarget(job.getId(), job.getType(), "7", ScanJobClaimToken.from(job), stale);
            applier.applyObservation(other, Instant.now().plusSeconds(30));
            assertThat(store.loadStrict(job.getId()).orElseThrow().getStatus()).isEqualTo(ScanJobStatus.RUNNING);
        }
        applier.applyObservation(pollTarget(job), Instant.now().plusSeconds(30));
        assertThat(store.loadStrict(job.getId()).orElseThrow().getStatus()).isEqualTo(ScanJobStatus.SUCCEEDED);
    }

    @ParameterizedTest
    @CsvSource({"ACTIVE_SCAN,TRACKING_LOST", "AJAX_SPIDER,START_OUTCOME_UNKNOWN"})
    void unboundLegacyReceiptKeepsCapacityAndProgressForOperatorReview(ScanJobType type, ScanJobStatus status) {
        var store = TestPostgresJobStore.freshStore();
        var job = observedJob("unbound", type);
        job.restoreLaunchAttempt(new ScanJob.LaunchAttempt("attempt", "controller", Instant.now(), 0));
        if (type != ScanJobType.AJAX_SPIDER) job.updateProgress(42);
        store.upsertAll(List.of(job));
        resultApplier(store).applyObservation(pollTarget(job), Instant.now().plusSeconds(30));
        var saved = store.loadStrict(job.getId()).orElseThrow();
        assertEquals(status, saved.getStatus());
        assertTrue(saved.isReconcilableHold());
        assertEquals(job.getZapScanId(), saved.getZapScanId());
        assertEquals(job.getLastKnownProgressPercent(), saved.getLastKnownProgressPercent());
        assertNull(saved.getCompletedAt());
        assertNull(saved.getClaimOwnerId());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void ajaxObservationLossKeepsTheSingletonUntilLateEvidenceOrOperatorConfirmation(boolean missing) {
        var store = TestPostgresJobStore.freshStore();
        var job = observedJob("ajax-loss", ScanJobType.AJAX_SPIDER);
        store.upsertAll(List.of(job));
        var sql = new JdbcTemplate(TestPostgresJobStore.dataSource());
        if (missing) {
            TestPostgresJobStore.saveObservation(job, EngineState.MISSING, null);
        } else {
            sql.update("UPDATE scan_jobs SET started_at = CURRENT_TIMESTAMP - interval '1 minute'");
        }
        resultApplier(store).applyObservation(pollTarget(job), Instant.now().plusSeconds(30));
        var held = store.loadStrict(job.getId()).orElseThrow();
        assertEquals(ScanJobStatus.START_OUTCOME_UNKNOWN, held.getStatus());
        assertTrue(held.isReconcilableHold());
        assertNull(held.getClaimOwnerId());
        store.admitQueuedJob(new ScanJob("next", ScanJobType.AJAX_SPIDER, Map.of(), Instant.now(), 1));
        assertTrue(store.claimQueuedJobs("node-b", Instant.now(), Instant.now().plusSeconds(30), 1, 3).isEmpty());

        try (var safety = new ScanJobLaunchSafety(store, mock(ScanJobRouting.class))) {
            safety.configureWorker("node-b", 30_000);
            safety.recover();
            if (missing) {
                // MISSING is immutable unless a restart proves interruption.
                var attempt = held.getLaunchAttempt();
                safety.confirmTrackingLostStopped(job.getId(), attempt.id(), attempt.resolutionVersion(),
                        new ScanJob.StopConfirmation("operator", "Original process confirmed stopped"), ignored -> {});
            } else {
                TestPostgresJobStore.saveObservation(job, EngineState.STOPPED_OUTCOME_UNKNOWN, null);
                safety.refreshHolds();
            }
        }
        assertEquals(missing ? ScanJobStatus.CANCELLED : ScanJobStatus.STOPPED,
                store.loadStrict(job.getId()).orElseThrow().getStatus());
        assertThat(store.claimQueuedJobs("node-b", Instant.now(), Instant.now().plusSeconds(30), 1, 3))
                .extracting(ScanJob::getId).containsExactly("next");
    }

    @ParameterizedTest(name = "terminal evidence with {0}")
    @ValueSource(strings = {"conflicting native ID", "future timestamp"})
    void invalidFinalCannotReleaseOrMasqueradeAsExpiredAbsence(String defect) {
        var store = TestPostgresJobStore.freshStore();
        var job = observedJob("invalid-final", ScanJobType.ACTIVE_SCAN);
        job.updateProgress(42);
        store.upsertAll(List.of(job));
        TestPostgresJobStore.saveObservation(job, EngineState.FINISHED, 100);
        var jdbc = new JdbcTemplate(TestPostgresJobStore.dataSource());
        String runId = job.acceptanceOrigin().observationRunId().toString();
        assertEquals(1, jdbc.update("""
                UPDATE scan_jobs SET started_at = CURRENT_TIMESTAMP - interval '1 minute' WHERE job_id = ?
                """, job.getId()));
        if ("conflicting native ID".equals(defect)) {
            assertEquals(1, jdbc.update("UPDATE scan_engine_observations SET native_scan_id = '8' WHERE observation_run_id = ?", runId));
        } else {
            assertEquals(1, jdbc.update("""
                    UPDATE scan_engine_observations SET source_observed_at = CURRENT_TIMESTAMP + interval '1 hour'
                    WHERE observation_run_id = ?
                    """, runId));
        }

        var applier = resultApplier(store);
        applier.applyObservation(pollTarget(job), Instant.now().plusSeconds(30));
        var saved = store.loadStrict(job.getId()).orElseThrow();
        assertEquals(ScanJobStatus.RUNNING, saved.getStatus());
        assertEquals(42, saved.getLastKnownProgress());
        assertEquals(job.getClaimFenceId(), saved.getClaimFenceId());
        assertEquals(job.getClaimExpiresAt(), saved.getClaimExpiresAt());

        assertEquals(1, jdbc.update("""
                UPDATE scan_engine_observations SET native_scan_id = '7', source_observed_at = CURRENT_TIMESTAMP
                WHERE observation_run_id = ?
                """, runId));
        applier.applyObservation(pollTarget(job), Instant.now().plusSeconds(30));
        var completed = store.loadStrict(job.getId()).orElseThrow();
        assertEquals(ScanJobStatus.SUCCEEDED, completed.getStatus());
        assertNull(completed.getClaimOwnerId());
    }

    @Test
    void ignoresStalePollResultAfterSameWorkerReclaimedRunningJob() {
        PostgresScanJobStore store = TestPostgresJobStore.freshStore();
        ScanJob job = observedJob("job-stale-poll", ScanJobType.ACTIVE_SCAN);
        Instant firstClaimAt = Instant.now().minusSeconds(90);
        job.claim("node-a", firstClaimAt, firstClaimAt.plusSeconds(30));
        ScanJobPollTarget staleTarget = pollTarget(job);
        Instant reclaimedAt = postgresNow().minusSeconds(5);
        job.claim("node-a", reclaimedAt, reclaimedAt.plusSeconds(60));
        store.upsertAll(List.of(job));
        TestPostgresJobStore.saveObservation(job, EngineState.FINISHED, 100);

        ScanJobResultApplier applier = resultApplier(store);

        applier.applyObservation(staleTarget, Instant.now().plusSeconds(30));

        ScanJob unchangedJob = store.load("job-stale-poll").orElseThrow();
        assertEquals(ScanJobStatus.RUNNING, unchangedJob.getStatus());
        assertEquals(0, unchangedJob.getLastKnownProgress());
        assertEquals(reclaimedAt, unchangedJob.getClaimHeartbeatAt());
    }

    @ParameterizedTest
    @EnumSource(ScanJobType.class)
    void successfulStartResultsNeverReadOrRewriteTheSavedReceipt(ScanJobType type) {
        ScanJobStore store = mock(ScanJobStore.class);
        ScanJobResultApplier applier = resultApplier(store);
        ScanJobStartTarget target = new ScanJobStartTarget("job-7", type, Map.of(),
                new ScanJobClaimToken("node-a", "original-fence"));
        ScanJobStartResult success = ScanJobStartResult.success(target, "7");

        applier.applyStartResult(success);
        applier.applyStartResult(success);

        verifyNoInteractions(store);
    }

    @Test
    void pollPersistenceFailureDoesNotStopOrOverwriteAlreadySavedReceipt() {
        FailingUpdateScanJobStore store = new FailingUpdateScanJobStore();
        ScanJob runningJob = runningJob("job-poll-write-fails", ScanJobType.ACTIVE_SCAN, 3, "active-1");
        ScanJob queuedJob = queuedClaimedJob("job-start-after-poll-failure", ScanJobType.SPIDER_SCAN, 2);
        recordReceipt(queuedJob, "spider-orphan");
        store.upsertAll(List.of(runningJob, queuedJob));
        ScanJobResultApplier applier = resultApplier(store);

        assertThrows(IllegalStateException.class, () ->
                applier.applyObservation(pollTarget(runningJob), Instant.now().plusSeconds(30)));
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
        PostgresScanJobStore store = TestPostgresJobStore.freshStore();
        ScanJob job = observedJob("job-renewed-result", ScanJobType.ACTIVE_SCAN);
        ScanJobPollTarget dispatchedTarget = pollTarget(job);
        store.upsertAll(List.of(job));
        TestPostgresJobStore.saveObservation(job, EngineState.RUNNING, 42);
        Instant renewedAt = postgresNow();
        Instant renewedUntil = renewedAt.plusSeconds(90);
        store.renewClaims("node-a", List.of(job.getId()), renewedAt, renewedUntil);
        ScanJob renewedJob = store.loadStrict(job.getId()).orElseThrow();
        assertEquals(dispatchedTarget.claimToken(), ScanJobClaimToken.from(renewedJob));

        ScanJobResultApplier applier = resultApplier(store);

        applier.applyObservation(dispatchedTarget, renewedAt.plusSeconds(30));

        ScanJob completedJob = store.load("job-renewed-result").orElseThrow();
        assertEquals(ScanJobStatus.RUNNING, completedJob.getStatus());
        assertEquals(42, completedJob.getLastKnownProgress());
        assertEquals(renewedUntil, completedJob.getClaimExpiresAt());
    }

    @Test
    void acceptsStartResultAfterLeaseRenewalPreservesClaimFence() {
        PostgresScanJobStore store = TestPostgresJobStore.freshStore();
        ScanJob job = queuedClaimedJob("job-renewed-start", ScanJobType.ACTIVE_SCAN, 3);
        ScanJobClaimToken dispatchedToken = ScanJobClaimToken.from(job);
        store.upsertAll(List.of(job));
        Instant renewedAt = postgresNow();
        Instant renewedUntil = renewedAt.plusSeconds(90);
        store.renewClaims("node-a", List.of(job.getId()), renewedAt, renewedUntil);
        ScanJob renewedJob = store.loadStrict(job.getId()).orElseThrow();
        assertEquals(dispatchedToken, ScanJobClaimToken.from(renewedJob));

        recordReceipt(renewedJob, "active-renewed");
        store.upsertAll(List.of(renewedJob));
        ScanJobResultApplier applier = resultApplier(store);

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

    @ParameterizedTest
    @EnumSource(ScanJobType.class)
    void busyDeferralsPreserveAttemptsAndFirstWaitTimeWhileUsingFamilyBackoff(ScanJobType type) {
        PostgresScanJobStore store = TestPostgresJobStore.freshStore();
        ScanJob job = queuedClaimedJob("job-busy", type, 3);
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
        PostgresScanJobStore store = TestPostgresJobStore.freshStore();
        ScanJob job = queuedClaimedJob("job-ready", ScanJobType.AJAX_SPIDER, 2);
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
        PostgresScanJobStore store = TestPostgresJobStore.freshStore();
        ScanJob job = queuedClaimedJob("job-timeout", ScanJobType.AJAX_SPIDER, 2);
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
        PostgresScanJobStore store = TestPostgresJobStore.freshStore();
        ScanJob job = queuedClaimedJob("job-cancelled", ScanJobType.AJAX_SPIDER, 2);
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
        PostgresScanJobStore store = TestPostgresJobStore.freshStore();
        ScanJob job = observedJob("ajax-pending-poll", ScanJobType.AJAX_SPIDER);
        var stalePoll = pollTarget(job);
        Instant now = postgresNow();
        job.requestCancellation(now, now.plusSeconds(30));
        job.scheduleCancellationRetry(now.plusSeconds(1), "Stop not yet accepted");
        store.upsertAll(List.of(job));

        resultApplier(store).applyObservation(stalePoll, now.plusSeconds(60));

        ScanJob preserved = store.load(job.getId()).orElseThrow();
        assertEquals(ScanJobStatus.RUNNING, preserved.getStatus());
        assertTrue(preserved.isCancellationPending());
        assertEquals(now.plusSeconds(30), preserved.getCancelDeadlineAt());
        assertEquals("Stop not yet accepted", preserved.getLastError());
        assertEquals(0, preserved.getLastKnownProgress());
        assertEquals("node-a", preserved.getClaimOwnerId());
    }

    @Test
    void explicitBusyLaunchConfirmsCancellationWithoutSendingGlobalStop() {
        PostgresScanJobStore store = TestPostgresJobStore.freshStore();
        ScanJob job = queuedClaimedJob("ajax-cancel-rejected", ScanJobType.AJAX_SPIDER, 2);
        ScanJobStartResult rejected = ScanJobStartResult.busy(startTarget(job), "scan_in_progress");
        Instant now = Instant.now();
        job.requestCancellation(now, now.plusSeconds(30));
        store.upsertAll(List.of(job));

        resultApplier(store).applyStartResult(rejected);

        ScanJob cancelled = store.load(job.getId()).orElseThrow();
        assertEquals(ScanJobStatus.CANCELLED, cancelled.getStatus());
        assertFalse(cancelled.isCancellationRequested());
        assertEquals(0, cancelled.getAttempts());
        assertNull(cancelled.getClaimOwnerId());
        assertNull(cancelled.getCancelNextAttemptAt());
    }

    @Test
    void ambiguousLaunchFailurePreservesCancellationAndAjaxReservation() {
        PostgresScanJobStore store = TestPostgresJobStore.freshStore();
        ScanJob job = queuedClaimedJob("ajax-cancel-ambiguous", ScanJobType.AJAX_SPIDER, 2);
        ScanJobStartResult failed = ScanJobStartResult.failure(startTarget(job), "dispatch timed out");
        Instant now = postgresNow();
        job.beginLaunch(new ScanJob.LaunchAttempt("unknown-attempt", "controller", now, 0));
        job.markLaunchUnknown("dispatch timed out");
        job.requestCancellation(now, now.plusSeconds(30));
        ScanJob next = new ScanJob("ajax-next", ScanJobType.AJAX_SPIDER, Map.of(), now, 2);
        store.upsertAll(List.of(job, next));

        resultApplier(store).applyStartResult(failed);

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
    void unconfirmedAjaxCancellationSurvivesMissingSampleUntilStoppedIsObserved() {
        PostgresScanJobStore store = TestPostgresJobStore.freshStore();
        ScanJob job = observedJob("ajax-unconfirmed", ScanJobType.AJAX_SPIDER);
        Instant now = Instant.now();
        job.requestCancellation(now.minusSeconds(40), now.minusSeconds(10));
        job.scheduleCancellationRetry(null, "Unable to confirm cancellation; scan may still be running");
        store.upsertAll(List.of(job));
        ScanJobResultApplier applier = resultApplier(store);
        ScanJobPollTarget poll = pollTarget(job);

        applier.applyObservation(poll, now.plusSeconds(60));

        ScanJob unconfirmed = store.load(job.getId()).orElseThrow();
        assertEquals(ScanJobStatus.RUNNING, unconfirmed.getStatus());
        assertTrue(unconfirmed.isCancellationRequested());
        assertFalse(unconfirmed.isCancellationPending());
        assertEquals("Unable to confirm cancellation; scan may still be running", unconfirmed.getLastError());
        assertEquals(1, unconfirmed.getCancelAttemptCount());

        TestPostgresJobStore.saveObservation(job, EngineState.STOPPED_OUTCOME_UNKNOWN, null);
        applier.applyObservation(poll, now.plusSeconds(60));

        ScanJob stopped = store.loadStrict(job.getId()).orElseThrow();
        assertEquals(ScanJobStatus.STOPPED, stopped.getStatus());
        assertNull(stopped.getLastKnownProgressPercent());
        assertNull(stopped.getClaimOwnerId());
    }

    private void recordReceipt(ScanJob job, String scanId) {
        job.beginLaunch(new ScanJob.LaunchAttempt("attempt-" + job.getId(), "controller", Instant.now(), 0));
        job.markRunning(scanId);
    }

    private ScanJobPollTarget pollTarget(ScanJob job) {
        return new ScanJobPollTarget(job.getId(), job.getType(), job.getZapScanId(),
                ScanJobClaimToken.from(job), job.acceptanceOrigin());
    }

    private ScanJobStartTarget startTarget(ScanJob job) {
        return new ScanJobStartTarget(job.getId(), job.getType(), job.getParameters(), ScanJobClaimToken.from(job));
    }

    private ScanJobResultApplier busyResultApplier(PostgresScanJobStore store, Duration maximumWait) {
        return new ScanJobResultApplier(store, "node-a",
                new ScanJobClaimManager(store, "node-a", ScanJobClaimMetrics.noop()),
                new ScanJobRetryPolicy(3, 2000, 8000, 2),
                new ScanJobRetryPolicy(2, 1000, 4000, 2), maximumWait);
    }

    private ScanJobResultApplier resultApplier(ScanJobStore store) {
        return new ScanJobResultApplier(store, "node-a",
                new ScanJobClaimManager(store, "node-a", ScanJobClaimMetrics.noop()),
                new ScanJobRetryPolicy(3, 0, 0, 1), new ScanJobRetryPolicy(2, 0, 0, 1));
    }

    private static Instant postgresNow() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS);
    }

    private ScanJob runningJob(String id, ScanJobType type, int maxAttempts, String scanId) {
        var job = queuedClaimedJob(id, type, maxAttempts);
        job.incrementAttempts();
        job.markRunning(scanId);
        return job;
    }

    private ScanJob queuedClaimedJob(String id, ScanJobType type, int maxAttempts) {
        Instant claimAt = postgresNow().minusSeconds(5);
        var job = new ScanJob(id, type, Map.of(ScanJobParameterNames.TARGET_URL, "https://example.com"),
                Instant.parse("2026-05-06T00:00:00Z"), maxAttempts);
        job.claim("node-a", claimAt, claimAt.plusSeconds(60));
        return job;
    }

    private static class FailingUpdateScanJobStore extends PostgresScanJobStore {
        FailingUpdateScanJobStore() {
            super(TestPostgresJobStore.dataSource(), TestPostgresJobStore.defaultProperties(),
                    new tools.jackson.databind.ObjectMapper());
            TestPostgresJobStore.truncate();
        }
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
