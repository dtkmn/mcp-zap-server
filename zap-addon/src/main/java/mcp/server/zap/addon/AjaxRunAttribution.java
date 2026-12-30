package mcp.server.zap.addon;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Proves AJAX Spider per-run provenance without relying on global status or scanId=0 events.
 *
 * ZAP's AjaxSpiderAPI.startScan() synchronously spawns {@code new Thread(spiderThread, "ZAP-AjaxSpiderApi")}
 * on the crawlStart API thread, and SpiderThread.run() synchronously publishes scan.started and scan.stopped
 * via publishSyncEvent() on that exact child thread. Binding a single-use, expiring handle via
 * InheritableThreadLocal strictly around delegate.handleApiAction() ensures:
 * - Only the spawned worker thread inherits a claimable handle (childValue returns null once claimed/expired/aborted).
 * - Only a single scan.started event on a non-caller thread can claim the handle (CAS PENDING -> STARTED).
 * - Only a scan.stopped event on that exact bound worker thread can stop the handle (CAS STARTED -> STOPPED).
 * - Unclaimed handles expire and abort cleanly; unsupported engines fail closed with no observationRunId.
 */
final class AjaxRunAttribution {
    static final String AJAX_EVENT_PUBLISHER = "org.zaproxy.zap.extension.spiderAjax.SpiderEventPublisher";
    static final Duration DEFAULT_CLAIM_TTL = Duration.ofSeconds(5);
    static final long DEFAULT_START_AWAIT_MS = 1500L;

    private final Clock clock;
    private final Duration claimTtl;
    private final ConcurrentHashMap<String, AjaxRunHandle> handles = new ConcurrentHashMap<>();
    private final InheritableThreadLocal<AjaxRunHandle> pendingRun;

    AjaxRunAttribution() {
        this(Clock.systemUTC(), DEFAULT_CLAIM_TTL);
    }

    AjaxRunAttribution(Clock clock, Duration claimTtl) {
        this.clock = Objects.requireNonNull(clock, "clock");
        this.claimTtl = Objects.requireNonNull(claimTtl, "claimTtl");
        this.pendingRun = new InheritableThreadLocal<>() {
            @Override
            protected AjaxRunHandle childValue(AjaxRunHandle parent) {
                // Only pass the handle to the immediate child created while still claimable;
                // grandchild threads spawned after scan.started never inherit it.
                return (parent != null && parent.isClaimable(clock.instant())) ? parent : null;
            }
        };
    }

    final class AjaxRunHandle {
        enum State { PENDING, STARTED, STOPPED, ABORTED }

        private final String observationRunId;
        private final String sessionId;
        private final BooleanSupplier sessionActive;
        private final Thread callerThread;
        private final Instant expiresAt;
        private final CountDownLatch startedLatch = new CountDownLatch(1);
        private final AtomicReference<State> state = new AtomicReference<>(State.PENDING);
        private final AtomicBoolean acknowledged = new AtomicBoolean(false);
        private final AtomicBoolean stopNotified = new AtomicBoolean(false);
        private final AtomicReference<Thread> workerThread = new AtomicReference<>();
        private final AtomicReference<Consumer<AjaxRunHandle>> stopCallback = new AtomicReference<>();

        private AjaxRunHandle(String observationRunId, String sessionId, BooleanSupplier sessionActive,
                              Thread callerThread, Instant expiresAt) {
            this.observationRunId = observationRunId;
            this.sessionId = sessionId;
            this.sessionActive = sessionActive;
            this.callerThread = callerThread;
            this.expiresAt = expiresAt;
        }

        String observationRunId() {
            return observationRunId;
        }

        String sessionId() {
            return sessionId;
        }

        boolean isClaimable(Instant now) {
            return state.get() == State.PENDING
                    && !now.isAfter(expiresAt)
                    && sessionActive.getAsBoolean();
        }

        boolean claimStarted(Thread worker, Instant now) {
            if (worker == null || worker == callerThread || now.isAfter(expiresAt) || !sessionActive.getAsBoolean()) {
                return false;
            }
            if (!state.compareAndSet(State.PENDING, State.STARTED)) {
                return false;
            }
            workerThread.set(worker);
            startedLatch.countDown();
            return true;
        }

        boolean awaitStarted(long timeoutMs) {
            try {
                if (timeoutMs > 0 && !startedLatch.await(timeoutMs, TimeUnit.MILLISECONDS)
                        && state.get() == State.PENDING) {
                    // A worker may have claimed the handle just before the timeout but not yet signalled.
                    return false;
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return false;
            }
            State current = state.get();
            return (current == State.STARTED || current == State.STOPPED)
                    && workerThread.get() != null
                    && sessionActive.getAsBoolean();
        }

        boolean acknowledge(Consumer<AjaxRunHandle> onStop) {
            State current = state.get();
            if ((current != State.STARTED && current != State.STOPPED)
                    || workerThread.get() == null
                    || !sessionActive.getAsBoolean()) {
                return false;
            }
            stopCallback.set(onStop);
            acknowledged.set(true);
            // Re-check in case scan.stopped raced before or during acknowledge().
            if (state.get() == State.STOPPED && onStop != null && stopNotified.compareAndSet(false, true)) {
                onStop.accept(this);
            }
            return true;
        }

        boolean isAcknowledged() {
            return acknowledged.get();
        }

        boolean isRunning() {
            Thread worker = workerThread.get();
            return state.get() == State.STARTED
                    && acknowledged.get()
                    && sessionActive.getAsBoolean()
                    && worker != null
                    && worker.isAlive();
        }

        boolean isBoundWorker(Thread thread) {
            return thread != null && thread == workerThread.get();
        }

        boolean isStopped() {
            return state.get() == State.STOPPED;
        }

        boolean isAborted() {
            return state.get() == State.ABORTED;
        }

        boolean markStopped(Thread worker) {
            if (worker == null || worker != workerThread.get()) {
                return false;
            }
            if (!state.compareAndSet(State.STARTED, State.STOPPED)) {
                return false;
            }
            handles.remove(observationRunId, this);
            return true;
        }

        void abort() {
            State prev = state.getAndSet(State.ABORTED);
            if (prev != State.ABORTED) {
                workerThread.set(null);
                stopCallback.set(null);
                startedLatch.countDown();
                handles.remove(observationRunId, this);
            }
        }
    }

    AjaxRunHandle beginCapture(String sessionId, BooleanSupplier sessionActive) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(sessionActive, "sessionActive");
        purgeExpired();
        String runId = UUID.randomUUID().toString();
        Instant expiresAt = clock.instant().plus(claimTtl);
        AjaxRunHandle handle = new AjaxRunHandle(runId, sessionId, sessionActive, Thread.currentThread(), expiresAt);
        handles.put(runId, handle);
        pendingRun.set(handle);
        return handle;
    }

    void clearCallerBinding() {
        pendingRun.remove();
    }

    boolean onScanStarted() {
        AjaxRunHandle handle = pendingRun.get();
        if (handle == null) {
            return false;
        }
        Thread current = Thread.currentThread();
        boolean claimed = handle.claimStarted(current, clock.instant());
        if (!claimed && !handle.isBoundWorker(current)) {
            // Do not keep an expired, aborted, or foreign handle on this thread.
            pendingRun.remove();
        }
        return claimed;
    }

    boolean onScanStopped() {
        AjaxRunHandle handle = pendingRun.get();
        pendingRun.remove();
        if (handle == null) {
            return false;
        }
        boolean stopped = handle.markStopped(Thread.currentThread());
        if (stopped && handle.isAcknowledged() && handle.stopNotified.compareAndSet(false, true)) {
            Consumer<AjaxRunHandle> callback = handle.stopCallback.get();
            if (callback != null) {
                callback.accept(handle);
            }
        }
        return stopped;
    }

    void abortSession(String sessionId) {
        if (sessionId == null) {
            return;
        }
        for (AjaxRunHandle handle : handles.values()) {
            if (sessionId.equals(handle.sessionId())) {
                handle.abort();
            }
        }
    }

    void abortAll() {
        for (AjaxRunHandle handle : handles.values()) {
            handle.abort();
        }
        handles.clear();
        pendingRun.remove();
    }

    int activeHandleCount() {
        purgeExpired();
        return handles.size();
    }

    private void purgeExpired() {
        Instant now = clock.instant();
        for (AjaxRunHandle handle : handles.values()) {
            if (handle.state.get() == AjaxRunHandle.State.PENDING && now.isAfter(handle.expiresAt)) {
                handle.abort();
            }
        }
    }
}
