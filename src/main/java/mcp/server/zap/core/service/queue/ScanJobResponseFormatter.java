package mcp.server.zap.core.service.queue;

import mcp.server.zap.core.model.ScanEngineObservation;
import mcp.server.zap.core.model.ScanJob;
import mcp.server.zap.core.model.ScanJobStatus;
import mcp.server.zap.core.model.ScanJobType;

import java.time.Instant;

public class ScanJobResponseFormatter {

    public String formatSubmission(ScanJob job, boolean idempotentReplay, Instant now) {
        StringBuilder sb = new StringBuilder();
        if (job.getStatus().isTerminal()) {
            appendClientCrawlSummary(sb, job, null, now);
        }
        sb.append("Scan job accepted")
                .append('\n')
                .append("Job ID: ").append(job.getId()).append('\n')
                .append("Type: ").append(job.getType()).append('\n')
                .append("Status: ").append(formatStatus(job)).append('\n')
                .append("Attempts: ").append(job.getAttempts()).append('/').append(job.getMaxAttempts());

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
        boolean held = job.getStatus() == ScanJobStatus.START_OUTCOME_UNKNOWN;
        boolean stoppedWhileHeld = held && hasObservedClientStop(job, observation, now);
        boolean showObservedStatus = stoppedWhileHeld || (held && hasCurrentRunningObservation(job, observation, now));
        StringBuilder sb = new StringBuilder();
        appendClientCrawlSummary(sb, job, observation, now);
        sb.append("Scan job details")
                .append('\n')
                .append("Job ID: ").append(job.getId()).append('\n')
                .append("Type: ").append(job.getType()).append('\n')
                .append("Status: ").append(showObservedStatus ? formatObservationState(observation) : formatStatus(job)).append('\n');
        if (showObservedStatus) {
            sb.append("Queue Control State: ").append(formatStatus(job)).append('\n')
                    .append("Controller Restrictions: ").append(HELD_CONTROLLER_RESTRICTIONS).append('\n');
        }
        sb.append("Attempts: ").append(job.getAttempts()).append('/').append(job.getMaxAttempts()).append('\n')
                .append(showObservedStatus ? "Progress: " + formatObservationProgress(observation) : formatProgress(job)).append('\n')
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
        // The stored launch diagnostic predates the observed stop. Keep the hold visible separately.
        if (!stoppedWhileHeld && hasText(job.getLastError()) && !isWaitingForEngine(job)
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

    // Keep the anchored Status and Progress lines below the summary for existing queue clients.
    private void appendClientCrawlSummary(StringBuilder output, ScanJob job, ScanEngineObservation observation,
                                          Instant now) {
        if (job.getType() != ScanJobType.CLIENT_SPIDER) {
            return;
        }
        ScanJobStatus status = job.getStatus();
        boolean observedStop = hasObservedClientStop(job, observation, now);
        // A queue poll can report 100 while the companion has a lower percentage for the same stop.
        if (observedStop || status == ScanJobStatus.SUCCEEDED || job.stopConfirmation() != null) {
            String progress = status == ScanJobStatus.SUCCEEDED ? job.getLastKnownProgress() + "%" : "unavailable";
            output.append("Crawl Status: STOPPED\nStop Reason: Unconfirmed\nReported Progress: ")
                    .append(observedStop ? formatObservationProgress(observation) : progress).append('\n');
        } else if (status.isTerminal()) {
            // A job can fail or be cancelled before the browser ever starts.
            output.append("Crawl Status: ").append(hasText(job.getZapScanId()) ? "Unconfirmed" : "No recorded start").append('\n');
        } else if ((status == ScanJobStatus.RUNNING || status == ScanJobStatus.START_OUTCOME_UNKNOWN)
                && hasCurrentRunningObservation(job, observation, now)) {
            output.append("Crawl Status: RUNNING\nReported Progress: ")
                    .append(formatObservationProgress(observation)).append('\n');
        } else {
            return;
        }
        output.append("Queue Status: ").append(status).append("\n\n");
    }

    private String formatStatus(ScanJob job) {
        if (job.getStatus() == ScanJobStatus.TRACKING_LOST) {
            return job.getStatus().name() + "\n" + ScanJob.TRACKING_LOST_MESSAGE;
        }
        if (job.isCancellationRequested()) {
            return job.getStatus().name() + (job.isCancellationPending()
                    ? " (cancellation pending)" : " (cancellation unconfirmed; automatic stop retries ended)");
        }
        if (isWaitingForEngine(job)) {
            return "QUEUED (waiting for engine)";
        }
        if (job.getType() == ScanJobType.CLIENT_SPIDER && job.getStatus() == ScanJobStatus.SUCCEEDED) {
            return "SUCCEEDED (queue only)";
        }
        if (job.getType() == ScanJobType.AJAX_SPIDER && job.getStatus() == ScanJobStatus.SUCCEEDED) {
            return "SUCCEEDED (ZAP reports stopped; crawl outcome unknown)";
        }
        return job.getStatus().name();
    }

    private boolean hasCurrentRunningObservation(ScanJob job, ScanEngineObservation observation, Instant now) {
        return !job.isCancellationRequested()
                && observation != null
                && observation.isCurrentRunningFor(job, now, ScanEngineObservation.DEFAULT_STALE_AFTER);
    }

    private boolean hasObservedClientStop(ScanJob job, ScanEngineObservation observation, Instant now) {
        return job.getType() == ScanJobType.CLIENT_SPIDER && observation != null
                && observation.engineState() == ScanEngineObservation.EngineState.STOPPED_OUTCOME_UNKNOWN
                && observation.matches(job) && !observation.hasFutureTimestamp(now);
    }

    private String formatProgress(ScanJob job) {
        if (job.trackingWasLost()) {
            return "Last known progress: " + (job.getLastKnownProgress() > 0 ? job.getLastKnownProgress() + "%" : "unknown");
        }
        if (job.hasUnresolvedLaunch()) return "Progress: unknown (possible execution remains held)";
        return job.getType() == ScanJobType.AJAX_SPIDER
                ? "Progress: unavailable (ZAP does not report a percentage)"
                : "Progress: " + job.getLastKnownProgress() + "%";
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
            case STOPPED_OUTCOME_UNKNOWN -> "clientSpider".equals(observation.component())
                    ? "STOPPED" : "STOPPED (ZAP reports stopped; crawl outcome unknown)";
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
