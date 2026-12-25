package mcp.server.zap.core.service.queue;

import mcp.server.zap.core.model.ResolvedScanStatus;
import mcp.server.zap.core.model.ResolvedScanStatus.DisplayStatus;
import mcp.server.zap.core.model.ResolvedScanStatus.Outcome;
import mcp.server.zap.core.model.ScanEngineObservation;
import mcp.server.zap.core.model.ScanJob;
import mcp.server.zap.core.model.ScanJobStatus;
import mcp.server.zap.core.model.ScanJobType;

import java.time.Instant;

public class ScanJobResponseFormatter {

    public String formatSubmission(ScanJob job, boolean idempotentReplay, Instant now) {
        ResolvedScanStatus resolved = ResolvedScanStatus.resolve(job, null, now);
        StringBuilder sb = new StringBuilder();
        sb.append("Scan job accepted")
                .append('\n')
                .append("Job ID: ").append(job.getId()).append('\n')
                .append("Type: ").append(job.getType()).append('\n')
                .append("Status: ").append(formatPrimaryStatus(job, resolved)).append('\n');
        if (resolved.outcome() != Outcome.NONE) {
            sb.append("Outcome: ").append(resolved.outcome().name()).append('\n');
        }
        sb.append("Attempts: ").append(job.getAttempts()).append('/').append(job.getMaxAttempts());

        if (job.getStatus() == ScanJobStatus.QUEUED && job.getQueuePosition() > 0) {
            sb.append('\n').append("Queue Position: ").append(job.getQueuePosition());
        }

        if (job.getStatus() == ScanJobStatus.QUEUED && job.getNextAttemptAt() != null) {
            sb.append('\n').append("Retry Not Before: ").append(job.getNextAttemptAt());
        }

        appendEngineWaitDetail(sb, job);
        appendCancellationDetail(sb, job);

        if (hasText(job.getZapScanId())) {
            sb.append('\n').append(formatScanIdentifier(job));
        }

        appendClaimDetail(sb, job, now);

        if (hasText(job.getIdempotencyKey())) {
            sb.append('\n').append("Idempotency Key: ").append(job.getIdempotencyKey());
        }

        if (idempotentReplay) {
            sb.append('\n').append("Admission: existing job returned for idempotent retry");
        }

        return sb.toString();
    }

    public String formatJobDetail(ScanJob job, int queuePosition, Instant now) {
        return formatJobDetail(job, queuePosition, now, null);
    }

    static final String HELD_CONTROLLER_RESTRICTIONS =
            "Controller ownership is unresolved; capacity remains held and this replica cannot adopt, "
                    + "cancel, or confirm completion of this scan.";

    public String formatJobDetail(ScanJob job, int queuePosition, Instant now, ScanEngineObservation observation) {
        ResolvedScanStatus resolved = ResolvedScanStatus.resolve(job, observation, now);
        boolean terminalObservedWhileHeld = resolved.projectedFromObservation()
                && (resolved.status() == DisplayStatus.FINISHED || resolved.status() == DisplayStatus.STOPPED);
        StringBuilder sb = new StringBuilder();
        sb.append("Scan job details")
                .append('\n')
                .append("Job ID: ").append(job.getId()).append('\n')
                .append("Type: ").append(job.getType()).append('\n')
                .append("Status: ").append(formatPrimaryStatus(job, resolved)).append('\n');
        if (resolved.outcome() != Outcome.NONE) {
            sb.append("Outcome: ").append(resolved.outcome().name()).append('\n');
        }
        if (resolved.projectedFromObservation()) {
            sb.append("Queue Control State: ").append(formatHeldControlState(job)).append('\n')
                    .append("Controller Restrictions: ").append(HELD_CONTROLLER_RESTRICTIONS).append('\n');
        }
        sb.append("Attempts: ").append(job.getAttempts()).append('/').append(job.getMaxAttempts()).append('\n')
                .append(formatProgress(resolved)).append('\n')
                .append("Submitted: ").append(job.getCreatedAt());

        if (job.getStartedAt() != null) {
            sb.append('\n').append("Started: ").append(job.getStartedAt());
        }
        if (job.getCompletedAt() != null) {
            sb.append('\n').append("Completed: ").append(job.getCompletedAt());
        }
        ScanJob.LaunchAttempt attempt = job.getLaunchAttempt();
        if (attempt != null && job.getStatus() == ScanJobStatus.TRACKING_LOST) {
            sb.append('\n').append("Launch Attempt ID: ").append(attempt.id())
                    .append('\n').append("Reconciliation Version: ").append(attempt.resolutionVersion());
        }
        ScanJob.StopConfirmation confirmation = job.stopConfirmation();
        if (confirmation != null) {
            sb.append("\nFinal scan result: unknown")
                    .append("\nConfirmed stopped by: ").append(confirmation.operatorId())
                    .append("\nConfirmation reason: ").append(confirmation.reason());
        }
        if (queuePosition > 0) {
            sb.append('\n').append("Queue Position: ").append(queuePosition);
        }
        if (job.getStatus() == ScanJobStatus.QUEUED && job.getNextAttemptAt() != null) {
            sb.append('\n').append("Retry Not Before: ").append(job.getNextAttemptAt());
        }
        if (hasText(job.getZapScanId())) {
            sb.append('\n').append(formatScanIdentifier(job))
                    .append("\nDispatch context: ").append(formatDispatchContext(attempt));
        }
        if (attempt != null && attempt.acceptanceOrigin() != null) {
            sb.append("\nAccepted by ZAP instance: ").append(attempt.acceptanceOrigin().instanceId())
                    .append("\nAccepted in ZAP session: ").append(attempt.acceptanceOrigin().sessionId());
            if (attempt.acceptanceOrigin().observationRunId() != null) {
                sb.append("\nEngine Observation Run ID: ").append(attempt.acceptanceOrigin().observationRunId());
            }
        }
        appendEngineObservationDetail(sb, job, observation, now);
        appendClaimDetail(sb, job, now);
        if (hasText(job.getIdempotencyKey())) {
            sb.append('\n').append("Idempotency Key: ").append(job.getIdempotencyKey());
        }
        // The stored launch diagnostic predates an observed terminal state. Keep the hold visible separately.
        if (!terminalObservedWhileHeld && hasText(job.getLastError()) && !isWaitingForEngine(job)
                && job.getStatus() != ScanJobStatus.TRACKING_LOST) {
            sb.append('\n').append("Last Error: ").append(job.getLastError());
        }
        appendEngineWaitDetail(sb, job);
        appendCancellationDetail(sb, job);
        if (isDeadLetterJob(job)) {
            sb.append('\n').append("Dead Letter: true");
        }

        return sb.toString();
    }

    private String formatScanIdentifier(ScanJob job) {
        String label = job.getType() == ScanJobType.AJAX_SPIDER ? "MCP-local AJAX tracking ID: " : "ZAP Scan ID: ";
        return label + job.getZapScanId();
    }

    private String formatDispatchContext(ScanJob.LaunchAttempt attempt) {
        if (attempt != null && attempt.acceptanceOrigin() != null) {
            return "instance and session acknowledged at acceptance";
        }
        if (attempt == null || attempt.report() == null) {
            return "unknown";
        }
        return attempt.report().instanceId() == null
                ? "session observed before dispatch, instance unknown"
                : "instance and session observed before dispatch";
    }

    private String formatPrimaryStatus(ScanJob job, ResolvedScanStatus resolved) {
        if (resolved.status() == DisplayStatus.TRACKING_LOST) {
            return DisplayStatus.TRACKING_LOST.name() + "\n" + ScanJob.TRACKING_LOST_MESSAGE;
        }
        if (resolved.projectedFromObservation()) {
            return resolved.status().name();
        }
        if (job.isCancellationRequested()) {
            return resolved.status().name() + (job.isCancellationPending()
                    ? " (cancellation pending)" : " (cancellation unconfirmed; automatic stop retries ended)");
        }
        if (isWaitingForEngine(job)) {
            return "QUEUED (waiting for engine)";
        }
        return resolved.status().name();
    }

    private String formatHeldControlState(ScanJob job) {
        if (job.isCancellationRequested()) {
            return job.getStatus().name() + (job.isCancellationPending()
                    ? " (cancellation pending)" : " (cancellation unconfirmed; automatic stop retries ended)");
        }
        return job.getStatus().name();
    }

    private String formatProgress(ResolvedScanStatus resolved) {
        return switch (resolved.progressMode()) {
            case PERCENTAGE -> "Progress: " + resolved.progressPercent() + "%";
            case UNAVAILABLE_AJAX -> "Progress: unavailable (ZAP does not report a percentage)";
            case UNKNOWN_HELD -> "Progress: unknown (possible execution remains held)";
            case LAST_KNOWN_OR_UNKNOWN -> "Last known progress: "
                    + (resolved.progressPercent() != null ? resolved.progressPercent() + "%" : "unknown");
        };
    }

    private boolean isWaitingForEngine(ScanJob job) {
        return job.getStatus() == ScanJobStatus.QUEUED && job.getBusyWaitStartedAt() != null
                && !job.isCancellationRequested();
    }

    private void appendCancellationDetail(StringBuilder output, ScanJob job) {
        if (job.isCancellationRequested()) {
            output.append('\n').append("Cancellation Requested: ").append(job.getCancelRequestedAt());
            if (job.getStatus() == ScanJobStatus.TRACKING_LOST) return;
            output.append('\n').append("Cancellation Retry Deadline: ").append(job.getCancelDeadlineAt());
            if (job.getCancelNextAttemptAt() != null) {
                output.append('\n').append("Next Stop Attempt: ").append(job.getCancelNextAttemptAt());
            }
        }
    }

    private void appendEngineWaitDetail(StringBuilder output, ScanJob job) {
        if (isWaitingForEngine(job)) {
            output.append('\n').append("Waiting Since: ").append(job.getBusyWaitStartedAt())
                    .append('\n').append("Waiting Reason: ").append(job.getLastError());
        }
    }

    private void appendEngineObservationDetail(StringBuilder output,
                                               ScanJob job,
                                               ScanEngineObservation observation,
                                               Instant now) {
        ScanJob.LaunchAttempt attempt = job.getLaunchAttempt();
        ScanJob.AcceptanceOrigin origin = attempt == null ? null : attempt.acceptanceOrigin();
        if (origin == null || origin.observationRunId() == null) {
            return;
        }
        if (observation == null || !observation.matches(job)) {
            output.append("\nEngine Observation: unavailable (no matching observation sample recorded yet)");
            return;
        }
        output.append("\nEngine Observation Source: ZAP companion add-on")
                .append("\nEngine Observation State: ").append(formatObservationState(observation))
                .append("\nEngine Observation Progress: ").append(formatObservationProgress(observation));
        if (observation.activityCount() != null) {
            output.append("\nEngine Observation Activity Count: ").append(observation.activityCount());
        } else if ("ajaxSpider".equals(observation.component())) {
            output.append("\nEngine Observation Activity: unavailable (no run-bound AJAX activity metric)");
        }
        output.append("\nEngine Observation Sequence: ").append(observation.observedSeq())
                .append("\nEngine Observed At: ").append(observation.sourceObservedAt())
                .append("\nEngine Observation Recorded At: ").append(observation.dbRecordedAt())
                .append("\nEngine Observation Freshness: ")
                .append(observation.formatFreshness(now, ScanEngineObservation.DEFAULT_STALE_AFTER));
    }

    private String formatObservationState(ScanEngineObservation observation) {
        return switch (observation.engineState()) {
            case RUNNING -> "RUNNING";
            case FINISHED -> "FINISHED";
            case STOPPED_OUTCOME_UNKNOWN -> "STOPPED (outcome unconfirmed)";
            case MISSING -> "unavailable (native scan removed or replaced)";
        };
    }

    private String formatObservationProgress(ScanEngineObservation observation) {
        if (observation.engineState() == ScanEngineObservation.EngineState.MISSING) {
            return "unavailable";
        }
        if ("ajaxSpider".equals(observation.component())) {
            return "unavailable (ZAP does not report a percentage)";
        }
        if (observation.progressPercent() == null) {
            return "unavailable";
        }
        return observation.progressPercent() + "%";
    }

    private void appendClaimDetail(StringBuilder output, ScanJob job, Instant now) {
        if (!hasText(job.getClaimOwnerId())) {
            return;
        }
        output.append('\n').append("Claim Owner: ").append(job.getClaimOwnerId());
        if (job.getClaimHeartbeatAt() != null) {
            output.append('\n').append("Claim Heartbeat: ").append(job.getClaimHeartbeatAt());
        }
        if (job.getClaimExpiresAt() != null) {
            output.append('\n').append("Claim Expires: ").append(job.getClaimExpiresAt());
            output.append('\n').append("Claim State: ").append(job.hasLiveClaim(now) ? "ACTIVE" : "EXPIRED");
        }
    }

    private boolean isDeadLetterJob(ScanJob job) {
        return job.getStatus() == ScanJobStatus.FAILED && job.getAttempts() >= job.getMaxAttempts();
    }

    private boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }
}
