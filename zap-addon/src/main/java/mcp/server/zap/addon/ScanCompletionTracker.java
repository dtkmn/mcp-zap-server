package mcp.server.zap.addon;

import java.util.Map;
import java.util.WeakHashMap;
import java.util.function.Predicate;

/**
 * Per-session event-backed lifecycle tracker for native numeric ZAP scans (Active Scan and HTTP Spider).
 * Proves uninterrupted completion strictly from exact scan object identity and monotonic ZAP scan IDs,
 * and disqualifies runs interrupted by explicit stop events, recycled IDs, or Safe mode transitions.
 */
final class ScanCompletionTracker {

    private static final class Entry {
        boolean uninterrupted = true;
        boolean completed;
    }

    private final Map<Object, Entry> entries = new WeakHashMap<>();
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
            entry.completed = false;
        }
    }

    synchronized void onStopped(Object scan) {
        if (!active || scan == null) {
            return;
        }
        Entry entry = entries.computeIfAbsent(scan, ignored -> new Entry());
        entry.uninterrupted = false;
        entry.completed = false;
    }

    synchronized void onCompleted(Object scan) {
        if (!active || scan == null) {
            return;
        }
        Entry entry = entries.get(scan);
        if (entry != null && entry.uninterrupted) {
            entry.completed = true;
        }
    }

    synchronized void onSafeMode(Predicate<Object> alreadyFinished) {
        if (!active) {
            return;
        }
        for (Map.Entry<Object, Entry> pair : entries.entrySet()) {
            Object scan = pair.getKey();
            Entry entry = pair.getValue();
            if (scan == null || entry == null || entry.completed) {
                continue;
            }
            if (alreadyFinished != null && alreadyFinished.test(scan)) {
                continue;
            }
            entry.uninterrupted = false;
            entry.completed = false;
        }
    }

    synchronized boolean isUninterrupted(Object scan) {
        if (!active || scan == null) {
            return false;
        }
        Entry entry = entries.get(scan);
        return entry != null && entry.uninterrupted;
    }

    synchronized boolean isCompletedUninterrupted(Object scan) {
        if (!active || scan == null) {
            return false;
        }
        Entry entry = entries.get(scan);
        return entry != null && entry.uninterrupted && entry.completed;
    }

    synchronized void invalidate() {
        active = false;
        entries.clear();
    }
}
