package mcp.server.zap.core.service.queue;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import mcp.server.zap.core.gateway.EngineBusyException;
import mcp.server.zap.core.gateway.NativeScanLaunch;
import mcp.server.zap.core.model.ScanEngineObservation.EngineState;
import mcp.server.zap.core.model.ScanJob;
import mcp.server.zap.core.model.ScanJobStatus;
import mcp.server.zap.core.model.ScanJobType;
import mcp.server.zap.core.service.jobstore.PostgresScanJobStore;
import mcp.server.zap.core.service.jobstore.TestPostgresJobStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static mcp.server.zap.core.service.GuardedQueueTestSupport.launch;
import static mcp.server.zap.core.service.GuardedQueueTestSupport.observedOrigin;
import static mcp.server.zap.core.service.GuardedQueueTestSupport.observedReplies;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ScanJobDispatcherTest {
    private final PostgresScanJobStore store = TestPostgresJobStore.freshStore();
    private ScanJobRuntimeExecutor runtimeExecutor;
    private ScanJobLaunchSafety safety;
    private ScanJobDispatcher dispatcher;
    private ScanJobClaimManager claims;
    private ScanJobResultApplier applier;

    @BeforeEach
    void setUp() {
        runtimeExecutor = mock(ScanJobRuntimeExecutor.class);
        safety = new ScanJobLaunchSafety(store, mock(ScanJobRouting.class));
        safety.configureWorker("worker", 30_000);
        safety.recover();
        dispatcher = new ScanJobDispatcher(runtimeExecutor, Executors.newFixedThreadPool(2));
        dispatcher.setLaunchSafety(safety);
        claims = new ScanJobClaimManager(store, "worker", ScanJobClaimMetrics.noop());
        var retry = new ScanJobRetryPolicy(3, 0, 0, 1);
        applier = spy(new ScanJobResultApplier(store, "worker", claims, retry, retry));
    }

    @AfterEach
    void tearDown() {
        dispatcher.close();
        safety.close();
    }

    private Map<String, CompletableFuture<Void>> dispatch(ScanJobWorkPlan plan) {
        return dispatcher.dispatch(plan, applier, Instant.now().plusSeconds(30));
    }

    private ScanJobWorkPlan claimWork(int activeLimit) {
        Instant now = Instant.now();
        return claims.claimWork(store.listUnfinished(), activeLimit, 1, now, now.plusSeconds(30));
    }

    private ScanJob job(String id, ScanJobType type) {
        return new ScanJob(id, type, Map.of("targetUrl", "https://example.com"), Instant.now(), 3);
    }

    private ScanJob runningScan(String scanId, int progress) {
        ScanJob job = job("job-" + scanId, ScanJobType.ACTIVE_SCAN);
        job.beginLaunch(new ScanJob.LaunchAttempt("attempt-" + scanId, "worker", Instant.now(), 0)
                .withAcceptanceOrigin(TestPostgresJobStore.newOrigin()));
        job.markRunning(scanId);
        job.updateProgress(progress);
        return job;
    }

    @Test
    void unconfiguredDispatchAndStopFailBeforeAnyRuntimeCall() {
        try (var missing = new ScanJobDispatcher(runtimeExecutor, Executors.newSingleThreadExecutor())) {
            assertThrows(NullPointerException.class, () -> missing.dispatch(new ScanJobWorkPlan(List.of(), List.of()), applier, Instant.now()));
            assertThrows(NullPointerException.class, () -> missing.executeStopRequest(new ScanJobStopRequest(ScanJobType.ACTIVE_SCAN, "id")));
            verifyNoInteractions(runtimeExecutor);
        }
    }

    @ParameterizedTest
    @EnumSource(ScanJobType.class)
    void startSavesTheIntentThenAdoptsTheReceiptOnTheSameAttempt(ScanJobType type) throws Exception {
        store.admitQueuedJob(job("job", type));
        ScanJobWorkPlan plan = claimWork(1);
        ScanJobStartTarget target = plan.startTargets().getFirst();
        var intentCommitted = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(runtimeExecutor.startScan(eq(target), any(NativeScanLaunch.class))).thenAnswer(invocation -> {
            NativeScanLaunch launch = launch(invocation);
            launch.beforeDispatch();
            intentCommitted.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            launch.accepted("native-1", observedOrigin(launch));
            return "native-1";
        });
        var completion = dispatch(plan).get(target.jobId());
        String attemptId;
        try {
            assertTrue(intentCommitted.await(5, TimeUnit.SECONDS));
            ScanJob pending = store.load(target.jobId()).orElseThrow();
            assertEquals(ScanJobStatus.STARTING, pending.getStatus());
            assertNull(pending.getZapScanId());
            attemptId = pending.getLaunchAttempt().id();
        } finally {
            release.countDown();
        }
        completion.get(5, TimeUnit.SECONDS);
        ScanJob saved = store.load(target.jobId()).orElseThrow();
        assertEquals(ScanJobStatus.RUNNING, saved.getStatus());
        assertEquals("native-1", saved.getZapScanId());
        assertEquals(attemptId, saved.getLaunchAttempt().id());
        assertEquals(1, saved.getAttempts());
        verify(runtimeExecutor).startScan(eq(target), any(NativeScanLaunch.class));
        verify(runtimeExecutor, never()).stopAjaxSpider(any());
    }

    @Test
    void distinguishesPreEffectBusyAndPreparationFailureFromPossibleExecution() throws Exception {
        store.admitQueuedJob(job("job", ScanJobType.SPIDER_SCAN));
        when(runtimeExecutor.startScan(any(), any(NativeScanLaunch.class)))
                .thenThrow(new EngineBusyException("Engine busy", null))
                .thenThrow(new IllegalArgumentException("preparation failed"));

        dispatch(claimWork(1)).get("job").get(5, TimeUnit.SECONDS);
        ScanJob busy = store.load("job").orElseThrow();
        assertEquals(ScanJobStatus.QUEUED, busy.getStatus());
        assertEquals(1, busy.getBusyWaitCount());
        assertEquals(0, busy.getAttempts());

        dispatch(claimWork(1)).get("job").get(5, TimeUnit.SECONDS);
        ScanJob failed = store.load("job").orElseThrow();
        assertEquals(ScanJobStatus.QUEUED, failed.getStatus());
        assertEquals(1, failed.getAttempts());
        assertTrue(failed.getLastError().contains("preparation failed"));
        assertNull(failed.getLaunchAttempt());
    }

    @Test
    void missingSampleThenExplicitLossNeverQueriesTheEngineOrFreesCapacity() throws Exception {
        ScanJob seven = runningScan("7", 42);
        store.upsertAll(List.of(seven));
        store.admitQueuedJob(job("waiting", ScanJobType.ACTIVE_SCAN));
        dispatch(claimWork(1)).get(seven.getId()).get(5, TimeUnit.SECONDS);
        assertEquals(ScanJobStatus.RUNNING, store.loadStrict(seven.getId()).orElseThrow().getStatus());

        TestPostgresJobStore.saveObservation(seven, EngineState.MISSING, 42);
        dispatch(claimWork(1)).get(seven.getId()).get(5, TimeUnit.SECONDS);
        ScanJob held = store.loadStrict(seven.getId()).orElseThrow();
        assertEquals(ScanJobStatus.TRACKING_LOST, held.getStatus());
        assertEquals(seven.acceptanceOrigin(), held.acceptanceOrigin());
        assertEquals(42, held.getLastKnownProgress());
        assertTrue(claimWork(1).startTargets().isEmpty());
        verifyNoInteractions(runtimeExecutor);
    }

    @Test
    void failedObservationReadDoesNotObscureAnIndependentStartReceipt() throws Exception {
        ScanJob seven = runningScan("7", 42);
        store.upsertAll(List.of(seven));
        store.admitQueuedJob(job("starting", ScanJobType.SPIDER_SCAN));
        var plan = claimWork(1);
        doThrow(new IllegalStateException("database unavailable")).when(applier)
                .applyObservation(eq(plan.pollTargets().getFirst()), any());
        when(runtimeExecutor.startScan(any(), any(NativeScanLaunch.class))).thenAnswer(observedReplies("1"));

        var completions = dispatch(plan);
        completions.get("starting").get(5, TimeUnit.SECONDS);
        assertThrows(java.util.concurrent.ExecutionException.class,
                () -> completions.get(seven.getId()).get(5, TimeUnit.SECONDS));
        assertEquals("1", store.loadStrict("starting").orElseThrow().getZapScanId());
        assertEquals(42, store.loadStrict(seven.getId()).orElseThrow().getLastKnownProgress());
        assertTrue(claimWork(1).pollTargets().stream().anyMatch(target -> target.jobId().equals(seven.getId())));
    }

    @Test
    void shutdownReleasesTheReservationForAnUnstartedPoll() throws Exception {
        dispatcher.close();
        dispatcher = new ScanJobDispatcher(runtimeExecutor, Executors.newSingleThreadExecutor());
        dispatcher.setLaunchSafety(safety);
        store.upsertAll(List.of(runningScan("7", 42), runningScan("8", 90)));
        ScanJobWorkPlan plan = claimWork(2);
        ScanJobPollTarget first = plan.pollTargets().getFirst();
        ScanJobPollTarget queued = plan.pollTargets().getLast();
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        doAnswer(call -> {
            started.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return call.callRealMethod();
        }).when(applier).applyObservation(eq(first), any());

        var completions = dispatch(plan);
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS));
            dispatcher.close();
        } finally {
            release.countDown();
        }
        assertTrue(completions.get(queued.jobId()).isCancelled());
        verify(applier, never()).applyObservation(eq(queued), any());
        assertTrue(claimWork(2).pollTargets().stream().anyMatch(target -> target.jobId().equals(queued.jobId())));
    }

    @Test
    void scan8FreesItsSlotWhileScan7IsStillWaiting() throws Exception {
        ScanJob seven = runningScan("7", 42);
        ScanJob eight = runningScan("8", 90);
        store.upsertAll(List.of(seven, eight));
        store.admitQueuedJob(job("waiting", ScanJobType.ACTIVE_SCAN));
        ScanJobWorkPlan first = claimWork(2);
        assertEquals(2, first.pollTargets().size());
        assertTrue(first.startTargets().isEmpty());

        var sevenIsWaiting = new CountDownLatch(1);
        var releaseSeven = new CountDownLatch(1);
        TestPostgresJobStore.saveObservation(seven, EngineState.RUNNING, 55);
        TestPostgresJobStore.saveObservation(eight, EngineState.FINISHED, 100);
        doAnswer(call -> {
            sevenIsWaiting.countDown();
            assertTrue(releaseSeven.await(5, TimeUnit.SECONDS));
            return call.callRealMethod();
        }).when(applier).applyObservation(argThat(target -> target.jobId().equals(seven.getId())), any());

        var results = dispatch(first);
        try {
            assertTrue(sevenIsWaiting.await(5, TimeUnit.SECONDS));
            results.get(eight.getId()).get(5, TimeUnit.SECONDS);
            assertFalse(results.get(seven.getId()).isDone());
            assertEquals(ScanJobStatus.SUCCEEDED, store.load(eight.getId()).orElseThrow().getStatus());
            ScanJob pending = store.load(seven.getId()).orElseThrow();
            assertEquals(ScanJobStatus.RUNNING, pending.getStatus());
            assertEquals(42, pending.getLastKnownProgress());
            ScanJobWorkPlan next = claimWork(2);
            assertTrue(next.pollTargets().isEmpty());
            assertEquals(List.of("waiting"), next.startTargets().stream().map(ScanJobStartTarget::jobId).toList());
        } finally {
            releaseSeven.countDown();
        }
        results.get(seven.getId()).get(5, TimeUnit.SECONDS);
        assertEquals(55, store.load(seven.getId()).orElseThrow().getLastKnownProgress());
        verifyNoInteractions(runtimeExecutor);
    }
}
