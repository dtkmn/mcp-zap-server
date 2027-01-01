package mcp.server.zap.core.service;

import mcp.server.zap.core.history.ScanHistoryLedgerService;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Service;

/**
 * MCP adapter for the shared scan history and release-evidence ledger.
 */
@Service
public class ScanHistoryMcpToolsService {
    private static final String STATUS_FILTER_DESCRIPTION =
            "Optional case-insensitive filter on the displayed status. Jobs use queued, starting, start_outcome_unknown, "
                    + "running, tracking_lost, stopped, interrupted, succeeded, failed, or cancelled. "
                    + "Use interrupted for a verified ZAP restart without a confirmed outcome. Use stopped for a verified stop "
                    + "even if the queue slot is still held. Historical direct scans use started. Reports use generated. "
                    + "Omit or leave blank for all statuses.";
    private final ScanHistoryLedgerService scanHistoryLedgerService;

    public ScanHistoryMcpToolsService(ScanHistoryLedgerService scanHistoryLedgerService) {
        this.scanHistoryLedgerService = scanHistoryLedgerService;
    }

    @Tool(
            name = "zap_scan_history_list",
            description = """
                    List accessible scan jobs, historical scans and reports, newest recorded time first.
                    When 'Next cursor' is present, repeat the same filters and pass that value as cursor
                    to read older entries. Omit cursor to start again at the newest entry.
                    """
    )
    public String listHistory(
            @ToolParam(required = false, description = "Optional evidence type filter: scan_job, scan_run, or report_artifact") String evidenceType,
            @ToolParam(required = false, description = STATUS_FILTER_DESCRIPTION) String status,
            @ToolParam(required = false, description = "Optional target or artifact substring filter") String target,
            @ToolParam(required = false, description = "Positive page size, capped at the configured maximum (default 50)") Integer limit,
            @ToolParam(required = false, description = "Inclusive recorded time, ISO 8601 with offset, e.g. 2026-05-01T00:00:00Z") String from,
            @ToolParam(required = false, description = "Exclusive recorded time, ISO 8601 with offset, e.g. 2026-06-01T00:00:00Z") String to,
            @ToolParam(required = false, description = "Next cursor returned by the previous page for the same filters") String cursor
    ) {
        return scanHistoryLedgerService.listHistory(evidenceType, status, target, limit, from, to, cursor);
    }

    @Tool(
            name = "zap_scan_history_get",
            description = "Read one scan history or release-evidence entry by ID."
    )
    public String getHistoryEntry(
            @ToolParam(description = "Entry ID returned by zap_scan_history_list") String entryId
    ) {
        return scanHistoryLedgerService.getHistoryEntry(entryId);
    }

    @Tool(
            name = "zap_scan_history_export",
            description = """
                    Export scan history as inline JSON text for internal evidence processing; no export file is created.
                    Use zap_scan_history_list for a readable listing, zap_scan_history_release_evidence for a summary bundle,
                    or zap_scan_history_customer_handoff for a customer-facing summary.
                    Returns version, generatedAt, retentionDays, entryCount, and entries containing scan/job/artifact records,
                    including internal IDs, paths, and metadata; review before sharing.
                    Only records accessible to the caller in the current workspace are included, newest first.
                    Omitted or blank filters select all accessible records; supplied filters combine with AND.
                    The snapshot is capped by limit, has no pagination, and returns an empty entries array when nothing matches.
                    It does not start scans or contact targets. Querying may delete expired stored ledger entries under
                    the configured retention policy; it does not refresh scan outcomes from ZAP.
                    """
    )
    public String exportHistory(
            @ToolParam(required = false, description = "Optional case-insensitive exact type filter: scan_job, scan_run, or report_artifact. Omit or leave blank for all types.") String evidenceType,
            @ToolParam(required = false, description = STATUS_FILTER_DESCRIPTION) String status,
            @ToolParam(required = false, description = "Optional case-insensitive substring of the target URL, target display name, or artifact location, e.g. api.example.com. Omit or leave blank for all targets.") String target,
            @ToolParam(required = false, description = "Positive maximum number of entries. Omission uses the configured export maximum (500 by default); larger values are capped to that maximum. Zero or negative values are rejected.") Integer limit
    ) {
        return scanHistoryLedgerService.exportHistory(evidenceType, status, target, limit);
    }

    @Tool(
            name = "zap_scan_history_release_evidence",
            description = "Export a release or pilot handoff evidence bundle with summary counts, target coverage, warnings, and bounded ledger entries."
    )
    public String exportReleaseEvidence(
            @ToolParam(required = false, description = "Optional release, pilot, or handoff label included in the exported bundle") String releaseName,
            @ToolParam(required = false, description = "Optional target or artifact substring filter for the evidence window") String target,
            @ToolParam(required = false, description = "Optional maximum entries to export, bounded by server configuration") Integer limit
    ) {
        return scanHistoryLedgerService.exportReleaseEvidence(releaseName, target, limit);
    }

    @Tool(
            name = "zap_scan_history_customer_handoff",
            description = "Generate a customer-safe Markdown handoff summary from scan history without raw internal IDs, backend references, workspace IDs, or metadata."
    )
    public String exportCustomerHandoff(
            @ToolParam(required = false, description = "Optional release, pilot, or customer handoff label included in the summary") String handoffName,
            @ToolParam(required = false, description = "Optional evidence-window selector used internally; the raw selector is never echoed in customer-facing output") String target,
            @ToolParam(required = false, description = "Optional maximum entries to review, bounded by server configuration") Integer limit
    ) {
        return scanHistoryLedgerService.exportCustomerHandoff(handoffName, target, limit);
    }
}
