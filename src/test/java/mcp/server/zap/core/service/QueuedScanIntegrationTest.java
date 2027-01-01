package mcp.server.zap.core.service;

import static mcp.server.zap.core.service.GuardedQueueTestSupport.extractOperationId;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import mcp.server.zap.core.configuration.ScanLimitProperties;
import mcp.server.zap.core.gateway.EngineScanExecution;
import mcp.server.zap.core.gateway.GatewayRecordFactory;
import mcp.server.zap.core.gateway.NativeScanLaunch;
import mcp.server.zap.core.gateway.ZapEngineAdapter;
import mcp.server.zap.core.model.ScanEngineObservation;
import mcp.server.zap.core.model.ScanEngineObservation.EngineState;
import mcp.server.zap.core.model.ScanJob;
import mcp.server.zap.core.model.ScanJobStatus;
import mcp.server.zap.core.model.ScanJobType;
import mcp.server.zap.core.service.auth.bootstrap.AuthSessionService;
import mcp.server.zap.core.service.authz.ToolActionAvailability;
import mcp.server.zap.core.service.jobstore.ScanJobStore;
import mcp.server.zap.core.service.jobstore.TestPostgresJobStore;
import mcp.server.zap.core.service.queue.leadership.SingleNodeQueueLeadershipCoordinator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.Answers;
import org.mockito.stubbing.Answer;

/** Scan requests through real queue admission, launch ownership and storage, with a fake native engine. */
abstract class QueuedScanIntegrationTest {
    private static final String TARGET = "https://example.invalid";

    @RegisterExtension
    final GuardedQueueTestSupport launches = new GuardedQueueTestSupport();

    private ScanJobStore store;
    private ScanJobQueueService queue;
    private ScanWorkflowService scanWorkflow;
    private final AtomicInteger nativeStarts = new AtomicInteger();
    private final AtomicInteger nativeStops = new AtomicInteger();
    private final AtomicInteger nativeProgressReads = new AtomicInteger();
    private final EngineScanExecution companion = mock(EngineScanExecution.class);
    private final ScanJob.AcceptanceOrigin origin = TestPostgresJobStore.newOrigin();
    private final AtomicBoolean lostReply = new AtomicBoolean();
    private final AtomicBoolean terminated = new AtomicBoolean();

    protected abstract ScanJobStore newStore() throws Exception;
    protected abstract void observe(ScanJob job, EngineState state);

    @BeforeEach
    void setUpScanQueue() throws Exception {
        store = newStore();
        Answer<Object> engine = invocation -> {
            Object[] arguments = invocation.getArguments();
            if (arguments.length > 0 && arguments[arguments.length - 1] instanceof NativeScanLaunch launch) {
                launch.beforeDispatch();
                assertThat(store.list()).anySatisfy(job -> {
                    assertThat(job.getStatus()).isEqualTo(ScanJobStatus.STARTING);
                    assertThat(job.getLaunchAttempt()).isNotNull();
                });
                int start = nativeStarts.incrementAndGet();
                if (lostReply.get()) throw new IllegalStateException("Fake engine accepted START but reply was lost");
                boolean ajax = invocation.getMock() instanceof AjaxSpiderService;
                String id = ajax ? "native-" + start : Integer.toString(start);
                launch.accepted(id, origin);
                return id;
            }
            String method = invocation.getMethod().getName();
            if (method.startsWith("start")) throw new AssertionError("Scan request bypassed guarded queue: " + method);
            if (method.startsWith("stop")) {
                nativeStops.incrementAndGet();
                terminated.set(true);
                return null;
            }
            if (method.endsWith("ProgressPercent") || method.equals("isAjaxSpiderRunning")) {
                nativeProgressReads.incrementAndGet();
                if (method.equals("isAjaxSpiderRunning")) return !terminated.get();
                throw new AssertionError("Unexpected native progress read: " + method);
            }
            return Answers.RETURNS_DEFAULTS.answer(invocation);
        };
        ActiveScanService active = mock(ActiveScanService.class, engine);
        SpiderScanService spider = mock(SpiderScanService.class, engine);
        AjaxSpiderService ajax = mock(AjaxSpiderService.class, engine);
        ClientSpiderService client = mock(ClientSpiderService.class, engine);
        ScanLimitProperties limits = new ScanLimitProperties();
        limits.setMaxConcurrentActiveScans(1);
        limits.setMaxConcurrentSpiderScans(1);
        queue = launches.guarded(new ScanJobQueueService(active, spider, ajax, client,
                mock(UrlValidationService.class), limits,
                new ScanJobQueueService.RetryPolicy(3, 0, 0, 1),
                new ScanJobQueueService.RetryPolicy(3, 0, 0, 1), false, store,
                new SingleNodeQueueLeadershipCoordinator()), companion);
        ToolActionAvailability actions = mock(ToolActionAvailability.class);
        when(actions.canCall(org.mockito.ArgumentMatchers.anyString())).thenReturn(true);
        scanWorkflow = new ScanWorkflowService(queue,
                mock(AuthSessionService.class), new ZapEngineAdapter(), new GatewayRecordFactory(), actions,
                TestOperationSupport.ids(), mock(ApiImportReceipts.class));
    }

    @ParameterizedTest
    @EnumSource(value = Kind.class, mode = EnumSource.Mode.EXCLUDE, names = "AUTO")
    void queueUsesOnlyPublishedProgressAndReleasesWithoutStatusRequests(Kind kind) {
        String id = extractOperationId(start(kind, "observed"));
        ScanJob job = onlyJob();
        int readsAtStart = nativeProgressReads.get();
        // First tick has no observation. A successful native response must never fill the gap.
        queue.processQueueOnceForTesting();
        assertThat(onlyJob().getStatus()).isEqualTo(ScanJobStatus.RUNNING);
        observe(job, EngineState.RUNNING);
        queue.processQueueOnceForTesting();
        assertThat(onlyJob().getLastKnownProgressPercent()).isEqualTo(kind == Kind.BROWSER ? null : 35);
        boolean browser = kind.type.hasUnconfirmedNativeStop();
        observe(job, browser ? EngineState.STOPPED_OUTCOME_UNKNOWN : EngineState.FINISHED);
        queue.processQueueOnceForTesting();

        ScanJob saved = onlyJob();
        assertThat(saved.getStatus()).isEqualTo(browser ? ScanJobStatus.STOPPED : ScanJobStatus.SUCCEEDED);
        assertThat(saved.getClaimOwnerId()).isNull();
        assertThat(saved.getCompletedAt()).isNotNull();
        assertThat(store.listUnfinished()).isEmpty();
        assertThat(scanWorkflow.getOperationStatus(id))
                .contains("Operation ID: " + id, "Status: " + saved.getStatus());
        assertThat(nativeProgressReads).hasValue(readsAtStart);
        assertThat(nativeStarts).hasValue(1);
        assertThat(nativeStops).hasValue(0);
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void operationIdTracksAndStopsTheSameGuardedScan(Kind kind) {
        String response = start(kind, "one");
        assertThat(response).contains("Execution Mode: queue");
        assertBrowserDeprecationWarning(kind, response);
        ScanJob job = onlyJob();
        assertThat(job.getType()).isEqualTo(kind.type);
        assertThat(job.getStatus()).isEqualTo(ScanJobStatus.RUNNING);
        boolean ajax = kind == Kind.BROWSER;
        assertThat(job.getZapScanId()).isEqualTo(ajax ? "native-1" : "1");
        assertThat(job.getLaunchAttempt()).isNotNull();
        var deliveries = new AtomicInteger();
        assertThat(job.acceptanceOrigin()).isEqualTo(origin);
        observe(job, EngineState.RUNNING);
        if (!ajax) {
            when(companion.prepareObservedCrawlStop(ScanEngineObservation.expectedComponent(kind.type), "1", origin))
                    .thenReturn(deliveries::incrementAndGet);
        }
        String operationId = extractOperationId(response);
        assertThat(scanWorkflow.getOperationStatus(operationId)).contains("RUNNING").doesNotContainIgnoringCase("deprecated");
        assertThat(scanWorkflow.stopOperation(operationId)).doesNotContainIgnoringCase("deprecated");
        boolean attributed = kind == Kind.HTTP || kind == Kind.AUTO;
        if (!ajax) {
            assertThat(deliveries).hasValue(1);
            assertThat(scanWorkflow.getOperationStatus(operationId)).contains("Status: RUNNING", "Stop Delivery: acknowledged");
            assertThat(store.listUnfinished()).hasSize(1);
            observe(job, attributed ? EngineState.CANCELLED : EngineState.STOPPED_OUTCOME_UNKNOWN);
        }
        queue.processQueueOnceForTesting();
        ScanJobStatus end = ajax || attributed ? ScanJobStatus.CANCELLED : ScanJobStatus.STOPPED;
        assertThat(store.load(job.getId()).orElseThrow().getStatus()).isEqualTo(end);
        assertThat(scanWorkflow.getOperationStatus(operationId)).contains("Operation ID: " + operationId, "Status: " + end);
        assertThat(nativeStarts).hasValue(1);
        assertThat(nativeStops).hasValue(ajax ? 1 : 0);
        assertThat(deliveries).hasValue(ajax ? 0 : 1);
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void lostReplyKeepsCapacityAndCannotLaunchAgainThroughStatusCancelOrAdmission(Kind kind) {
        lostReply.set(true);
        String response = start(kind, "uncertain");
        assertBrowserDeprecationWarning(kind, response);
        ScanJob job = onlyJob();
        assertThat(job.getStatus()).isEqualTo(ScanJobStatus.START_OUTCOME_UNKNOWN);
        assertThat(job.getZapScanId()).isNull();
        String attempt = job.getLaunchAttempt().id();
        String handle = extractOperationId(response);
        assertThat(scanWorkflow.getOperationStatus(handle)).contains("START_OUTCOME_UNKNOWN").doesNotContainIgnoringCase("deprecated");
        String heldReplay = start(kind, "uncertain");
        assertThat(heldReplay)
                .contains("Admission: existing job returned for idempotent retry",
                        "START_OUTCOME_UNKNOWN",
                        "Do not submit a replacement or retry this operation while ownership is unresolved");
        assertBrowserDeprecationWarning(kind, heldReplay);
        assertThat(scanWorkflow.stopOperation(handle)).doesNotContainIgnoringCase("deprecated");
        String replayedAfterStop = start(kind, "uncertain");
        assertThat(replayedAfterStop)
                .contains("Admission: existing job returned for idempotent retry",
                        "Status: START_OUTCOME_UNKNOWN (cancellation pending)",
                        "Do not submit a replacement or retry this operation while ownership is unresolved");
        assertBrowserDeprecationWarning(kind, replayedAfterStop);
        String following = start(kind, "following");
        assertThat(following).contains("accepted.", "QUEUED");
        assertBrowserDeprecationWarning(kind, following);
        for (int pass = 0; pass < 3; pass++) queue.processQueueOnceForTesting();
        ScanJob held = store.load(job.getId()).orElseThrow();
        assertThat(held.getStatus()).isEqualTo(ScanJobStatus.START_OUTCOME_UNKNOWN);
        assertThat(held.getLaunchAttempt().id()).isEqualTo(attempt);
        assertThat(held.isCancellationRequested()).isTrue();
        assertThat(store.list()).hasSize(2).anySatisfy(next -> {
            assertThat(next.getId()).isNotEqualTo(job.getId());
            assertThat(next.getStatus()).isEqualTo(ScanJobStatus.QUEUED);
        });
        assertThat(nativeStarts).hasValue(1);
        assertThat(nativeStops).hasValue(0);
    }

    @Test
    void browserIdempotentReplayWarnsForSameJobAndRejectsStrategyChangeWithSameKey() {
        String first = scanWorkflow.startCrawl(TARGET, "browser", "ajax-migrate-key", null);
        String replayed = scanWorkflow.startCrawl(TARGET, " BROWSER ", "ajax-migrate-key", null);
        assertBrowserDeprecationWarning(Kind.BROWSER, first);
        assertBrowserDeprecationWarning(Kind.BROWSER, replayed);
        assertThat(replayed).contains("Admission: existing job returned for idempotent retry");
        ScanJob job = onlyJob();
        assertThat(job.getType()).isEqualTo(ScanJobType.AJAX_SPIDER);
        observe(job, EngineState.RUNNING);
        for (String start : List.of(first, replayed)) {
            assertThat(scanWorkflow.getOperationStatus(extractOperationId(start)))
                    .contains("Job ID: " + job.getId(), "RUNNING")
                    .doesNotContainIgnoringCase("deprecated");
        }
        assertThatThrownBy(() -> scanWorkflow.startCrawl(TARGET, "client", "ajax-migrate-key", null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("different queued scan request");
        String migrated = scanWorkflow.startCrawl(TARGET, "client", "client-fresh-key", null);
        assertThat(migrated)
                .contains("Execution Mode: queue", "Strategy: client")
                .doesNotContainIgnoringCase("deprecated");
        assertThat(store.list()).hasSize(2);
        assertThat(nativeStarts).hasValue(1);
    }

    @Test
    void idempotentScanAdmissionReusesJobAndRejectsChangedParameters() {
        String first = scanWorkflow.startAttack(TARGET, "false", "policy-a", "same", null);
        String second = scanWorkflow.startAttack(TARGET, "false", "policy-a", "same", null);
        ScanJob job = onlyJob();
        assertThat(job.getParameters()).containsEntry("recurse", "false").containsEntry("policy", "policy-a");
        assertThat(scanWorkflow.getOperationStatus(extractOperationId(first))).contains("Status: UNKNOWN", "Scan Stop: unavailable");
        observe(job, EngineState.RUNNING);
        assertThat(scanWorkflow.getOperationStatus(extractOperationId(first))).contains("RUNNING");
        assertThat(scanWorkflow.getOperationStatus(extractOperationId(second))).contains("RUNNING");
        assertThatThrownBy(() -> scanWorkflow.startAttack(TARGET, "false", "policy-b", "same", null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("different queued scan request");
        assertThat(store.list()).hasSize(1);
        assertThat(nativeStarts).hasValue(1);
    }

    private String start(Kind kind, String key) {
        return kind == Kind.ATTACK ? scanWorkflow.startAttack(TARGET, "true", null, key, null)
                : scanWorkflow.startCrawl(TARGET, kind.name().toLowerCase(java.util.Locale.ROOT), key, null);
    }

    private void assertBrowserDeprecationWarning(Kind kind, String response) {
        if (kind == Kind.BROWSER) {
            assertThat(response).contains(
                    "Note: Deprecation warning: strategy=browser (AJAX Spider) is deprecated for new crawls. "
                            + "Prefer explicit strategy=client (Client Spider) for future intentional crawls. "
                            + "Retain this operation ID and do not replace accepted or held work.");
        } else {
            assertThat(response).doesNotContainIgnoringCase("deprecated");
        }
    }

    private ScanJob onlyJob() {
        var jobs = store.list();
        assertThat(jobs).hasSize(1);
        return jobs.getFirst();
    }

    enum Kind {
        HTTP(ScanJobType.SPIDER_SCAN), AUTO(ScanJobType.SPIDER_SCAN), BROWSER(ScanJobType.AJAX_SPIDER),
        CLIENT(ScanJobType.CLIENT_SPIDER), ATTACK(ScanJobType.ACTIVE_SCAN);

        final ScanJobType type;
        Kind(ScanJobType type) { this.type = type; }
    }
}
