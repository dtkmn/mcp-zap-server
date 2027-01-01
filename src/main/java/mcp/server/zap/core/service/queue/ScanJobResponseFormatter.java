package mcp.server.zap.core.service.queue;

import mcp.server.zap.core.exception.QueueRoutingException;
import mcp.server.zap.core.model.ResolvedScanStatus;
import mcp.server.zap.core.model.ResolvedScanStatus.DisplayStatus;
import mcp.server.zap.core.model.ResolvedScanStatus.Outcome;
import mcp.server.zap.core.model.ScanEngineObservation;
import mcp.server.zap.core.model.ScanJob;
import mcp.server.zap.core.model.ScanJobStatus;
import mcp.server.zap.core.model.ScanJobType;
import mcp.server.zap.report.RetainedReportFormat;

import java.time.Instant;

public class ScanJobResponseFormatter {
    public static final String ORIGINAL_REPORT_PATH_ONLY = "Report lookup: original file path only";

    public String formatSubmission(ScanJob job, boolean idempotentReplay, Instant now) {
        return formatSubmission(job, idempotentReplay, now, null);
    }

    public String formatSubmission(ScanJob job, boolean idempotentReplay, Instant now, ScanEngineObservation observation) {
        ResolvedScanStatus resolved = ResolvedScanStatus.resolve(job, observation, now);
        String title = resolved.status() == DisplayStatus.FAILED ? "Scan job failed" : "Scan job accepted";
        StringBuilder sb = statusHeader(title, job, resolved, observation, now, null);
        if (job.hasObservationRun()) {
            sb.append('\n').append(formatProgress(resolved));
        }

        if (job.getStatus() == ScanJobStatus.QUEUED && job.getQueuePosition() > 0) {
            sb.append('\n').append("Queue Position: ").append(job.getQueuePosition());
        }

        if (job.getStatus() == ScanJobStatus.QUEUED && job.getNextAttemptAt() != null) {
            sb.append('\n').append("Retry Not Before: ").append(job.getNextAttemptAt());
        }

        appendEngineWaitDetail(sb, job);
        appendCancellationDetail(sb, job, resolved);

        if (hasText(job.getZapScanId())) {
            sb.append('\n').append(formatScanIdentifier(job));
        }

        appendClaimDetail(sb, job, now);

        if (hasText(job.getIdempotencyKey())) {
            sb.append('\n').append("Idempotency Key: ").append(job.getIdempotencyKey());
        }

        if (job.getStatus() == ScanJobStatus.FAILED && job.getLastError() != null
                && job.getLastError().startsWith(QueueRoutingException.PREFIX)) {
            sb.append('\n').append("Last Error: ").append(job.getLastError());
        }
        if (idempotentReplay) {
            sb.append('\n').append("Admission: existing job returned for idempotent retry");
        }

        return sb.toString();
    }

    public String formatAlreadyTerminal(ScanJob job, Instant now, ScanEngineObservation observation) {
        ResolvedScanStatus resolved = ResolvedScanStatus.resolve(job, observation, now);
        String title = "Scan job " + job.getId() + " is already terminal with status " + resolved.status() + ".";
        StringBuilder output = statusHeader(title, job, resolved, observation, now, null).append('\n').append(formatProgress(resolved));
        appendStopEvidence(output, job, observation, now);
        return output.toString();
    }

    public String formatJobDetail(ScanJob job, int queuePosition, Instant now) {
        return formatJobDetail(job, queuePosition, now, null);
    }

    static final String HELD_CONTROLLER_RESTRICTIONS =
            "Capacity remains held. This replica cannot take over the original worker.";

    private StringBuilder statusHeader(String title, ScanJob job, ResolvedScanStatus resolved,
                                       ScanEngineObservation observation, Instant now, String reportStatus) {
        StringBuilder sb = new StringBuilder(title)
                .append('\n')
                .append("Job ID: ").append(job.getId()).append('\n')
                .append("Type: ").append(job.getType()).append('\n')
                .append("Status: ").append(formatPrimaryStatus(job, resolved)).append('\n');
        if (resolved.status() == DisplayStatus.START_OUTCOME_UNKNOWN
                && job.acceptanceOrigin() != null && hasText(job.getZapScanId())
                && !"legacy-unverified".equals(job.getLaunchAttempt().controllerId())) {
            sb.append("Launch: accepted\n");
        }
        if (resolved.outcome() != Outcome.NONE) {
            sb.append("Outcome: ").append(resolved.outcome().name()).append('\n');
        }
        if (resolved.projectedFromObservation()) {
            String restrictions = resolved.status() == DisplayStatus.INTERRUPTED
                    ? "Capacity remains held until the queue records the interruption." : HELD_CONTROLLER_RESTRICTIONS;
            sb.append("Queue Control State: ").append(formatHeldControlState(job)).append('\n')
                    .append("Controller Restrictions: ").append(restrictions).append('\n');
        }
        appendStopControl(sb, job, resolved, observation, now);
        if (reportStatus != null) {
            // A manual file export remains independent of the automatic saving decision.
            var attempt = job.getLaunchAttempt();
            boolean file = attempt != null && attempt.report() != null
                    && attempt.report().storage() == ScanJob.ReportStorage.FILE;
            sb.append(file ? "Automatic report saving: " : "Report status: ").append(reportStatus).append('\n');
        } else if (requiresOriginalReportPath(job)) {
            sb.append(ORIGINAL_REPORT_PATH_ONLY).append('\n');
        }
        if ("AVAILABLE".equals(reportStatus)) {
            sb.append("Report scope: ").append(RetainedReportFormat.SCOPE).append('\n');
        }
        return sb.append("Attempts: ").append(job.getAttempts()).append('/').append(job.getMaxAttempts());
    }

    private static boolean requiresOriginalReportPath(ScanJob job) {
        // Older jobs can still have a pinned file receipt. Preserve any recorded report decision.
        var attempt = job.getLaunchAttempt();
        return job.getStatus() == ScanJobStatus.SUCCEEDED && job.getRoutingIntent() == null
                && (attempt == null || (attempt.acceptanceOrigin() == null
                        && attempt.report() == null && attempt.reportSkipReason() == null));
    }

    private void appendStopControl(StringBuilder sb, ScanJob job, ResolvedScanStatus resolved,
                                   ScanEngineObservation observation, Instant now) {
        String label = job.getType().isActiveFamily() ? "Scan Stop" : "Crawl Stop";
        ScanJob.LaunchAttempt attempt = job.getLaunchAttempt();
        if (job.needsObservedStop() && resolved.status() != DisplayStatus.INTERRUPTED
                && resolved.status() != DisplayStatus.STOPPED
                && resolved.status() != DisplayStatus.FINISHED) {
            sb.append(label).append(": ");
            if (!job.hasBoundRunForStop()) {
                sb.append("unavailable (no verified, individually addressable run)");
            } else if (job.isCancellationPending()) {
                sb.append("pending");
            } else if (attempt.crawlStop() != null) {
                sb.append("unconfirmed");
            } else if (observation != null && observation.isCurrentRunningFor(job, now, ScanEngineObservation.DEFAULT_STALE_AFTER)) {
                sb.append(job.isCancellationRequested() ? "unconfirmed" : "available");
            } else {
                sb.append("unavailable (no fresh observation of the original run)");
            }
            sb.append('\n');
        }
        if (attempt != null && attempt.crawlStop() != null) {
            sb.append(label).append(" Delivery: ").append(attempt.crawlStop().acknowledged()
                    ? "acknowledged" : "unconfirmed").append('\n');
        }
    }

    private void appendStopEvidence(StringBuilder sb, ScanJob job, ScanEngineObservation observation, Instant now) {
        if (job.getStatus() == ScanJobStatus.STOPPED && job.requiresCompanionStop()
                && job.getCancelRequestedAt() != null && job.hasBoundRunForStop()) {
            sb.append("\nCancellation Requested: ").append(job.getCancelRequestedAt());
            if (observation != null && observation.isVerifiedStopFor(job, now) && job.followsCrawlStop(observation)) {
                sb.append("\nThe companion confirmed this ").append(job.getType().isActiveFamily() ? "scan" : "crawl")
                        .append(" stopped. The cause remains unconfirmed.");
            }
        }
    }

    public String formatJobDetail(ScanJob job, int queuePosition, Instant now, ScanEngineObservation observation) {
        return formatJobDetail(job, queuePosition, now, observation, null);
    }

    public String formatJobDetail(ScanJob job, int queuePosition, Instant now, ScanEngineObservation observation,
                                  String reportStatus) {
        ResolvedScanStatus resolved = ResolvedScanStatus.resolve(job, observation, now);
        StringBuilder sb = statusHeader("Scan job details", job, resolved, observation, now, reportStatus).append('\n')
                .append(formatProgress(resolved)).append('\n')
                .append("Submitted: ").append(job.getCreatedAt());

        if (job.getStartedAt() != null) {
            sb.append('\n').append("Started: ").append(job.getStartedAt());
        }
        if (job.getCompletedAt() != null) {
            sb.append('\n').append("Completed: ").append(job.getCompletedAt());
        }
        ScanJob.LaunchAttempt attempt = job.getLaunchAttempt();
        if (attempt != null
                && (job.getStatus() == ScanJobStatus.TRACKING_LOST
                        || (job.getStatus() == ScanJobStatus.START_OUTCOME_UNKNOWN && !resolved.projectedFromObservation()))) {
            sb.append('\n').append("Launch Attempt ID: ").append(attempt.id())
                    .append('\n').append("Reconciliation Version: ").append(attempt.resolutionVersion());
        }
        appendStopEvidence(sb, job, observation, now);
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
        // The stored launch diagnostic predates this verified observation.
        if (!resolved.projectedFromObservation() && resolved.status() != DisplayStatus.STOPPED
                && hasText(job.getLastError()) && !isWaitingForEngine(job)
                && job.getStatus() != ScanJobStatus.TRACKING_LOST) {
            sb.append('\n').append("Last Error: ").append(job.getLastError());
        }
        appendEngineWaitDetail(sb, job);
        appendCancellationDetail(sb, job, resolved);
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
        if (resolved.projectedFromObservation() || job.awaitingCompanionStop()) {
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
        if (job.getStatus() != ScanJobStatus.TRACKING_LOST && job.isCancellationRequested()) {
            return job.getStatus().name() + (job.isCancellationPending()
                    ? " (cancellation pending)" : " (cancellation unconfirmed; automatic stop retries ended)");
        }
        return job.getStatus().name();
    }

    private String formatProgress(ResolvedScanStatus resolved) {
        return switch (resolved.progressMode()) {
            case PERCENTAGE -> resolved.progressPercent() == null
                    ? "Progress: unknown" : "Progress: " + resolved.progressPercent() + "%";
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

    private void appendCancellationDetail(StringBuilder output, ScanJob job, ResolvedScanStatus resolved) {
        if (job.isCancellationRequested()) {
            output.append('\n').append("Cancellation Requested: ").append(job.getCancelRequestedAt());
            if (resolved.status() == DisplayStatus.INTERRUPTED
                    || (job.getStatus() == ScanJobStatus.TRACKING_LOST && !job.isCancellationPending())) return;
            output.append('\n').append("Cancellation Retry Deadline: ").append(job.getCancelDeadlineAt());
            if (resolved.status() == DisplayStatus.STOPPED || resolved.status() == DisplayStatus.FINISHED) return;
            if (job.usesObservedStop()) {
                String subject = job.getType().isActiveFamily() ? "scan" : "crawl";
                if (job.getLaunchAttempt().crawlStop() != null) {
                    output.append("\nAwaiting confirmation from the original ").append(subject).append('.');
                } else if (job.isCancellationPending()) {
                    output.append("\nWaiting for a fresh observation and permission to stop the original ").append(subject).append('.');
                }
            } else if (job.getCancelNextAttemptAt() != null) {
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
            case INTERRUPTED -> "INTERRUPTED";
            case CANCELLED -> "CANCELLED";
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
