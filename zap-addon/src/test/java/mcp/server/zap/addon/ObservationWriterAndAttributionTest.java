package mcp.server.zap.addon;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.lang.reflect.Proxy;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import mcp.server.zap.addon.ObservationSample.EngineState;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ObservationWriterAndAttributionTest {
    private static final String INSTANCE_ID = "66a3079e-2efd-4864-8d84-f387ee595bc6";
    private static final String SESSION_ID = "9a53656c-e6cd-4a31-863f-79064cb1f6bd";

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        MutableClock(Instant start) {
            this.current = new AtomicReference<>(start);
        }

        void advance(Duration delta) {
            current.updateAndGet(t -> t.plus(delta));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }

    @Test
    void observationConfigIsDisabledByDefaultUsesFixedTableAndValidatesInputs() {
        assertEquals("scan_engine_observations", ObservationPostgresConfig.OBSERVATION_TABLE);
        assertTrue(ObservationPostgresConfig.fromMap(Map.of()).isEmpty());
        assertTrue(ObservationPostgresConfig.fromMap(Map.of(
                ObservationPostgresConfig.ENV_URL, "   "
        )).isEmpty());
        assertTrue(ObservationPostgresConfig.fromMap(Map.of(
                ObservationPostgresConfig.ENV_URL, "jdbc:sqlite:/tmp/test.db"
        )).isEmpty());

        var clampedLow = ObservationPostgresConfig.fromMap(Map.of(
                ObservationPostgresConfig.ENV_URL, "jdbc:postgresql://127.0.0.1:5432/zap",
                ObservationPostgresConfig.ENV_USERNAME, "mcp_zap_observer",
                ObservationPostgresConfig.ENV_PASSWORD, "secret",
                ObservationPostgresConfig.ENV_POLL_INTERVAL_MS, "10"
        )).orElseThrow();
        assertEquals(ObservationPostgresConfig.MIN_POLL_INTERVAL_MS, clampedLow.pollIntervalMs());
        assertEquals("mcp_zap_observer", clampedLow.username());

        var clampedHigh = ObservationPostgresConfig.fromMap(Map.of(
                ObservationPostgresConfig.ENV_URL, "jdbc:postgresql://127.0.0.1:5432/zap",
                ObservationPostgresConfig.ENV_POLL_INTERVAL_MS, "999999"
        )).orElseThrow();
        assertEquals(ObservationPostgresConfig.MAX_POLL_INTERVAL_MS, clampedHigh.pollIntervalMs());

        var badPollFallback = ObservationPostgresConfig.fromMap(Map.of(
                ObservationPostgresConfig.ENV_URL, "jdbc:postgresql://127.0.0.1:5432/zap",
                ObservationPostgresConfig.ENV_POLL_INTERVAL_MS, "not-a-number"
        )).orElseThrow();
        assertEquals(ObservationPostgresConfig.DEFAULT_POLL_INTERVAL_MS, badPollFallback.pollIntervalMs());
    }

    @Test
    void observationSampleEnforcesComponentAndMonotonicInvariants() {
        String runId = UUID.randomUUID().toString();
        Instant now = Instant.parse("2026-12-20T12:00:00Z");

        assertThrows(IllegalArgumentException.class, () -> new ObservationSample(
                INSTANCE_ID, SESSION_ID, runId, "ajaxSpider", "0", EngineState.RUNNING, null, null, 1, now));
        assertThrows(IllegalArgumentException.class, () -> new ObservationSample(
                INSTANCE_ID, SESSION_ID, runId, "ajaxSpider", null, EngineState.RUNNING, 50, null, 1, now));
        assertThrows(IllegalArgumentException.class, () -> new ObservationSample(
                INSTANCE_ID, SESSION_ID, runId, "spider", null, EngineState.RUNNING, 50, null, 1, now));
        assertThrows(IllegalArgumentException.class, () -> new ObservationSample(
                INSTANCE_ID, SESSION_ID, runId, "ascan", null, EngineState.RUNNING, 50, null, 1, now));
        assertThrows(IllegalArgumentException.class, () -> new ObservationSample(
                INSTANCE_ID, SESSION_ID, runId, "passiveScan", "1", EngineState.RUNNING, 50, null, 1, now));
        assertThrows(IllegalArgumentException.class, () -> new ObservationSample(
                INSTANCE_ID, SESSION_ID, runId, "ajaxSpider", null, EngineState.FINISHED, null, null, 1, now));
        var activeSample = new ObservationSample(
                INSTANCE_ID, SESSION_ID, runId, "ascan", "1", EngineState.FINISHED, 100, null, 1, now);
        assertEquals("ascan", activeSample.component());
        assertEquals(EngineState.FINISHED, activeSample.engineState());
        assertThrows(IllegalArgumentException.class, () -> new ObservationSample(
                "not-a-uuid", SESSION_ID, runId, "spider", "1", EngineState.RUNNING, 50, null, 1, now));
        assertThrows(IllegalArgumentException.class, () -> new ObservationSample(
                INSTANCE_ID, SESSION_ID, runId, "spider", "1", EngineState.RUNNING, 101, null, 1, now));
        assertThrows(IllegalArgumentException.class, () -> new ObservationSample(
                INSTANCE_ID, SESSION_ID, runId, "ajaxSpider", null, EngineState.RUNNING, null, -1, 1, now));
        assertThrows(IllegalArgumentException.class, () -> new ObservationSample(
                INSTANCE_ID, SESSION_ID, runId, "spider", "1", EngineState.RUNNING, 10, null, 0, now));
    }

    @Test
    void clientSpiderStopPreservesReportedProgressWithoutClaimingCompletion() {
        String runId = UUID.randomUUID().toString();
        for (int progress : List.of(42, 100)) {
            var stopped = new ObservationSample(
                    INSTANCE_ID, SESSION_ID, runId, "clientSpider", "3",
                    EngineState.STOPPED_OUTCOME_UNKNOWN, progress, null, 1, Instant.EPOCH);
            assertEquals(EngineState.STOPPED_OUTCOME_UNKNOWN, stopped.engineState());
            assertEquals(progress, stopped.progressPercent());
            assertThrows(IllegalArgumentException.class, () -> new ObservationSample(
                    INSTANCE_ID, SESSION_ID, runId, "clientSpider", "3",
                    EngineState.FINISHED, progress, null, 1, Instant.EPOCH));
        }
    }

    @Test
    void ajaxAttributionProvesWorkerThreadProvenanceOneUseCaptureAndGrandchildIsolation() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-20T12:00:00Z"));
        AjaxRunAttribution attribution = new AjaxRunAttribution(clock, Duration.ofSeconds(5));
        AtomicBoolean sessionActive = new AtomicBoolean(true);

        CountDownLatch allowStop = new CountDownLatch(1);
        CountDownLatch grandchildChecked = new CountDownLatch(1);
        AtomicBoolean workerStarted = new AtomicBoolean(false);
        AtomicBoolean secondStartRejected = new AtomicBoolean(false);
        AtomicBoolean grandchildClaimed = new AtomicBoolean(true);
        AtomicBoolean wrongThreadStopRejected = new AtomicBoolean(false);
        AtomicInteger stopCallbacks = new AtomicInteger(0);

        AjaxRunAttribution.AjaxRunHandle handle = attribution.beginCapture(SESSION_ID, sessionActive::get);
        assertFalse(attribution.onScanStarted());
        handle.abort();
        handle = attribution.beginCapture(SESSION_ID, sessionActive::get);

        Thread worker;
        try {
            worker = new Thread(() -> {
                workerStarted.set(attribution.onScanStarted());
                secondStartRejected.set(!attribution.onScanStarted());

                Thread grandchild = new Thread(() -> {
                    grandchildClaimed.set(attribution.onScanStarted());
                    grandchildChecked.countDown();
                }, "ZAP-AjaxSpider-Grandchild");
                grandchild.start();
                try {
                    assertTrue(grandchildChecked.await(2, TimeUnit.SECONDS));
                    assertTrue(allowStop.await(2, TimeUnit.SECONDS));
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                } finally {
                    attribution.onScanStopped();
                }
            }, "ZAP-AjaxSpiderApi");
            worker.start();
        } finally {
            attribution.clearCallerBinding();
        }

        assertTrue(handle.awaitStarted(2000));
        assertTrue(grandchildChecked.await(2, TimeUnit.SECONDS));
        assertTrue(workerStarted.get());
        assertTrue(secondStartRejected.get());
        assertFalse(grandchildClaimed.get());
        assertTrue(handle.acknowledge(h -> stopCallbacks.incrementAndGet()));
        assertTrue(handle.isRunning());

        Thread outsider = new Thread(() -> wrongThreadStopRejected.set(!attribution.onScanStopped()));
        outsider.start();
        outsider.join(2000);
        assertTrue(wrongThreadStopRejected.get());
        assertTrue(handle.isRunning());
        assertEquals(0, stopCallbacks.get());

        allowStop.countDown();
        worker.join(2000);
        assertTrue(handle.isStopped());
        assertFalse(handle.isRunning());
        assertEquals(1, stopCallbacks.get());
        assertEquals(0, attribution.activeHandleCount());
    }

    @Test
    void ajaxAttributionHandlesFastStopRaceExpirySessionAbortAndUnsupportedFailClosed() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-20T12:00:00Z"));
        AjaxRunAttribution attribution = new AjaxRunAttribution(clock, Duration.ofSeconds(2));

        AtomicInteger fastStopCalls = new AtomicInteger(0);
        AjaxRunAttribution.AjaxRunHandle fastHandle = attribution.beginCapture(SESSION_ID, () -> true);
        Thread fastWorker;
        try {
            fastWorker = new Thread(() -> {
                assertTrue(attribution.onScanStarted());
                assertTrue(attribution.onScanStopped());
            }, "ZAP-AjaxSpiderApi-Fast");
            fastWorker.start();
        } finally {
            attribution.clearCallerBinding();
        }
        fastWorker.join(2000);
        assertTrue(fastHandle.awaitStarted(500));
        assertTrue(fastHandle.acknowledge(h -> fastStopCalls.incrementAndGet()));
        assertEquals(1, fastStopCalls.get());

        AjaxRunAttribution.AjaxRunHandle unsupported = attribution.beginCapture(SESSION_ID, () -> true);
        attribution.clearCallerBinding();
        assertFalse(unsupported.awaitStarted(50));
        unsupported.abort();
        assertTrue(unsupported.isAborted());

        AjaxRunAttribution.AjaxRunHandle expiring = attribution.beginCapture(SESSION_ID, () -> true);
        AtomicBoolean lateClaim = new AtomicBoolean(true);
        Thread lateWorker;
        try {
            lateWorker = new Thread(() -> {
                clock.advance(Duration.ofSeconds(3));
                lateClaim.set(attribution.onScanStarted());
            });
            lateWorker.start();
        } finally {
            attribution.clearCallerBinding();
        }
        lateWorker.join(2000);
        assertFalse(lateClaim.get());
        assertEquals(0, attribution.activeHandleCount());

        String otherSession = UUID.randomUUID().toString();
        AjaxRunAttribution.AjaxRunHandle h1 = attribution.beginCapture(SESSION_ID, () -> true);
        attribution.clearCallerBinding();
        AjaxRunAttribution.AjaxRunHandle h2 = attribution.beginCapture(otherSession, () -> true);
        attribution.clearCallerBinding();
        attribution.abortSession(SESSION_ID);
        assertTrue(h1.isAborted());
        assertFalse(h2.isAborted());
        attribution.abortAll();
        assertTrue(h2.isAborted());
        assertEquals(0, attribution.activeHandleCount());
    }

    @Test
    void nativeObjectReplacementBecomesMissingNeverRecycledIdProgressAndFailClosedOnUnbound() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-20T12:00:00Z"));
        List<ObservationSample> written = new ArrayList<>();

        // Simulate controller slot holding a live scan object; replacing it with a new object under ID 7
        // MUST invalidate the bound handle rather than reading the replacement scan's progress (90%).
        record FakeScan(int progress, boolean stopped) {}
        AtomicReference<FakeScan> accepted = new AtomicReference<>(new FakeScan(15, false));
        AtomicReference<FakeScan> slot7 = new AtomicReference<>(accepted.get());

        NumericScanHandle.Binder binder = (component, scanId) -> {
            if ("missing".equals(scanId)) {
                return null; // Unbindable native object must fail closed.
            }
            FakeScan bound = slot7.get();
            return () -> {
                FakeScan current = slot7.get();
                if (current != bound) {
                    return NumericScanHandle.Snapshot.invalid();
                }
                return NumericScanHandle.Snapshot.active(current.stopped(), current.progress());
            };
        };

        try (CrawlObservationTracker tracker = new CrawlObservationTracker(
                INSTANCE_ID, written::add, binder,
                new AjaxRunAttribution(clock, Duration.ofSeconds(5)),
                clock, 2000L, 3000L, 16, false)) {

            assertNull(tracker.registerNumericCrawl(SESSION_ID, () -> true, "spider", "missing"));

            String runId = tracker.registerNumericCrawl(SESSION_ID, () -> true, "spider", "7");
            assertNotNull(runId);
            tracker.flushPendingSafe();
            assertEquals(1, written.size());
            assertEquals(EngineState.RUNNING, written.get(0).engineState());
            assertEquals(15, written.get(0).progressPercent());

            // Replace slot 7 with a BRAND-NEW scan object at 90% progress (recycled numeric ID!).
            clock.advance(Duration.ofSeconds(2));
            slot7.set(new FakeScan(90, false));
            tracker.tickSafe();

            assertEquals(2, written.size());
            assertEquals(EngineState.MISSING, written.get(1).engineState());
            assertEquals(15, written.get(1).progressPercent(), "Must never read replacement scan's 90% progress");
            assertEquals(0, tracker.trackedRunCount());
        }
    }

    @Test
    void trackerPublishesHttpClientAndAjaxTruthfullyWithoutGlobalAjaxCountsAndPreservesSourceTimestamp() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-20T12:00:00Z"));
        List<ObservationSample> written = new CopyOnWriteArrayList<>();
        AtomicBoolean dbDown = new AtomicBoolean(false);
        PostgresObservationWriter.ObservationSink sink = sample -> {
            if (dbDown.get()) {
                throw new SQLException("simulated DB outage");
            }
            written.add(sample);
        };
        AtomicReference<NumericScanHandle.Snapshot> spiderSnap =
                new AtomicReference<>(NumericScanHandle.Snapshot.active(false, 0));
        AtomicReference<NumericScanHandle.Snapshot> clientSnap =
                new AtomicReference<>(NumericScanHandle.Snapshot.active(false, 0));
        AtomicReference<NumericScanHandle.Snapshot> activeSnap =
                new AtomicReference<>(NumericScanHandle.Snapshot.active(false, 0));

        NumericScanHandle.Binder binder = (component, scanId) -> switch (component) {
            case "clientSpider" -> clientSnap::get;
            case "ascan" -> activeSnap::get;
            default -> spiderSnap::get;
        };
        AjaxRunAttribution attribution = new AjaxRunAttribution(clock, Duration.ofSeconds(5));
        AtomicBoolean sessionActive = new AtomicBoolean(true);

        try (CrawlObservationTracker tracker = new CrawlObservationTracker(
                INSTANCE_ID, sink, binder, attribution, clock, 2000L, 3000L, 16, false)) {

            // 1) HTTP Spider lifecycle + DB outage preserving original sourceObservedAt.
            String httpRunId = tracker.registerNumericCrawl(SESSION_ID, sessionActive::get, "spider", "7");
            assertNotNull(httpRunId);
            clock.advance(Duration.ofSeconds(2));
            spiderSnap.set(NumericScanHandle.Snapshot.active(false, 35));
            dbDown.set(true);
            tracker.tickSafe(); // Captured at T+2s, write fails, shared backoff = 2s.
            assertTrue(written.isEmpty());

            clock.advance(Duration.ofSeconds(1));
            spiderSnap.set(NumericScanHandle.Snapshot.active(true, 100, true));
            tracker.tickSafe(); // Terminal captured at T+3s, skipped during shared backoff.
            assertTrue(written.isEmpty());

            Instant terminalCapturedAt = Instant.parse("2026-12-20T12:00:03Z");
            clock.advance(Duration.ofSeconds(20));
            dbDown.set(false);
            tracker.tickSafe();

            assertEquals(1, written.size());
            ObservationSample flushedHttp = written.get(0);
            assertEquals(httpRunId, flushedHttp.observationRunId());
            assertEquals(EngineState.FINISHED, flushedHttp.engineState());
            assertEquals(100, flushedHttp.progressPercent());
            assertNull(flushedHttp.activityCount());
            assertEquals(terminalCapturedAt, flushedHttp.sourceObservedAt());
            assertEquals(0, tracker.trackedRunCount());

            // 2) HTTP Spider stopped without completion proof (even at 100% or < 100%) reports STOPPED_OUTCOME_UNKNOWN.
            written.clear();
            spiderSnap.set(NumericScanHandle.Snapshot.active(false, 42));
            assertNotNull(tracker.registerNumericCrawl(SESSION_ID, sessionActive::get, "spider", "8"));
            clock.advance(Duration.ofSeconds(2));
            spiderSnap.set(NumericScanHandle.Snapshot.active(true, 42, false));
            tracker.tickSafe();
            assertEquals(1, written.size());
            assertEquals(EngineState.STOPPED_OUTCOME_UNKNOWN, written.get(0).engineState());
            assertEquals(42, written.get(0).progressPercent());

            written.clear();
            spiderSnap.set(NumericScanHandle.Snapshot.active(false, 80));
            assertNotNull(tracker.registerNumericCrawl(SESSION_ID, sessionActive::get, "spider", "9"));
            clock.advance(Duration.ofSeconds(2));
            spiderSnap.set(NumericScanHandle.Snapshot.active(true, 100, false));
            tracker.tickSafe();
            assertEquals(1, written.size());
            assertEquals(EngineState.STOPPED_OUTCOME_UNKNOWN, written.get(0).engineState());
            assertEquals(100, written.get(0).progressPercent());

            // 2b) Active Scan lifecycle: confirmed uninterrupted completion -> FINISHED; interrupted -> STOPPED_OUTCOME_UNKNOWN.
            written.clear();
            activeSnap.set(NumericScanHandle.Snapshot.active(false, 15));
            String activeRunId = tracker.registerNumericCrawl(SESSION_ID, sessionActive::get, "ascan", "11");
            assertNotNull(activeRunId);
            clock.advance(Duration.ofSeconds(2));
            activeSnap.set(NumericScanHandle.Snapshot.active(true, 100, true));
            tracker.tickSafe();
            assertEquals(1, written.size());
            assertEquals(activeRunId, written.get(0).observationRunId());
            assertEquals("ascan", written.get(0).component());
            assertEquals(EngineState.FINISHED, written.get(0).engineState());
            assertEquals(100, written.get(0).progressPercent());

            written.clear();
            activeSnap.set(NumericScanHandle.Snapshot.active(false, 30));
            assertNotNull(tracker.registerNumericCrawl(SESSION_ID, sessionActive::get, "ascan", "12"));
            clock.advance(Duration.ofSeconds(2));
            activeSnap.set(NumericScanHandle.Snapshot.active(true, 100, false));
            tracker.tickSafe();
            assertEquals(1, written.size());
            assertEquals("ascan", written.get(0).component());
            assertEquals(EngineState.STOPPED_OUTCOME_UNKNOWN, written.get(0).engineState());
            assertEquals(100, written.get(0).progressPercent());

            // 3) Client Spider 100% stopped ALWAYS maps to STOPPED_OUTCOME_UNKNOWN (even if confirmedCompleted=true).
            written.clear();
            clientSnap.set(NumericScanHandle.Snapshot.active(false, 25));
            assertNotNull(tracker.registerNumericCrawl(SESSION_ID, sessionActive::get, "clientSpider", "3"));
            clock.advance(Duration.ofSeconds(2));
            clientSnap.set(NumericScanHandle.Snapshot.active(true, 100, true));
            tracker.tickSafe();
            assertEquals(1, written.size());
            assertEquals(EngineState.STOPPED_OUTCOME_UNKNOWN, written.get(0).engineState());
            assertEquals(100, written.get(0).progressPercent());

            // 4) AJAX Spider truthful lifecycle: BOTH progressPercent AND activityCount remain null!
            written.clear();
            CountDownLatch allowAjaxStop = new CountDownLatch(1);
            AjaxRunAttribution.AjaxRunHandle handle = attribution.beginCapture(SESSION_ID, sessionActive::get);
            Thread ajaxWorker;
            try {
                ajaxWorker = new Thread(() -> {
                    assertTrue(attribution.onScanStarted());
                    try {
                        allowAjaxStop.await(2, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    } finally {
                        attribution.onScanStopped();
                    }
                }, "ZAP-AjaxSpiderApi-Tracker");
                ajaxWorker.start();
            } finally {
                attribution.clearCallerBinding();
            }
            assertTrue(handle.awaitStarted(2000));
            String ajaxRunId = tracker.registerAjaxCrawl(handle, sessionActive::get);
            assertEquals(handle.observationRunId(), ajaxRunId);

            clock.advance(Duration.ofSeconds(2));
            tracker.tickSafe();
            assertEquals(1, written.size());
            assertEquals(EngineState.RUNNING, written.get(0).engineState());
            assertNull(written.get(0).nativeScanId());
            assertNull(written.get(0).progressPercent());
            assertNull(written.get(0).activityCount());

            allowAjaxStop.countDown();
            ajaxWorker.join(2000);
            clock.advance(Duration.ofSeconds(2));
            tracker.tickSafe();
            assertEquals(2, written.size());
            assertEquals(EngineState.STOPPED_OUTCOME_UNKNOWN, written.get(1).engineState());
            assertNull(written.get(1).progressPercent());
            assertNull(written.get(1).activityCount());
            assertEquals(0, tracker.trackedRunCount());
        }
    }

    @Test
    void samplingIsDecoupledFromBlockedDbIoWithSharedBackoffAggregateBudgetAndBoundedTerminalRetention() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-20T12:00:00Z"));
        AtomicInteger sinkAttempts = new AtomicInteger();
        AtomicBoolean failSink = new AtomicBoolean(true);
        CountDownLatch insideBlockedWrite = new CountDownLatch(1);
        CountDownLatch releaseBlockedWrite = new CountDownLatch(1);
        AtomicBoolean blockOnce = new AtomicBoolean(false);
        Set<String> flushedRunIds = new HashSet<>();

        PostgresObservationWriter.ObservationSink sink = sample -> {
            sinkAttempts.incrementAndGet();
            if (blockOnce.compareAndSet(true, false)) {
                insideBlockedWrite.countDown();
                try {
                    releaseBlockedWrite.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
            if (failSink.get()) {
                throw new SQLException("DB down");
            }
            flushedRunIds.add(sample.observationRunId());
        };

        AtomicInteger progressVal = new AtomicInteger(10);
        AtomicBoolean stoppedVal = new AtomicBoolean(false);
        NumericScanHandle.Binder binder = (c, id) -> () ->
                NumericScanHandle.Snapshot.active(stoppedVal.get(), progressVal.get());

        try (CrawlObservationTracker tracker = new CrawlObservationTracker(
                INSTANCE_ID, sink, binder,
                new AjaxRunAttribution(clock, Duration.ofSeconds(5)),
                clock, 2000L, 3000L, 2, false)) {

            // Register 4 runs; first DB failure MUST abort the entire batch after 1 write attempt (shared backoff!).
            List<String> runIds = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                runIds.add(tracker.registerNumericCrawl(SESSION_ID, () -> true, "spider", String.valueOf(i)));
            }
            assertEquals(0, tracker.flushPendingSafe());
            assertEquals(1, sinkAttempts.get(), "Shared backoff must stop flush batch after 1 DB failure, not 4");

            // Second immediate flush during backoff window makes 0 DB calls.
            assertEquals(0, tracker.flushPendingSafe());
            assertEquals(1, sinkAttempts.get());

            // Prove sampling runs completely independently while a writer thread is blocked in DB I/O!
            clock.advance(Duration.ofSeconds(3));
            failSink.set(false);
            blockOnce.set(true);
            Thread blockedWriter = new Thread(tracker::flushPendingSafe, "test-blocked-writer");
            blockedWriter.start();
            assertTrue(insideBlockedWrite.await(2, TimeUnit.SECONDS));

            // Advance progress and run pure in-memory sampling while writer is stuck in DB I/O.
            progressVal.set(60);
            clock.advance(Duration.ofSeconds(1));
            tracker.sampleAllSafe();
            ObservationSample latest = tracker.latestSampleForTest(runIds.get(0));
            assertNotNull(latest);
            assertEquals(60, latest.progressPercent());

            releaseBlockedWrite.countDown();
            blockedWriter.join(2000);

            // Max writes per flush (2) bounded the batch; next flush drains remaining runs cleanly.
            assertEquals(2, flushedRunIds.size());
            assertEquals(2, tracker.flushPendingSafe());
            assertEquals(4, flushedRunIds.size());

            // Transition and drain the 4 active runs cleanly before testing prolonged-outage terminal retention.
            stoppedVal.set(true);
            progressVal.set(100);
            clock.advance(Duration.ofSeconds(1));
            tracker.sampleAllSafe();
            assertEquals(2, tracker.flushPendingSafe());
            assertEquals(2, tracker.flushPendingSafe());
            assertEquals(0, tracker.trackedRunCount());

            // Verify bounded terminal retention (<= MAX_TERMINAL_PENDING = 32) during prolonged outage.
            failSink.set(true);
            for (int i = 10; i < 50; i++) {
                clock.advance(Duration.ofMillis(10));
                tracker.registerNumericCrawl(SESSION_ID, () -> true, "spider", String.valueOf(i));
            }
            assertEquals(CrawlObservationTracker.MAX_TERMINAL_PENDING, tracker.terminalPendingCount(),
                    "Terminal pending retention must stay bounded at <= 32");

            // Advance past TERMINAL_RETRY_TTL (5 minutes) -> all expired terminal runs evicted.
            clock.advance(CrawlObservationTracker.TERMINAL_RETRY_TTL.plusSeconds(1));
            tracker.sampleAllSafe();
            assertEquals(0, tracker.terminalPendingCount());
            assertEquals(0, tracker.trackedRunCount());
        }
    }

    @Test
    void sessionInvalidationStopsPublishingImmediately() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-20T12:00:00Z"));
        List<ObservationSample> written = new ArrayList<>();
        AtomicBoolean sessionActive = new AtomicBoolean(true);
        try (CrawlObservationTracker tracker = new CrawlObservationTracker(
                INSTANCE_ID,
                written::add,
                (c, id) -> () -> NumericScanHandle.Snapshot.active(false, 50),
                new AjaxRunAttribution(clock, Duration.ofSeconds(5)),
                clock, 2000L, 3000L, 16, false)) {
            assertNotNull(tracker.registerNumericCrawl(SESSION_ID, sessionActive::get, "spider", "1"));
            sessionActive.set(false);
            tracker.invalidateSession(SESSION_ID);
            tracker.tickSafe();
            assertTrue(written.isEmpty());
            assertEquals(0, tracker.trackedRunCount());
        }
    }

    @Test
    void postgresWriterSqlEnforcesFixedTableMonotonicityAndSetsTimeoutsWithoutTouchingScanJobs() throws Exception {
        String sql = PostgresObservationWriter.buildUpsertSql();
        assertTrue(sql.contains("INSERT INTO scan_engine_observations "));
        assertTrue(sql.contains("ON CONFLICT (instance_id, session_id, observation_run_id) DO UPDATE SET"));
        assertTrue(sql.contains("EXCLUDED.observed_seq > scan_engine_observations.observed_seq"));
        assertTrue(sql.contains("EXCLUDED.source_observed_at >= scan_engine_observations.source_observed_at"));
        assertTrue(sql.contains("scan_engine_observations.engine_state = 'RUNNING'"));
        assertTrue(sql.contains("EXCLUDED.progress_percent IS NOT NULL AND EXCLUDED.progress_percent >= scan_engine_observations.progress_percent"));
        assertTrue(sql.contains("EXCLUDED.activity_count IS NOT NULL AND EXCLUDED.activity_count >= scan_engine_observations.activity_count"));
        assertTrue(sql.contains("CURRENT_TIMESTAMP"));
        assertTrue(sql.contains("SESSION_USER"));
        assertFalse(sql.contains("scan_jobs"));

        AtomicReference<Properties> seenProps = new AtomicReference<>();
        AtomicInteger closedConnections = new AtomicInteger();
        AtomicInteger executeCalls = new AtomicInteger();
        AtomicBoolean failExecute = new AtomicBoolean(false);

        PreparedStatement ps = (PreparedStatement) Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[]{PreparedStatement.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "executeUpdate" -> {
                        executeCalls.incrementAndGet();
                        if (failExecute.get()) {
                            throw new SQLException("boom");
                        }
                        yield 1;
                    }
                    case "close" -> null;
                    default -> null;
                });

        Connection conn = (Connection) Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[]{Connection.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "isClosed" -> false;
                    case "setAutoCommit" -> null;
                    case "prepareStatement" -> ps;
                    case "close" -> {
                        closedConnections.incrementAndGet();
                        yield null;
                    }
                    default -> null;
                });

        var config = new ObservationPostgresConfig(
                "jdbc:postgresql://127.0.0.1:5432/zap", "mcp_zap_observer", "pw", 2000L);
        var sample = new ObservationSample(
                INSTANCE_ID, SESSION_ID, UUID.randomUUID().toString(), "spider", "1",
                EngineState.RUNNING, 25, null, 1L, Instant.parse("2026-12-20T12:00:00Z"));

        try (PostgresObservationWriter writer = new PostgresObservationWriter(config, (url, props) -> {
            seenProps.set(props);
            return conn;
        })) {
            writer.write(sample);
            assertEquals("2", seenProps.get().getProperty("connectTimeout"));
            assertEquals("2", seenProps.get().getProperty("socketTimeout"));
            assertEquals("2", seenProps.get().getProperty("loginTimeout"));
            assertEquals("mcpzap-observer", seenProps.get().getProperty("ApplicationName"));
            assertEquals(1, executeCalls.get());

            failExecute.set(true);
            assertThrows(SQLException.class, () -> writer.write(sample));
            assertEquals(1, closedConnections.get());
        }
    }

    @Test
    void bundledAddonLibsLoadPostgresDriverDirectlyInIsolatedClassLoader(@TempDir Path tempDir) throws Exception {
        String archivePath = System.getProperty("mcpzap.addon.archive");
        assertNotNull(archivePath, "mcpzap.addon.archive system property must be configured by Gradle");
        Path archive = Path.of(archivePath);
        assertTrue(Files.isRegularFile(archive), "Built add-on archive must exist: " + archive);

        List<URL> jarUrls = new ArrayList<>();
        try (ZipFile zip = new ZipFile(archive.toFile())) {
            for (String libName : List.of("libs/postgresql-42.7.15.jar", "libs/checker-qual-3.55.1.jar")) {
                ZipEntry entry = zip.getEntry(libName);
                assertNotNull(entry, "Missing bundled library in .zap archive: " + libName);
                Path extracted = tempDir.resolve(Path.of(libName).getFileName().toString());
                try (InputStream in = zip.getInputStream(entry)) {
                    Files.copy(in, extracted);
                }
                jarUrls.add(extracted.toUri().toURL());
            }
        }

        try (URLClassLoader isolated = new URLClassLoader(
                jarUrls.toArray(URL[]::new), ClassLoader.getPlatformClassLoader())) {
            Class<?> driverClass = Class.forName("org.postgresql.Driver", true, isolated);
            assertSame(isolated, driverClass.getClassLoader(),
                    "PostgreSQL driver must load from bundled add-on libs, not parent app classpath");
            java.sql.Driver driver = (java.sql.Driver) driverClass.getDeclaredConstructor().newInstance();
            assertTrue(driver.acceptsURL("jdbc:postgresql://127.0.0.1:5432/mcpzap"));
            assertFalse(driver.acceptsURL("jdbc:sqlite:/tmp/test.db"));
        }
    }

    @Test
    void fairRoundRobinCursorDeliversAll64ContinuouslyResampledRunsWithinFourPasses() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-20T12:00:00Z"));
        Set<String> deliveredRunIds = new HashSet<>();
        AtomicInteger progress = new AtomicInteger(10);

        try (CrawlObservationTracker tracker = new CrawlObservationTracker(
                INSTANCE_ID,
                sample -> deliveredRunIds.add(sample.observationRunId()),
                (c, id) -> () -> NumericScanHandle.Snapshot.active(false, progress.get()),
                new AjaxRunAttribution(clock, Duration.ofSeconds(5)),
                clock, 2000L, 3000L, CrawlObservationTracker.MAX_WRITES_PER_FLUSH, false)) {

            Set<String> allRuns = new HashSet<>();
            for (int i = 0; i < CrawlObservationTracker.MAX_TRACKED_RUNS; i++) {
                String runId = tracker.registerNumericCrawl(SESSION_ID, () -> true, "spider", String.valueOf(i));
                assertNotNull(runId);
                allRuns.add(runId);
            }
            assertEquals(64, allRuns.size());

            // Continuously resample ALL 64 runs before every single flush pass (16 writes/pass).
            for (int pass = 0; pass < 4; pass++) {
                clock.advance(Duration.ofSeconds(2));
                progress.incrementAndGet();
                tracker.sampleAllSafe();
                int wrote = tracker.flushPendingSafe();
                assertEquals(16, wrote, "Each pass should deliver a full 16-run slice");
            }
            assertEquals(allRuns, deliveredRunIds,
                    "All 64 continuously resampled runs must be delivered within 4 passes without starvation");
        }
    }

    @Test
    void concurrentNumericAndAjaxAdmissionNeverExceedsMaxTrackedRuns() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-20T12:00:00Z"));
        AjaxRunAttribution attribution = new AjaxRunAttribution(clock, Duration.ofSeconds(10));
        CountDownLatch releaseWorkers = new CountDownLatch(1);
        List<Thread> workers = new CopyOnWriteArrayList<>();

        // Pre-prepare 20 live AJAX handles whose workers are running.
        List<AjaxRunAttribution.AjaxRunHandle> ajaxHandles = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            AjaxRunAttribution.AjaxRunHandle h = attribution.beginCapture(SESSION_ID, () -> true);
            Thread w;
            try {
                w = new Thread(() -> {
                    attribution.onScanStarted();
                    try {
                        releaseWorkers.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    } finally {
                        attribution.onScanStopped();
                    }
                }, "ZAP-Ajax-Conc-" + i);
                w.start();
                workers.add(w);
            } finally {
                attribution.clearCallerBinding();
            }
            assertTrue(h.awaitStarted(2000));
            ajaxHandles.add(h);
        }

        // Pre-fill 44 numeric runs, then race 40 concurrent callers (20 numeric + 20 AJAX) for the remaining 20 slots!
        int totalCallers = 40;
        CyclicBarrier barrier = new CyclicBarrier(totalCallers);
        ExecutorService pool = Executors.newFixedThreadPool(totalCallers);
        AtomicInteger admittedNumeric = new AtomicInteger();
        AtomicInteger admittedAjax = new AtomicInteger();
        try (CrawlObservationTracker tracker = new CrawlObservationTracker(
                INSTANCE_ID,
                sample -> {},
                (c, id) -> () -> NumericScanHandle.Snapshot.active(false, 10),
                attribution,
                clock, 2000L, 3000L, 16, false)) {

            for (int i = 0; i < 44; i++) {
                assertNotNull(tracker.registerNumericCrawl(SESSION_ID, () -> true, "spider", String.valueOf(i)));
                admittedNumeric.incrementAndGet();
            }

            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                final int idx = i;
                futures.add(pool.submit(() -> {
                    try {
                        barrier.await(5, TimeUnit.SECONDS);
                    } catch (Exception ignored) {
                    }
                    if (tracker.registerNumericCrawl(SESSION_ID, () -> true, "spider", String.valueOf(100 + idx)) != null) {
                        admittedNumeric.incrementAndGet();
                    }
                }));
                final AjaxRunAttribution.AjaxRunHandle h = ajaxHandles.get(i);
                futures.add(pool.submit(() -> {
                    try {
                        barrier.await(5, TimeUnit.SECONDS);
                    } catch (Exception ignored) {
                    }
                    if (tracker.registerAjaxCrawl(h, () -> true) != null) {
                        admittedAjax.incrementAndGet();
                    }
                }));
            }
            for (Future<?> f : futures) {
                f.get(10, TimeUnit.SECONDS);
            }
            assertEquals(CrawlObservationTracker.MAX_TRACKED_RUNS, admittedNumeric.get() + admittedAjax.get());
            assertEquals(CrawlObservationTracker.MAX_TRACKED_RUNS, tracker.trackedRunCount());
            assertEquals(admittedAjax.get(), attribution.activeHandleCount(),
                    "Every rejected AJAX handle must be aborted and removed from attribution");
        } finally {
            releaseWorkers.countDown();
            for (Thread w : workers) {
                w.join(2000);
            }
            pool.shutdownNow();
        }
    }

    @Test
    void deadAjaxWorkerWithoutStopEventRetiresAttributionHandleOnFlushAndOnTtlEviction() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-20T12:00:00Z"));
        AjaxRunAttribution attribution = new AjaxRunAttribution(clock, Duration.ofSeconds(5));
        AtomicBoolean failDb = new AtomicBoolean(false);
        List<ObservationSample> written = new ArrayList<>();

        try (CrawlObservationTracker tracker = new CrawlObservationTracker(
                INSTANCE_ID,
                sample -> {
                    if (failDb.get()) throw new SQLException("outage");
                    written.add(sample);
                },
                (c, id) -> null,
                attribution,
                clock, 2000L, 3000L, 16, false)) {

            // Case 1: Worker dies WITHOUT calling onScanStopped(), then terminal sample flushes.
            AjaxRunAttribution.AjaxRunHandle h1 = attribution.beginCapture(SESSION_ID, () -> true);
            Thread deadWorker1;
            try {
                deadWorker1 = new Thread(() -> assertTrue(attribution.onScanStarted()), "ZAP-Ajax-Dead-1");
                deadWorker1.start();
            } finally {
                attribution.clearCallerBinding();
            }
            deadWorker1.join(2000);
            assertTrue(h1.awaitStarted(1000));
            assertNotNull(tracker.registerAjaxCrawl(h1, () -> true));
            assertEquals(1, attribution.activeHandleCount());

            clock.advance(Duration.ofSeconds(2));
            tracker.tickSafe();
            assertEquals(1, written.size());
            assertEquals(EngineState.STOPPED_OUTCOME_UNKNOWN, written.get(0).engineState());
            assertEquals(0, tracker.trackedRunCount());
            assertEquals(0, attribution.activeHandleCount(),
                    "Flushed dead-worker AJAX run must retire its STARTED handle from AjaxRunAttribution");

            // Case 2: Worker dies WITHOUT onScanStopped() during DB outage, then terminal TTL expires.
            failDb.set(true);
            AjaxRunAttribution.AjaxRunHandle h2 = attribution.beginCapture(SESSION_ID, () -> true);
            Thread deadWorker2;
            try {
                deadWorker2 = new Thread(() -> assertTrue(attribution.onScanStarted()), "ZAP-Ajax-Dead-2");
                deadWorker2.start();
            } finally {
                attribution.clearCallerBinding();
            }
            deadWorker2.join(2000);
            assertTrue(h2.awaitStarted(1000));
            assertNotNull(tracker.registerAjaxCrawl(h2, () -> true));
            assertEquals(1, attribution.activeHandleCount());

            clock.advance(Duration.ofSeconds(2));
            tracker.sampleAllSafe();
            assertEquals(1, tracker.terminalPendingCount());

            clock.advance(CrawlObservationTracker.TERMINAL_RETRY_TTL.plusSeconds(1));
            tracker.sampleAllSafe();
            assertEquals(0, tracker.trackedRunCount());
            assertEquals(0, attribution.activeHandleCount(),
                    "TTL-evicted dead-worker AJAX run must also retire its STARTED handle from AjaxRunAttribution");
        }
    }

    @Test
    void binderOrPollExceptionsAfterAcceptanceOmitObservationRunIdWithoutBreakingReceipt() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-20T12:00:00Z"));
        CrawlStartReceipt receipt = CrawlStartReceipt.capture(
                "spider", INSTANCE_ID, SESSION_ID, () -> true, () -> "7");

        // 1) Binder throws RuntimeException after acceptance -> omit observationRunId, preserve receipt.
        try (CrawlObservationTracker throwingBinderTracker = new CrawlObservationTracker(
                INSTANCE_ID,
                sample -> {},
                (c, id) -> {
                    throw new IllegalStateException("simulated ZAP extension error");
                },
                new AjaxRunAttribution(clock, Duration.ofSeconds(5)),
                clock, 2000L, 3000L, 16, false)) {
            String obsId = CrawlObservationTracker.attachOptionalObservation(
                    throwingBinderTracker, "spider", SESSION_ID, () -> true, receipt, null);
            assertNull(obsId);
            assertEquals("7", receipt.scanId());
            assertEquals(INSTANCE_ID, receipt.instanceId());
            assertEquals(SESSION_ID, receipt.sessionId());
            assertEquals(0, throwingBinderTracker.trackedRunCount());
        }

        // 2) Initial handle.poll() throws RuntimeException after acceptance -> omit observationRunId, preserve receipt.
        try (CrawlObservationTracker throwingPollTracker = new CrawlObservationTracker(
                INSTANCE_ID,
                sample -> {},
                (c, id) -> () -> {
                    throw new IllegalStateException("simulated native poll crash");
                },
                new AjaxRunAttribution(clock, Duration.ofSeconds(5)),
                clock, 2000L, 3000L, 16, false)) {
            String obsId = CrawlObservationTracker.attachOptionalObservation(
                    throwingPollTracker, "spider", SESSION_ID, () -> true, receipt, null);
            assertNull(obsId);
            assertEquals("7", receipt.scanId());
            assertEquals(0, throwingPollTracker.trackedRunCount());
        }
    }

    @Test
    void scanCompletionTrackerDistinguishesNaturalCompletionFromStopSafeModeAndRecycledIds() {
        ScanCompletionTracker tracker = new ScanCompletionTracker();
        Object natural = new Object();
        Object stopped = new Object();
        Object safeModeInterrupted = new Object();
        Object recycled = new Object();

        tracker.onStarted(natural, 1);
        assertTrue(tracker.isUninterrupted(natural));
        assertFalse(tracker.isCompletedUninterrupted(natural));
        tracker.onCompleted(natural);
        assertTrue(tracker.isCompletedUninterrupted(natural));

        tracker.onStarted(stopped, 2);
        tracker.onStopped(stopped);
        tracker.onCompleted(stopped);
        assertFalse(tracker.isUninterrupted(stopped));
        assertFalse(tracker.isCompletedUninterrupted(stopped));

        tracker.onStarted(safeModeInterrupted, 3);
        tracker.onSafeMode(null);
        tracker.onCompleted(safeModeInterrupted);
        assertFalse(tracker.isUninterrupted(safeModeInterrupted));
        assertFalse(tracker.isCompletedUninterrupted(safeModeInterrupted));
        assertTrue(tracker.isCompletedUninterrupted(natural),
                "Safe mode must not retroactively invalidate a scan that already completed");

        tracker.onStarted(recycled, 3);
        tracker.onCompleted(recycled);
        assertFalse(tracker.isUninterrupted(recycled), "Non-increasing scan IDs must not qualify");
        assertFalse(tracker.isCompletedUninterrupted(recycled));

        tracker.invalidate();
        assertFalse(tracker.isUninterrupted(natural));
        assertFalse(tracker.isCompletedUninterrupted(natural));
    }
}
