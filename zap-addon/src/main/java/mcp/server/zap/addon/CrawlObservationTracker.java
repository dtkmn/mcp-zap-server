package mcp.server.zap.addon;

import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import mcp.server.zap.addon.ObservationSample.EngineState;

/**
 * Asynchronous progress publisher with exact-run cancellation inside the ZAP JVM.
 *
 * Design guarantees:
 * - Sampling ({@code mcpzap-observation-sampler}) and DB delivery ({@code mcpzap-observation-writer})
 *   run on separate single-threaded daemon executors so blocked DB I/O never blocks sampling or crawlStart.
 * - HTTP/Client Spider runs bind exact native scan objects via {@link NumericScanHandle} and never
 *   re-query numeric IDs without verifying object/controller identity.
 * - AJAX Spider publishes truthful lifecycle observations solely from {@link AjaxRunAttribution};
 *   unsafe global counters (such as global {@code numberOfResults}) are never read.
 * - Shared admission across numeric and AJAX crawls is serialized atomically against {@link #MAX_TRACKED_RUNS}.
 * - Aggregate DB work per flush is bounded by {@link #MAX_FLUSH_BUDGET_MS}, {@link #MAX_WRITES_PER_FLUSH},
 *   fair round-robin cursor advancement by visited slots, and shared sink-level exponential backoff.
 * - All tracker retirement paths also retire any bound {@link AjaxRunAttribution.AjaxRunHandle}.
 * - A binding failure after ZAP accepts work must preserve the receipt for reconciliation.
 */
final class CrawlObservationTracker implements AutoCloseable {

    static final int MAX_TRACKED_RUNS = 64;
    static final int MAX_TERMINAL_PENDING = 32;
    static final int MAX_TERMINAL_RETRIES = 10;
    static final Duration TERMINAL_RETRY_TTL = Duration.ofMinutes(5);
    static final long MAX_BACKOFF_MS = 30_000L;
    static final long MAX_FLUSH_BUDGET_MS = 3_000L;
    static final int MAX_WRITES_PER_FLUSH = 16;
    private static final long WARN_LOG_INTERVAL_MS = 30_000L;
    private static final Logger LOGGER = Logger.getLogger(CrawlObservationTracker.class.getName());

    /** The tracker owns this sink from startup until shutdown. */
    @FunctionalInterface
    interface ObservationSink extends AutoCloseable {
        /** True only if this observation was accepted and committed. */
        boolean write(ObservationSample sample) throws SQLException;

        default boolean publishProbe(String instanceId, String sessionId, String challenge) throws SQLException {
            return false;
        }

        default void interruptPreviousBoot(String instanceId) throws SQLException {}

        @Override
        default void close() {}
    }

    private final String instanceId;
    private final ObservationSink sink;
    private final NumericScanHandle.Binder numericBinder;
    private final AjaxRunAttribution ajaxAttribution;
    private final Clock clock;
    private final long pollIntervalMs;
    private final long maxFlushBudgetMs;
    private final int maxWritesPerFlush;
    private final ScheduledExecutorService samplerExecutor;
    private final ScheduledExecutorService writerExecutor;
    private final ConcurrentHashMap<String, TrackedRun> runs = new ConcurrentHashMap<>();
    private final Object admissionLock = new Object();
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicBoolean flushScheduled = new AtomicBoolean(false);
    private final AtomicInteger roundRobinCursor = new AtomicInteger(0);
    private final Object sinkBackoffLock = new Object();
    private int sharedConsecutiveFailures;
    private Instant sharedNextRetryAt;
    private volatile long lastWarnMillis;

    private static final class TrackedRun {
        private final Object lock = new Object();
        final String sessionId;
        final BooleanSupplier sessionActive;
        final String observationRunId;
        final String component;
        final String nativeScanId;
        final NumericScanHandle numericHandle;
        final AjaxRunAttribution.AjaxRunHandle ajaxHandle;
        final boolean preserveReport;

        long nextSeq = 1L;
        Instant lastSourceObservedAt;
        Integer lastProgress;
        ObservationSample pendingSample;
        long lastFlushedSeq;
        boolean stopAttempted;
        boolean stopAccepted;
        boolean terminal;
        Instant terminalSince;
        int terminalFlushAttempts;

        TrackedRun(String sessionId, BooleanSupplier sessionActive, String observationRunId,
                   String component, String nativeScanId,
                   NumericScanHandle numericHandle, AjaxRunAttribution.AjaxRunHandle ajaxHandle,
                   boolean preserveReport) {
            this.sessionId = sessionId;
            this.sessionActive = sessionActive;
            this.observationRunId = observationRunId;
            this.component = component;
            this.nativeScanId = nativeScanId;
            this.numericHandle = numericHandle;
            this.ajaxHandle = ajaxHandle;
            this.preserveReport = preserveReport;
        }
    }

    CrawlObservationTracker(String instanceId,
                            ObservationSink sink,
                            NumericScanHandle.Binder numericBinder,
                            AjaxRunAttribution ajaxAttribution,
                            long pollIntervalMs) {
        this(instanceId, sink, numericBinder, ajaxAttribution, Clock.systemUTC(),
                pollIntervalMs, MAX_FLUSH_BUDGET_MS, MAX_WRITES_PER_FLUSH, true);
    }

    CrawlObservationTracker(String instanceId,
                            ObservationSink sink,
                            NumericScanHandle.Binder numericBinder,
                            AjaxRunAttribution ajaxAttribution,
                            Clock clock,
                            long pollIntervalMs,
                            long maxFlushBudgetMs,
                            int maxWritesPerFlush,
                            boolean startSchedulers) {
        this.instanceId = Objects.requireNonNull(instanceId, "instanceId");
        this.sink = Objects.requireNonNull(sink, "sink");
        this.numericBinder = Objects.requireNonNull(numericBinder, "numericBinder");
        this.ajaxAttribution = Objects.requireNonNull(ajaxAttribution, "ajaxAttribution");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.pollIntervalMs = Math.max(ObservationPostgresConfig.MIN_POLL_INTERVAL_MS, pollIntervalMs);
        this.maxFlushBudgetMs = Math.max(100L, maxFlushBudgetMs);
        this.maxWritesPerFlush = Math.max(1, maxWritesPerFlush);
        if (startSchedulers) {
            this.samplerExecutor = Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "mcpzap-observation-sampler");
                thread.setDaemon(true);
                return thread;
            });
            this.writerExecutor = Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "mcpzap-observation-writer");
                thread.setDaemon(true);
                return thread;
            });
            boolean started = false;
            try {
                samplerExecutor.scheduleWithFixedDelay(
                        this::sampleAllSafe, this.pollIntervalMs, this.pollIntervalMs, TimeUnit.MILLISECONDS);
                writerExecutor.scheduleWithFixedDelay(
                        this::flushPendingSafe, this.pollIntervalMs, this.pollIntervalMs, TimeUnit.MILLISECONDS);
                // The first call may precede writer grants, or miss a still-locked final write.
                writerExecutor.scheduleWithFixedDelay(
                        this::interruptPreviousBootSafe, this.pollIntervalMs, MAX_BACKOFF_MS, TimeUnit.MILLISECONDS);
                started = true;
            } finally {
                if (!started) close();
            }
        } else {
            this.samplerExecutor = null;
            this.writerExecutor = null;
        }
    }

    AjaxRunAttribution ajaxAttribution() {
        return ajaxAttribution;
    }

    void interruptPreviousBootSafe() {
        if (closed.get()) return;
        try {
            sink.interruptPreviousBoot(instanceId);
        } catch (SQLException | RuntimeException failure) {
            logThrottledWarning("Previous boot observation recovery deferred", failure);
        }
    }

    /** Check the current identity on both sides of the write without locking registration or sampling. */
    boolean publishProbe(String expectedInstance, String sessionId, String challenge, BooleanSupplier sessionActive) {
        if (closed.get() || runs.size() >= MAX_TRACKED_RUNS
                || !instanceId.equals(expectedInstance) || !sessionActive.getAsBoolean()) return false;
        try {
            ObservationSample.requireUuid(instanceId, "instanceId");
            ObservationSample.requireUuid(sessionId, "sessionId");
            ObservationSample.requireUuid(challenge, "challenge");
            return sink.publishProbe(instanceId, sessionId, challenge)
                    && !closed.get() && runs.size() < MAX_TRACKED_RUNS && sessionActive.getAsBoolean();
        } catch (SQLException | RuntimeException failure) {
            // JDBC exceptions can contain credentials and connection details.
            logThrottledWarning("Observation writer probe failed", failure);
            return false;
        }
    }

    /**
     * Return the bound run ID or null. If registration fails, the caller can still return
     * the accepted receipt so MCP holds the job instead of submitting the work again.
     */
    static String bindAcceptedRun(CrawlObservationTracker tracker,
                                  String component,
                                  String sessionId,
                                  BooleanSupplier sessionActive,
                                  CrawlStartReceipt receipt,
                                  AjaxRunAttribution.AjaxRunHandle ajaxHandle,
                                  boolean preserveReport) {
        if (tracker == null || !sessionActive.getAsBoolean()) {
            if (ajaxHandle != null) {
                ajaxHandle.abort();
            }
            return null;
        }
        try {
            if ("ajaxSpider".equals(component)) {
                if (ajaxHandle != null && ajaxHandle.awaitStarted(AjaxRunAttribution.DEFAULT_START_AWAIT_MS)) {
                    return tracker.registerAjaxCrawl(ajaxHandle, sessionActive);
                }
                if (ajaxHandle != null) {
                    ajaxHandle.abort();
                }
                return null;
            }
            if (receipt.scanId() != null) {
                return tracker.registerNumericCrawl(sessionId, sessionActive, component, receipt.scanId(), preserveReport);
            }
            return null;
        } catch (RuntimeException failure) {
            if (ajaxHandle != null) {
                ajaxHandle.abort();
            }
            tracker.logThrottledWarning(
                    "Observation binding failed after acceptance; omitting observationRunId", failure);
            return null;
        }
    }

    String registerNumericCrawl(String sessionId, BooleanSupplier sessionActive, String component, String nativeScanId) {
        return registerNumericCrawl(sessionId, sessionActive, component, nativeScanId, false);
    }

    /**
     * Bind the exact accepted numeric scan object and enqueue its initial observation.
     * A null result preserves the acceptance receipt without claiming a verified binding.
     */
    String registerNumericCrawl(String sessionId, BooleanSupplier sessionActive,
                                String component, String nativeScanId, boolean preserveReport) {
        try {
            if (closed.get() || !sessionActive.getAsBoolean()) {
                return null;
            }
            NumericScanHandle handle = numericBinder.bind(component, nativeScanId);
            if (handle == null) {
                return null;
            }
            NumericScanHandle.Snapshot initial = handle.poll();
            if (initial == null || !initial.valid()) {
                return null;
            }
            String runId = UUID.randomUUID().toString();
            TrackedRun run = new TrackedRun(sessionId, sessionActive, runId, component, nativeScanId, handle, null,
                    preserveReport);
            synchronized (run.lock) {
                applyNumericSnapshotLocked(run, initial);
            }
            synchronized (admissionLock) {
                if (closed.get() || !sessionActive.getAsBoolean()) {
                    return null;
                }
                evictExpiredOrExcessTerminalRuns();
                if (runs.size() >= MAX_TRACKED_RUNS) {
                    return null;
                }
                runs.put(runId, run);
                evictExpiredOrExcessTerminalRuns();
            }
            requestImmediateFlush();
            return runId;
        } catch (RuntimeException failure) {
            logThrottledWarning("Numeric observation registration failed; omitting observationRunId", failure);
            return null;
        }
    }

    /**
     * Register an AJAX Spider crawl ONLY after exact worker-thread/event provenance and same-session OK.
     * Return no binding and abort the handle on any rejection path.
     */
    String registerAjaxCrawl(AjaxRunAttribution.AjaxRunHandle handle, BooleanSupplier sessionActive) {
        if (handle == null) {
            return null;
        }
        try {
            if (closed.get() || !sessionActive.getAsBoolean()) {
                handle.abort();
                return null;
            }
            String runId = handle.observationRunId();
            TrackedRun run = new TrackedRun(handle.sessionId(), sessionActive, runId, "ajaxSpider", null, null, handle,
                    false);
            synchronized (run.lock) {
                recordSampleLocked(run, EngineState.RUNNING, null);
            }
            synchronized (admissionLock) {
                if (closed.get() || !sessionActive.getAsBoolean()) {
                    handle.abort();
                    return null;
                }
                evictExpiredOrExcessTerminalRuns();
                if (runs.size() >= MAX_TRACKED_RUNS) {
                    handle.abort();
                    return null;
                }
                runs.put(runId, run);
            }
            if (!handle.acknowledge(stopped -> onAjaxRunStopped(run))) {
                retireRun(run);
                return null;
            }
            requestImmediateFlush();
            return runId;
        } catch (RuntimeException failure) {
            handle.abort();
            logThrottledWarning("AJAX observation registration failed; omitting observationRunId", failure);
            return null;
        }
    }

    private void onAjaxRunStopped(TrackedRun run) {
        synchronized (run.lock) {
            if (!run.terminal && run.sessionActive.getAsBoolean()) {
                run.terminal = true;
                run.terminalSince = clock.instant();
                recordSampleLocked(run, EngineState.STOPPED_OUTCOME_UNKNOWN, null);
            }
        }
        evictExpiredOrExcessTerminalRuns();
        requestImmediateFlush();
    }

    /** The same run monitor serializes stop, repeat requests, and terminal sampling. */
    boolean requestCrawlStop(String expectedInstance, String sessionId, String observationRunId,
                             String component, String nativeScanId) {
        if (!instanceId.equals(expectedInstance) || observationRunId == null
                || !("spider".equals(component) || "clientSpider".equals(component) || "ascan".equals(component))) {
            return false;
        }
        TrackedRun run = runs.get(observationRunId);
        if (run == null || !run.sessionId.equals(sessionId) || !run.component.equals(component)
                || !run.nativeScanId.equals(nativeScanId)) {
            return false;
        }
        synchronized (run.lock) {
            if (closed.get() || runs.get(observationRunId) != run || run.terminal || run.stopAttempted
                    || !run.sessionActive.getAsBoolean()) {
                return false;
            }
            // A missing acknowledgement can follow a real stop. Never deliver it twice.
            run.stopAttempted = true;
            run.stopAccepted = run.numericHandle.requestStop();
            return run.stopAccepted;
        }
    }

    void invalidateSession(String sessionId) {
        if (sessionId == null) {
            return;
        }
        ajaxAttribution.abortSession(sessionId);
        for (TrackedRun run : runs.values()) {
            if (sessionId.equals(run.sessionId)) {
                retireRun(run);
            }
        }
    }

    int trackedRunCount() {
        return runs.size();
    }

    int terminalPendingCount() {
        int count = 0;
        for (TrackedRun run : runs.values()) {
            synchronized (run.lock) {
                if (run.terminal) {
                    count++;
                }
            }
        }
        return count;
    }

    ObservationSample latestSampleForTest(String observationRunId) {
        TrackedRun run = runs.get(observationRunId);
        if (run == null) {
            return null;
        }
        synchronized (run.lock) {
            return run.pendingSample;
        }
    }

    /** Retire a run from tracker state AND retire its bound AJAX attribution handle if any. */
    private void retireRun(TrackedRun run) {
        runs.remove(run.observationRunId, run);
        if (run.ajaxHandle != null) {
            run.ajaxHandle.abort();
        }
    }

    /** Coalesced async wake-up on the dedicated writer thread; never blocks caller or sampler. */
    private void requestImmediateFlush() {
        if (writerExecutor != null && !closed.get() && flushScheduled.compareAndSet(false, true)) {
            try {
                writerExecutor.execute(() -> {
                    flushScheduled.set(false);
                    flushPendingSafe();
                });
            } catch (RuntimeException ignored) {
                flushScheduled.set(false);
            }
        }
    }

    /** Pure in-memory sampling pass (ZERO DB I/O). Safe to call directly in unit tests. */
    void sampleAllSafe() {
        if (closed.get()) {
            return;
        }
        for (TrackedRun run : runs.values()) {
            try {
                sampleRun(run);
            } catch (RuntimeException failure) {
                logThrottledWarning("Observation sampling tick failed", failure);
            }
        }
        evictExpiredOrExcessTerminalRuns();
    }

    /**
     * Bounded aggregate DB flush pass with deterministic round-robin cursor advancement by visited slots
     * and shared sink-level exponential backoff.
     */
    int flushPendingSafe() {
        if (closed.get()) {
            return 0;
        }
        evictExpiredOrExcessTerminalRuns();
        Instant now = clock.instant();
        synchronized (sinkBackoffLock) {
            if (sharedNextRetryAt != null && now.isBefore(sharedNextRetryAt)) {
                return 0;
            }
        }

        List<TrackedRun> snapshot = new ArrayList<>(runs.values());
        int total = snapshot.size();
        if (total == 0) {
            return 0;
        }
        snapshot.sort(Comparator.comparing(r -> r.observationRunId));
        int startIndex = Math.floorMod(roundRobinCursor.get(), total);
        long startMillis = clock.millis();
        int writes = 0;
        int visited = 0;

        for (int offset = 0; offset < total; offset++) {
            if (closed.get() || writes >= maxWritesPerFlush) {
                break;
            }
            if (offset > 0 && (clock.millis() - startMillis) >= maxFlushBudgetMs) {
                break;
            }
            visited++;
            TrackedRun run = snapshot.get((startIndex + offset) % total);
            if (!run.sessionActive.getAsBoolean()) {
                retireRun(run);
                continue;
            }
            ObservationSample toWrite;
            synchronized (run.lock) {
                if (run.pendingSample == null || run.pendingSample.observedSeq() <= run.lastFlushedSeq) {
                    if (run.terminal) {
                        retireRun(run);
                    }
                    continue;
                }
                toWrite = run.pendingSample;
            }
            if (!run.sessionActive.getAsBoolean() || closed.get()) {
                retireRun(run);
                continue;
            }
            try {
                boolean committed = sink.write(toWrite);
                writes++;
                synchronized (sinkBackoffLock) {
                    sharedConsecutiveFailures = 0;
                    sharedNextRetryAt = null;
                }
                synchronized (run.lock) {
                    run.lastFlushedSeq = Math.max(run.lastFlushedSeq, toWrite.observedSeq());
                    if (run.terminal && run.pendingSample.observedSeq() <= run.lastFlushedSeq) {
                        retireRun(run);
                    }
                }
                if (committed && run.preserveReport && toWrite.engineState() == EngineState.FINISHED
                        && "ascan".equals(toWrite.component())
                        && run.numericHandle instanceof NumericScanHandle.Reportable bound) {
                    // A local reference keeps the original binding alive even after tracker retirement.
                    try {
                        if (!closed.get() && run.sessionActive.getAsBoolean()) {
                            bound.onCommittedFinish().accept(toWrite);
                        }
                    } catch (RuntimeException failure) {
                        logThrottledWarning("Unable to schedule completed report", failure);
                    }
                }
            } catch (SQLException | RuntimeException failure) {
                logThrottledWarning("Observation write to PostgreSQL failed; shared backoff engaged", failure);
                synchronized (sinkBackoffLock) {
                    sharedConsecutiveFailures++;
                    long backoffMs = Math.min(MAX_BACKOFF_MS,
                            pollIntervalMs * (1L << Math.min(4, sharedConsecutiveFailures - 1)));
                    sharedNextRetryAt = clock.instant().plusMillis(backoffMs);
                }
                synchronized (run.lock) {
                    if (run.terminal) {
                        run.terminalFlushAttempts++;
                        if (run.terminalFlushAttempts >= MAX_TERMINAL_RETRIES) {
                            retireRun(run);
                        }
                    }
                }
                break;
            }
        }
        roundRobinCursor.set((startIndex + Math.max(1, visited)) % total);
        evictExpiredOrExcessTerminalRuns();
        return writes;
    }

    /** Convenience method for synchronous unit tests (sample then flush). */
    void tickSafe() {
        sampleAllSafe();
        flushPendingSafe();
    }

    private void sampleRun(TrackedRun run) {
        if (!run.sessionActive.getAsBoolean()) {
            retireRun(run);
            return;
        }
        synchronized (run.lock) {
            if (run.terminal) {
                return;
            }
            if ("ajaxSpider".equals(run.component)) {
                sampleAjaxLocked(run);
            } else {
                sampleNumericLocked(run);
            }
        }
    }

    private void sampleNumericLocked(TrackedRun run) {
        NumericScanHandle.Snapshot snapshot;
        try {
            snapshot = run.numericHandle.poll();
        } catch (RuntimeException failure) {
            logThrottledWarning("Native numeric scan poll failed; marking observation unavailable", failure);
            snapshot = NumericScanHandle.Snapshot.invalid();
        }
        if (snapshot == null || !snapshot.valid()) {
            run.terminal = true;
            run.terminalSince = clock.instant();
            recordSampleLocked(run, EngineState.MISSING, run.lastProgress);
            return;
        }
        applyNumericSnapshotLocked(run, snapshot);
    }

    private void applyNumericSnapshotLocked(TrackedRun run, NumericScanHandle.Snapshot snapshot) {
        int bounded = Math.max(0, Math.min(100, snapshot.progressPercent()));
        if (run.lastProgress != null) {
            // Cleanup can drive the native percentage to 100 even when work was interrupted.
            if (run.stopAttempted && bounded == 100 && !snapshot.confirmedCompleted()) {
                bounded = run.lastProgress;
            }
            bounded = Math.max(run.lastProgress, bounded);
        }
        if (snapshot.stopped()) {
            run.terminal = true;
            run.terminalSince = clock.instant();
            boolean canConfirmFinished = !"clientSpider".equals(run.component)
                    && !"ajaxSpider".equals(run.component)
                    && snapshot.confirmedCompleted()
                    && bounded >= 100;
            EngineState terminalState = EngineState.STOPPED_OUTCOME_UNKNOWN;
            if (canConfirmFinished) {
                terminalState = EngineState.FINISHED;
            } else if ("spider".equals(run.component) && run.stopAccepted && !snapshot.confirmedCompleted()) {
                // Only HTTP Spider can attribute an explicit stop to this call via its synchronous event.
                terminalState = EngineState.CANCELLED;
            }
            recordSampleLocked(run, terminalState, bounded);
        } else {
            // Reserve 100% for a terminal observation, even if native progress gets there first.
            int runningProgress = bounded == 100 ? 99 : bounded;
            recordSampleLocked(run, EngineState.RUNNING, runningProgress);
        }
    }

    private void sampleAjaxLocked(TrackedRun run) {
        AjaxRunAttribution.AjaxRunHandle handle = run.ajaxHandle;
        if (handle == null || handle.isAborted()) {
            retireRun(run);
            return;
        }
        if (!handle.isRunning()) {
            run.terminal = true;
            run.terminalSince = clock.instant();
            recordSampleLocked(run, EngineState.STOPPED_OUTCOME_UNKNOWN, null);
            return;
        }
        recordSampleLocked(run, EngineState.RUNNING, null);
    }

    private void recordSampleLocked(TrackedRun run, EngineState state, Integer progress) {
        Instant now = clock.instant();
        if (run.lastSourceObservedAt != null && now.isBefore(run.lastSourceObservedAt)) {
            now = run.lastSourceObservedAt;
        }
        run.lastSourceObservedAt = now;
        if (progress != null) {
            run.lastProgress = progress;
        }
        long seq = run.nextSeq++;
        run.pendingSample = new ObservationSample(
                instanceId,
                run.sessionId,
                run.observationRunId,
                run.component,
                run.nativeScanId,
                state,
                progress,
                null,
                seq,
                now
        );
    }

    private void evictExpiredOrExcessTerminalRuns() {
        Instant now = clock.instant();
        List<TrackedRun> terminalPending = new ArrayList<>();
        for (TrackedRun run : runs.values()) {
            if (!run.sessionActive.getAsBoolean()) {
                retireRun(run);
                continue;
            }
            synchronized (run.lock) {
                if (!run.terminal) {
                    continue;
                }
                boolean flushed = run.pendingSample == null || run.pendingSample.observedSeq() <= run.lastFlushedSeq;
                boolean expired = run.terminalSince != null && now.isAfter(run.terminalSince.plus(TERMINAL_RETRY_TTL));
                boolean retriesExhausted = run.terminalFlushAttempts >= MAX_TERMINAL_RETRIES;
                if (flushed || expired || retriesExhausted) {
                    retireRun(run);
                } else {
                    terminalPending.add(run);
                }
            }
        }
        if (terminalPending.size() > MAX_TERMINAL_PENDING) {
            terminalPending.sort(Comparator.comparing(r -> {
                synchronized (r.lock) {
                    return r.terminalSince == null ? Instant.EPOCH : r.terminalSince;
                }
            }));
            int toDrop = terminalPending.size() - MAX_TERMINAL_PENDING;
            for (int i = 0; i < toDrop; i++) {
                retireRun(terminalPending.get(i));
            }
        }
    }

    private void logThrottledWarning(String message, Throwable failure) {
        long nowMs = clock.millis();
        if (nowMs - lastWarnMillis >= WARN_LOG_INTERVAL_MS) {
            lastWarnMillis = nowMs;
            LOGGER.log(Level.WARNING, "{0} ({1})", new Object[]{message, failure.getClass().getSimpleName()});
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        ajaxAttribution.abortAll();
        runs.clear();
        if (samplerExecutor != null) {
            samplerExecutor.shutdownNow();
        }
        if (writerExecutor != null) {
            writerExecutor.shutdownNow();
        }
        sink.close();
    }
}
