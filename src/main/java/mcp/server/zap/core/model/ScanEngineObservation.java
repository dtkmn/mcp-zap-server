package mcp.server.zap.core.model;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** Read-only engine progress observation published independently by the ZAP companion add-on. */
public record ScanEngineObservation(
        UUID instanceId,
        UUID sessionId,
        UUID observationRunId,
        String component,
        String nativeScanId,
        EngineState engineState,
        Integer progressPercent,
        Integer activityCount,
        long observedSeq,
        Instant sourceObservedAt,
        Instant dbRecordedAt,
        String recordedByRole
) {
    public static final Duration DEFAULT_STALE_AFTER = Duration.ofSeconds(15);

    public enum EngineState {
        RUNNING(false),
        FINISHED(true),
        STOPPED_OUTCOME_UNKNOWN(true),
        INTERRUPTED(true),
        CANCELLED(true),
        MISSING(true);

        private final boolean terminal;

        EngineState(boolean terminal) {
            this.terminal = terminal;
        }

        public boolean isTerminal() {
            return terminal;
        }
    }

    public ScanEngineObservation {
        Objects.requireNonNull(instanceId, "instanceId");
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(observationRunId, "observationRunId");
        Objects.requireNonNull(component, "component");
        Objects.requireNonNull(engineState, "engineState");
        Objects.requireNonNull(sourceObservedAt, "sourceObservedAt");
        Objects.requireNonNull(dbRecordedAt, "dbRecordedAt");
        if (observedSeq <= 0) {
            throw new IllegalArgumentException("observedSeq must be positive");
        }
        if (progressPercent != null && (progressPercent < 0 || progressPercent > 100)) {
            throw new IllegalArgumentException("progressPercent must be between 0 and 100");
        }
        if (activityCount != null && activityCount < 0) {
            throw new IllegalArgumentException("activityCount must not be negative");
        }
        if (engineState == EngineState.CANCELLED && !"spider".equals(component)) {
            throw new IllegalArgumentException("Only a bound HTTP Spider crawl can confirm cancellation");
        }
        if (("clientSpider".equals(component) || "ajaxSpider".equals(component))
                && engineState == EngineState.FINISHED) {
            throw new IllegalArgumentException(component + " cannot assert confirmed FINISHED completion");
        }
    }

    public static String expectedComponent(ScanJobType type) {
        if (type == null) {
            return null;
        }
        return switch (type) {
            case SPIDER_SCAN, SPIDER_SCAN_AS_USER -> "spider";
            case CLIENT_SPIDER -> "clientSpider";
            case AJAX_SPIDER -> "ajaxSpider";
            case ACTIVE_SCAN, ACTIVE_SCAN_AS_USER -> "ascan";
        };
    }

    public boolean isTerminal() {
        return engineState.isTerminal();
    }

    public boolean isVerifiedStopFor(ScanJob job, Instant now) {
        return engineState == EngineState.STOPPED_OUTCOME_UNKNOWN && matches(job) && !hasFutureTimestamp(now);
    }

    /** Require exact instance, session, observationRunId, component, and native scan ID agreement. */
    public boolean matches(ScanJob job) {
        if (job == null) {
            return false;
        }
        ScanJob.LaunchAttempt attempt = job.getLaunchAttempt();
        if (attempt == null || attempt.acceptanceOrigin() == null) {
            return false;
        }
        ScanJob.AcceptanceOrigin origin = attempt.acceptanceOrigin();
        if (origin.observationRunId() == null
                || !origin.observationRunId().equals(observationRunId)
                || !origin.instanceId().equals(instanceId)
                || !origin.sessionId().equals(sessionId)) {
            return false;
        }
        String expected = expectedComponent(job.getType());
        if (expected == null || !expected.equals(component)) {
            return false;
        }
        if ("ajaxSpider".equals(component)) {
            return nativeScanId == null && progressPercent == null;
        }
        return nativeScanId != null && nativeScanId.equals(job.getZapScanId());
    }

    /**
     * True if either the source sample timestamp or the database arrival timestamp lies in the future
     * relative to {@code now}. Future-dated samples are invalid and must never assert current RUNNING.
     */
    public boolean hasFutureTimestamp(Instant now) {
        Instant reference = now == null ? Instant.now() : now;
        return sourceObservedAt.isAfter(reference) || dbRecordedAt.isAfter(reference);
    }

    /**
     * True only when this sample represents an active {@link EngineState#RUNNING} state whose source
     * and database timestamps are both non-future and within {@code staleAfter}.
     */
    public boolean isCurrentRunning(Instant now, Duration staleAfter) {
        if (engineState != EngineState.RUNNING) {
            return false;
        }
        Instant reference = now == null ? Instant.now() : now;
        if (hasFutureTimestamp(reference)) {
            return false;
        }
        Duration threshold = staleAfter == null || staleAfter.isNegative() ? DEFAULT_STALE_AFTER : staleAfter;
        Duration sourceAge = Duration.between(sourceObservedAt, reference);
        Duration dbAge = Duration.between(dbRecordedAt, reference);
        return sourceAge.compareTo(threshold) <= 0 && dbAge.compareTo(threshold) <= 0;
    }

    /** A recent heartbeat vetoes release even if skew or buffering makes it unsuitable for display. */
    public boolean blocksStopConfirmation(ScanJob job, Instant databaseTime) {
        return engineState == EngineState.RUNNING && matches(job)
                && Duration.between(dbRecordedAt, databaseTime).compareTo(DEFAULT_STALE_AFTER) <= 0;
    }

    /** True only when this observation matches the job's exact accepted tuple and is fresh non-future RUNNING. */
    public boolean isCurrentRunningFor(ScanJob job, Instant now, Duration staleAfter) {
        return matches(job) && isCurrentRunning(now, staleAfter);
    }

    /**
     * Evaluate freshness using both source sample time and DB arrival time so buffered old samples
     * flushed after a DB outage and future-dated timestamps never masquerade as fresh.
     */
    public String formatFreshness(Instant now, Duration staleAfter) {
        Instant reference = now == null ? Instant.now() : now;
        Duration threshold = staleAfter == null || staleAfter.isNegative() ? DEFAULT_STALE_AFTER : staleAfter;
        if (hasFutureTimestamp(reference)) {
            return "invalid (future timestamp)";
        }
        Duration sourceAge = Duration.between(sourceObservedAt, reference);
        Duration dbAge = Duration.between(dbRecordedAt, reference);
        Duration flushLag = nonNegative(Duration.between(sourceObservedAt, dbRecordedAt));
        if (isTerminal()) {
            if (flushLag.compareTo(threshold) > 0) {
                return "terminal (buffered flush delay: " + flushLag.toSeconds() + "s)";
            }
            return "terminal";
        }
        Duration effectiveAge = sourceAge.compareTo(dbAge) >= 0 ? sourceAge : dbAge;
        if (effectiveAge.compareTo(threshold) <= 0) {
            return "fresh";
        }
        if (sourceAge.compareTo(dbAge) >= 0) {
            return "stale (" + sourceAge.toSeconds() + "s since source sample)";
        }
        return "stale (" + dbAge.toSeconds() + "s since database record)";
    }

    private static Duration nonNegative(Duration value) {
        return value.isNegative() ? Duration.ZERO : value;
    }
}
