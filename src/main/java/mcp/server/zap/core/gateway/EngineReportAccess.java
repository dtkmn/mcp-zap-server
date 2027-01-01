package mcp.server.zap.core.gateway;

import java.util.List;
import java.util.UUID;
import mcp.server.zap.core.exception.QueueRoutingException;

/**
 * Gateway-facing access contract for engine generated reports.
 */
public interface EngineReportAccess {

    List<String> listReportTemplates();

    /** Configured routing cannot infer a job's origin from the primary engine. */
    default boolean requiresAcceptedOrigin() {
        return false;
    }

    /** Opaque identity for this engine session, unavailable on a stock installation. */
    UUID reportSession();

    /** Atomic snapshot of persistent instance identity (when supported) and current report session. */
    default ReportContext reportContext() {
        return new ReportContext(null, reportSession());
    }

    /** Publication must also be verified independently in the queue database. */
    default boolean probeObservationWriter(ReportContext expected, UUID challenge) {
        return false;
    }

    /** Verify the completed run's alert IDs, stage the report and return its file SHA-256. */
    String exportRetainedReport(UUID sessionId, String scanId, UUID requestId);

    /** Verify instance and session identity (when instanceId was recorded), stage the report and return its SHA-256. */
    default String exportRetainedReport(UUID instanceId, UUID sessionId, String scanId, UUID requestId) {
        if (instanceId != null) {
            throw new IllegalStateException("Instance-verified retained report export is not supported");
        }
        return exportRetainedReport(sessionId, scanId, requestId);
    }

    record ReportContext(UUID instanceId, UUID sessionId) {
        public ReportContext {
            if (sessionId == null) {
                throw new IllegalArgumentException("Report context requires a session ID");
            }
        }

        public void requireDestination(ReportContext current) {
            if (current == null || instanceId == null || !instanceId.equals(current.instanceId())) {
                throw new QueueRoutingException("The worker's ZAP primary conflicts with the queued destination.");
            }
            if (!sessionId.equals(current.sessionId())) {
                throw new QueueRoutingException("The original queued ZAP session is no longer available.");
            }
        }
    }

    String generateReport(ReportGenerationRequest request);

    /**
     * Generates a report for the validated, canonical URL prefixes supplied by ReportService.
     * Engines may preserve equivalent root URI spellings, but must not broaden the target scope.
     * The default retains the native filter unchanged.
     */
    default String generateScopedReport(ReportGenerationRequest request) {
        return generateReport(request);
    }

    record ReportGenerationRequest(
            String title,
            String template,
            String theme,
            String description,
            String contexts,
            String sites,
            String sections,
            String includedConfidences,
            String includedRisks,
            String reportFileName,
            String reportFileNamePattern,
            String reportDirectory,
            String display
    ) {
    }
}
