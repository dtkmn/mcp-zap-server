package mcp.server.zap.core.service.queue;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import mcp.server.zap.core.gateway.EngineBusyException;
import mcp.server.zap.core.gateway.EngineReportAccess;
import mcp.server.zap.core.gateway.NativeScanLaunch;
import mcp.server.zap.core.gateway.ScanTrackingLostException;
import mcp.server.zap.core.model.ScanJob;
import mcp.server.zap.core.model.ScanJobStatus;
import mcp.server.zap.core.model.ScanJobType;
import mcp.server.zap.core.service.jobstore.ScanJobStore;
import mcp.server.zap.core.service.jobstore.SqliteScanJobStore;
import mcp.server.zap.core.service.protection.ClientWorkspaceResolver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

class ScanJobLaunchSafetyTest {
    @TempDir Path temporary;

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
        try (var store = SqliteScanJobStore.inMemory(); var safety = safety(store, "worker")) {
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
        tools.jackson.databind.ObjectMapper mapper = tools.jackson.databind.json.JsonMapper.builder()
                .enable(tools.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();
        UUID session = UUID.randomUUID();
        String legacy = "{\"sessionId\":\"" + session + "\",\"workspaceId\":\"default\"}";
        var binding = mapper.readValue(legacy, ScanJob.ReportBinding.class);
        assertThat(binding).isEqualTo(new ScanJob.ReportBinding(session, "default", null, null, null));
        assertThat(mapper.writeValueAsString(binding)).doesNotContain("instanceId");
    }

    @Test
    void legacyJsonIgnoresOnlyUnusedLabelAndRetainsOwnershipValidation() throws Exception {
        tools.jackson.databind.ObjectMapper mapper = tools.jackson.databind.json.JsonMapper.builder()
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
        try (var store = SqliteScanJobStore.inMemory(); var safety = safety(store, "worker")) {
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
    void acceptanceOriginSurvivesReportUpdateReconciliationAndDatabaseReopen() throws Exception {
        Path db = temporary.toRealPath().resolve("origin/scan-jobs.sqlite");
        var mapper = new tools.jackson.databind.ObjectMapper();
        var origin = new ScanJob.AcceptanceOrigin(UUID.randomUUID(), UUID.randomUUID());
        var report = new ScanJob.ReportBinding(UUID.randomUUID(), "original", UUID.randomUUID());
        String attemptId;
        try (var store = new SqliteScanJobStore(db, mapper); var safety = safety(store, "worker")) {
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
        }
        try (var reopened = new SqliteScanJobStore(db, mapper)) {
            ScanJob saved = reopened.loadStrict("job").orElseThrow();
            assertThat(saved.getStatus()).isEqualTo(ScanJobStatus.CANCELLED);
            assertThat(saved.getLaunchAttempt().id()).isEqualTo(attemptId);
            assertThat(saved.getLaunchAttempt().acceptanceOrigin()).isEqualTo(origin);
            assertThat(saved.getLaunchAttempt().report()).isEqualTo(report);
            assertThat(saved.getLaunchAttempt().resolutionVersion()).isEqualTo(1);
            assertThat(saved.getLastKnownProgress()).isEqualTo(42);
        }
    }

    @Test
    void aClaimAloneDoesNotHoldTheLocalQueueAfterRestart() throws Exception {
        Path db = temporary.toRealPath().resolve("state/scan-jobs.sqlite");
        var mapper = new tools.jackson.databind.ObjectMapper();
        try (var first = new SqliteScanJobStore(db, mapper)) {
            claim(first, "claimed-only", "previous-worker");
        }
        try (var reopened = new SqliteScanJobStore(db, mapper);
             var safety = safety(reopened, "replacement-worker")) {
            ScanJob job = reopened.load("claimed-only").orElseThrow();
            assertThat(job.getStatus()).isEqualTo(ScanJobStatus.FAILED);
            assertThat(job.getClaimOwnerId()).isNull();
            assertThat(job.getLaunchAttempt()).isNull();
            assertThat(safety.admissionFenced()).isFalse();
        }
    }

    @Test
    void acceptedStartWithLostReplyDoesNotRetryOrReleaseCapacityAcrossControllerRestart() throws Exception {
        AtomicInteger nativeStarts = new AtomicInteger();
        Path db = temporary.toRealPath().resolve("state/scan-jobs.sqlite");
        String jobId;
        try (var firstStore = new SqliteScanJobStore(db, new tools.jackson.databind.ObjectMapper());
             ScanJobLaunchSafety first = safety(firstStore, "worker-a")) {
            ScanJobStartTarget target = claim(firstStore, "job", "worker-a");
            jobId = target.jobId();
            try (ScanJobDispatcher dispatcher = dispatcher(first, launch -> {
                launch.beforeDispatch();
                nativeStarts.incrementAndGet();
                throw new IllegalStateException("fake engine accepted the start but its reply was lost");
            })) {
                dispatcher.dispatch(work(target), applier(firstStore, "worker-a"), Instant.now().plusSeconds(30))
                        .get(jobId).get(5, TimeUnit.SECONDS);
            }
            ScanJob held = firstStore.load(jobId).orElseThrow();
            assertThat(held.getStatus()).isEqualTo(ScanJobStatus.START_OUTCOME_UNKNOWN);
            assertThat(held.getAttempts()).isEqualTo(1);
            firstStore.admitQueuedJob(job("later"));
            for (int cycle = 0; cycle < 3; cycle++) {
                Instant afterLease = Instant.now().plusSeconds(120 + cycle);
                assertThat(firstStore.claimQueuedJobs("replacement", afterLease, afterLease.plusSeconds(30), 1, 1)).isEmpty();
            }
        }
        try (var restartedStore = new SqliteScanJobStore(db, new tools.jackson.databind.ObjectMapper());
             ScanJobLaunchSafety restarted = safety(restartedStore, "worker-a")) {
            assertThat(restartedStore.load(jobId).orElseThrow().getStatus()).isEqualTo(ScanJobStatus.START_OUTCOME_UNKNOWN);
            assertThat(restartedStore.load("later").orElseThrow().getStatus()).isEqualTo(ScanJobStatus.FAILED);
            assertThat(restartedStore.load("later").orElseThrow().getLastError()).contains("before dispatch");
            assertThat(restarted.admissionFenced()).isTrue();
            assertThatThrownBy(restarted::requireAdmissionSafe).hasMessageContaining("Native starts are fenced");
            restartedStore.admitQueuedJob(job("new-after-restart"));
            Instant later = Instant.now().plusSeconds(1000);
            assertThat(restartedStore.claimQueuedJobs("replacement", later, later.plusSeconds(30), 1, 1)).isEmpty();
        }
        assertThat(nativeStarts).hasValue(1);
    }

    @Test
    void intentPersistenceFailurePreventsNativeEffect() throws Exception {
        SqliteScanJobStore store = new SqliteScanJobStore() {
            @Override public java.util.Optional<ScanJob> updateClaimedJob(String id, ScanJobClaimToken token,
                    Instant now, java.util.function.UnaryOperator<ScanJob> update) {
                throw new IllegalStateException("fake persistence failure before native start");
            }
        };
        AtomicInteger effects = new AtomicInteger();
        try (store; ScanJobLaunchSafety safety = safety(store, "worker")) {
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
        SqliteScanJobStore store = SqliteScanJobStore.inMemory();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger starts = new AtomicInteger();
        try (store; ScanJobLaunchSafety safety = safety(store, "worker")) {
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
    void authoritativeBusyReplyReleasesExactUnacceptedAttempt() throws Exception {
        SqliteScanJobStore store = SqliteScanJobStore.inMemory();
        try (store; ScanJobLaunchSafety safety = safety(store, "worker")) {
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
        SqliteScanJobStore store = SqliteScanJobStore.inMemory();
        AtomicInteger stops = new AtomicInteger();
        try (store; ScanJobLaunchSafety safety = safety(store, "worker")) {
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
        SqliteScanJobStore store = SqliteScanJobStore.inMemory();
        try (store; ScanJobLaunchSafety safety = safety(store, "worker")) {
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
            applier(store, "worker").applyStartResult(ScanJobStartResult.success(target, "7"));
            assertThat(store.listUnfinished()).extracting(ScanJob::getId).containsExactly("job");
            assertThat(store.load("job").orElseThrow().getStatus()).isEqualTo(ScanJobStatus.START_OUTCOME_UNKNOWN);
        }
    }

    @Test
    void liveSiblingReceiptSurvivesJoinButExpiredForeignOwnershipBecomesHeld() throws Exception {
        SqliteScanJobStore store = SqliteScanJobStore.inMemory();
        try (store; ScanJobLaunchSafety first = safety(store, "worker-a")) {
            ScanJobLaunchSafety.StartAttempt launch = first.newAttempt(claim(store, "job", "worker-a"));
            launch.beforeDispatch(); launch.accepted("8"); launch.finished();
            try (ScanJobLaunchSafety sibling = safety(store, "worker-b")) {
                assertThat(store.load("job").orElseThrow().getStatus()).isEqualTo(ScanJobStatus.RUNNING);
                ScanJob job = store.load("job").orElseThrow();
                store.updateLaunchAttempt("job", job.getLaunchAttempt().id(), 0, current -> {
                    Instant past = Instant.now().minusSeconds(60);
                    current.claim("worker-a", past, past);
                    return current;
                });
                sibling.refreshHolds();
                assertThat(store.load("job").orElseThrow().getStatus()).isEqualTo(ScanJobStatus.START_OUTCOME_UNKNOWN);
                assertThat(store.claimRunningJobs("worker-b", Instant.now(), Instant.now().plusSeconds(30))).isEmpty();
            }
        }
    }

    @Test
    void stopEffectIsSerializedWithReconciliationAndStaleStopIsRejected() throws Exception {
        SqliteScanJobStore store = SqliteScanJobStore.inMemory();
        List<String> events = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch stopEntered = new CountDownLatch(1);
        CountDownLatch releaseStop = new CountDownLatch(1);
        try (store; ScanJobLaunchSafety safety = safety(store, "worker")) {
            ScanJobLaunchSafety.StartAttempt attempt = safety.newAttempt(claim(store, "job", "worker"));
            attempt.beforeDispatch(); attempt.accepted("9"); attempt.finished();
            ScanJob job = store.load("job").orElseThrow();
            store.updateLaunchAttempt("job", job.getLaunchAttempt().id(), 0, current -> {
                current.requestCancellation(Instant.now(), Instant.now().plusSeconds(30));
                return current;
            }).orElseThrow();
            ScanJobStopRequest stop = ScanJobStopRequest.owned(job);
            try (var threads = Executors.newFixedThreadPool(2)) {
                var stopping = threads.submit(() -> safety.executeOwnedStop(stop, () -> {
                    events.add("stop entered");
                    stopEntered.countDown();
                    awaitIgnoringInterrupt(releaseStop);
                    events.add("ID rejected");
                    throw new ScanTrackingLostException(stop.scanId(), null);
                }));
                assertThat(stopEntered.await(2, TimeUnit.SECONDS)).isTrue();
                var resolving = threads.submit(() -> {
                    safety.confirmTrackingLostStopped("job", stop.launchAttemptId(), stop.resolutionVersion(),
                            new ScanJob.StopConfirmation("operator", "Execution stopped"), ignored -> {});
                    events.add("operator resolved");
                });
                releaseStop.countDown();
                stopping.get(2, TimeUnit.SECONDS); resolving.get(2, TimeUnit.SECONDS);
            }
            assertThat(events).containsExactly("stop entered", "ID rejected", "operator resolved");
            assertThatThrownBy(() -> safety.executeOwnedStop(stop, () -> events.add("unsafe stale stop")))
                    .hasMessageContaining("receipt changed");
        } finally { releaseStop.countDown(); }
    }

    private ScanJobLaunchSafety safety(ScanJobStore store, String worker) {
        ScanJobLaunchSafety safety = new ScanJobLaunchSafety(store);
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
