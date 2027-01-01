package mcp.server.zap.core.service;

import static mcp.server.zap.core.service.GuardedQueueTestSupport.acceptedReply;
import static mcp.server.zap.core.service.GuardedQueueTestSupport.extractOperationId;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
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
import mcp.server.zap.core.service.jobstore.PostgresScanJobStore;
import mcp.server.zap.core.service.jobstore.TestPostgresJobStore;
import mcp.server.zap.core.service.queue.ScanJobClaimToken;
import mcp.server.zap.core.service.queue.ScanJobLaunchSafety;
import mcp.server.zap.core.service.queue.ScanJobRouting;
import mcp.server.zap.core.service.queue.ScanJobStopRequest;
import mcp.server.zap.core.service.queue.leadership.LeadershipDecision;
import mcp.server.zap.core.service.queue.leadership.QueueLeadershipCoordinator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;

/** Independent queues and real PostgreSQL locks, with only the engine boundary replaced. */
class HeldCrawlStopTest {
    private final PostgresScanJobStore store = TestPostgresJobStore.freshStore();
    private final JdbcTemplate jdbc = new JdbcTemplate(TestPostgresJobStore.dataSource());
    private final ScanJob.AcceptanceOrigin origin = TestPostgresJobStore.newOrigin();
    private final EngineScanExecution engine = mock(EngineScanExecution.class);
    private final ActiveScanService active = mock(ActiveScanService.class);
    private final SpiderScanService spider = mock(SpiderScanService.class);
    private final AjaxSpiderService ajax = mock(AjaxSpiderService.class);
    private final ClientSpiderService client = mock(ClientSpiderService.class);
    private final List<ScanJobQueueService> queues = new ArrayList<>();

    private record Pod(ScanJobQueueService queue, ScanJobLaunchSafety safety, ScanWorkflowService workflow) {
    }

    private Pod pod(String name) {
        return pod(name, TestPostgresJobStore.sameDatabaseStore());
    }

    private Pod pod(String name, PostgresScanJobStore db) {
        var limits = mock(ScanLimitProperties.class);
        when(limits.getMaxConcurrentSpiderScans()).thenReturn(1);
        when(limits.getMaxConcurrentActiveScans()).thenReturn(1);
        var leader = mock(QueueLeadershipCoordinator.class);
        when(leader.nodeId()).thenReturn(name);
        when(leader.evaluateLeadership()).thenReturn(LeadershipDecision.asLeader());
        var policy = new ScanJobQueueService.RetryPolicy(1, 0, 0, 1);
        var queue = new ScanJobQueueService(active, spider, ajax, client,
                mock(UrlValidationService.class), limits, policy, policy, false, db, leader);
        queues.add(queue);
        var safety = new ScanJobLaunchSafety(db, mock(ScanJobRouting.class));
        safety.configureCrawlStops(engine);
        queue.configureLaunchSafety(safety);
        var actions = mock(ToolActionAvailability.class);
        when(actions.canCall(anyString())).thenReturn(true);
        return new Pod(queue, safety, new ScanWorkflowService(queue, mock(AuthSessionService.class),
                new ZapEngineAdapter(), new GatewayRecordFactory(), actions,
                TestOperationSupport.ids(), mock(ApiImportReceipts.class)));
    }

    @AfterEach
    void close() {
        queues.forEach(ScanJobQueueService::shutdownExecutor);
    }

    private ScanJob running(ScanJobType type, boolean live) {
        Instant then = Instant.now().minusSeconds(60);
        ScanJob job = new ScanJob("job", type, Map.of(), then, 1);
        job.beginLaunch(new ScanJob.LaunchAttempt("attempt", "original", then, 0).withAcceptanceOrigin(origin));
        job.markRunning(type == ScanJobType.AJAX_SPIDER ? "ajax-spider:tracking" : "7");
        job.claim("a", then, then.plusSeconds(live ? 180 : 30));
        store.upsertAll(List.of(job));
        TestPostgresJobStore.saveObservation(job, EngineState.RUNNING, type == ScanJobType.AJAX_SPIDER ? null : 35);
        return job;
    }

    private void publish(EngineState state, long sequence) {
        assertThat(jdbc.update("""
                UPDATE scan_engine_observations SET engine_state = ?, observed_seq = ?, source_observed_at = CURRENT_TIMESTAMP
                WHERE observation_run_id = ?
                """, state.name(), sequence, origin.observationRunId().toString())).isEqualTo(1);
    }

    private String startClient(Pod owner, ScanJob.AcceptanceOrigin receipt) {
        when(client.startClientSpiderJob(anyString(), any(), any(), any(), any(NativeScanLaunch.class)))
                .thenAnswer(acceptedReply("7", receipt));
        String id = extractOperationId(owner.workflow.startCrawl("https://example.invalid", "client", null, null));
        clearInvocations(client);
        return id;
    }

    private String startObservedClient(Pod owner) {
        String id = startClient(owner, origin);
        ScanJob job = store.listUnfinished().getFirst();
        TestPostgresJobStore.saveObservation(job, EngineState.RUNNING, 35);
        assertThat(owner.workflow.getOperationStatus(id)).contains("\nStatus: RUNNING\n", "\nProgress: 35%\n")
                .doesNotContain("START_OUTCOME_UNKNOWN");
        return id;
    }

    private void expireOwnerLease(Pod owner, ScanJob job) {
        owner.queue.shutdownExecutor();
        queues.remove(owner.queue);
        job.claim(job.getClaimOwnerId(), Instant.now().minusSeconds(60), Instant.now().minusSeconds(30));
        store.upsertAll(List.of(job));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void clientOwnerWaitsForCompanionCleanupEvenIfItDiesAfterAcknowledgement(boolean loseOwner) {
        var a = pod("a");
        String id = startObservedClient(a);
        var calls = new AtomicInteger();
        when(engine.prepareObservedCrawlStop("clientSpider", "7", origin)).thenReturn(calls::incrementAndGet);

        assertThat(a.workflow.stopOperation(id)).contains("Operation ID: " + id, "\nStatus: RUNNING\n", "\nProgress: 35%\n",
                        "Crawl Stop: pending", "Crawl Stop Delivery: acknowledged")
                .doesNotContain("START_OUTCOME_UNKNOWN", "Controller Restrictions:", "previous worker's lease",
                        "Next Stop Attempt:", "Status: CANCELLED");
        assertThat(calls).hasValue(1);
        var pending = store.listUnfinished().getFirst();
        assertThat(pending.getStatus()).isEqualTo(ScanJobStatus.RUNNING);
        assertThat(pending.isCancellationPending()).isTrue();
        if (loseOwner) {
            expireOwnerLease(a, pending);
        }
        var reader = loseOwner ? pod("b") : a;
        // A replay at the sequence used to reserve the stop cannot confirm later cleanup.
        publish(EngineState.STOPPED_OUTCOME_UNKNOWN, 1);
        assertThat(reader.workflow.getOperationStatus(id)).doesNotContain("Status: STOPPED", "Status: CANCELLED");
        assertThat(store.listUnfinished()).hasSize(1);

        publish(EngineState.RUNNING, 2);
        reader.queue.processQueueOnceForTesting();
        assertThat(reader.workflow.getOperationStatus(id)).contains("Operation ID: " + id, "\nStatus: RUNNING\n",
                        "\nProgress: 35%\n", "Crawl Stop: pending", "Crawl Stop Delivery: acknowledged")
                .doesNotContain("zap_operation_stop", "Status: CANCELLED");
        assertThat(reader.workflow.stopOperation(id)).contains("Operation ID: " + id, "\nStatus: RUNNING\n",
                "Crawl Stop: pending", "Crawl Stop Delivery: acknowledged").doesNotContain("Status: CANCELLED");
        Instant now = Instant.now();
        store.admitQueuedJob(new ScanJob("waiting", ScanJobType.SPIDER_SCAN, Map.of(), now, 1));
        assertThat(store.claimQueuedJobs("other", now, now.plusSeconds(30), 1, 1)).isEmpty();

        publish(EngineState.STOPPED_OUTCOME_UNKNOWN, 3);
        assertThat(reader.workflow.getOperationStatus(id)).contains("Operation ID: " + id, "Status: STOPPED",
                        "Outcome: UNCONFIRMED", "\nProgress: 35%\n", "Crawl Stop Delivery: acknowledged")
                .doesNotContain("Status: CANCELLED", "START_OUTCOME_UNKNOWN");
        assertThat(reader.workflow.stopOperation(id)).contains("Operation ID: " + id, "Status: STOPPED",
                "Crawl Stop Delivery: acknowledged", "The companion confirmed this crawl stopped.")
                .doesNotContain("zap_operation_stop", "Status: CANCELLED");
        assertThat(store.claimQueuedJobs("other", now, now.plusSeconds(30), 1, 1))
                .extracting(ScanJob::getId).containsExactly("waiting");
        assertThat(calls).hasValue(1);
        verify(engine).prepareObservedCrawlStop("clientSpider", "7", origin);
        verifyNoInteractions(client);
    }

    @Test
    void clientOwnerWaitsForFreshEvidenceAndSettlesAfterLostReplyWithoutStatusReads() {
        var a = pod("a");
        String id = startObservedClient(a);
        assertThat(jdbc.update("""
                UPDATE scan_engine_observations SET source_observed_at = now() - interval '1 hour'
                WHERE observation_run_id = ?
                """, origin.observationRunId().toString())).isEqualTo(1);
        var calls = new AtomicInteger();
        when(engine.prepareObservedCrawlStop("clientSpider", "7", origin)).thenReturn(() -> {
            calls.incrementAndGet();
            throw new IllegalStateException("lost acknowledgement");
        });
        a.workflow.stopOperation(id);
        assertThat(store.listUnfinished()).extracting(ScanJob::isCancellationPending).containsExactly(true);
        verifyNoInteractions(engine, client);

        publish(EngineState.RUNNING, 2);
        a.queue.processQueueOnceForTesting();
        a.queue.processQueueOnceForTesting();
        assertThat(calls).hasValue(1);
        assertThat(store.listUnfinished()).hasSize(1);

        publish(EngineState.STOPPED_OUTCOME_UNKNOWN, 3);
        a.queue.processQueueOnceForTesting();
        assertThat(store.listUnfinished()).isEmpty();
        assertThat(a.workflow.getOperationStatus(id)).contains("Status: STOPPED", "Outcome: UNCONFIRMED",
                "Crawl Stop Delivery: unconfirmed", "\nProgress: 35%\n");
        assertThat(calls).hasValue(1);
        verifyNoInteractions(client);
    }

    @Test
    void clientEndingDuringOwnerDiscoveryCannotReceiveAnUnneededStop() {
        var a = pod("a");
        String id = startObservedClient(a);
        var calls = new AtomicInteger();
        when(engine.prepareObservedCrawlStop("clientSpider", "7", origin)).thenAnswer(invocation -> {
            publish(EngineState.STOPPED_OUTCOME_UNKNOWN, 2);
            return (Runnable) calls::incrementAndGet;
        });
        a.workflow.stopOperation(id);
        assertThat(a.workflow.getOperationStatus(id)).contains("Status: STOPPED", "Outcome: UNCONFIRMED")
                .doesNotContain("Status: CANCELLED", "Crawl Stop Delivery: acknowledged");
        assertThat(calls).hasValue(0);
        assertThat(store.listUnfinished()).isEmpty();
        verifyNoInteractions(client);
    }

    @Test
    void changedFenceDuringDiscoveryBlocksDeliveryEvenForTheSameOwner() {
        var a = pod("a");
        String id = startObservedClient(a);
        String jobId = store.listUnfinished().getFirst().getId();
        String newFence = UUID.randomUUID().toString();
        var calls = new AtomicInteger();
        when(engine.prepareObservedCrawlStop("clientSpider", "7", origin)).thenAnswer(invocation -> {
            assertThat(jdbc.update("""
                    UPDATE scan_jobs SET claim_fence_id = ?
                    WHERE job_id = ? AND claim_owner_id = ? AND claim_expires_at > CURRENT_TIMESTAMP
                    """, newFence, jobId, GuardedQueueTestSupport.workerId(a.queue))).isEqualTo(1);
            return (Runnable) () -> { throw new AssertionError("Cannot deliver a stop prepared under a previous lease"); };
        }).thenReturn(calls::incrementAndGet);
        assertThat(a.workflow.stopOperation(id)).doesNotContain("Crawl Stop Delivery: acknowledged", "Status: CANCELLED");
        verify(engine).prepareObservedCrawlStop("clientSpider", "7", origin);
        assertThat(calls).hasValue(0);
        assertThat(store.listUnfinished()).extracting(ScanJob::getClaimFenceId).containsExactly(newFence);

        expireOwnerLease(a, store.loadStrict(jobId).orElseThrow());
        publish(EngineState.RUNNING, 2);
        var b = pod("b");
        b.queue.processQueueOnceForTesting();
        assertThat(b.workflow.getOperationStatus(id)).contains("Operation ID: " + id, "Crawl Stop Delivery: acknowledged");
        b.queue.processQueueOnceForTesting();
        verify(engine, times(2)).prepareObservedCrawlStop("clientSpider", "7", origin);
        assertThat(calls).hasValue(1);
        verifyNoInteractions(client);
    }

    @Test
    void ownerRetriesDiscoveryAfterFailureButDeliversOnlyOnce() {
        var a = pod("a");
        String id = startObservedClient(a);
        var calls = new AtomicInteger();
        when(engine.prepareObservedCrawlStop("clientSpider", "7", origin))
                .thenThrow(new IllegalStateException("endpoint unavailable"))
                .thenReturn(calls::incrementAndGet);
        assertThat(a.workflow.stopOperation(id)).contains("Crawl Stop: pending")
                .doesNotContain("Crawl Stop Delivery: acknowledged");
        assertThat(calls).hasValue(0);

        a.queue.processQueueOnceForTesting();
        assertThat(calls).hasValue(1);
        assertThat(a.workflow.stopOperation(id)).contains("Operation ID: " + id, "Crawl Stop Delivery: acknowledged");
        a.queue.processQueueOnceForTesting();
        verify(engine, times(2)).prepareObservedCrawlStop("clientSpider", "7", origin);
        assertThat(calls).hasValue(1);
        verifyNoInteractions(client);
    }

    @Test
    void onlyNewerMissingEvidenceAfterOwnerAcknowledgementHoldsCapacityForReconciliation() {
        var a = pod("a");
        String id = startObservedClient(a);
        var calls = new AtomicInteger();
        when(engine.prepareObservedCrawlStop("clientSpider", "7", origin)).thenReturn(calls::incrementAndGet);
        assertThat(a.workflow.stopOperation(id)).contains("Crawl Stop Delivery: acknowledged");

        publish(EngineState.MISSING, 1);
        a.queue.processQueueOnceForTesting();
        assertThat(a.workflow.getOperationStatus(id)).doesNotContain("Status: TRACKING_LOST");
        assertThat(store.listUnfinished()).extracting(ScanJob::getStatus).containsExactly(ScanJobStatus.RUNNING);

        publish(EngineState.MISSING, 2);
        a.queue.processQueueOnceForTesting();
        assertThat(a.workflow.getOperationStatus(id)).contains("Operation ID: " + id, "\nStatus: TRACKING_LOST\n",
                "Outcome: UNCONFIRMED", "Crawl Stop Delivery: acknowledged");
        assertThat(a.workflow.stopOperation(id)).contains("Status: TRACKING_LOST");
        ScanJob held = store.listUnfinished().getFirst();
        assertThat(held.getStatus()).isEqualTo(ScanJobStatus.TRACKING_LOST);
        Instant now = Instant.now();
        store.admitQueuedJob(new ScanJob("waiting", ScanJobType.SPIDER_SCAN, Map.of(), now, 1));
        assertThat(store.claimQueuedJobs("other", now, now.plusSeconds(30), 1, 1)).isEmpty();

        var attempt = held.getLaunchAttempt();
        assertThat(a.queue.confirmTrackingLostStopped(held.getId(), attempt.id(), attempt.resolutionVersion(),
                "operator", "Confirmed original crawl is no longer running")).contains("Confirmed stopped by: operator");
        assertThat(store.claimQueuedJobs("other", now, now.plusSeconds(30), 1, 1))
                .extracting(ScanJob::getId).containsExactly("waiting");
        verify(engine).prepareObservedCrawlStop("clientSpider", "7", origin);
        assertThat(calls).hasValue(1);
        verifyNoInteractions(client);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void provenSkipAfterReservationKeepsIntentWithoutReopeningAnExpiredWindow(boolean expired) {
        var db = spy(TestPostgresJobStore.sameDatabaseStore());
        var a = pod("a", db);
        String id = startObservedClient(a);
        var deliveries = new AtomicInteger();
        when(engine.prepareObservedCrawlStop("clientSpider", "7", origin)).thenReturn(deliveries::incrementAndGet);
        var writes = new AtomicInteger();
        doAnswer(call -> {
            // Interpose between the commit reserving this request and the guarded dispatch.
            if (writes.incrementAndGet() == 2) {
                ScanJob reserved = call.getArgument(0);
                assertThat(reserved.getLaunchAttempt().crawlStop()).isNotNull();
                if (expired) {
                    assertThat(jdbc.update("""
                            UPDATE scan_jobs SET cancel_requested_at = now() - interval '31 seconds',
                                cancel_deadline_at = now() - interval '1 second', cancel_next_attempt_at = NULL
                            WHERE job_id = ?
                            """, reserved.getId())).isEqualTo(1);
                } else {
                    assertThat(jdbc.update("UPDATE scan_jobs SET claim_fence_id = ? WHERE job_id = ?",
                            UUID.randomUUID().toString(), reserved.getId())).isEqualTo(1);
                }
            }
            return call.callRealMethod();
        }).when(db).updateObservedCrawlStop(any(), any());

        assertThat(a.workflow.stopOperation(id)).doesNotContain("Crawl Stop Delivery:");
        var skipped = store.listUnfinished().getFirst();
        assertThat(skipped.isCancellationRequested()).isTrue();
        assertThat(skipped.isCancellationPending()).isEqualTo(!expired);
        assertThat(skipped.getLaunchAttempt().crawlStop()).isNull();
        assertThat(deliveries).hasValue(0);
        a.queue.processQueueOnceForTesting();
        assertThat(deliveries).hasValue(expired ? 0 : 1);
        assertThat(a.workflow.stopOperation(id)).contains("Crawl Stop Delivery: acknowledged");
        assertThat(deliveries).hasValue(1);
        verifyNoInteractions(client);
    }

    @Test
    void expiredConfirmationWindowCannotRepeatAnAcknowledgedClientStop() {
        var a = pod("a");
        String id = startObservedClient(a);
        var calls = new AtomicInteger();
        when(engine.prepareObservedCrawlStop("clientSpider", "7", origin)).thenReturn(calls::incrementAndGet);
        assertThat(a.workflow.stopOperation(id)).contains("Crawl Stop Delivery: acknowledged");
        String jobId = store.listUnfinished().getFirst().getId();
        assertThat(jdbc.update("""
                UPDATE scan_jobs SET cancel_requested_at = now() - interval '31 seconds',
                    cancel_deadline_at = now() - interval '1 second', cancel_next_attempt_at = now() - interval '1 second'
                WHERE job_id = ?
                """, jobId)).isEqualTo(1);
        a.queue.processQueueOnceForTesting();
        publish(EngineState.RUNNING, 2);
        assertThat(a.workflow.stopOperation(id)).contains("Operation ID: " + id, "Crawl Stop Delivery: acknowledged")
                .doesNotContain("Status: CANCELLED");
        a.queue.processQueueOnceForTesting();
        assertThat(store.listUnfinished()).hasSize(1);
        assertThat(calls).hasValue(1);
        verify(engine).prepareObservedCrawlStop("clientSpider", "7", origin);
        verifyNoInteractions(client);
    }

    @Test
    void clientReceiptWithoutAnObservationRunCannotStopByNativeId() {
        var a = pod("a");
        String id = startClient(a, new ScanJob.AcceptanceOrigin(origin.instanceId(), origin.sessionId()));
        assertThat(a.workflow.getOperationStatus(id)).contains("Operation ID: " + id, "Crawl Stop: unavailable")
                .doesNotContain("zap_operation_stop");
        assertThat(a.workflow.stopOperation(id)).contains("Operation ID: " + id, "Crawl Stop: unavailable")
                .doesNotContain("zap_operation_stop", "Status: CANCELLED", "Crawl Stop Delivery:");
        assertThat(a.workflow.getOperationStatus(id)).contains("Operation ID: " + id, "Crawl Stop: unavailable")
                .doesNotContain("zap_operation_stop");
        assertThat(store.listUnfinished()).extracting(ScanJob::isCancellationRequested).containsExactly(false);
        verifyNoInteractions(engine, client);
    }

    private String startHttp(Pod owner) {
        when(spider.startSpiderScanJob(anyString(), any(NativeScanLaunch.class))).thenAnswer(acceptedReply("7", origin));
        return extractOperationId(owner.workflow.startCrawl("https://example.invalid", "http", null, null));
    }

    private String startActive(Pod owner) {
        when(active.startActiveScanJob(anyString(), anyString(), any(), any(NativeScanLaunch.class)))
                .thenAnswer(acceptedReply("7", origin));
        return extractOperationId(owner.workflow.startAttack("https://example.invalid", "true", "Default", null, null));
    }

    @ParameterizedTest
    @ValueSource(strings = {"spider", "clientSpider", "ascan"})
    void originalSignedOperationStopsOnceAcrossPodsAndSurvivesALostReply(String component) throws Exception {
        var a = pod("a");
        String id = switch (component) {
            case "spider" -> startHttp(a);
            case "clientSpider" -> startClient(a, origin);
            case "ascan" -> startActive(a);
            default -> throw new AssertionError(component);
        };
        String label = "ascan".equals(component) ? "Scan Stop" : "Crawl Stop";
        ScanJob job = store.listUnfinished().getFirst();
        expireOwnerLease(a, job);
        TestPostgresJobStore.saveObservation(job, EngineState.RUNNING, 35);
        var b = pod("b");
        var c = pod("c");
        assertThat(b.workflow.getOperationStatus(id)).contains("Operation ID: " + id,
                "Status: RUNNING", "Progress: 35%", label + ": available", "zap_operation_status", "zap_operation_stop");
        b.queue.setScanJobAccessBoundary(ignored -> false);
        assertThatThrownBy(() -> b.workflow.getOperationStatus(id)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> b.workflow.stopOperation(id)).isInstanceOf(IllegalArgumentException.class);
        b.queue.setScanJobAccessBoundary(ignored -> true);
        assertThatThrownBy(() -> b.workflow.stopOperation(id + "x")).isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(engine);
        assertThat(store.loadStrict(job.getId()).orElseThrow().isCancellationRequested()).isFalse();
        var calls = new AtomicInteger();
        when(engine.prepareObservedCrawlStop(component, "7", origin)).thenReturn(() -> {
            calls.incrementAndGet();
            throw new IllegalStateException("lost acknowledgement");
        });
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var gate = new CountDownLatch(1);
            var replies = List.of(b, c).stream().map(p -> workers.submit(() -> {
                gate.await();
                return p.workflow.stopOperation(id);
            })).toList();
            gate.countDown();
            for (var reply : replies) {
                assertThat(reply.get(5, TimeUnit.SECONDS)).contains("Operation ID: " + id,
                        "Status: RUNNING", label + ": pending", "Queue Control State: START_OUTCOME_UNKNOWN")
                        .doesNotContain("Status: CANCELLED", "Start a new", "Native launch outcome is unknown");
            }
        }
        b.queue.processQueue();
        c.queue.processQueue();
        assertThat(calls).hasValue(1);
        verify(engine).prepareObservedCrawlStop(component, "7", origin);
        verify(spider, never()).stopSpiderScanJob(anyString(), any());
        verify(active, never()).stopActiveScanJob(anyString(), any());
        verifyNoInteractions(client);
        assertThat(store.loadStrict(job.getId()).orElseThrow().getLaunchAttempt().crawlStop().afterSeq()).isEqualTo(1);
        assertThat(c.workflow.getOperationStatus(id)).contains(label + " Delivery: unconfirmed");
        boolean attributed = "spider".equals(component);
        EngineState end = attributed ? EngineState.CANCELLED : EngineState.STOPPED_OUTCOME_UNKNOWN;
        String status = attributed ? "Status: CANCELLED" : "Status: STOPPED";
        publish(end, 1);
        assertThat(b.workflow.getOperationStatus(id)).doesNotContain(status);
        assertThat(store.listUnfinished()).hasSize(1);
        publish(end, 2);
        assertThat(c.workflow.getOperationStatus(id)).contains(status, "Progress: 35%",
                attributed ? "Outcome: CANCELLED" : "Outcome: UNCONFIRMED");
        assertThat(b.workflow.stopOperation(id)).contains("Operation ID: " + id, status)
                .doesNotContain("stop requested.", "zap_operation_stop");
        assertThat(store.listUnfinished()).isEmpty();
        assertThat(calls).hasValue(1);
    }

    @ParameterizedTest
    @EnumSource(value = EngineState.class, names = {"FINISHED", "STOPPED_OUTCOME_UNKNOWN", "MISSING"})
    void changedEvidenceDuringDiscoverySuppressesDelivery(EngineState end) {
        running(ScanJobType.SPIDER_SCAN, false);
        var b = pod("b");
        var calls = new AtomicInteger();
        when(engine.prepareObservedCrawlStop("spider", "7", origin)).thenAnswer(invocation -> {
            publish(end, 2);
            return (Runnable) calls::incrementAndGet;
        });
        String reply = b.queue.cancelScanJob("job");
        assertThat(calls).hasValue(0);
        assertThat(reply).doesNotContain("Status: CANCELLED").contains(switch (end) {
            case FINISHED -> "Status: SUCCEEDED";
            case STOPPED_OUTCOME_UNKNOWN -> "Status: STOPPED";
            default -> "Status: START_OUTCOME_UNKNOWN";
        });
        assertThat(store.listUnfinished()).hasSize(end == EngineState.MISSING ? 1 : 0);
    }

    @Test
    void freshRunningEvidenceDuringLiveLeaseDefersStopUntilFailoverWithoutAdoption() {
        running(ScanJobType.CLIENT_SPIDER, true);
        var b = pod("b");
        var calls = new AtomicInteger();
        when(engine.prepareObservedCrawlStop("clientSpider", "7", origin)).thenReturn(calls::incrementAndGet);
        assertThat(b.queue.cancelScanJob("job")).contains("\nStatus: RUNNING\n", "\nCrawl Stop: pending\n")
                .doesNotContain("START_OUTCOME_UNKNOWN");
        verifyNoInteractions(engine, client);
        var job = store.loadStrict("job").orElseThrow();
        assertThat(job.getClaimOwnerId()).isEqualTo("a");
        assertThatThrownBy(() -> b.safety.executeOwnedStop(ScanJobStopRequest.owned(job), calls::incrementAndGet))
                .isInstanceOf(IllegalStateException.class);
        job.claim("a", Instant.now().minusSeconds(60), Instant.now().minusSeconds(30));
        store.upsertAll(List.of(job));
        b.queue.processQueue();
        b.queue.processQueue();
        assertThat(calls).hasValue(1);
        assertThat(store.loadStrict("job").orElseThrow().getStatus()).isEqualTo(ScanJobStatus.START_OUTCOME_UNKNOWN);
        assertThat(b.queue.getScanJobStatus("job")).contains("Status: RUNNING", "Crawl Stop: pending");
        publish(EngineState.STOPPED_OUTCOME_UNKNOWN, 2);
        assertThat(b.queue.getScanJobStatus("job")).contains("Status: STOPPED", "Outcome: UNCONFIRMED",
                "Crawl Stop Delivery: acknowledged");
        verifyNoInteractions(client);
    }

    @Test
    void staleAjaxObservationHoldsTheAcceptedCrawlWithoutASecondEngineRead() {
        var owner = pod("a");
        when(ajax.startAjaxSpiderJobTracked(anyString(), anyString(), any(), any(NativeScanLaunch.class)))
                .thenAnswer(acceptedReply("ajax-spider:7", origin));
        String id = extractOperationId(owner.workflow.startCrawl("https://example.invalid", "browser", null, null));
        var job = store.listUnfinished().getFirst();
        TestPostgresJobStore.saveObservation(job, EngineState.RUNNING, null);
        clearInvocations(ajax);
        owner.queue.processQueueOnceForTesting();
        assertThat(jdbc.update("UPDATE scan_engine_observations SET source_observed_at = now() - interval '1 minute'"))
                .isOne();
        owner.queue.processQueueOnceForTesting();
        assertThat(store.loadStrict(job.getId()).orElseThrow().isReconcilableHold()).isTrue();
        assertThat(owner.workflow.getOperationStatus(id))
                .contains("Launch: accepted", "Reconciliation Version:", "capacity remains held")
                .doesNotContain("Native launch outcome is unknown");
        publish(EngineState.STOPPED_OUTCOME_UNKNOWN, 2);
        owner.queue.processQueueOnceForTesting();
        assertThat(store.listUnfinished()).isEmpty();
        assertThat(owner.workflow.getOperationStatus(id)).contains("Status: STOPPED", "Outcome: UNCONFIRMED");
        verifyNoInteractions(ajax);
    }

    @Test
    void neitherForeignLeaseNorOrphanedAjaxReceiptAllowsAGlobalStop() {
        running(ScanJobType.AJAX_SPIDER, true);
        var b = pod("b");
        assertThat(b.queue.cancelScanJob("job")).contains("cancellation pending");
        var saved = store.loadStrict("job").orElseThrow();
        saved.claim("a", Instant.now().minusSeconds(60), Instant.now().minusSeconds(30));
        store.upsertAll(List.of(saved));
        b.queue.processQueue();
        assertThat(b.queue.cancelScanJob("job")).contains("Status: RUNNING", "Crawl Stop: unavailable");
        verifyNoInteractions(ajax, engine);
    }

    @ParameterizedTest
    @ValueSource(strings = {"source", "other-run", "future", "wrong-id", "unsupported", "unrequested"})
    void cannotDeliverOrReleaseWithInvalidOrUnsolicitedEvidence(String evidence) {
        running(ScanJobType.SPIDER_SCAN, false);
        var b = pod("b");
        switch (evidence) {
            case "source" -> jdbc.update("UPDATE scan_engine_observations SET source_observed_at = now() - interval '1 hour'");
            case "future" -> jdbc.update("UPDATE scan_engine_observations SET source_observed_at = now() + interval '1 hour'");
            case "wrong-id" -> jdbc.update("UPDATE scan_engine_observations SET native_scan_id = '8'");
            case "other-run" -> jdbc.update("UPDATE scan_engine_observations SET observation_run_id = ?", UUID.randomUUID().toString());
            case "unsupported" -> {
                var saved = store.loadStrict("job").orElseThrow();
                saved.restoreLaunchAttempt(new ScanJob.LaunchAttempt("legacy", "a", Instant.now(), 0));
                store.upsertAll(List.of(saved));
            }
            case "unrequested" -> publish(EngineState.CANCELLED, 2);
            default -> throw new AssertionError(evidence);
        }
        String result = b.queue.cancelScanJob("job");
        assertThat(result).doesNotContain("Status: CANCELLED", "Crawl Stop: available");
        if ("unsupported".equals(evidence)) {
            assertThat(result).contains("Crawl Stop: unavailable");
            assertThat(store.loadStrict("job").orElseThrow().isCancellationRequested()).isFalse();
        }
        assertThat(store.listUnfinished()).hasSize(1);
        verifyNoInteractions(engine, spider);
    }

    @Test
    void operatorCanResolveOnlyAfterMissingEvidenceWithdrawsTheUnsentReservation() {
        running(ScanJobType.SPIDER_SCAN, false);
        var b = pod("b");
        var calls = new AtomicInteger();
        when(engine.prepareObservedCrawlStop("spider", "7", origin)).thenAnswer(invocation -> {
            var saved = store.loadStrict("job").orElseThrow();
            assertThat(saved.getLaunchAttempt().resolutionVersion()).isEqualTo(1);
            publish(EngineState.MISSING, 2);
            assertThatThrownBy(() -> b.queue.confirmTrackingLostStopped("job", "attempt", 1,
                    "operator", "disposal confirmed")).hasMessageContaining("delivery may still be in flight");
            return (Runnable) calls::incrementAndGet;
        });
        assertThat(b.queue.cancelScanJob("job")).doesNotContain("Confirmed stopped by: operator");
        var receipt = store.loadStrict("job").orElseThrow().getLaunchAttempt();
        assertThat(receipt.crawlStop()).isNull();
        assertThat(receipt.resolutionVersion()).isEqualTo(2);
        assertThat(b.queue.confirmTrackingLostStopped("job", "attempt", 2, "operator", "disposal confirmed"))
                .contains("Outcome: UNCONFIRMED", "Confirmed stopped by: operator");
        assertThat(calls).hasValue(0);
    }

    @ParameterizedTest
    @EnumSource(value = ScanJobType.class, mode = EnumSource.Mode.EXCLUDE, names = "AJAX_SPIDER")
    void trackingLostKeepsItsSlotWhileTheCompanionStillReportsRunning(ScanJobType type) {
        ScanJob job = running(type, false);
        job.markTrackingLost();
        store.upsertAll(List.of(job));
        Instant now = Instant.now();
        store.admitQueuedJob(new ScanJob("waiting", type, Map.of(), now, 1));
        var other = pod("b");

        assertThatThrownBy(() -> other.queue.confirmTrackingLostStopped("job", "attempt", 0,
                "operator", "Checked the original execution"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("still RUNNING");

        ScanJob held = store.loadStrict("job").orElseThrow();
        assertThat(held.getStatus()).isEqualTo(ScanJobStatus.TRACKING_LOST);
        assertThat(held.getLaunchAttempt()).isEqualTo(job.getLaunchAttempt());
        assertThat(held.getCompletedAt()).isNull();
        assertThat(store.claimQueuedJobs("worker", now, now.plusSeconds(30), 1, 1)).isEmpty();

        // MISSING leaves the hold in place but permits independent operator confirmation.
        publish(EngineState.MISSING, 2);
        assertThat(other.queue.confirmTrackingLostStopped("job", "attempt", 0,
                "operator", "Verified shutdown")).contains("Confirmed stopped by: operator");
        assertThat(store.claimQueuedJobs("worker", now, now.plusSeconds(30), 1, 1))
                .extracting(ScanJob::getId).containsExactly("waiting");
        verifyNoInteractions(engine, client, spider, ajax);
    }

    @ParameterizedTest
    @CsvSource({", unknown", "0, 0%", "35, 35%"})
    void queueSettlementKeepsTheExactStopPercentageAfterTheSampleIsGone(Integer progress, String expected) {
        ScanJob job = running(ScanJobType.ACTIVE_SCAN, false);
        job.updateProgress(66);
        job.markTrackingLost();
        store.upsertAll(List.of(job));
        assertThat(jdbc.update("""
                UPDATE scan_engine_observations SET engine_state = 'STOPPED_OUTCOME_UNKNOWN',
                observed_seq = 2, progress_percent = ? WHERE observation_run_id = ?
                """, progress, origin.observationRunId().toString())).isOne();

        pod("b").safety.refreshHolds();
        assertThat(store.loadStrict("job").orElseThrow().getStatus()).isEqualTo(ScanJobStatus.STOPPED);
        assertThat(jdbc.update("DELETE FROM scan_engine_observations WHERE observation_run_id = ?",
                origin.observationRunId().toString())).isOne();
        assertThat(pod("c").queue.getScanJobStatus("job"))
                .contains("Status: STOPPED", "Progress: " + expected)
                .doesNotContain("Progress: 66%");
        verifyNoInteractions(engine, client, spider, ajax);
    }

    @ParameterizedTest
    @CsvSource({
            "status, FINISHED, SUCCEEDED, 100", "status, STOPPED_OUTCOME_UNKNOWN, STOPPED, 35",
            "queue, FINISHED, SUCCEEDED, 100", "queue, STOPPED_OUTCOME_UNKNOWN, STOPPED, 35",
            "operator, FINISHED, SUCCEEDED, 100", "operator, STOPPED_OUTCOME_UNKNOWN, STOPPED, 35",
            "queue, INTERRUPTED, INTERRUPTED, 35", "status, INTERRUPTED, INTERRUPTED, 35",
            "operator, INTERRUPTED, INTERRUPTED, 35"
    })
    void lateCompanionResultResolvesTrackingLossOnce(String path, EngineState evidence,
                                                      ScanJobStatus expected, int progress) {
        var owner = pod("a");
        String id = startHttp(owner);
        ScanJob job = store.listUnfinished().getFirst();
        owner.queue.shutdownExecutor();
        queues.remove(owner.queue);
        clearInvocations(spider);
        job.markTrackingLost();
        store.upsertAll(List.of(job));
        var attempt = job.getLaunchAttempt();
        var other = pod("b");
        Instant now = Instant.now();
        store.admitQueuedJob(new ScanJob("waiting", job.getType(), Map.of(), now, 1));
        assertThat(other.workflow.getOperationStatus(id)).contains("Status: TRACKING_LOST");
        assertThat(store.claimQueuedJobs("worker", now, now.plusSeconds(30), 1, 1)).isEmpty();

        TestPostgresJobStore.saveObservation(job, evidence, progress);
        String detail = switch (path) {
            case "status" -> other.workflow.getOperationStatus(id);
            case "queue" -> {
                other.safety.refreshHolds();
                yield null;
            }
            case "operator" -> other.queue.confirmTrackingLostStopped(job.getId(), attempt.id(),
                    attempt.resolutionVersion(), "operator", "Checked original execution");
            default -> throw new AssertionError(path);
        };
        if (detail != null) {
            String label = evidence == EngineState.INTERRUPTED ? "Last known progress: " : "Progress: ";
            assertThat(detail).contains("Status: " + expected, label + progress + "%")
                    .doesNotContain("Confirmed stopped by:", "Final scan result: unknown", "Tracking lost", "CANCELLED");
        }
        // Check the committed row before another status read could mask a missed queue or operator transition.
        ScanJob saved = store.loadStrict(job.getId()).orElseThrow();
        assertThat(saved.getStatus()).isEqualTo(expected);
        assertThat(saved.getLastKnownProgress()).isEqualTo(progress);
        assertThat(saved.getCompletedAt()).isNotNull();
        assertThat(saved.getLastError()).isNull();
        assertThat(saved.stopConfirmation()).isNull();
        assertThat(saved.getLaunchAttempt().resolutionVersion()).isEqualTo(attempt.resolutionVersion() + 1);
        assertThatThrownBy(() -> other.queue.confirmTrackingLostStopped(job.getId(), attempt.id(),
                attempt.resolutionVersion(), "operator", "Late review")).isInstanceOf(IllegalStateException.class);
        assertThat(other.workflow.getOperationStatus(id)).contains("Operation ID: " + id, "Status: " + expected);
        assertThat(store.loadStrict(job.getId()).orElseThrow().getLaunchAttempt()).isEqualTo(saved.getLaunchAttempt());
        assertThat(store.claimQueuedJobs("worker", now, now.plusSeconds(30), 1, 1))
                .extracting(ScanJob::getId).containsExactly("waiting");
        verifyNoInteractions(engine, client, spider, ajax);
    }

    @ParameterizedTest
    @CsvSource({"http, false", "client, true"})
    void originalIdShowsTheObservedCrawlWhileTrackingRemainsLost(String strategy, boolean earlierStop) {
        var owner = pod("owner");
        String id = "client".equals(strategy) ? startClient(owner, origin) : startHttp(owner);
        ScanJob job = store.listUnfinished().getFirst();
        owner.queue.shutdownExecutor();
        queues.remove(owner.queue);
        clearInvocations(spider, client);
        job.updateProgress(35);
        if (earlierStop) job.requestCancellation(Instant.now(), Instant.now().plusSeconds(30));
        job.markTrackingLost();
        store.upsertAll(List.of(job));
        var reader = pod("reader");
        TestPostgresJobStore.saveObservation(job, EngineState.RUNNING, 70);

        String status = reader.workflow.getOperationStatus(id);
        assertThat(status).contains("Operation ID: " + id, "\nStatus: RUNNING\n", "\nProgress: 70%\n",
                        "\nQueue Control State: TRACKING_LOST\n", "Controller Restrictions:", "Capacity remains held",
                        "zap_operation_status", "Do not submit a replacement")
                .doesNotContain("Last known progress:", "START_OUTCOME_UNKNOWN", "Native launch outcome is unknown",
                        "Final scan result unknown", "zap_attack_start", "zap_passive_scan_wait",
                        "zap_findings_summary", "zap_report_generate", "Next Stop Attempt:");
        if (earlierStop) assertThat(status).contains("Cancellation Requested:", "unconfirmed");
        else assertThat(status).contains("Crawl Stop: available", "zap_operation_stop");

        assertThat(jdbc.update("""
                UPDATE scan_engine_observations SET observed_seq = 2, progress_percent = 82,
                source_observed_at = CURRENT_TIMESTAMP WHERE observation_run_id = ?
                """, origin.observationRunId().toString())).isOne();
        assertThat(reader.workflow.getOperationStatus(id)).contains("Operation ID: " + id,
                "\nStatus: RUNNING\n", "\nProgress: 82%\n", "Queue Control State: TRACKING_LOST");

        // Age the stored source time to exercise the stale display without waiting for a real timeout.
        assertThat(jdbc.update("""
                UPDATE scan_engine_observations SET
                source_observed_at = CURRENT_TIMESTAMP - interval '1 minute' WHERE observation_run_id = ?
                """, origin.observationRunId().toString())).isOne();
        assertThat(reader.workflow.getOperationStatus(id)).contains("Operation ID: " + id,
                        "\nStatus: TRACKING_LOST\n", "Last known progress: 82%", "Engine Observation Freshness: stale")
                .doesNotContain("\nStatus: RUNNING", "\nProgress:", "zap_operation_stop", "START_OUTCOME_UNKNOWN");
        assertThat(reader.workflow.stopOperation(id)).startsWith("Crawl stop unavailable.")
                .contains("Operation ID: " + id, "\nStatus: TRACKING_LOST\n")
                .doesNotContain("stop requested.", "zap_operation_stop", "Status: CANCELLED");
        publish(EngineState.RUNNING, 3);
        assertThat(reader.workflow.getOperationStatus(id)).contains("Operation ID: " + id,
                "\nStatus: RUNNING\n", "\nProgress: 82%\n", "Queue Control State: TRACKING_LOST");
        ScanJob held = store.loadStrict(job.getId()).orElseThrow();
        assertThat(held.getStatus()).isEqualTo(ScanJobStatus.TRACKING_LOST);
        assertThat(held.getLaunchAttempt()).isEqualTo(job.getLaunchAttempt());
        assertThat(held.getLastKnownProgress()).isEqualTo(35);
        assertThat(held.isCancellationRequested()).isEqualTo(earlierStop);
        assertThat(held.isCancellationPending()).isFalse();
        verifyNoInteractions(engine, client, spider, ajax);

        var calls = new AtomicInteger();
        when(engine.prepareObservedCrawlStop(ScanEngineObservation.expectedComponent(job.getType()), "7", origin))
                .thenReturn(calls::incrementAndGet);
        assertThat(reader.workflow.stopOperation(id)).contains("Operation ID: " + id, "Crawl Stop Delivery: acknowledged",
                        "Status: RUNNING", "Queue Control State: TRACKING_LOST")
                .doesNotContain("Status: CANCELLED", "zap_operation_stop");
        assertThat(calls).hasValue(1);
        publish(earlierStop ? EngineState.STOPPED_OUTCOME_UNKNOWN : EngineState.CANCELLED, 4);
        assertThat(reader.workflow.getOperationStatus(id)).contains("Operation ID: " + id,
                earlierStop ? "Status: STOPPED" : "Status: CANCELLED", "Progress: 82%");
        verifyNoInteractions(client, spider, ajax);
    }

    @ParameterizedTest
    @EnumSource(value = ScanJobType.class, mode = EnumSource.Mode.EXCLUDE, names = "AJAX_SPIDER")
    void lostTrackingAllowsOneExactStopButOnlyNewerTerminationFreesTheSlot(ScanJobType type) {
        ScanJob job = running(type, false);
        job.markTrackingLost();
        store.upsertAll(List.of(job));
        var b = pod("b");
        var c = pod("c");
        var calls = new AtomicInteger();
        when(engine.prepareObservedCrawlStop(ScanEngineObservation.expectedComponent(type), "7", origin))
                .thenReturn(calls::incrementAndGet);

        assertThat(b.queue.cancelScanJob("job")).contains("Status: RUNNING", "Queue Control State: TRACKING_LOST",
                "Stop Delivery: acknowledged").doesNotContain("Status: CANCELLED");
        assertThat(c.queue.cancelScanJob("job")).contains("Stop Delivery: acknowledged");
        assertThat(calls).hasValue(1);
        var reserved = store.loadStrict("job").orElseThrow();
        assertThat(reserved.getStatus()).isEqualTo(ScanJobStatus.TRACKING_LOST);
        assertThat(reserved.getLaunchAttempt().crawlStop().afterSeq()).isOne();
        assertThat(reserved.getClaimOwnerId()).isNull();
        assertThat(reserved.getCompletedAt()).isNull();
        assertThatThrownBy(() -> c.queue.confirmTrackingLostStopped("job", "attempt",
                reserved.getLaunchAttempt().resolutionVersion(), "ops", "independent check"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("still RUNNING");
        Instant now = Instant.now();
        store.admitQueuedJob(new ScanJob("waiting", type, Map.of(), now, 1));
        publish(EngineState.STOPPED_OUTCOME_UNKNOWN, 1);
        assertThat(b.queue.getScanJobStatus("job")).doesNotContain("\nStatus: STOPPED");
        assertThat(store.claimQueuedJobs("next", now, now.plusSeconds(30), 1, 1)).isEmpty();
        publish(EngineState.STOPPED_OUTCOME_UNKNOWN, 2);
        assertThat(c.queue.getScanJobStatus("job")).contains("Status: STOPPED", "Outcome: UNCONFIRMED",
                "Progress: 35%").doesNotContain("Status: CANCELLED", "Status: SUCCEEDED");
        assertThat(store.claimQueuedJobs("next", now, now.plusSeconds(30), 1, 1))
                .extracting(ScanJob::getId).containsExactly("waiting");
        verifyNoInteractions(client, spider, ajax);
    }

    @ParameterizedTest
    @CsvSource({"RUNNING,false,35", "RUNNING,true,0", "START_OUTCOME_UNKNOWN,false,35", "START_OUTCOME_UNKNOWN,true,35"})
    void verifiedRestartReleasesOnlyTheOriginalReceiptAcrossReplicas(
            ScanJobStatus state, boolean pendingStop, int progress) {
        var owner = pod("a");
        String id = startHttp(owner);
        var job = store.listUnfinished().getFirst();
        if (state == ScanJobStatus.START_OUTCOME_UNKNOWN) job.markLaunchUnknown("Unresolved launch");
        if (pendingStop) job.requestCancellation(Instant.now(), Instant.now().plusSeconds(20));
        store.upsertAll(List.of(job));
        TestPostgresJobStore.saveObservation(job, EngineState.INTERRUPTED, progress);
        var peer = pod("b");
        if (pendingStop || state == ScanJobStatus.START_OUTCOME_UNKNOWN) {
            peer.safety.refreshHolds();
            assertThat(store.listUnfinished()).isEmpty();
        }
        for (var reader : List.of(peer, owner)) {
            assertThat(reader.workflow.getOperationStatus(id)).contains("Operation ID: " + id,
                    "Status: INTERRUPTED", "Outcome: UNCONFIRMED", "Last known progress: " + progress + "%",
                    "ZAP restarted").doesNotContain("Queue Control State:", "CANCELLED", "SUCCEEDED",
                    "zap_operation_stop", "Crawl Stop: pending", "Continue:");
        }
        var saved = store.loadStrict(job.getId()).orElseThrow();
        assertThat(saved.getStatus()).isEqualTo(ScanJobStatus.INTERRUPTED);
        assertThat(saved.getClaimOwnerId()).isNull();
        assertThat(saved.isCancellationPending()).isFalse();
        assertThat(saved.getLaunchAttempt().resolutionVersion()).isOne();
        assertThat(saved.acceptanceOrigin()).isEqualTo(origin);
        assertThat(owner.workflow.stopOperation(id)).contains("Status: INTERRUPTED", "Outcome: UNCONFIRMED")
                .doesNotContain("stop requested", "CANCELLED");
        assertThat(store.loadStrict(job.getId()).orElseThrow().getCompletedAt()).isEqualTo(saved.getCompletedAt());
        verifyNoInteractions(engine);
    }

    @ParameterizedTest
    @EnumSource(value = ScanJobStatus.class, names = {"RUNNING", "START_OUTCOME_UNKNOWN", "TRACKING_LOST"})
    void interruptionSeenBeforeTheLockedRecheckDoesNotImplySlotRelease(ScanJobStatus state) {
        var owner = pod("a");
        var db = spy(TestPostgresJobStore.sameDatabaseStore());
        var peer = pod("b", db);
        String id = startHttp(owner);
        var job = store.listUnfinished().getFirst();
        if (state == ScanJobStatus.START_OUTCOME_UNKNOWN) job.markLaunchUnknown("Unresolved launch");
        if (state == ScanJobStatus.TRACKING_LOST) job.markTrackingLost();
        store.upsertAll(List.of(job));
        TestPostgresJobStore.saveObservation(job, EngineState.INTERRUPTED, 35);
        doThrow(new IllegalStateException("observation unavailable")).when(db).readForReconciliation(any());

        assertThat(peer.workflow.getOperationStatus(id))
                .contains("Operation ID: " + id, "Status: INTERRUPTED", "Outcome: UNCONFIRMED",
                        "Queue Control State: " + state, "Capacity remains held", "zap_operation_status")
                .doesNotContain("zap_operation_stop", "still reports this run as RUNNING", "SUCCEEDED", "CANCELLED");
        assertThat(store.listUnfinished()).extracting(ScanJob::getStatus).containsExactly(state);
        assertThat(owner.workflow.getOperationStatus(id))
                .contains("Status: INTERRUPTED").doesNotContain("Capacity remains held", "Queue Control State:");
        assertThat(store.listUnfinished()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"percentage", "missing", "unrequested", "future", "different-session"})
    void unverifiedEvidenceCannotResolveOrRewriteAMissingRun(String evidence) {
        ScanJob job = running(ScanJobType.SPIDER_SCAN, false);
        job.markTrackingLost();
        store.upsertAll(List.of(job));
        var other = pod("b");
        switch (evidence) {
            case "percentage" -> jdbc.update("UPDATE scan_engine_observations SET progress_percent = 100");
            case "missing" -> publish(EngineState.MISSING, 2);
            case "unrequested" -> publish(EngineState.CANCELLED, 2);
            case "future" -> jdbc.update("""
                    UPDATE scan_engine_observations SET engine_state = 'FINISHED', progress_percent = 100,
                    source_observed_at = now() + interval '1 hour'
                    """);
            case "different-session" -> jdbc.update("""
                    UPDATE scan_engine_observations SET engine_state = 'FINISHED', progress_percent = 100, session_id = ?
                    """, UUID.randomUUID().toString());
            default -> throw new AssertionError(evidence);
        }
        String timestamp = "SELECT updated_at::text FROM scan_jobs WHERE job_id = 'job'";
        String before = jdbc.queryForObject(timestamp, String.class);
        other.safety.refreshHolds();
        String status = other.queue.getScanJobStatus("job");
        if ("percentage".equals(evidence)) {
            assertThat(status).contains("\nStatus: RUNNING\n", "\nProgress: 100%\n", "Queue Control State: TRACKING_LOST")
                    .doesNotContain("SUCCEEDED", "CONFIRMED_COMPLETE");
        } else {
            assertThat(status).contains("Status: TRACKING_LOST").doesNotContain("\nStatus: RUNNING");
        }
        assertThat(jdbc.queryForObject(timestamp, String.class)).isEqualTo(before);
        ScanJob held = store.loadStrict("job").orElseThrow();
        assertThat(held.getStatus()).isEqualTo(ScanJobStatus.TRACKING_LOST);
        assertThat(held.getLaunchAttempt()).isEqualTo(job.getLaunchAttempt());
        verifyNoInteractions(engine, client, spider, ajax);
    }

    @Test
    void statusReturnsTheWinnerWhenOperatorAndQueueCompeteForTheSameHeldReceipt() throws Exception {
        ScanJob job = running(ScanJobType.SPIDER_SCAN, false);
        job.markTrackingLost();
        store.upsertAll(List.of(job));
        var readerStore = spy(TestPostgresJobStore.sameDatabaseStore());
        var resolverStore = spy(TestPostgresJobStore.sameDatabaseStore());
        var reader = pod("reader", readerStore);
        var operator = pod("operator", resolverStore);
        var maintenance = pod("maintenance", resolverStore);
        publish(EngineState.STOPPED_OUTCOME_UNKNOWN, 2);

        // Pause the status request after it reads the old version. Both other callers
        // must reach the compare-and-set before either can change the stored receipt.
        var readerReady = new CountDownLatch(1);
        var resumeReader = new CountDownLatch(1);
        var bothReady = new CyclicBarrier(2);
        doAnswer(call -> {
            readerReady.countDown();
            assertThat(resumeReader.await(10, TimeUnit.SECONDS)).isTrue();
            return call.callRealMethod();
        }).when(readerStore).reconcileLaunchAttempt(eq("job"), eq("attempt"), eq(0L), any());
        doAnswer(call -> {
            bothReady.await(5, TimeUnit.SECONDS);
            return call.callRealMethod();
        }).when(resolverStore).reconcileLaunchAttempt(eq("job"), eq("attempt"), eq(0L), any());
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var status = workers.submit(() -> reader.queue.getScanJobStatus("job"));
            try {
                assertThat(readerReady.await(5, TimeUnit.SECONDS)).isTrue();
                var review = workers.submit(() -> {
                    try {
                        assertThat(operator.queue.confirmTrackingLostStopped("job", "attempt", 0,
                                "operator", "Original execution ended")).contains("Status: STOPPED");
                    } catch (IllegalStateException alreadySettled) {
                        assertThat(alreadySettled).hasMessageContaining("reconciliation version changed");
                    }
                });
                maintenance.safety.refreshHolds();
                review.get(5, TimeUnit.SECONDS);
            } finally {
                resumeReader.countDown();
            }
            assertThat(status.get(5, TimeUnit.SECONDS)).contains("Status: STOPPED", "Progress: 35%")
                    .doesNotContain("TRACKING_LOST", "CANCELLED");
        }
        var saved = store.loadStrict("job").orElseThrow();
        assertThat(saved.getStatus()).isEqualTo(ScanJobStatus.STOPPED);
        assertThat(saved.getLaunchAttempt().resolutionVersion()).isEqualTo(1);
        assertThat(saved.stopConfirmation()).isNull();
        verifyNoInteractions(engine, client, spider, ajax);
    }

    @ParameterizedTest
    @ValueSource(ints = {-60, 60})
    void clockSkewCannotTurnARecentRunningSampleIntoPermissionToRelease(int offsetSeconds) {
        ScanJob job = running(ScanJobType.SPIDER_SCAN, false);
        job.markTrackingLost();
        store.upsertAll(List.of(job));
        jdbc.update("UPDATE scan_engine_observations SET source_observed_at = now() + ? * interval '1 second'",
                offsetSeconds);
        var other = pod("b");
        assertThatThrownBy(() -> other.queue.confirmTrackingLostStopped("job", "attempt", 0,
                "operator", "Checked the original execution"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("still RUNNING");
        assertThat(store.loadStrict("job").orElseThrow().getStatus()).isEqualTo(ScanJobStatus.TRACKING_LOST);
    }

    @ParameterizedTest
    @EnumSource(value = EngineState.class, names = {"RUNNING", "CANCELLED"})
    void operatorCannotOverrideEvidencePublishedWhileWaitingForTheStopLock(EngineState state) {
        running(ScanJobType.SPIDER_SCAN, false);
        var b = pod("b");
        when(engine.prepareObservedCrawlStop("spider", "7", origin)).thenReturn(() -> {});
        assertThat(b.queue.cancelScanJob("job")).contains("Crawl Stop Delivery: acknowledged");
        jdbc.update("UPDATE scan_engine_observations SET source_observed_at = now() - interval '1 hour'");
        var db = spy(TestPostgresJobStore.sameDatabaseStore());
        // Deterministically publish after any unlocked checks, just before obtaining the receipt lock.
        doAnswer(call -> {
            publish(state, 2);
            return call.callRealMethod();
        }).when(db).reconcileLaunchAttempt(eq("job"), eq("attempt"), eq(1L), any());
        try (var safety = new ScanJobLaunchSafety(db, mock(ScanJobRouting.class))) {
            assertThatThrownBy(() -> safety.confirmTrackingLostStopped("job", "attempt", 1,
                    new ScanJob.StopConfirmation("operator", "Earlier check"), ignored -> {}))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining(state == EngineState.RUNNING ? "still RUNNING" : "terminal outcome");
        }
        assertThat(store.loadStrict("job").orElseThrow().stopConfirmation()).isNull();
        assertThat(b.queue.getScanJobStatus("job")).contains("Status: " + state.name());
    }

    @Test
    void observationReadFailureCannotReleaseCapacityDuringReconciliation() {
        running(ScanJobType.SPIDER_SCAN, false);
        var b = pod("b");
        when(engine.prepareObservedCrawlStop("spider", "7", origin)).thenReturn(() -> {});
        assertThat(b.queue.cancelScanJob("job")).contains("Crawl Stop Delivery: acknowledged");
        var db = spy(TestPostgresJobStore.sameDatabaseStore());
        doThrow(new IllegalStateException("observation unavailable")).when(db).readForReconciliation(any());
        try (var safety = new ScanJobLaunchSafety(db, mock(ScanJobRouting.class))) {
            assertThatThrownBy(() -> safety.confirmTrackingLostStopped("job", "attempt", 1,
                    new ScanJob.StopConfirmation("operator", "Earlier check"), ignored -> {}))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("observation unavailable");
        }
        assertThat(store.listUnfinished()).hasSize(1);
        assertThat(b.queue.getScanJobStatus("job")).contains("Crawl Stop: pending", "Status: RUNNING");
    }

    @Test
    void delayedStopDoesNotBlockQueueAdmissionOrAllowPrematureOperatorClearance() throws Exception {
        running(ScanJobType.SPIDER_SCAN, false);
        Instant now = Instant.now();
        var other = new ScanJob("other", ScanJobType.SPIDER_SCAN, Map.of(), now, 1);
        other.beginLaunch(new ScanJob.LaunchAttempt("other-attempt", "other-owner", now, 0));
        other.markRunning("7");
        other.claim("other-worker", now, now.plusSeconds(60));
        store.upsertAll(List.of(other));
        var b = pod("b");
        var entered = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        when(engine.prepareObservedCrawlStop("spider", "7", origin)).thenReturn(() -> {
            entered.countDown();
            try {
                assertThat(finish.await(8, TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        });
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var stop = workers.submit(() -> b.queue.cancelScanJob("job"));
            try {
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                var updating = workers.submit(() -> store.updateClaimedJob("other", ScanJobClaimToken.from(other),
                        Instant.now(), row -> {
                            row.updateProgress(41);
                            return row;
                        }));
                assertThat(updating.get(3, TimeUnit.SECONDS).orElseThrow().getLastKnownProgress()).isEqualTo(41);
                // A row mutation alone is compatible with PostgreSQL's ROW EXCLUSIVE
                // lock. Exercise an actual queue-wide write while the reply is delayed.
                workers.submit(() -> store.admitQueuedJob(new ScanJob("waiting", ScanJobType.SPIDER_SCAN,
                        Map.of(), now, 1))).get(3, TimeUnit.SECONDS);
                assertThat(store.listUnfinished()).hasSize(3);
                // The database just received the heartbeat, even if its source clock lags.
                jdbc.update("UPDATE scan_engine_observations SET source_observed_at = now() - interval '1 hour'");
                assertThatThrownBy(() -> b.queue.confirmTrackingLostStopped("job", "attempt", 1,
                        "operator", "Original execution ended")).hasMessageContaining("still RUNNING");
                publish(EngineState.RUNNING, 2);
            } finally {
                finish.countDown();
            }
            assertThat(stop.get(5, TimeUnit.SECONDS)).contains("Crawl Stop Delivery: acknowledged",
                    "Crawl Stop: pending", "Status: RUNNING").doesNotContain("Status: CANCELLED");
        }
        assertThat(store.loadStrict("other").orElseThrow().getClaimOwnerId()).isEqualTo("other-worker");
        assertThat(store.listUnfinished()).hasSize(3);
        publish(EngineState.FINISHED, 3);
        assertThat(b.queue.getScanJobStatus("job")).contains("Status: SUCCEEDED", "Outcome: CONFIRMED_COMPLETE")
                .doesNotContain("Status: CANCELLED");
    }

    @Test
    void expiredRequestCannotDispatchUntilCallerExplicitlyRetries() {
        var job = running(ScanJobType.SPIDER_SCAN_AS_USER, false);
        Instant now = Instant.now();
        job.requestCancellation(now.minusSeconds(60), now.minusSeconds(5));
        store.upsertAll(List.of(job));
        var b = pod("b");
        b.queue.processQueue();
        assertThat(b.queue.getScanJobStatus("job")).contains("Crawl Stop: unconfirmed");
        verifyNoInteractions(engine);
        var calls = new AtomicInteger();
        when(engine.prepareObservedCrawlStop("spider", "7", origin)).thenReturn(calls::incrementAndGet);
        assertThat(b.queue.cancelScanJob("job")).contains("Crawl Stop: pending").doesNotContain("Status: CANCELLED");
        assertThat(calls).hasValue(1);
    }
}
