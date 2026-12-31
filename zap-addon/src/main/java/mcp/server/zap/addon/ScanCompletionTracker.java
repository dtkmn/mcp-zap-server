package mcp.server.zap.addon;

import java.util.Map;
import java.util.WeakHashMap;

/**
 * Per-session event-backed lifecycle tracker for native numeric ZAP scans (Active Scan and HTTP Spider).
 * Proves uninterrupted completion strictly from exact scan object identity and monotonic ZAP scan IDs,
 * and disqualifies runs interrupted by explicit stop events, recycled IDs, or Safe mode transitions.
 */
final class ScanCompletionTracker {

    enum Completion { NONE, BEFORE_PROGRESS, COMPLETE }

    private static final class Entry {
        boolean uninterrupted = true;
        Completion completion = Completion.NONE;
    }

    private final Map<Object, Entry> entries = new WeakHashMap<>();
    private final ThreadLocal<Object> requestedStop = new ThreadLocal<>();
    private int lastId = -1;
    private boolean active = true;

    synchronized void onStarted(Object scan, int scanId) {
        if (!active || scan == null) {
            return;
        }
        if (scanId > lastId) {
            lastId = scanId;
            entries.computeIfAbsent(scan, ignored -> new Entry());
        } else {
            Entry entry = entries.computeIfAbsent(scan, ignored -> new Entry());
            entry.uninterrupted = false;
            entry.completion = Completion.NONE;
        }
    }

    // HTTP Spider can publish scan.completed inside stopScan(). Only scan.stopped on
    // this invocation's thread and for this very object proves the stop won the race.
    boolean requestStop(Object scan, Runnable stop) {
        if (requestedStop.get() != null || !isUninterrupted(scan) || isCompletedUninterrupted(scan)) {
            return false;
        }
        requestedStop.set(scan);
        try {
            stop.run();
            return requestedStop.get() == null;
        } catch (RuntimeException uncertain) {
            // ZAP can throw after setting the stop flag and before publishing scan.stopped.
            // A later scan.completed cannot then prove an uninterrupted run.
            synchronized (this) {
                entries.remove(scan);
            }
            throw uncertain;
        } finally {
            requestedStop.remove();
        }
    }

    synchronized void onStopped(Object scan) {
        if (!active || scan == null) {
            return;
        }
        if (requestedStop.get() == scan) {
            requestedStop.remove();
        }
        Entry entry = entries.computeIfAbsent(scan, ignored -> new Entry());
        entry.uninterrupted = false;
        entry.completion = Completion.NONE;
    }

    void onCompleted(Object scan) {
        onCompleted(scan, Completion.COMPLETE);
    }

    void onSpiderCompleted(Object scan, int progress) {
        // HTTP Spider's no-seed exit emits completion *before* publishing any progress.
        // Its generic completion event does not carry the unsuccessful outcome.
        onCompleted(scan, progress == 0 ? Completion.BEFORE_PROGRESS : Completion.COMPLETE);
    }

    private synchronized void onCompleted(Object scan, Completion completion) {
        if (!active || scan == null) {
            return;
        }
        Entry entry = entries.get(scan);
        if (entry != null && entry.uninterrupted && entry.completion == Completion.NONE) {
            entry.completion = completion;
        }
    }

    synchronized void onSafeMode() {
        if (!active) {
            return;
        }
        for (Entry entry : entries.values()) {
            if (entry.completion == Completion.NONE) {
                entry.uninterrupted = false;
            }
        }
    }

    synchronized boolean isUninterrupted(Object scan) {
        if (!active || scan == null) {
            return false;
        }
        Entry entry = entries.get(scan);
        return entry != null && entry.uninterrupted;
    }

    boolean isCompletedUninterrupted(Object scan) {
        return completionOf(scan) != Completion.NONE;
    }

    synchronized Completion completionOf(Object scan) {
        if (!active || scan == null) {
            return Completion.NONE;
        }
        Entry entry = entries.get(scan);
        return entry != null && entry.uninterrupted ? entry.completion : Completion.NONE;
    }

    synchronized void invalidate() {
        active = false;
        entries.clear();
    }
}
