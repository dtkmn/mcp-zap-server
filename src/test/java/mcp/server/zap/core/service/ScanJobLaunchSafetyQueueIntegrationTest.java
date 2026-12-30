package mcp.server.zap.core.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.mock;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.ToIntFunction;
import mcp.server.zap.core.service.queue.ScanJobRouting;
import mcp.server.zap.core.configuration.ApiKeyProperties;
import mcp.server.zap.core.configuration.ScanLimitProperties;
import mcp.server.zap.core.gateway.NativeScanLaunch;
import mcp.server.zap.core.gateway.ScanTrackingLostException;
import mcp.server.zap.core.model.ScanJob;
import mcp.server.zap.core.model.ScanJobStatus;
import mcp.server.zap.core.model.ScanJobType;
import mcp.server.zap.core.service.jobstore.PostgresScanJobStore;
import mcp.server.zap.core.service.jobstore.ScanJobStore;
import mcp.server.zap.core.service.jobstore.TestPostgresJobStore;
import mcp.server.zap.core.service.protection.ClientWorkspaceResolver;
import mcp.server.zap.core.service.protection.RequestIdentityHolder;
import mcp.server.zap.core.service.queue.ScanJobLaunchSafety;
import mcp.server.zap.core.service.queue.leadership.SingleNodeQueueLeadershipCoordinator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.Answers;
import org.mockito.stubbing.Answer;
import org.zaproxy.clientapi.core.ClientApiException;

class ScanJobLaunchSafetyQueueIntegrationTest {
    private static final String TARGET = "https://example.invalid";
    private final PostgresScanJobStore sharedStore = TestPostgresJobStore.freshStore();

    @AfterEach
    void clearRequestIdentity() {
        RequestIdentityHolder.clear();
    }

    @Test
    void confirmingScan7ReleasesExactlyOneSlotAndSurvivesControllerRestart() throws Exception {
        StartReply unexpectedStart = launch -> { throw new AssertionError("Confirmation must not start native work"); };
        try (Fixture live = fixture(() -> {}, unexpectedStart)) {
            assertConfirmingScan7ReleasesOneSlot(live.queue, live.queue, live.store);
            assertThat(live.nativeStarts).hasValue(0);
            assertThat(live.nativeStops).hasValue(0);
        }
        try (Fixture restarted = fixture(() -> {}, unexpectedStart)) {
            assertThat(restarted.queue.getScanJobStatus("job-7"))
                    .contains("Status: CANCELLED", "Last known progress: 42%", "Final scan result: unknown",
                            "Confirmed stopped by: operator", "Confirmation reason: Verified the original execution ended");
        }
    }

    @Test
    void permissiveAccessBoundaryCannotReleaseAnotherWorkspacesHold() throws Exception {
        try (Fixture live = fixture(() -> {}, launch -> { throw new AssertionError(); })) {
            var job = new ScanJob("job-7", ScanJobType.ACTIVE_SCAN, Map.of(), Instant.now(), 1, "owner-a", null);
            job.beginLaunch(new ScanJob.LaunchAttempt("attempt-7", "controller", Instant.now(), 0));
            job.markRunning("7");
            job.markTrackingLost();
            live.store.upsertAll(List.of(job));
            live.queue.setClientWorkspaceResolver(new ClientWorkspaceResolver(new ApiKeyProperties()));
            live.queue.setScanJobAccessBoundary(ignored -> true);
            RequestIdentityHolder.set("operator-b", "workspace-b");

            assertThatThrownBy(() -> live.queue.confirmTrackingLostStopped("job-7", "attempt-7", 0, "operator-b", "Execution ended"))
                    .isInstanceOf(IllegalArgumentException.class).hasMessage("No scan job found for ID: job-7");
            assertThat(live.job("job-7").getStatus()).isEqualTo(ScanJobStatus.TRACKING_LOST);
        }
    }

    // Run the same admission scenario through both real stores.
    static void assertConfirmingScan7ReleasesOneSlot(ScanJobQueueService queue, ScanJobQueueService competingQueue,
                                                    ScanJobStore store) throws Exception {
        Instant now = Instant.now();
        for (int id = 7; id <= 10; id++) {
            ScanJobType type = id == 10 ? ScanJobType.SPIDER_SCAN : ScanJobType.ACTIVE_SCAN;
            ScanJob held = new ScanJob("job-" + id, type, Map.of(), now, 1);
            held.beginLaunch(new ScanJob.LaunchAttempt("attempt-" + id, "controller", now, 0));
            held.markRunning(Integer.toString(id));
            held.updateProgress(42);
            held.markTrackingLost();
            store.upsertAll(List.of(held));
        }
        store.admitQueuedJob(new ScanJob("waiting-active", ScanJobType.ACTIVE_SCAN, Map.of(), now, 1));
        store.admitQueuedJob(new ScanJob("another-active", ScanJobType.ACTIVE_SCAN, Map.of(), now, 1));
        store.admitQueuedJob(new ScanJob("waiting-spider", ScanJobType.SPIDER_SCAN, Map.of(), now, 1));

        assertThat(queue.getScanJobStatus("job-7"))
                .contains("Status: TRACKING_LOST", "Last known progress: 42%", "Launch Attempt ID: attempt-7", "Reconciliation Version: 0");
        String reason = "Verified the original execution ended";
        assertThatThrownBy(() -> queue.confirmTrackingLostStopped("job-7", "attempt-8", 0, "operator", reason))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> queue.confirmTrackingLostStopped("job-7", "attempt-7", 1, "operator", reason))
                .isInstanceOf(IllegalStateException.class);
        assertThat(store.claimQueuedJobs("worker", now, now.plusSeconds(60), 3, 1)).isEmpty();

        // Two requests may present the same valid receipt; only one can retire it.
        var ready = new CountDownLatch(2);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> tryConfirmingScan7(queue, reason, ready));
            var second = executor.submit(() -> tryConfirmingScan7(competingQueue, reason, ready));
            assertThat(List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(true, false);
        }
        ScanJob confirmed = store.loadStrict("job-7").orElseThrow();
        assertThat(confirmed.getLaunchAttempt().resolutionVersion()).isEqualTo(1);
        assertThat(confirmed.getLaunchAttempt().stopConfirmation()).isEqualTo(new ScanJob.StopConfirmation("operator", reason));
        assertThat(confirmed.getCompletedAt()).isNotNull();
        assertThat(store.claimQueuedJobs("worker", now, now.plusSeconds(60), 3, 1))
                .extracting(ScanJob::getId).containsExactly("waiting-active");
        assertThatThrownBy(() -> queue.confirmTrackingLostStopped("job-7", "attempt-7", 0, "operator", reason))
                .isInstanceOf(IllegalStateException.class);
        assertThat(store.claimQueuedJobs("other-worker", now, now.plusSeconds(60), 3, 1)).isEmpty();
        assertThat(store.countByStatus(ScanJobStatus.TRACKING_LOST)).isEqualTo(3);
    }

    private static boolean tryConfirmingScan7(ScanJobQueueService queue, String reason, CountDownLatch ready) throws Exception {
        ready.countDown();
        assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
        try {
            assertThat(queue.confirmTrackingLostStopped("job-7", "attempt-7", 0, "operator", reason))
                    .contains("Status: CANCELLED", "Final scan result: unknown");
            return true;
        } catch (IllegalStateException rejected) {
            assertThat(rejected.getMessage()).containsAnyOf("Only a TRACKING_LOST job", "reconciliation version changed");
            return false;
        }
    }

    @ParameterizedTest
    @EnumSource(value = ScanJobType.class, mode = EnumSource.Mode.EXCLUDE, names = "AJAX_SPIDER")
    void missingAcknowledgedIdHoldsTheJobThroughCancellationAndRestart(ScanJobType type) throws Exception {
        AtomicInteger polls = new AtomicInteger();
        AtomicBoolean timeout = new AtomicBoolean(true);
        AtomicBoolean missingId = new AtomicBoolean();
        AtomicInteger progress = new AtomicInteger(7);
        StartReply accepted = launch -> {
            launch.accepted("42");
            return "42";
        };
        String id;
        String attemptId;
        try (Fixture live = fixture(() -> { }, accepted, scanId -> {
            polls.incrementAndGet();
            if (timeout.getAndSet(false)) throw new IllegalStateException("Timed out reading scan status");
            if (missingId.get()) {
                String code = type == ScanJobType.CLIENT_SPIDER ? "illegal_parameter" : "does_not_exist";
                throw new ScanTrackingLostException(scanId, new ClientApiException("Unknown scan", code, "scanId"));
            }
            return progress.get();
        })) {
            enqueue(live.queue, type, "original");
            id = live.onlyJob().getId();
            attemptId = live.job(id).getLaunchAttempt().id();
            live.queue.processQueueOnceForTesting();
            assertThat(live.job(id).getStatus()).isEqualTo(ScanJobStatus.RUNNING);
            assertThat(live.job(id).getLastError()).contains("Timed out");
            live.queue.processQueueOnceForTesting();
            assertThat(live.job(id).getLastKnownProgress()).isEqualTo(7);
            assertThat(live.job(id).getLastError()).isNull();
            assertThat(live.job(id).getZapScanId()).isEqualTo("42");
            missingId.set(true);
            assertThat(live.queue.cancelScanJob(id)).contains("Stop: unavailable");
            live.queue.processQueueOnceForTesting();
            ScanJob held = live.job(id);
            assertThat(held.getStatus()).isEqualTo(ScanJobStatus.TRACKING_LOST);
            assertThat(held.getClaimOwnerId()).isNull();
            assertThat(held.getCompletedAt()).isNull();
            assertThat(held.isCancellationPending()).isFalse();
            assertThat(held.isCancellationRequested()).isFalse();
            int observedPolls = polls.get();
            // A different scan can subsequently appear under the original number.
            missingId.set(false);
            progress.set(100);
            enqueue(live.queue, type, "next");
            live.queue.getScanJobStatus(id);
            live.queue.cancelScanJob(id);
            live.queue.processQueueOnceForTesting();
            assertThat(live.job(id).getStatus()).isEqualTo(ScanJobStatus.TRACKING_LOST);
            assertThat(live.otherJob(id).getStatus()).isEqualTo(ScanJobStatus.QUEUED);
            assertThat(live.nativeStarts).hasValue(1);
            assertThat(live.nativeStops).hasValue(0);
            assertThat(polls).hasValue(observedPolls);
        }
        int pollsBeforeRestart = polls.get();
        try (Fixture restarted = fixture(() -> { }, accepted, scanId -> {
            polls.incrementAndGet();
            return 100;
        })) {
            restarted.queue.processQueueOnceForTesting();
            restarted.queue.cancelScanJob(id);
            ScanJob held = restarted.job(id);
            assertThat(held.getStatus()).isEqualTo(ScanJobStatus.TRACKING_LOST);
            assertThat(held.getLastKnownProgress()).isEqualTo(7);
            assertThat(held.getZapScanId()).isEqualTo("42");
            assertThat(held.getLaunchAttempt().id()).isEqualTo(attemptId);
            assertThat(restarted.otherJob(id).getStatus()).isEqualTo(ScanJobStatus.QUEUED);
            assertThat(restarted.nativeStarts).hasValue(0);
            assertThat(restarted.nativeStops).hasValue(0);
            assertThat(polls).hasValue(pollsBeforeRestart);
        }
    }

    @ParameterizedTest
    @EnumSource(ScanJobType.class)
    void lostNativeReplyAndPublicCancellationRetainCapacityWithoutRedispatch(ScanJobType type) throws Exception {
        try (Fixture fixture = fixture(launch -> {
            throw new IllegalStateException("Fake native engine accepted the start, but its reply was lost");
        })) {
            String response = enqueue(fixture.queue, type, "first");
            ScanJob held = fixture.onlyJob();
            String id = held.getId();
            String attempt = held.getLaunchAttempt().id();
            assertThat(response).contains(id);
            assertThat(held.getType()).isEqualTo(type);
            assertThat(held.getStatus()).isEqualTo(ScanJobStatus.START_OUTCOME_UNKNOWN);
            assertThat(held.getZapScanId()).isNull();

            fixture.queue.cancelScanJob(id);
            ScanJob cancelledBeforeId = fixture.job(id);
            assertThat(cancelledBeforeId.getStatus()).isEqualTo(ScanJobStatus.START_OUTCOME_UNKNOWN);
            assertThat(cancelledBeforeId.isCancellationRequested()).isTrue();
            assertThat(cancelledBeforeId.getStatus().isTerminal()).isFalse();
            assertThat(fixture.nativeStops).hasValue(0);

            enqueue(fixture.queue, type, "follower");
            String followerId = fixture.otherJob(id).getId();
            fixture.expireAndLoseWorkerClaim(id);
            for (int cycle = 0; cycle < 3; cycle++) fixture.queue.processQueueOnceForTesting();

            assertThat(fixture.job(id).getStatus()).isEqualTo(ScanJobStatus.START_OUTCOME_UNKNOWN);
            assertThat(fixture.job(id).getLaunchAttempt().id()).isEqualTo(attempt);
            assertThat(fixture.job(id).getAttempts()).isEqualTo(1);
            assertThat(fixture.job(id).isCancellationRequested()).isTrue();
            assertThat(fixture.job(followerId).getStatus()).isEqualTo(ScanJobStatus.QUEUED);
            assertThat(fixture.nativeStarts).hasValue(1);
            assertThat(fixture.nativeStops).hasValue(0);
        }
    }

    @Test
    void unverifiedStopCannotArmRetriesAndOnlyTheCorrectMissingNumberLosesTracking() throws Exception {
        AtomicInteger statusCalls = new AtomicInteger();
        try (Fixture live = fixture(() -> { }, launch -> {
            launch.accepted("42");
            return "42";
        }, scanId -> {
            assertThat(scanId).isEqualTo("42");
            return switch (statusCalls.incrementAndGet()) {
                case 1 -> 42;
                case 2 -> throw new IllegalStateException("Status temporarily unavailable");
                case 3 -> throw new ScanTrackingLostException("43", new ClientApiException("Unknown scan", "does_not_exist", "scanId"));
                default -> throw new ScanTrackingLostException(scanId, new ClientApiException("Unknown scan", "does_not_exist", "scanId"));
            };
        })) {
            enqueue(live.queue, ScanJobType.SPIDER_SCAN, "original");
            String id = live.onlyJob().getId();
            for (int attempt = 0; attempt <= 3; attempt++) {
                assertThat(live.queue.cancelScanJob(id)).contains("Crawl Stop: unavailable");
                ScanJob pending = live.job(id);
                assertThat(pending.getStatus()).isEqualTo(ScanJobStatus.RUNNING);
                assertThat(pending.getCancelDeadlineAt()).isNull();
                assertThat(pending.isCancellationRequested()).isFalse();
                assertThat(live.nativeStops).hasValue(0);
                assertThat(statusCalls).hasValue(attempt);
                live.queue.processQueueOnceForTesting();
            }
            assertThat(live.job(id).getStatus()).isEqualTo(ScanJobStatus.TRACKING_LOST);
            live.queue.cancelScanJob(id);
            live.queue.getScanJobStatus(id);
            live.queue.processQueueOnceForTesting();
            assertThat(live.nativeStops).hasValue(0);
            assertThat(statusCalls).hasValue(4);
            assertThat(live.nativeStarts).hasValue(1);
        }
    }

    @ParameterizedTest
    @EnumSource(ScanJobType.class)
    void cancellationBeforeIdSurvivesClaimLossAndLateIdWithoutPrematureRelease(ScanJobType type) throws Exception {
        CountDownLatch nativeStartEntered = new CountDownLatch(1);
        CountDownLatch releaseReply = new CountDownLatch(1);
        String nativeId = "native-" + type.name().toLowerCase(java.util.Locale.ROOT);
        try (Fixture fixture = fixture(launch -> {
            nativeStartEntered.countDown();
            if (!releaseReply.await(3, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Fake native reply was not released by the test");
            }
            launch.accepted(nativeId);
            return nativeId;
        }); var caller = Executors.newSingleThreadExecutor()) {
            var submission = caller.submit(() -> enqueue(fixture.queue, type, "first"));
            try {
                assertThat(nativeStartEntered.await(2, TimeUnit.SECONDS)).isTrue();
                ScanJob starting = fixture.onlyJob();
                String id = starting.getId();
                String attempt = starting.getLaunchAttempt().id();
                assertThat(starting.getStatus()).isEqualTo(ScanJobStatus.STARTING);

                fixture.queue.cancelScanJob(id);
                assertThat(fixture.job(id).isCancellationRequested()).isTrue();
                assertThat(fixture.job(id).getZapScanId()).isNull();
                assertThat(fixture.job(id).getStatus().isTerminal()).isFalse();
                enqueue(fixture.queue, type, "follower");
                String followerId = fixture.otherJob(id).getId();
                fixture.expireAndLoseWorkerClaim(id);
                for (int cycle = 0; cycle < 2; cycle++) fixture.queue.processQueueOnceForTesting();
                assertThat(fixture.job(followerId).getStatus()).isEqualTo(ScanJobStatus.QUEUED);
                assertThat(fixture.nativeStarts).hasValue(1);
                assertThat(fixture.nativeStops).hasValue(0);

                releaseReply.countDown();
                assertThat(submission.get(3, TimeUnit.SECONDS)).contains(id);
                ScanJob adopted = fixture.job(id);
                assertThat(adopted.getStatus()).isEqualTo(ScanJobStatus.RUNNING);
                assertThat(adopted.getZapScanId()).isEqualTo(nativeId);
                assertThat(adopted.getLaunchAttempt().id()).isEqualTo(attempt);
                assertThat(adopted.isCancellationRequested()).isTrue();
                assertThat(adopted.getAttempts()).isEqualTo(1);
                assertThat(fixture.nativeStarts).hasValue(1);
                assertThat(fixture.nativeStops).hasValue(0);

                // A late number by itself cannot turn a pending request into authority to stop.
                fixture.queue.processQueueOnceForTesting();
                if (type != ScanJobType.AJAX_SPIDER) {
                    assertThat(fixture.job(id).getStatus()).isEqualTo(ScanJobStatus.TRACKING_LOST);
                    assertThat(fixture.job(id).isCancellationPending()).isFalse();
                    assertThat(fixture.job(id).isCancellationRequested()).isTrue();
                    fixture.nativeTerminated.set(true);
                    assertThat(fixture.queue.cancelScanJob(id)).contains("Stop: unavailable");
                    fixture.queue.processQueueOnceForTesting();
                    assertThat(fixture.nativeStops).hasValue(0);
                    assertThat(fixture.job(id).getStatus()).isEqualTo(ScanJobStatus.TRACKING_LOST);
                    assertThat(fixture.job(followerId).getStatus()).isEqualTo(ScanJobStatus.QUEUED);
                    assertThat(fixture.nativeStarts).hasValue(1);
                    return;
                }
                // AJAX retains its separate lifecycle gate and native termination check.
                assertThat(fixture.nativeStops.get()).isGreaterThan(0);
                assertThat(fixture.job(id).getStatus()).isEqualTo(ScanJobStatus.RUNNING);
                assertThat(fixture.job(id).isCancellationRequested()).isTrue();
                assertThat(fixture.job(followerId).getStatus()).isEqualTo(ScanJobStatus.QUEUED);
                assertThat(fixture.nativeStarts).hasValue(1);

                fixture.nativeTerminated.set(true);
                fixture.queue.cancelScanJob(id);
                assertThat(fixture.job(id).getStatus()).isEqualTo(ScanJobStatus.CANCELLED);
                await().atMost(3, TimeUnit.SECONDS).untilAsserted(() ->
                        assertThat(fixture.job(followerId).getStatus()).isEqualTo(ScanJobStatus.RUNNING));
                assertThat(fixture.nativeStarts).hasValue(2);
            } finally {
                releaseReply.countDown();
            }
        }
    }

    @Test
    void concurrentQueueActivityDoesNotMisclassifyOwnPreflightClaimAsLegacyLaunch() throws Exception {
        CountDownLatch preflightEntered = new CountDownLatch(1);
        CountDownLatch releasePreflight = new CountDownLatch(1);
        try (Fixture fixture = fixture(() -> {
            preflightEntered.countDown();
            if (!releasePreflight.await(3, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Fake preflight was not released by the test");
            }
        }, launch -> {
            launch.accepted("native-configured");
            return "native-configured";
        }); var caller = Executors.newSingleThreadExecutor()) {
            var submission = caller.submit(() -> enqueue(fixture.queue, ScanJobType.ACTIVE_SCAN, "first"));
            try {
                assertThat(preflightEntered.await(2, TimeUnit.SECONDS)).isTrue();
                ScanJob configuring = fixture.onlyJob();
                String id = configuring.getId();
                assertThat(configuring.getStatus()).isEqualTo(ScanJobStatus.QUEUED);
                assertThat(configuring.hasLiveClaim(Instant.now())).isTrue();
                assertThat(configuring.getLaunchAttempt()).isNull();
                assertThat(fixture.nativeStarts).hasValue(0);

                assertThat(fixture.queue.getScanJobStatus(id)).contains(id);
                enqueue(fixture.queue, ScanJobType.ACTIVE_SCAN, "follower");
                String followerId = fixture.otherJob(id).getId();
                fixture.queue.processQueueOnceForTesting();

                assertThat(fixture.job(id).getStatus()).isEqualTo(ScanJobStatus.QUEUED);
                assertThat(fixture.job(id).getLaunchAttempt()).isNull();
                assertThat(fixture.job(followerId).getStatus()).isEqualTo(ScanJobStatus.QUEUED);
                assertThat(fixture.nativeStarts).hasValue(0);
                assertThat(fixture.nativeStops).hasValue(0);

                releasePreflight.countDown();
                assertThat(submission.get(3, TimeUnit.SECONDS)).contains(id);
                assertThat(fixture.job(id).getStatus()).isEqualTo(ScanJobStatus.RUNNING);
                assertThat(fixture.job(id).getZapScanId()).isEqualTo("native-configured");
                assertThat(fixture.job(id).getLaunchAttempt()).isNotNull();
                assertThat(fixture.job(id).getAttempts()).isEqualTo(1);
                assertThat(fixture.job(followerId).getStatus()).isEqualTo(ScanJobStatus.QUEUED);
                assertThat(fixture.nativeStarts).hasValue(1);
                assertThat(fixture.nativeStops).hasValue(0);
            } finally {
                releasePreflight.countDown();
            }
        }
    }

    private static String enqueue(ScanJobQueueService queue, ScanJobType type, String key) {
        return switch (type) {
            case ACTIVE_SCAN -> queue.queueActiveScan(TARGET, "true", null, key);
            case ACTIVE_SCAN_AS_USER -> queue.queueActiveScanAsUser("context-1", "user-1", TARGET,
                    "true", null, key);
            case SPIDER_SCAN -> queue.queueSpiderScan(TARGET, key);
            case SPIDER_SCAN_AS_USER -> queue.queueSpiderScanAsUser("context-1", "user-1", TARGET,
                    "10", "true", "false", key);
            case AJAX_SPIDER -> queue.queueAjaxSpiderScan(TARGET, key);
            case CLIENT_SPIDER -> queue.queueClientSpiderScan(TARGET, 4, key);
        };
    }

    private Fixture fixture(StartReply reply) throws Exception {
        return fixture(() -> { }, reply);
    }

    private Fixture fixture(StartPreflight preflight, StartReply reply) throws Exception {
        return fixture(preflight, reply, null);
    }

    private Fixture fixture(StartPreflight preflight, StartReply reply, ToIntFunction<String> progress) throws Exception {
        PostgresScanJobStore store = sharedStore;
        AtomicInteger starts = new AtomicInteger();
        AtomicInteger stops = new AtomicInteger();
        AtomicBoolean terminated = new AtomicBoolean();
        Answer<Object> nativeBoundary = invocation -> {
            Object[] arguments = invocation.getArguments();
            if (arguments.length > 0 && arguments[arguments.length - 1] instanceof NativeScanLaunch launch) {
                preflight.prepare();
                launch.beforeDispatch();
                starts.incrementAndGet();
                return reply.receive(launch);
            }
            String method = invocation.getMethod().getName();
            if (method.equals("stopActiveScanJob") || method.equals("stopSpiderScanJob")
                    || method.equals("stopClientSpiderJob") || method.equals("stopAjaxSpiderJob")) {
                stops.incrementAndGet();
                return null;
            }
            if (method.equals("getActiveScanProgressPercent") || method.equals("getSpiderScanProgressPercent")
                    || method.equals("getClientSpiderProgressPercent")) {
                if (progress != null) return progress.applyAsInt(invocation.getArgument(0));
                return terminated.get() ? 100 : 0;
            }
            if (method.equals("isAjaxSpiderRunning")) return !terminated.get();
            return Answers.RETURNS_DEFAULTS.answer(invocation);
        };
        ScanLimitProperties limits = new ScanLimitProperties();
        limits.setMaxConcurrentActiveScans(1);
        limits.setMaxConcurrentSpiderScans(1);
        ScanJobQueueService queue = new ScanJobQueueService(mock(ActiveScanService.class, nativeBoundary),
                mock(SpiderScanService.class, nativeBoundary), mock(AjaxSpiderService.class, nativeBoundary),
                mock(ClientSpiderService.class, nativeBoundary), mock(UrlValidationService.class), limits,
                new ScanJobQueueService.RetryPolicy(3, 0, 0, 1),
                new ScanJobQueueService.RetryPolicy(3, 0, 0, 1), false, store,
                new SingleNodeQueueLeadershipCoordinator());
        ScanJobLaunchSafety safety = new ScanJobLaunchSafety(store, mock(ScanJobRouting.class));
        queue.configureLaunchSafety(safety);
        return new Fixture(queue, store, safety, starts, stops, terminated);
    }

    @FunctionalInterface
    private interface StartPreflight {
        void prepare() throws Exception;
    }

    @FunctionalInterface
    private interface StartReply {
        String receive(NativeScanLaunch launch) throws Exception;
    }

    private record Fixture(ScanJobQueueService queue, PostgresScanJobStore store, ScanJobLaunchSafety safety,
                           AtomicInteger nativeStarts, AtomicInteger nativeStops,
                           AtomicBoolean nativeTerminated) implements AutoCloseable {
        ScanJob onlyJob() {
            assertThat(store.list()).hasSize(1);
            return store.list().getFirst();
        }

        ScanJob job(String id) {
            return store.load(id).orElseThrow();
        }

        ScanJob otherJob(String id) {
            List<ScanJob> others = store.list().stream().filter(job -> !job.getId().equals(id)).toList();
            assertThat(others).hasSize(1);
            return others.getFirst();
        }

        void expireAndLoseWorkerClaim(String id) {
            ScanJob job = job(id);
            store.updateLaunchAttempt(id, job.getLaunchAttempt().id(), job.getLaunchAttempt().resolutionVersion(), current -> {
                Instant past = Instant.now().minusSeconds(60);
                current.claim("departed-worker", past, past);
                return current;
            }).orElseThrow();
        }

        @Override
        public void close() throws Exception {
            queue.shutdownExecutor();
            safety.close();
        }
    }
}
