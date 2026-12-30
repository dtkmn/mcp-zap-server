package mcp.server.zap.addon;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** One immutable engine observation sample emitted by the ZAP companion add-on. */
record ObservationSample(
        String instanceId,
        String sessionId,
        String observationRunId,
        String component,
        String nativeScanId,
        EngineState engineState,
        Integer progressPercent,
        Integer activityCount,
        long observedSeq,
        Instant sourceObservedAt
) {
    enum EngineState {
        RUNNING(false),
        FINISHED(true),
        CANCELLED(true),
        STOPPED_OUTCOME_UNKNOWN(true),
        MISSING(true);

        private final boolean terminal;

        EngineState(boolean terminal) {
            this.terminal = terminal;
        }

        boolean isTerminal() {
            return terminal;
        }
    }

    ObservationSample {
        requireUuid(instanceId, "instanceId");
        requireUuid(sessionId, "sessionId");
        requireUuid(observationRunId, "observationRunId");
        if (!"spider".equals(component)
                && !"clientSpider".equals(component)
                && !"ajaxSpider".equals(component)
                && !"ascan".equals(component)) {
            throw new IllegalArgumentException("Unsupported observation component: " + component);
        }
        Objects.requireNonNull(engineState, "engineState");
        Objects.requireNonNull(sourceObservedAt, "sourceObservedAt");
        if (("clientSpider".equals(component) || "ajaxSpider".equals(component))
                && engineState == EngineState.FINISHED) {
            throw new IllegalArgumentException(component + " reports a stop without confirming the crawl outcome");
        }
        if (engineState == EngineState.CANCELLED && !"spider".equals(component)) {
            throw new IllegalArgumentException("Only HTTP Spider supports confirmed cancellation");
        }
        if (observedSeq <= 0) {
            throw new IllegalArgumentException("observedSeq must be positive");
        }
        if ("ajaxSpider".equals(component)) {
            if (nativeScanId != null) {
                throw new IllegalArgumentException("AJAX Spider observations must not carry a native scan ID");
            }
            if (progressPercent != null) {
                throw new IllegalArgumentException("AJAX Spider observations must not invent a progress percentage");
            }
        } else {
            if (nativeScanId == null || !nativeScanId.matches("0|[1-9][0-9]{0,9}")) {
                throw new IllegalArgumentException("Numeric crawl observation requires canonical native scan ID");
            }
            if (progressPercent != null && (progressPercent < 0 || progressPercent > 100)) {
                throw new IllegalArgumentException("progressPercent must be between 0 and 100");
            }
        }
        if (activityCount != null && activityCount < 0) {
            throw new IllegalArgumentException("activityCount must not be negative");
        }
    }

    private static void requireUuid(String value, String name) {
        try {
            if (value == null || !UUID.fromString(value).toString().equals(value)) {
                throw new IllegalArgumentException(name + " must be a canonical UUID");
            }
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException(name + " must be a canonical UUID", invalid);
        }
    }
}
