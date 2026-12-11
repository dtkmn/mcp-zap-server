package mcp.server.zap.core.service.queue;

import java.util.Objects;

public record ScanJobPollResult(
        ScanJobPollTarget target,
        Outcome outcome,
        int progress,
        String error
) {
    public enum Outcome {
        PROGRESS,
        TRANSIENT_FAILURE,
        TRACKING_LOST
    }

    public ScanJobPollResult {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(outcome, "outcome");
    }

    public static ScanJobPollResult success(ScanJobPollTarget target, int progress) {
        return new ScanJobPollResult(target, Outcome.PROGRESS, progress, null);
    }

    public static ScanJobPollResult failure(ScanJobPollTarget target, String error) {
        return new ScanJobPollResult(target, Outcome.TRANSIENT_FAILURE, 0, error);
    }

    public static ScanJobPollResult trackingLost(ScanJobPollTarget target) {
        return new ScanJobPollResult(target, Outcome.TRACKING_LOST, 0, null);
    }
}
