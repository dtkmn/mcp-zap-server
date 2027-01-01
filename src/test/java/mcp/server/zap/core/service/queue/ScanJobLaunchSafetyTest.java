package mcp.server.zap.core.service.queue;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import mcp.server.zap.core.exception.ZapApiException;
import mcp.server.zap.core.gateway.EngineBusyException;
import mcp.server.zap.core.gateway.EngineScanExecution;
import mcp.server.zap.core.gateway.EngineReportAccess;
import mcp.server.zap.core.gateway.NativeScanLaunch;
import mcp.server.zap.core.model.ScanEngineObservation;
import mcp.server.zap.core.model.ScanEngineObservation.EngineState;
import mcp.server.zap.core.model.ScanJob;
import mcp.server.zap.core.model.ScanJobStatus;
import mcp.server.zap.core.model.ScanJobType;
import mcp.server.zap.core.service.jobstore.PostgresScanJobStore;
import mcp.server.zap.core.service.jobstore.ScanJobStore;
import mcp.server.zap.core.service.jobstore.TestPostgresJobStore;
import mcp.server.zap.core.service.protection.ClientWorkspaceResolver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;

class ScanJobLaunchSafetyTest {

    @Test
    void acceptedAjaxWithoutObservationRetainsReceiptAndBlocksReplacementEvenAfterRestart() {
        var store = TestPostgresJobStore.freshStore();
        var intent = new ScanJob.RoutingIntent(UUID.randomUUID(), UUID.randomUUID(), null, "workspace");
        var origin = new ScanJob.AcceptanceOrigin(intent.instanceId(), intent.sessionId());
        Instant now = Instant.now();
        try (var first = safety(store, "first")) {
            store.admitQueuedJob(new ScanJob("ajax", ScanJobType.AJAX_SPIDER, Map.of(), now, 1)
                    .restoreRoutingIntent(intent));
            var claimed = store.claimQueuedJobs("first", now, now.plusSeconds(15), 1, 1).getFirst();
            var attempt = first.newAttempt(new ScanJobStartTarget(claimed.getId(), claimed.getType(),
                    claimed.getParameters(), ScanJobClaimToken.from(claimed), claimed.getRequesterId(), intent));
            attempt.beforeDispatch();
            attempt.accepted("ajax-spider:1", origin);
            attempt.finished();
        }
        try (var second = safety(store, "second")) {
            second.refreshHolds();
            var held = store.loadStrict("ajax").orElseThrow();
            assertThat(held.getStatus()).isEqualTo(ScanJobStatus.START_OUTCOME_UNKNOWN);
            assertThat(held.acceptanceOrigin()).isEqualTo(origin);
            assertThat(held.getZapScanId()).isEqualTo("ajax-spider:1");
            assertThat(held.getClaimOwnerId()).isNull();
            store.admitQueuedJob(new ScanJob("next", ScanJobType.AJAX_SPIDER, Map.of(), now, 1));
            assertThat(store.claimQueuedJobs("second", now.plusSeconds(30), now.plusSeconds(60), 1, 1)).isEmpty();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aConfiguredLaunchCannotBorrowThePrimaryReportContextWhenAcknowledgementIsMissing(boolean retain) {
        var reports = mock(EngineReportAccess.class);
        when(reports.requiresAcceptedOrigin()).thenReturn(true);
        var store = TestPostgresJobStore.freshStore();
        try (var safety = safety(store, "worker")) {
            safety.configureReports(reports, mock(ClientWorkspaceResolver.class), retain);
            var attempt = safety.newAttempt(claim(store, "job", "worker"));
            attempt.beforeDispatch();
            assertThatThrownBy(() -> attempt.accepted("7")).hasMessageContaining("acknowledged ZAP instance and session");
            attempt.failed();
            attempt.finished();
            var held = store.loadStrict("job").orElseThrow();
            assertThat(held.getStatus()).isEqualTo(ScanJobStatus.START_OUTCOME_UNKNOWN);
            assertThat(held.getZapScanId()).isNull();
            assertThat(held.getLaunchAttempt().report()).isNull();
            verify(reports, times(0)).reportContext();
        }
    }

    @Test
    void reservationRejectsAStaleOriginEvenUnderTheSameLaunchVersionAndNativeNumber() {
        var store = TestPostgresJobStore.freshStore();
        try (var safety = safety(store, "worker")) {
            var job = accept(safety, store, claim(store, "job", "worker"));
            var origin = job.acceptanceOrigin();
            job.requestCancellation(Instant.now(), Instant.now().plusSeconds(30));
            store.upsertAll(List.of(job));
            var expected = store.loadStrict("job").orElseThrow();
            var receipt = expected.getLaunchAttempt();
            var staleUpdates = new AtomicInteger();
            for (var stale : new ScanJob.AcceptanceOrigin[] {
                    null,
                    new ScanJob.AcceptanceOrigin(UUID.randomUUID(), origin.sessionId(), origin.observationRunId()),
                    new ScanJob.AcceptanceOrigin(origin.instanceId(), UUID.randomUUID(), origin.observationRunId()),
                    new ScanJob.AcceptanceOrigin(origin.instanceId(), origin.sessionId(), UUID.randomUUID())}) {
                var other = store.loadStrict("job").orElseThrow().restoreLaunchAttempt(
                        new ScanJob.LaunchAttempt(receipt.id(), receipt.controllerId(), receipt.dispatchedAt(),
                                receipt.resolutionVersion(), null, receipt.report(), stale));
                assertThat(store.updateObservedCrawlStop(other, ignored -> staleUpdates.incrementAndGet())).isEmpty();
            }
            assertThat(staleUpdates).hasValue(0);
            assertThat(store.loadStrict("job").orElseThrow().getLaunchAttempt()).isEqualTo(receipt);
            TestPostgresJobStore.saveObservation(expected, EngineState.RUNNING, 35);
            var running = store.loadEngineObservationStrict(expected).orElseThrow();
            var reserved = store.updateObservedCrawlStop(expected, locked ->
                    locked.reserveCrawlStop(running, receipt.controllerId(), "worker", Instant.now())).orElseThrow();
            assertThat(reserved.getLaunchAttempt().crawlStop()).isEqualTo(new ScanJob.CrawlStop(1, false));
            assertThat(store.updateObservedCrawlStop(expected, ScanJob::acknowledgeCrawlStop)).isEmpty();
            assertThat(store.updateObservedCrawlStop(reserved, ScanJob::acknowledgeCrawlStop)).isPresent();
            assertThat(store.loadStrict("job").orElseThrow().getLaunchAttempt().crawlStop())
                    .isEqualTo(new ScanJob.CrawlStop(1, true));
        }
    }

    @ParameterizedTest
    @CsvSource({"false,false", "true,false", "true,true"})
    void bindsTheOriginalContextOnlyWhenEnabledAndAvailable(boolean enabled, boolean available) {
        var reports = mock(EngineReportAccess.class);
        var workspaces = mock(ClientWorkspaceResolver.class);
        UUID instance = UUID.randomUUID();
        UUID session = UUID.randomUUID();
        when(workspaces.resolveWorkspaceId("requester")).thenReturn("original");
        if (available) when(reports.reportContext()).thenReturn(new EngineReportAccess.ReportContext(instance, session));
        else when(reports.reportContext()).thenThrow(new IllegalStateException());
        var store = TestPostgresJobStore.freshStore();
        try (var safety = safety(store, "worker")) {
            safety.configureReports(reports, workspaces, enabled);
            var attempt = safety.newAttempt(claim(store, "job", "worker"));
            attempt.beforeDispatch();
            attempt.accepted("7");
            attempt.finished();
            var row = store.loadStrict("job").orElseThrow();
            assertThat(row.getStatus()).isEqualTo(ScanJobStatus.RUNNING);
            assertThat(row.getLaunchAttempt().report()).isEqualTo(available
                    ? new ScanJob.ReportBinding(session, "original", instance) : null);
            verify(reports, times(enabled ? 1 : 0)).reportContext();
        }
    }

    @Test
    void legacyReportBindingJsonWithoutInstanceIdDeserializesAsNullAndOmitsField() throws Exception {
        ObjectMapper mapper = tools.jackson.databind.json.JsonMapper.builder()
                .enable(tools.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();
        UUID session = UUID.randomUUID();
        String legacy = "{\"sessionId\":\"" + session + "\",\"workspaceId\":\"default\"}";
        var binding = mapper.readValue(legacy, ScanJob.ReportBinding.class);
        assertThat(binding).isEqualTo(new ScanJob.ReportBinding(session, "default", null, null, null));
        assertThat(mapper.writeValueAsString(binding)).doesNotContain("instanceId");
    }

    @Test
    void legacyJsonIgnoresOnlyUnusedLabelAndRetainsOwnershipValidation() throws Exception {
        ObjectMapper mapper = tools.jackson.databind.json.JsonMapper.builder()
                .enable(tools.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();
        String legacy = """
                {"id":"attempt","controllerId":"controller","engineIncarnation":"old-label",
                 "dispatchedAt":"2026-01-01T00:00:00Z","resolutionVersion":7}
                """;
        var attempt = mapper.readValue(legacy, ScanJob.LaunchAttempt.class);
        assertThat(attempt).isEqualTo(new ScanJob.LaunchAttempt("attempt", "controller",
                Instant.parse("2026-01-01T00:00:00Z"), 7));
        assertThat(attempt.acceptanceOrigin()).isNull();
        assertThat(mapper.writeValueAsString(attempt)).doesNotContain("engineIncarnation", "acceptanceOrigin");
        assertThatThrownBy(() -> mapper.readValue(legacy.replace("old-label", "x")
                .replace("engineIncarnation", "unexpectedField"), ScanJob.LaunchAttempt.class)).isInstanceOf(Exception.class);
        for (String invalid : List.of(legacy.replace("\"attempt\"", "\"\""),
                legacy.replace("\"controller\"", "null"),
                legacy.replace("\"2026-01-01T00:00:00Z\"", "null"),
                legacy.replace(":7", ":-1"))) {
            assertThatThrownBy(() -> mapper.readValue(invalid, ScanJob.LaunchAttempt.class)).isInstanceOf(Exception.class);
        }
    }

    @Test
    void acceptanceOriginJsonRequiresBothSourceIdentifiers() {
        var mapper = tools.jackson.databind.json.JsonMapper.builder()
                .enable(tools.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();
        var origin = new ScanJob.AcceptanceOrigin(UUID.randomUUID(), UUID.randomUUID());
        var attempt = new ScanJob.LaunchAttempt("attempt", "controller", Instant.now(), 0)
                .withAcceptanceOrigin(origin);
        String json = mapper.writeValueAsString(attempt);
        assertThat(mapper.readValue(json, ScanJob.LaunchAttempt.class)).isEqualTo(attempt);
        for (String invalid : List.of(
                json.replace("\"" + origin.instanceId() + "\"", "null"),
                json.replace("\"" + origin.sessionId() + "\"", "null"),
                json.replace(origin.instanceId().toString(), "not-a-uuid"))) {
            assertThatThrownBy(() -> mapper.readValue(invalid, ScanJob.LaunchAttempt.class))
                    .isInstanceOf(Exception.class);
        }
    }

    @ParameterizedTest
    @EnumSource(ScanJobType.class)
    void repeatedAcceptancePreservesProgressAndConflictingOriginCannotReplaceIt(ScanJobType type) {
        var origin = new ScanJob.AcceptanceOrigin(UUID.randomUUID(), UUID.randomUUID());
        String scanId = type == ScanJobType.AJAX_SPIDER ? "ajax-spider:7" : "7";
        var store = TestPostgresJobStore.freshStore();
        try (var safety = safety(store, "worker")) {
            var launch = safety.newAttempt(claim(store, "job", "worker", type));
            launch.beforeDispatch();
            launch.accepted(scanId, origin);
            ScanJob accepted = store.loadStrict("job").orElseThrow();
            assertThat(accepted.getZapScanId()).isEqualTo(scanId);
            assertThat(accepted.getLaunchAttempt().acceptanceOrigin()).isEqualTo(origin);
            store.updateLaunchAttempt("job", accepted.getLaunchAttempt().id(), 0, current -> {
                current.updateProgress(42);
                current.recordTransientError("last refresh unavailable");
                return current;
            }).orElseThrow();

            launch.accepted(scanId, origin);
            ScanJob repeated = store.loadStrict("job").orElseThrow();
            assertThat(repeated.getStartedAt()).isEqualTo(accepted.getStartedAt());
            assertThat(repeated.getLastKnownProgress()).isEqualTo(42);
            assertThat(repeated.getLastError()).isEqualTo("last refresh unavailable");
            assertThat(repeated.getClaimHeartbeatAt()).isEqualTo(accepted.getClaimHeartbeatAt());
            assertThat(repeated.getLaunchAttempt()).isEqualTo(accepted.getLaunchAttempt());

            assertThatThrownBy(() -> launch.accepted(scanId,
                    new ScanJob.AcceptanceOrigin(UUID.randomUUID(), origin.sessionId())))
                    .hasMessageContaining("different acceptance receipt");
            assertThatThrownBy(() -> launch.accepted(scanId, null))
                    .hasMessageContaining("different acceptance receipt");
            assertThatThrownBy(() -> launch.accepted("different-id", origin))
                    .hasMessageContaining("different acceptance receipt");
            ScanJob unchanged = store.loadStrict("job").orElseThrow();
            assertThat(unchanged.getZapScanId()).isEqualTo(scanId);
            assertThat(unchanged.getLaunchAttempt()).isEqualTo(repeated.getLaunchAttempt());
            assertThat(unchanged.getLastKnownProgress()).isEqualTo(42);
            assertThat(unchanged.getLastError()).isEqualTo(repeated.getLastError());

            store.updateLaunchAttempt("job", accepted.getLaunchAttempt().id(), 0, current -> {
                current.markSucceeded(100);
                return current;
            }).orElseThrow();
            Instant completedAt = store.loadStrict("job").orElseThrow().getCompletedAt();
            launch.accepted(scanId, origin);
            assertThat(store.loadStrict("job").orElseThrow().getStatus()).isEqualTo(ScanJobStatus.SUCCEEDED);
            assertThat(store.loadStrict("job").orElseThrow().getCompletedAt()).isEqualTo(completedAt);
            launch.finished();
        }
    }

    @Test
    void acceptanceOriginSurvivesReportUpdateAndReconciliation() {
        var origin = new ScanJob.AcceptanceOrigin(UUID.randomUUID(), UUID.randomUUID());
        var report = new ScanJob.ReportBinding(UUID.randomUUID(), "original", UUID.randomUUID());
        String attemptId;
        var store = TestPostgresJobStore.freshStore();
        try (var safety = safety(store, "worker")) {
            var launch = safety.newAttempt(claim(store, "job", "worker"));
            launch.beforeDispatch();
            launch.accepted("7", origin);
            launch.finished();
            ScanJob job = store.loadStrict("job").orElseThrow();
            attemptId = job.getLaunchAttempt().id();
            store.updateLaunchAttempt("job", attemptId, 0, current -> {
                current.restoreLaunchAttempt(current.getLaunchAttempt().withReport(report));
                current.updateProgress(42);
                current.markTrackingLost();
                current.confirmTrackingLostStopped(new ScanJob.StopConfirmation("operator", "Stopped externally"));
                return current;
            }).orElseThrow();

            ScanJob saved = TestPostgresJobStore.sameDatabaseStore().loadStrict("job").orElseThrow();
            assertThat(saved.getStatus()).isEqualTo(ScanJobStatus.CANCELLED);
            assertThat(saved.getLaunchAttempt().id()).isEqualTo(attemptId);
            assertThat(saved.getLaunchAttempt().acceptanceOrigin()).isEqualTo(origin);
            assertThat(saved.getLaunchAttempt().report()).isEqualTo(report);
            assertThat(saved.getLaunchAttempt().resolutionVersion()).isEqualTo(1);
            assertThat(saved.getLastKnownProgress()).isEqualTo(42);
        }
    }

    @Test
    void expiredClaimWithoutLaunchAttemptDoesNotHoldCapacity() {
        var store = TestPostgresJobStore.freshStore();
        claim(store, "claimed-only", "previous-worker");
        try (var safety = safety(store, "replacement-worker")) {
            Instant afterLease = Instant.now().plusSeconds(60);
            List<ScanJob> reclaimed = store.claimQueuedJobs("replacement-worker", afterLease, afterLease.plusSeconds(30), 1, 1);
            assertThat(reclaimed).extracting(ScanJob::getId).containsExactly("claimed-only");
            assertThat(reclaimed.getFirst().getLaunchAttempt()).isNull();
            assertThat(safety.admissionFenced()).isFalse();
        }
    }

    @Test
    void acceptedStartWithLostReplyDoesNotRetryOrReleaseCapacityAcrossReplacementController() throws Exception {
        AtomicInteger nativeStarts = new AtomicInteger();
        String jobId;
        ScanJob.LaunchAttempt attempt;
        var store = TestPostgresJobStore.freshStore();
        try (ScanJobLaunchSafety first = safety(store, "worker-a")) {
            ScanJobStartTarget target = claim(store, "job", "worker-a");
            jobId = target.jobId();
            try (ScanJobDispatcher dispatcher = dispatcher(first, launch -> {
                launch.beforeDispatch();
                nativeStarts.incrementAndGet();
                throw new IllegalStateException("fake engine accepted the start but its reply was lost");
            })) {
                dispatcher.dispatch(work(target), applier(store, "worker-a"), Instant.now().plusSeconds(30))
                        .get(jobId).get(5, TimeUnit.SECONDS);
            }
            ScanJob held = store.loadStrict(jobId).orElseThrow();
            assertThat(held.getStatus()).isEqualTo(ScanJobStatus.START_OUTCOME_UNKNOWN);
            assertThat(held.getAttempts()).isEqualTo(1);
            assertThat(held.getZapScanId()).isNull();
            attempt = held.getLaunchAttempt();
            assertThat(attempt.resolutionVersion()).isZero();
            store.admitQueuedJob(job("later"));
            assertActiveSlotHeld(strictReplicaStore(), "replacement");
        }
        var restartedStore = strictReplicaStore();
        try (ScanJobLaunchSafety restarted = safety(restartedStore, "worker-b")) {
            var restored = restartedStore.loadStrict(jobId).orElseThrow();
            assertThat(restored.getStatus()).isEqualTo(ScanJobStatus.START_OUTCOME_UNKNOWN);
            assertThat(restored.getLaunchAttempt()).isEqualTo(attempt);
            assertThat(restored.getAttempts()).isEqualTo(1);
            assertThat(restored.getZapScanId()).isNull();
            assertThat(restartedStore.loadStrict("later").orElseThrow().getStatus()).isEqualTo(ScanJobStatus.QUEUED);
            assertActiveSlotHeld(restartedStore, "worker-b");
            restartedStore.admitQueuedJob(job("new-after-restart"));
            Instant later = Instant.now().plusSeconds(1000);
            assertThat(restartedStore.claimQueuedJobs("worker-b", later, later.plusSeconds(30), 1, 1)).isEmpty();
            assertThat(restarted.admissionFenced()).isFalse();
        }
        assertThat(nativeStarts).hasValue(1);
    }

    @Test
    void intentPersistenceFailurePreventsNativeEffect() throws Exception {
        TestPostgresJobStore.truncate();
        PostgresScanJobStore store = new PostgresScanJobStore(
                TestPostgresJobStore.dataSource(), TestPostgresJobStore.defaultProperties(), new ObjectMapper()) {
            @Override public java.util.Optional<ScanJob> updateClaimedJob(String id, ScanJobClaimToken token,
                    Instant now, java.util.function.UnaryOperator<ScanJob> update) {
                throw new IllegalStateException("fake persistence failure before native start");
            }
        };
        AtomicInteger effects = new AtomicInteger();
        try (ScanJobLaunchSafety safety = safety(store, "worker")) {
            ScanJobStartTarget target = claim(store, "job", "worker");
            try (ScanJobDispatcher dispatcher = dispatcher(safety, launch -> {
                launch.beforeDispatch();
                effects.incrementAndGet();
                launch.accepted("1");
                return "1";
            })) {
                var result = dispatcher.dispatch(work(target), applier(store, "worker"), Instant.now().plusSeconds(30));
                assertThatThrownBy(() -> result.get(target.jobId()).get(5, TimeUnit.SECONDS))
                        .isInstanceOf(java.util.concurrent.ExecutionException.class)
                        .hasRootCauseMessage("fake persistence failure before native start");
            }
        }
        assertThat(effects).hasValue(0);
    }

    @Test
    void lateAcceptedIdAdoptsSameAttemptAndPreservesCancellation() throws Exception {
        PostgresScanJobStore store = TestPostgresJobStore.freshStore();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger starts = new AtomicInteger();
        try (ScanJobLaunchSafety safety = safety(store, "worker")) {
            ScanJobStartTarget target = claim(store, "job", "worker");
            try (ScanJobDispatcher dispatcher = dispatcher(safety, launch -> {
                launch.beforeDispatch();
                starts.incrementAndGet();
                entered.countDown();
                awaitIgnoringInterrupt(release);
                launch.accepted("native-1");
                return "native-1";
            })) {
                var completion = dispatcher.dispatch(work(target), applier(store, "worker"), Instant.now().plusSeconds(30))
                        .get(target.jobId());
                String attempt;
                try {
                    assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                    ScanJob starting = store.load("job").orElseThrow();
                    attempt = starting.getLaunchAttempt().id();
                    assertThat(starting.getStatus()).isEqualTo(ScanJobStatus.STARTING);
                    store.updateLaunchAttempt("job", attempt, 0, current -> {
                        current.requestCancellation(Instant.now(), Instant.now().plusSeconds(30));
                        return current;
                    }).orElseThrow();
                } finally {
                    release.countDown();
                }
                completion.get(5, TimeUnit.SECONDS);
                ScanJob adopted = store.load("job").orElseThrow();
                assertThat(adopted.getStatus()).isEqualTo(ScanJobStatus.RUNNING);
                assertThat(adopted.getZapScanId()).isEqualTo("native-1");
                assertThat(adopted.getLaunchAttempt().id()).isEqualTo(attempt);
                assertThat(adopted.isCancellationRequested()).isTrue();
                assertThat(adopted.getAttempts()).isEqualTo(1);
            }
        }
        assertThat(starts).hasValue(1);
    }

    @Test
    void refusedDispatchAfterSavingIntentFailsOnceWithoutHoldingOrRelaunching() throws Exception {
        var store = TestPostgresJobStore.freshStore();
        try (var safety = safety(store, "worker")) {
            var target = claim(store, "job", "worker");
            try (var dispatcher = dispatcher(safety, launch -> {
                launch.beforeDispatch();
                throw ZapApiException.beforeDispatch("session changed", null);
            })) {
                dispatcher.dispatch(work(target), applier(store, "worker"), Instant.now().plusSeconds(30))
                        .get(target.jobId()).get(5, TimeUnit.SECONDS);
                var refused = store.loadStrict("job").orElseThrow();
                assertThat(refused.getStatus()).isEqualTo(ScanJobStatus.FAILED);
                assertThat(refused.getZapScanId()).isNull();
                assertThat(refused.getLastError()).contains("No start request was sent");
                assertThat(store.listUnfinished()).isEmpty();
            }
        }
    }

    @Test
    void authoritativeBusyReplyReleasesExactUnacceptedAttempt() throws Exception {
        PostgresScanJobStore store = TestPostgresJobStore.freshStore();
        try (ScanJobLaunchSafety safety = safety(store, "worker")) {
            ScanJobStartTarget target = claim(store, "job", "worker");
            try (ScanJobDispatcher dispatcher = dispatcher(safety, launch -> {
                launch.beforeDispatch();
                throw new EngineBusyException("explicit fake native rejection", null);
            })) {
                dispatcher.dispatch(work(target), applier(store, "worker"), Instant.now().plusSeconds(30))
                        .get(target.jobId()).get(5, TimeUnit.SECONDS);
                ScanJob waiting = store.load("job").orElseThrow();
                assertThat(waiting.getStatus()).isEqualTo(ScanJobStatus.QUEUED);
                assertThat(waiting.getAttempts()).isZero();
                assertThat(waiting.getLaunchAttempt()).isNull();
                assertThat(waiting.getBusyWaitCount()).isEqualTo(1);
            }
        }
    }

    @Test
    void staleCallbackAndStopCannotActAfterOperatorAdvancesResolutionVersion() throws Exception {
        PostgresScanJobStore store = TestPostgresJobStore.freshStore();
        AtomicInteger stops = new AtomicInteger();
        try (ScanJobLaunchSafety safety = safety(store, "worker")) {
            ScanJobStartTarget target = claim(store, "job", "worker");
            ScanJobLaunchSafety.StartAttempt attempt = safety.newAttempt(target);
            attempt.beforeDispatch();
            attempt.accepted("7");
            attempt.finished();
            ScanJob held = store.load("job").orElseThrow();
            held.markTrackingLost();
            store.upsertAll(List.of(held));
            String id = held.getLaunchAttempt().id();
            safety.confirmTrackingLostStopped("job", id, 0, new ScanJob.StopConfirmation("operator", "Execution stopped"), ignored -> {});
            attempt.withheld();
            assertThatThrownBy(() -> attempt.accepted("reused-native-id")).hasMessageContaining("ownership changed");
            assertThatThrownBy(() -> safety.executeOwnedStop(
                    new ScanJobStopRequest(ScanJobType.ACTIVE_SCAN, "reused-native-id", "job", id, 0), stops::incrementAndGet))
                    .hasMessageContaining("receipt changed");
            assertThat(store.load("job").orElseThrow().getStatus()).isEqualTo(ScanJobStatus.CANCELLED);
            assertThat(store.load("job").orElseThrow().getLaunchAttempt().resolutionVersion()).isEqualTo(1);
            assertThat(stops).hasValue(0);
        }
    }

    @Test
    void lateStartResultKeepsTheOriginalReceiptOnHold() throws Exception {
        PostgresScanJobStore store = TestPostgresJobStore.freshStore();
        try (ScanJobLaunchSafety safety = safety(store, "worker")) {
            ScanJobStartTarget target = claim(store, "job", "worker");
            ScanJobLaunchSafety.StartAttempt attempt = safety.newAttempt(target);
            attempt.beforeDispatch();
            attempt.accepted("7");
            attempt.finished();
            ScanJob job = store.load("job").orElseThrow();
            store.updateLaunchAttempt("job", job.getLaunchAttempt().id(), 0, current -> {
                current.markLaunchUnknown("fake controller ownership loss between receipt and result application");
                return current;
            });
            // A contradictory late callback must not release an already acknowledged run.
            attempt.withheld();
            applier(store, "worker").applyStartResult(ScanJobStartResult.success(target, "7"));
            assertThat(store.loadStrict("job").orElseThrow().getZapScanId()).isEqualTo("7");
            assertThat(store.listUnfinished()).extracting(ScanJob::getId).containsExactly("job");
            assertThat(store.load("job").orElseThrow().getStatus()).isEqualTo(ScanJobStatus.START_OUTCOME_UNKNOWN);
        }
    }

    @Test
    void liveSiblingReceiptSurvivesJoinButExpiredForeignOwnershipBecomesHeld() throws Exception {
        PostgresScanJobStore store = TestPostgresJobStore.freshStore();
        try (ScanJobLaunchSafety first = safety(store, "worker-a")) {
            ScanJobLaunchSafety.StartAttempt launch = first.newAttempt(claim(store, "job", "worker-a"));
            launch.beforeDispatch();
            launch.accepted("native-42");
            launch.finished();
            var receipt = store.loadStrict("job").orElseThrow().getLaunchAttempt();
            var peer = strictReplicaStore();
            try (ScanJobLaunchSafety sibling = safety(peer, "worker-b")) {
                var running = peer.loadStrict("job").orElseThrow();
                assertThat(running.getStatus()).isEqualTo(ScanJobStatus.RUNNING);
                assertThat(running.getZapScanId()).isEqualTo("native-42");
                assertThat(running.getLaunchAttempt()).isEqualTo(receipt);
                assertThat(running.getClaimOwnerId()).isEqualTo("worker-a");

                store.updateLaunchAttempt("job", receipt.id(), 0, current -> {
                    Instant past = Instant.now().minusSeconds(60);
                    current.claim("worker-a", past, past);
                    return current;
                }).orElseThrow();
                sibling.refreshHolds();
                var orphan = peer.loadStrict("job").orElseThrow();
                assertThat(orphan.getStatus()).isEqualTo(ScanJobStatus.START_OUTCOME_UNKNOWN);
                assertThat(orphan.getZapScanId()).isEqualTo("native-42");
                assertThat(orphan.getLaunchAttempt().id()).isEqualTo(receipt.id());
                peer.admitQueuedJob(job("waiting"));
                assertActiveSlotHeld(peer, "worker-b");
            }
        }
    }

    @ParameterizedTest
    @EnumSource(value = ScanJobType.class, mode = EnumSource.Mode.EXCLUDE, names = "AJAX_SPIDER")
    void neitherControllerCanSendANumericStopEvenWithAnOlderPendingRequest(ScanJobType type) {
        var store = TestPostgresJobStore.freshStore();
        var peer = TestPostgresJobStore.sameDatabaseStore();
        try (var owner = safety(store, "worker"); var reader = safety(peer, "reader")) {
            var attempt = owner.newAttempt(claim(store, "job", "worker", type));
            attempt.beforeDispatch();
            attempt.accepted("7");
            attempt.finished();
            var older = store.loadStrict("job").orElseThrow();
            older.requestCancellation(Instant.now(), Instant.now().plusSeconds(60));
            store.upsertAll(List.of(older));
            var pending = peer.loadStrict("job").orElseThrow();
            assertThat(pending.acceptanceOrigin()).isNull();
            assertThat(pending.getRoutingIntent()).isNull();
            assertThat(pending.isCancellationPending()).isTrue();
            assertThat(owner.isForeignLaunch(pending)).isFalse();
            var request = ScanJobStopRequest.owned(pending);
            var calls = new AtomicInteger();
            for (var controller : List.of(owner, reader)) {
                assertThatThrownBy(() -> controller.executeOwnedStop(request, calls::incrementAndGet))
                        .isInstanceOf(IllegalStateException.class);
            }
            assertThat(calls).hasValue(0);
            var saved = store.loadStrict("job").orElseThrow();
            assertThat(saved.getStatus()).isEqualTo(ScanJobStatus.RUNNING);
            assertThat(saved.getLaunchAttempt()).isEqualTo(pending.getLaunchAttempt());
            assertThat(saved.getCancelRequestedAt()).isEqualTo(pending.getCancelRequestedAt());
            assertThat(saved.getCompletedAt()).isNull();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void staleHeartbeatHoldsAPendingStopWithoutErasingItsReservationOrLosingALateFinal(boolean acknowledged) {
        var store = spy(TestPostgresJobStore.freshStore());
        try (var owner = safety(store, "worker")) {
            var running = accept(owner, store, claim(store, "pending", "worker"));
            TestPostgresJobStore.saveObservation(running, EngineState.RUNNING, 35);
            var heartbeat = store.loadEngineObservationStrict(running).orElseThrow();
            var receipt = running.getLaunchAttempt();
            store.updateLaunchAttempt("pending", receipt.id(), 0, locked -> {
                Instant now = Instant.now();
                locked.requestCancellation(now, now.plusSeconds(90));
                locked.reserveCrawlStop(heartbeat, receipt.controllerId(), "worker", now);
                if (acknowledged) locked.acknowledgeCrawlStop();
                return locked;
            }).orElseThrow();
            var reserved = store.loadStrict("pending").orElseThrow();
            owner.refreshHolds();
            assertThat(store.loadStrict("pending").orElseThrow().getStatus()).isEqualTo(ScanJobStatus.RUNNING);
            doAnswer(call -> {
                var read = (ScanJobStore.ObservationRead) call.callRealMethod();
                return new ScanJobStore.ObservationRead(read.sample(), read.readAt().plusSeconds(16));
            }).when(store).readForReconciliation(any());
            owner.refreshHolds();
            var held = store.loadStrict("pending").orElseThrow();
            assertThat(held.getStatus()).isEqualTo(ScanJobStatus.TRACKING_LOST);
            assertThat(held.getLaunchAttempt()).isEqualTo(reserved.getLaunchAttempt());
            assertThat(held.getCancelDeadlineAt()).isEqualTo(reserved.getCancelDeadlineAt());
            assertThat(held.isCancellationPending()).isFalse();
            assertThat(held.getClaimOwnerId()).isNull();
            if (!acknowledged) {
                assertThatThrownBy(() -> owner.confirmTrackingLostStopped("pending", receipt.id(), 1,
                        new ScanJob.StopConfirmation("operator", "premature"), ignored -> {}))
                        .hasMessageContaining("delivery may still be in flight");
            }

            TestPostgresJobStore.advanceObservation(running.acceptanceOrigin(), EngineState.FINISHED);
            owner.refreshHolds();
            assertThat(store.loadStrict("pending").orElseThrow().getStatus()).isEqualTo(ScanJobStatus.SUCCEEDED);
        }
    }

    @Test
    void overdueAjaxCancellationWaitsForTheLifecycleGateAndKeepsTheOriginalReceipt() {
        var store = TestPostgresJobStore.freshStore();
        try (var owner = safety(store, "worker")) {
            var ajax = accept(owner, store, claim(store, "ajax", "worker", ScanJobType.AJAX_SPIDER));
            var receipt = ajax.getLaunchAttempt();
            store.updateLaunchAttempt("ajax", receipt.id(), 0, job -> {
                Instant now = Instant.now();
                job.requestCancellation(now, now.plusSeconds(90));
                return job;
            }).orElseThrow();
            new JdbcTemplate(TestPostgresJobStore.dataSource()).update(
                    "UPDATE scan_jobs SET started_at = CURRENT_TIMESTAMP - interval '16 seconds'");
            assertThat(store.tryWithAjaxLifecycleLock(ignored -> {
                owner.refreshHolds();
                return store.loadStrict("ajax").orElseThrow().getStatus();
            })).contains(ScanJobStatus.RUNNING);

            owner.refreshHolds();
            var held = store.loadStrict("ajax").orElseThrow();
            assertThat(held.getStatus()).isEqualTo(ScanJobStatus.START_OUTCOME_UNKNOWN);
            assertThat(held.getLaunchAttempt()).isEqualTo(receipt);
            assertThat(held.isCancellationPending()).isFalse();
            TestPostgresJobStore.saveObservation(held, EngineState.STOPPED_OUTCOME_UNKNOWN, null);
            owner.refreshHolds();
            assertThat(store.loadStrict("ajax").orElseThrow().getStatus()).isEqualTo(ScanJobStatus.STOPPED);
        }
    }

    @Test
    void aStaleHeartbeatCannotClearAnUnacknowledgedDeliveryOnAHeldReceipt() {
        var store = TestPostgresJobStore.freshStore();
        var origin = TestPostgresJobStore.newOrigin();
        var job = job("held");
        Instant now = Instant.now();
        job.beginLaunch(new ScanJob.LaunchAttempt("attempt", "departed", now, 0).withAcceptanceOrigin(origin));
        job.markRunning("7");
        job.markLaunchUnknown("Original controller offline");
        job.requestCancellation(now, now.plusSeconds(120));
        store.upsertAll(List.of(job));
        TestPostgresJobStore.saveObservation(job, EngineState.RUNNING, 35);
        var running = store.loadEngineObservationStrict(job).orElseThrow();
        var held = store.loadStrict("held").orElseThrow();
        var reserved = store.updateObservedCrawlStop(held, locked ->
                locked.reserveCrawlStop(running, "replacement", "worker", Instant.now())).orElseThrow();

        var peer = spy(TestPostgresJobStore.sameDatabaseStore());
        // Advance only the database read clock. A send at the last moment may
        // still be on the wire after the cancellation window closes.
        Instant lastReply = reserved.getCancelDeadlineAt().plusMillis(EngineScanExecution.COMPANION_STOP_TIMEOUT_MS);
        var readAt = new AtomicReference<>(reserved.getCancelDeadlineAt().minusSeconds(1));
        doAnswer(call -> {
            var snapshot = (ScanJobStore.ObservationRead) call.callRealMethod();
            assertThat(snapshot.sample().blocksStopConfirmation(reserved, readAt.get())).isFalse();
            return new ScanJobStore.ObservationRead(snapshot.sample(), readAt.get());
        }).when(peer).readForReconciliation(any());
        try (var operator = safety(peer, "reader")) {
            var confirmation = new ScanJob.StopConfirmation("operator", "Observed execution end");
            for (Instant at : List.of(readAt.get(), lastReply.minusMillis(1))) {
                readAt.set(at);
                assertThatThrownBy(() -> operator.confirmTrackingLostStopped("held", "attempt", 1,
                        confirmation, ignored -> {})).isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("delivery may still be in flight");
                var saved = store.loadStrict("held").orElseThrow();
                assertThat(saved.getStatus()).isEqualTo(ScanJobStatus.START_OUTCOME_UNKNOWN);
                assertThat(saved.getLaunchAttempt()).isEqualTo(reserved.getLaunchAttempt());
                assertThat(saved.stopConfirmation()).isNull();
            }
            readAt.set(lastReply);
            assertThat(operator.confirmTrackingLostStopped("held", "attempt", 1, confirmation, ignored -> {})
                    .stopConfirmation()).isEqualTo(confirmation);
        }
    }

    @ParameterizedTest
    @CsvSource({
            "ACTIVE_SCAN,   FINISHED,                SUCCEEDED, 45, 100",
            "SPIDER_SCAN,   FINISHED,                SUCCEEDED, 45, 100",
            "ACTIVE_SCAN,   STOPPED_OUTCOME_UNKNOWN, STOPPED,   64, 64",
            "SPIDER_SCAN,   STOPPED_OUTCOME_UNKNOWN, STOPPED,   64, 64",
            "CLIENT_SPIDER, STOPPED_OUTCOME_UNKNOWN, STOPPED,   64, 64",
            "AJAX_SPIDER,   STOPPED_OUTCOME_UNKNOWN, STOPPED,,"
    })
    void replacementReleasesCapacityOnlyForTheLockedTerminalObservation(
            ScanJobType type, EngineState terminal, ScanJobStatus expected, Integer progress, Integer finalProgress) {
        var store = TestPostgresJobStore.freshStore();
        Instant now = Instant.now();
        var confirmation = new ScanJob.StopConfirmation("operator", "External confirmation");
        try (var podA = safety(store, "worker-a")) {
            var job = accept(podA, store, claim(store, "job-1", "worker-a", type));
            var origin = job.acceptanceOrigin();
            String attemptId = job.getLaunchAttempt().id();
            store.updateLaunchAttempt(job.getId(), attemptId, 0, current -> {
                Instant expired = now.minusSeconds(60);
                current.claim("worker-a", expired, expired);
                return current;
            }).orElseThrow();
            store.admitQueuedJob(new ScanJob("waiting", type, Map.of("targetUrl", "https://example.invalid"), now, 1));
            TestPostgresJobStore.saveObservation(job, EngineState.RUNNING, progress);
            try (var podB = safety(store, "worker-b")) {
                var held = store.loadStrict(job.getId()).orElseThrow();
                assertThat(held.getStatus()).isEqualTo(ScanJobStatus.START_OUTCOME_UNKNOWN);
                assertThat(store.claimQueuedJobs("worker-b", now, now.plusSeconds(30), 1, 1)).isEmpty();
                assertThatThrownBy(() -> podB.confirmTrackingLostStopped(job.getId(), attemptId, 0, confirmation, ignored -> {}))
                        .isInstanceOf(IllegalStateException.class).hasMessageContaining("still RUNNING");

                // An earlier terminal hint cannot override the current RUNNING row under lock.
                var hint = new ScanEngineObservation(origin.instanceId(), origin.sessionId(), origin.observationRunId(),
                        ScanEngineObservation.expectedComponent(type), type == ScanJobType.AJAX_SPIDER ? null : "7",
                        terminal, finalProgress, null, 1L,
                        now.minusSeconds(2), now.minusSeconds(1), "observer");
                assertThat(podB.trySettleFromObservation(held, hint, now)).isEmpty();

                TestPostgresJobStore.advanceObservation(origin, terminal);
                if (terminal == EngineState.STOPPED_OUTCOME_UNKNOWN) {
                    var sql = new JdbcTemplate(TestPostgresJobStore.dataSource());
                    assertThat(sql.update("""
                            UPDATE scan_engine_observations SET source_observed_at = CURRENT_TIMESTAMP + interval '2 minutes'
                            WHERE observation_run_id = ?
                            """, origin.observationRunId().toString())).isEqualTo(1);
                    podB.refreshHolds();
                    assertThat(store.loadStrict(job.getId()).orElseThrow().getStatus()).isEqualTo(ScanJobStatus.START_OUTCOME_UNKNOWN);
                    assertThat(sql.update("""
                            UPDATE scan_engine_observations SET observed_seq = 3, source_observed_at = CURRENT_TIMESTAMP
                            WHERE observation_run_id = ?
                            """, origin.observationRunId().toString())).isEqualTo(1);
                }
                podB.refreshHolds();
                var settled = store.loadStrict(job.getId()).orElseThrow();
                assertThat(settled.getStatus()).isEqualTo(expected);
                assertThat(settled.getLastKnownProgressPercent()).isEqualTo(finalProgress);
                assertThat(settled.getLastKnownProgress()).isEqualTo(finalProgress == null ? 0 : finalProgress);
                assertThat(settled.getCompletedAt()).isNotNull();
                assertThat(settled.getLaunchAttempt().resolutionVersion()).isEqualTo(1);
                assertThat(store.claimQueuedJobs("worker-b", now, now.plusSeconds(30), 1, 1))
                        .extracting(ScanJob::getId).containsExactly("waiting");
                assertThatThrownBy(() -> podB.confirmTrackingLostStopped(job.getId(), attemptId, 0, confirmation, ignored -> {}))
                        .isInstanceOf(IllegalStateException.class);
            }
        }
    }

    @Test
    void operatorCanReconcileWedgedStartOutcomeUnknownAndReleaseCapacity() throws Exception {
        String attemptId;
        var store = TestPostgresJobStore.freshStore();
        try (ScanJobLaunchSafety first = safety(store, "worker-a")) {
            ScanJobStartTarget target = claim(store, "wedged", "worker-a");
            try (ScanJobDispatcher dispatcher = dispatcher(first, launch -> {
                launch.beforeDispatch();
                throw new IllegalStateException("Blind timeout during native start");
            })) {
                dispatcher.dispatch(work(target), applier(store, "worker-a"), Instant.now().plusSeconds(30))
                        .get("wedged").get(5, TimeUnit.SECONDS);
            }
            attemptId = store.load("wedged").orElseThrow().getLaunchAttempt().id();
        }
        var restartedStore = TestPostgresJobStore.sameDatabaseStore();
        try (ScanJobLaunchSafety restarted = safety(restartedStore, "worker-b")) {
            restartedStore.admitQueuedJob(job("unblocked"));
            assertThat(restartedStore.claimQueuedJobs("worker-b", Instant.now(), Instant.now().plusSeconds(30), 1, 1)).isEmpty();
            ScanJob reconciled = restarted.confirmTrackingLostStopped("wedged", attemptId, 0,
                    new ScanJob.StopConfirmation("operator", "Verified ZAP has no active scan running"), ignored -> {});
            assertThat(reconciled.getStatus()).isEqualTo(ScanJobStatus.CANCELLED);
            assertThat(reconciled.getLaunchAttempt().resolutionVersion()).isEqualTo(1);
            assertThat(restartedStore.claimQueuedJobs("worker-b", Instant.now(), Instant.now().plusSeconds(30), 1, 1))
                    .extracting(ScanJob::getId).containsExactly("unblocked");
        }
    }

    private PostgresScanJobStore strictReplicaStore() {
        // An SQL failure must not look like an empty claim result.
        var properties = TestPostgresJobStore.defaultProperties();
        properties.setFailFast(true);
        return new PostgresScanJobStore(TestPostgresJobStore.dataSource(), properties, new ObjectMapper());
    }

    private void assertActiveSlotHeld(PostgresScanJobStore peer, String worker) {
        Instant now = Instant.now();
        assertThat(peer.claimRunningJobs(worker, now, now.plusSeconds(60))).isEmpty();
        for (int cycle = 0; cycle < 3; cycle++) {
            Instant afterLease = now.plusSeconds(120 + cycle);
            assertThat(peer.claimQueuedJobs(worker, afterLease, afterLease.plusSeconds(60), 1, 0)).isEmpty();
        }
    }

    private ScanJobLaunchSafety safety(ScanJobStore store, String worker) {
        ScanJobLaunchSafety safety = new ScanJobLaunchSafety(store, mock(ScanJobRouting.class));
        safety.configureWorker(worker, 15000);
        safety.recover();
        return safety;
    }

    private ScanJob job(String id) {
        return new ScanJob(id, ScanJobType.ACTIVE_SCAN, Map.of("targetUrl", "https://example.invalid"),
                Instant.now(), 3, "requester", null);
    }

    private ScanJobStartTarget claim(ScanJobStore store, String id, String worker) {
        return claim(store, id, worker, ScanJobType.ACTIVE_SCAN);
    }

    private ScanJobStartTarget claim(ScanJobStore store, String id, String worker, ScanJobType type) {
        store.admitQueuedJob(new ScanJob(id, type, Map.of("targetUrl", "https://example.invalid"),
                Instant.now(), 3, "requester", null));
        ScanJob job = store.claimQueuedJobs(worker, Instant.now(), Instant.now().plusSeconds(15), 1, 1).getFirst();
        return new ScanJobStartTarget(id, job.getType(), job.getParameters(), ScanJobClaimToken.from(job));
    }

    private ScanJob accept(ScanJobLaunchSafety owner, ScanJobStore store, ScanJobStartTarget target) {
        var launch = owner.newAttempt(target);
        launch.beforeDispatch();
        launch.accepted(target.type() == ScanJobType.AJAX_SPIDER ? "ajax-spider:1" : "7", TestPostgresJobStore.newOrigin());
        launch.finished();
        return store.loadStrict(target.jobId()).orElseThrow();
    }

    private ScanJobWorkPlan work(ScanJobStartTarget target) { return new ScanJobWorkPlan(List.of(), List.of(target)); }

    private ScanJobResultApplier applier(ScanJobStore store, String worker) {
        ScanJobRetryPolicy policy = new ScanJobRetryPolicy(3, 0, 0, 1);
        return new ScanJobResultApplier(store, worker, new ScanJobClaimManager(store, worker, null), policy, policy);
    }

    private ScanJobDispatcher dispatcher(ScanJobLaunchSafety safety, Function<NativeScanLaunch, String> action) {
        ScanJobRuntimeExecutor fake = new ScanJobRuntimeExecutor(null, null, null) {
            @Override public String startScan(ScanJobStartTarget target, NativeScanLaunch launch) {
                return action.apply(launch);
            }
        };
        ScanJobDispatcher dispatcher = new ScanJobDispatcher(fake, Executors.newSingleThreadExecutor());
        dispatcher.setLaunchSafety(safety);
        return dispatcher;
    }

    private static void awaitIgnoringInterrupt(CountDownLatch latch) {
        boolean interrupted = false;
        try {
            while (true) {
                try { if (!latch.await(3, TimeUnit.SECONDS)) throw new IllegalStateException("Fake engine latch timed out"); return; }
                catch (InterruptedException e) { interrupted = true; }
            }
        } finally { if (interrupted) Thread.currentThread().interrupt(); }
    }
}
