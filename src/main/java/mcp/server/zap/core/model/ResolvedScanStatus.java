package mcp.server.zap.core.model;

import java.time.Instant;
import java.util.Objects;

/**
 * Unified three-axis status projection across all scan types (Active Scan, HTTP Spider,
 * Client Spider, and legacy AJAX Spider), combining queue control-plane state with optional
 * exact-bound ZAP companion observations.
 */
public record ResolvedScanStatus(
        DisplayStatus status,
        Outcome outcome,
        ControlState controlState,
        Integer progressPercent,
        ProgressMode progressMode,
        boolean projectedFromObservation
) {
    public enum DisplayStatus {
        QUEUED,
        STARTING,
        RUNNING,
        UNKNOWN,
        SUCCEEDED,
        FINISHED,
        STOPPED,
        INTERRUPTED,
        CANCELLED,
        FAILED,
        START_OUTCOME_UNKNOWN,
        TRACKING_LOST
    }

    public enum Outcome {
        NONE,
        CONFIRMED_COMPLETE,
        UNCONFIRMED,
        CANCELLED,
        FAILED
    }

    public enum ControlState {
        QUEUED,
        OWNED,
        CANCELLATION_PENDING,
        CANCELLATION_UNCONFIRMED,
        HELD_OWNERSHIP_UNRESOLVED,
        TRACKING_LOST,
        RELEASED
    }

    public enum ProgressMode {
        PERCENTAGE,
        UNAVAILABLE_AJAX,
        UNKNOWN_HELD,
        LAST_KNOWN_OR_UNKNOWN
    }

    public ResolvedScanStatus {
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(outcome, "outcome");
        Objects.requireNonNull(controlState, "controlState");
        Objects.requireNonNull(progressMode, "progressMode");
    }

    public static ResolvedScanStatus resolve(ScanJob job, ScanEngineObservation observation, Instant now) {
        Objects.requireNonNull(job, "job");
        Instant reference = now == null ? Instant.now() : now;
        boolean ajax = job.getType() == ScanJobType.AJAX_SPIDER;

        boolean matchedObservation = observation != null
                && observation.matches(job)
                && !observation.hasFutureTimestamp(reference);
        boolean freshRunningObs = matchedObservation
                && observation.isCurrentRunning(reference, ScanEngineObservation.DEFAULT_STALE_AFTER);
        boolean terminalObsFinished = matchedObservation && job.followsCrawlStop(observation)
                && observation.engineState() == ScanEngineObservation.EngineState.FINISHED;
        boolean terminalObsStopped = matchedObservation && job.followsCrawlStop(observation)
                && observation.engineState() == ScanEngineObservation.EngineState.STOPPED_OUTCOME_UNKNOWN;

        ScanJobStatus jobStatus = job.getStatus();
        boolean observedInterruption = matchedObservation
                && observation.engineState() == ScanEngineObservation.EngineState.INTERRUPTED
                && job.canSettleFromCompanion(observation);
        if (jobStatus == ScanJobStatus.INTERRUPTED || observedInterruption) {
            ControlState control = switch (jobStatus) {
                case TRACKING_LOST -> ControlState.TRACKING_LOST;
                case START_OUTCOME_UNKNOWN -> ControlState.HELD_OWNERSHIP_UNRESOLVED;
                case RUNNING -> ControlState.OWNED;
                default -> ControlState.RELEASED;
            };
            Integer lastKnown = observedInterruption && observation.progressPercent() != null
                    ? observation.progressPercent() : job.getLastKnownProgressPercent();
            return new ResolvedScanStatus(DisplayStatus.INTERRUPTED, Outcome.UNCONFIRMED, control,
                    ajax ? null : lastKnown, ajax ? ProgressMode.UNAVAILABLE_AJAX : ProgressMode.LAST_KNOWN_OR_UNKNOWN,
                    observedInterruption);
        }
        // A native percentage can jump to 100 when the engine stops early. A stop is
        // conclusive about execution ending, never about successful completion or its cause.
        if (terminalObsStopped && (jobStatus == ScanJobStatus.TRACKING_LOST
                || jobStatus == ScanJobStatus.START_OUTCOME_UNKNOWN)) {
            ControlState hold = jobStatus == ScanJobStatus.TRACKING_LOST
                    ? ControlState.TRACKING_LOST : ControlState.HELD_OWNERSHIP_UNRESOLVED;
            return new ResolvedScanStatus(DisplayStatus.STOPPED, Outcome.UNCONFIRMED, hold,
                    observation.progressPercent(), ajax ? ProgressMode.UNAVAILABLE_AJAX : ProgressMode.PERCENTAGE,
                    true);
        }
        if (terminalObsStopped && (jobStatus == ScanJobStatus.SUCCEEDED || jobStatus == ScanJobStatus.STOPPED
                || (jobStatus == ScanJobStatus.RUNNING && !job.isCancellationRequested()))) {
            return new ResolvedScanStatus(DisplayStatus.STOPPED, Outcome.UNCONFIRMED,
                    jobStatus.isTerminal() ? ControlState.RELEASED : ControlState.OWNED,
                    observation.progressPercent(), ajax ? ProgressMode.UNAVAILABLE_AJAX : ProgressMode.PERCENTAGE,
                    false);
        }
        if (jobStatus.isTerminal()) {
            return resolveTerminal(job, observation, ajax, terminalObsFinished || terminalObsStopped);
        }

        if (jobStatus == ScanJobStatus.TRACKING_LOST) {
            // A matching heartbeat describes execution without restoring queue ownership.
            if (freshRunningObs) {
                return new ResolvedScanStatus(DisplayStatus.RUNNING, Outcome.NONE, ControlState.TRACKING_LOST,
                        observation.progressPercent(), ProgressMode.PERCENTAGE, true);
            }
            Integer lastKnown = job.getLastKnownProgressPercent();
            if (matchedObservation && observation.engineState() == ScanEngineObservation.EngineState.RUNNING
                    && observation.progressPercent() != null) {
                lastKnown = observation.progressPercent();
            }
            return new ResolvedScanStatus(
                    DisplayStatus.TRACKING_LOST,
                    Outcome.UNCONFIRMED,
                    ControlState.TRACKING_LOST,
                    lastKnown,
                    ProgressMode.LAST_KNOWN_OR_UNKNOWN,
                    false
            );
        }

        if (jobStatus == ScanJobStatus.START_OUTCOME_UNKNOWN) {
            return resolveHeld(job, observation, ajax, freshRunningObs, terminalObsFinished);
        }

        ControlState control = activeControlState(job, jobStatus == ScanJobStatus.QUEUED
                ? ControlState.QUEUED : ControlState.OWNED);

        if (jobStatus == ScanJobStatus.RUNNING && job.hasObservationRun()
                && (!job.isCancellationRequested() || job.awaitingCompanionStop())) {
            if (freshRunningObs) {
                return new ResolvedScanStatus(DisplayStatus.RUNNING, Outcome.NONE, control,
                        observation.progressPercent(), ajax ? ProgressMode.UNAVAILABLE_AJAX : ProgressMode.PERCENTAGE, false);
            }
            if (!terminalObsFinished) {
                Integer lastKnown = matchedObservation && observation.engineState() == ScanEngineObservation.EngineState.RUNNING
                        ? observation.progressPercent() : null;
                if (lastKnown == null && job.getLastKnownProgress() < 100) {
                    lastKnown = job.getLastKnownProgressPercent();
                }
                return new ResolvedScanStatus(DisplayStatus.UNKNOWN, Outcome.UNCONFIRMED, control,
                        ajax ? null : lastKnown, ajax ? ProgressMode.UNAVAILABLE_AJAX : ProgressMode.LAST_KNOWN_OR_UNKNOWN,
                        false);
            }
        }

        if (jobStatus == ScanJobStatus.STARTING) {
            return new ResolvedScanStatus(
                    DisplayStatus.STARTING,
                    Outcome.NONE,
                    control,
                    null,
                    ProgressMode.UNKNOWN_HELD,
                    false
            );
        }

        DisplayStatus display = jobStatus == ScanJobStatus.RUNNING
                ? DisplayStatus.RUNNING
                : DisplayStatus.QUEUED;
        return new ResolvedScanStatus(
                display,
                Outcome.NONE,
                control,
                ajax ? null : job.getLastKnownProgressPercent(),
                ajax ? ProgressMode.UNAVAILABLE_AJAX : ProgressMode.PERCENTAGE,
                false
        );
    }

    private static ResolvedScanStatus resolveTerminal(ScanJob job,
                                                      ScanEngineObservation observation,
                                                      boolean ajax,
                                                      boolean hasTerminalObservation) {
        ScanJobStatus jobStatus = job.getStatus();
        if (jobStatus == ScanJobStatus.STOPPED
                || (jobStatus == ScanJobStatus.SUCCEEDED && job.getType().hasUnconfirmedNativeStop())) {
            Integer progress = resolveStoppedProgress(job, observation, ajax, hasTerminalObservation);
            return new ResolvedScanStatus(
                    DisplayStatus.STOPPED,
                    Outcome.UNCONFIRMED,
                    ControlState.RELEASED,
                    progress,
                    ajax ? ProgressMode.UNAVAILABLE_AJAX : ProgressMode.PERCENTAGE,
                    false
            );
        }
        if (jobStatus == ScanJobStatus.SUCCEEDED) {
            return new ResolvedScanStatus(
                    DisplayStatus.SUCCEEDED,
                    Outcome.CONFIRMED_COMPLETE,
                    ControlState.RELEASED,
                    job.getLastKnownProgressPercent(),
                    ProgressMode.PERCENTAGE,
                    false
            );
        }
        if (jobStatus == ScanJobStatus.CANCELLED) {
            Outcome outcome = job.stopConfirmation() != null ? Outcome.UNCONFIRMED : Outcome.CANCELLED;
            if (job.trackingWasLost()) {
                Integer lastKnown = job.getLastKnownProgressPercent();
                return new ResolvedScanStatus(
                        DisplayStatus.CANCELLED,
                        outcome,
                        ControlState.RELEASED,
                        lastKnown,
                        ProgressMode.LAST_KNOWN_OR_UNKNOWN,
                        false
                );
            }
            Integer progress = resolveStoppedProgress(job, observation, ajax, hasTerminalObservation);
            return new ResolvedScanStatus(
                    DisplayStatus.CANCELLED,
                    outcome,
                    ControlState.RELEASED,
                    progress,
                    ajax ? ProgressMode.UNAVAILABLE_AJAX : ProgressMode.PERCENTAGE,
                    false
            );
        }
        return new ResolvedScanStatus(
                DisplayStatus.FAILED,
                Outcome.FAILED,
                ControlState.RELEASED,
                ajax ? null : job.getLastKnownProgressPercent(),
                ajax ? ProgressMode.UNAVAILABLE_AJAX : ProgressMode.PERCENTAGE,
                false
        );
    }

    private static ResolvedScanStatus resolveHeld(ScanJob job,
                                                  ScanEngineObservation observation,
                                                  boolean ajax,
                                                  boolean freshRunningObs,
                                                  boolean terminalObsFinished) {
        if (terminalObsFinished && !job.getType().hasUnconfirmedNativeStop()) {
            Integer pct = observation.progressPercent();
            return new ResolvedScanStatus(
                    DisplayStatus.FINISHED,
                    Outcome.CONFIRMED_COMPLETE,
                    ControlState.HELD_OWNERSHIP_UNRESOLVED,
                    pct,
                    pct != null ? ProgressMode.PERCENTAGE : ProgressMode.UNKNOWN_HELD,
                    true
            );
        }
        if (freshRunningObs) {
            if (ajax) {
                return new ResolvedScanStatus(
                        DisplayStatus.RUNNING,
                        Outcome.NONE,
                        ControlState.HELD_OWNERSHIP_UNRESOLVED,
                        null,
                        ProgressMode.UNAVAILABLE_AJAX,
                        true
                );
            }
            Integer pct = observation.progressPercent();
            return new ResolvedScanStatus(
                    DisplayStatus.RUNNING,
                    Outcome.NONE,
                    ControlState.HELD_OWNERSHIP_UNRESOLVED,
                    pct,
                    pct != null ? ProgressMode.PERCENTAGE : ProgressMode.UNKNOWN_HELD,
                    true
            );
        }
        return new ResolvedScanStatus(
                DisplayStatus.START_OUTCOME_UNKNOWN,
                Outcome.NONE,
                ControlState.HELD_OWNERSHIP_UNRESOLVED,
                null,
                ProgressMode.UNKNOWN_HELD,
                false
        );
    }

    private static Integer resolveStoppedProgress(ScanJob job,
                                                  ScanEngineObservation observation,
                                                  boolean ajax,
                                                  boolean hasTerminalObservation) {
        if (ajax) {
            return null;
        }
        if (hasTerminalObservation && observation.progressPercent() != null) {
            return observation.progressPercent();
        }
        return job.getLastKnownProgressPercent();
    }

    private static ControlState activeControlState(ScanJob job, ControlState defaultState) {
        if (!job.isCancellationRequested()) {
            return defaultState;
        }
        return job.isCancellationPending()
                ? ControlState.CANCELLATION_PENDING
                : ControlState.CANCELLATION_UNCONFIRMED;
    }

    public boolean isHeldControl() {
        return controlState == ControlState.HELD_OWNERSHIP_UNRESOLVED;
    }
}
