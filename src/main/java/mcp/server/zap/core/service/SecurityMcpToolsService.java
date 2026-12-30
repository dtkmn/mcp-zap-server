package mcp.server.zap.core.service;

import java.util.Locale;
import mcp.server.zap.core.gateway.ArtifactRecord;
import mcp.server.zap.core.gateway.EngineAdapter;
import mcp.server.zap.core.gateway.EngineCapability;
import mcp.server.zap.core.gateway.GatewayRecordFactory;
import mcp.server.zap.core.gateway.TargetDescriptor;
import mcp.server.zap.core.model.ScanJob;
import mcp.server.zap.core.service.authz.ToolActionAvailability;
import mcp.server.zap.core.service.authz.ToolScopeRegistry;
import mcp.server.zap.report.RetainedReportFormat;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Service;

/**
 * MCP tools for crawling, active scans, findings, and reports.
 */
@Service
public class SecurityMcpToolsService {
    private static final String DEFINITION_TYPE_OPENAPI = "openapi";
    private static final String SOURCE_KIND_CONTENT = "content";
    private static final String REPORT_FORMAT_HTML = "html";
    private static final String REPORT_FORMAT_JSON = "json";
    private static final String NEXT_ACTIONS_HEADER = "Next Actions:";
    private static final String OPERATION_REPORT_HELP =
            "An operationId selects only that operation's active findings and excludes passive alerts and other runs.";
    private static final String FINDINGS_SCOPE_NOTICE =
            "The shared ZAP session may contain alerts from multiple scans of this target. This tool cannot isolate a single scan.";

    private final ScanWorkflowService scanWorkflowService;
    private final ActiveScanService activeScanService;
    private final ReportService reportService;
    private final FindingsService findingsService;
    private final OpenApiService openApiService;
    private final EngineAdapter engineAdapter;
    private final GatewayRecordFactory gatewayRecordFactory;
    private final ToolActionAvailability toolActionAvailability;

    public SecurityMcpToolsService(ScanWorkflowService scanWorkflowService,
                                   ActiveScanService activeScanService,
                                   ReportService reportService,
                                   FindingsService findingsService,
                                   OpenApiService openApiService,
                                   EngineAdapter engineAdapter,
                                   GatewayRecordFactory gatewayRecordFactory,
                                   ToolActionAvailability toolActionAvailability) {
        this.scanWorkflowService = scanWorkflowService;
        this.activeScanService = activeScanService;
        this.reportService = reportService;
        this.findingsService = findingsService;
        this.openApiService = openApiService;
        this.engineAdapter = engineAdapter;
        this.gatewayRecordFactory = gatewayRecordFactory;
        this.toolActionAvailability = toolActionAvailability;
    }

    @Tool(
            name = "zap_target_import",
            description = """
                    Import an OpenAPI/Swagger definition, GraphQL schema, or SOAP WSDL to prepare API endpoints for testing.
                    Use when you have an API definition; use zap_crawl_start to discover ordinary web pages.
                    Requires a reachable, configured ZAP instance with the matching OpenAPI, GraphQL, or SOAP add-on.
                    Import changes the current ZAP session and may send requests to the definition source and API targets;
                    use only authorized targets. It does not start an active scan: after reviewing import messages,
                    call zap_attack_start with the API target URL only when active testing is permitted and approved.
                    Content mode accepts actual OpenAPI JSON/YAML text with a required full HTTP(S) hostOverride
                    and an explicitly enabled shared filesystem; it cannot read chat attachments automatically.
                    Returns an Operation ID, definition type, source kind and import status. Use zap_operation_status
                    with zap:scan:read to read this receipt. Importing requires zap:api:import.
                    URL and file imports can return brief diagnostics. Content imports withhold
                    contents, internal paths and raw warning text. Review warnings before proceeding.
                    Invalid inputs, blocked URLs, and ZAP API failures raise errors.
                    """
    )
    public String importTargetDefinition(
            @ToolParam(description = "Required definition format: openapi (OpenAPI/Swagger), graphql (GraphQL schema), or soap (WSDL). Case-insensitive.") String definitionType,
            @ToolParam(description = "Required source mode: url for a definition ZAP downloads, file for a definition on ZAP's filesystem, or content for self-contained OpenAPI JSON/YAML text. Content is OpenAPI-only and requires configured shared staging. Case-insensitive.") String sourceKind,
            @ToolParam(description = "Required definition URL, ZAP-readable file path, or actual JSON/YAML text when sourceKind=content. A chat attachment name, client-local path or inaccessible resource URI is not definition content. Content imports are bounded to 1 MiB and reject external references and YAML aliases.") String source,
            @ToolParam(required = false, description = "Required for graphql: HTTP(S) API endpoint to test, for example https://api.example.com/graphql; must be reachable by ZAP and allowed by server URL policy. Ignored for openapi and soap.") String endpointUrl,
            @ToolParam(required = false, description = "OpenAPI target override allowed by server URL policy. Required full HTTP(S) URL for content imports, for example https://api.example.com/v1. URL/file imports also allow authority/path with an explicit host, for example api.example.com:9090/v1; omit only for trusted definition-derived targets constrained by ZAP egress controls. Ignored for graphql and soap.") String hostOverride
    ) {
        gatewayRecordFactory.requireCapability(engineAdapter, EngineCapability.TARGET_IMPORT, "target import");
        String normalizedType = normalizeDefinitionType(definitionType);
        String normalizedSourceKind = normalizeSourceKind(sourceKind);
        if (SOURCE_KIND_CONTENT.equals(normalizedSourceKind) && !DEFINITION_TYPE_OPENAPI.equals(normalizedType)) {
            throw new IllegalArgumentException("sourceKind=content is supported only for OpenAPI definitions");
        }
        String normalizedSource = SOURCE_KIND_CONTENT.equals(normalizedSourceKind) ? source : requireText(source, "source");
        String delegateResponse = importDefinition(
                normalizedType,
                normalizedSourceKind,
                normalizedSource,
                endpointUrl,
                hostOverride
        );
        return formatImportMessage(normalizedType, normalizedSourceKind, delegateResponse);
    }

    @Tool(
            name = "zap_crawl_start",
            description = "Queue a crawl of a target host or root URL. All storage backends use the protected scan queue. Keep the returned operation ID to check status or stop the crawl. Use strategy=http for traditional server-rendered sites or strategy=client for JavaScript-driven apps using Client Spider. strategy=browser selects the AJAX Spider API and is deprecated for new crawls; prefer explicit strategy=client for future intentional browser crawls while keeping existing operation IDs. strategy=auto selects HTTP Spider without automatic fallback. Auto does not detect JavaScript coverage. Client Spider requires the Client Side Integration add-on and headless Firefox. Prepared browser authentication sessions require strategy=client; prepared HTTP form-login sessions require http or auto."
    )
    public String startCrawl(
            @ToolParam(description = "Target host or root URL to crawl, for example https://app.example.com or https://app.example.com/admin") String targetUrl,
            @ToolParam(required = false, description = "Optional crawl strategy: auto selects HTTP without automatic fallback, http for traditional link discovery, client for Client Spider on JavaScript-driven apps (preferred for new browser crawls), or browser for the AJAX Spider API (deprecated for new crawls; remains AJAX without automatic remap). Auto does not detect JavaScript coverage.") String strategy,
            @ToolParam(required = false, description = "Optional idempotency key for reusing the same queued request; different parameters with the same key are rejected.") String idempotencyKey,
            @ToolParam(required = false, description = "Optional session ID from zap_auth_session_prepare. Use a kind=browser profile with strategy=client, or a kind=form profile with http/auto. The deprecated browser strategy means AJAX Spider and rejects authSessionId.") String authSessionId
    ) {
        return scanWorkflowService.startCrawl(targetUrl, strategy, idempotencyKey, authSessionId);
    }

    @Tool(
            name = ToolScopeRegistry.OPERATION_STATUS,
            description = "Check an API import, crawl or active scan using its original MCP Operation ID. Requires zap:scan:read. "
                    + "Import receipts show the recorded outcome and original context availability. For scans, returns the operation type, "
                    + "latest recorded status, available progress and any restrictions on stopping it. "
                    + "A stop request or 100% progress alone does not confirm completion."
    )
    public String getOperationStatus(
            @ToolParam(description = "Original Operation ID returned by zap_target_import, zap_crawl_start or zap_attack_start") String operationId
    ) {
        return scanWorkflowService.getOperationStatus(operationId);
    }

    @Tool(
            name = ToolScopeRegistry.OPERATION_STOP,
            description = "Request a stop for a crawl or active scan using its original MCP Operation ID. "
                    + "A request can be pending or unavailable. Check zap_operation_status with the same ID "
                    + "to confirm the final outcome."
    )
    public String stopOperation(
            @ToolParam(description = "Original Operation ID returned by zap_crawl_start or zap_attack_start") String operationId
    ) {
        return scanWorkflowService.stopOperation(operationId);
    }

    @Tool(
            name = "zap_scan_policies_list",
            description = "List the active-scan policies currently configured in ZAP so you can inspect a policy before choosing it for zap_attack_start. This reads policy names without starting a scan or changing policy rules. Requires zap:scan:policy:read. Policy inspection does not reserve or freeze the configuration for a later scan."
    )
    public String listScanPolicies() {
        StringBuilder output = new StringBuilder(activeScanService.listScanPolicies())
                .append('\n').append(NEXT_ACTIONS_HEADER).append('\n');
        appendAction(output, "zap_scan_policy_view", "- Inspect: call zap_scan_policy_view with a listed policy name to review its rules.");
        appendAction(output, "zap_attack_start", "- Approved testing: call zap_attack_start with the selected policy name only when active testing of the target is authorized.");
        return output.toString().trim();
    }

    @Tool(
            name = "zap_scan_policy_view",
            description = "Inspect a currently configured active-scan policy: category and rule counts, enabled state, attack strength and alert threshold. Rule details honor ruleFilter and limit; the summary still describes the whole policy. This reads configuration without starting a scan or changing policy rules. Requires zap:scan:policy:read. Policy inspection does not reserve or freeze the configuration for a later scan."
    )
    public String viewScanPolicy(
            @ToolParam(description = "Required policy name returned by zap_scan_policies_list. Matching is case-insensitive.") String scanPolicyName,
            @ToolParam(required = false, description = "Optional exact rule ID or category ID, or case-insensitive rule-name substring. Omit to include all rules.") String ruleFilter,
            @ToolParam(required = false, description = "Maximum rule details to return: a whole number from 1 to 100, default 25.") String limit
    ) {
        StringBuilder output = new StringBuilder(activeScanService.viewScanPolicy(scanPolicyName, ruleFilter, limit))
                .append('\n').append(NEXT_ACTIONS_HEADER).append('\n');
        appendAction(output, "zap_scan_policies_list", "- Other policies: call zap_scan_policies_list to inspect the available names.");
        appendAction(output, "zap_scan_policy_view", "- More rules: call zap_scan_policy_view with a narrower ruleFilter or a higher limit, up to 100.");
        appendAction(output, "zap_attack_start", "- Approved testing: call zap_attack_start with the selected policy name only when active testing of the target is authorized.");
        return output.toString().trim();
    }

    @Tool(
            name = "zap_attack_start",
            description = "Queue an active scan of an authorized target host or base URL after crawling or importing the target. All storage backends use the protected scan queue. Keep the returned operation ID to check status or stop the scan. If you supply authSessionId, it must be a prepared form-login session."
    )
    public String startAttack(
            @ToolParam(description = "Target host or base URL to attack, for example https://app.example.com or https://app.example.com/api") String targetUrl,
            @ToolParam(required = false, description = "Optional recurse flag (default: true)") String recurse,
            @ToolParam(required = false, description = "Optional active-scan policy name. Use zap_scan_policies_list and zap_scan_policy_view to inspect configured policies; omit to use ZAP's default policy.") String policy,
            @ToolParam(required = false, description = "Optional idempotency key for reusing the same queued request; different parameters with the same key are rejected.") String idempotencyKey,
            @ToolParam(required = false, description = "Optional form-login session ID returned by zap_auth_session_prepare.") String authSessionId
    ) {
        return scanWorkflowService.startAttack(targetUrl, recurse, policy, idempotencyKey, authSessionId);
    }

    @Tool(
            name = "zap_findings_snapshot",
            description = "Export a normalized findings snapshot with measured ZAP version and installed add-on inventory as JSON for a required target baseUrl covered by scan evidence visible to the caller, so CI or release workflows can save a baseline. Unavailable scanner identity is explicitly marked incomplete. "
                    + FINDINGS_SCOPE_NOTICE
    )
    public String exportFindingsSnapshot(
            @ToolParam(description = "Required nonblank target base URL covered by scan evidence visible to the caller") String baseUrl
    ) {
        return findingsService.exportFindingsSnapshot(baseUrl);
    }

    @Tool(
            name = "zap_findings_diff",
            description = "Compare current findings for a required target baseUrl covered by scan evidence visible to the caller against a previously exported findings snapshot. New/resolved counts require matching complete scanner inventories; otherwise only informational observed changes are reported. Matching inventory does not prove application remediation or equal scan coverage. "
                    + FINDINGS_SCOPE_NOTICE
    )
    public String diffFindings(
            @ToolParam(description = "Required nonblank target base URL covered by scan evidence visible to the caller") String baseUrl,
            @ToolParam(description = "JSON findings snapshot returned earlier by zap_findings_snapshot") String baselineSnapshot,
            @ToolParam(description = "Maximum grouped result lines to render") Integer maxGroups
    ) {
        return findingsService.diffFindings(baseUrl, baselineSnapshot, maxGroups);
    }

    @Tool(
            name = "zap_findings_summary",
            description = "Summarize recorded alerts by risk, including while a scan is in progress. "
                    + FINDINGS_SCOPE_NOTICE
                    + " Alert counts do not establish scan completion, coverage, or safety. Requires a nonblank target baseUrl covered by scan evidence visible to the caller."
    )
    public String getFindingsSummary(
            @ToolParam(description = "Required nonblank target base URL covered by scan evidence visible to the caller, for example https://app.example.com/admin") String baseUrl
    ) {
        gatewayRecordFactory.requireCapability(engineAdapter, EngineCapability.FINDINGS_READ, "findings read");
        String normalizedBaseUrl = trimToEmpty(baseUrl);
        TargetDescriptor target = gatewayRecordFactory.optionalTarget(normalizedBaseUrl, TargetDescriptor.Kind.WEB);
        String findingsSummary = findingsService.getFindingsSummary(normalizedBaseUrl);
        return formatFindingsSummary(targetScope(target), findingsSummary);
    }

    @Tool(
            name = "zap_findings_details",
            description = "Drill into findings after reading the summary. "
                    + FINDINGS_SCOPE_NOTICE
                    + " Requires a nonblank target baseUrl covered by scan evidence visible to the caller. By default this returns grouped details for matching alerts. Set includeInstances=true when you need bounded raw alert occurrences with concrete URLs, params, evidence, or attack samples."
    )
    public String getFindingsDetails(
            @ToolParam(description = "Required nonblank target base URL covered by scan evidence visible to the caller") String baseUrl,
            @ToolParam(required = false, description = "Optional plugin ID filter when you already know the ZAP alert/plugin identifier to inspect") String pluginId,
            @ToolParam(required = false, description = "Optional alert name filter when you want one alert family only") String alertName,
            @ToolParam(required = false, description = "Optional true to include bounded raw instances with concrete URLs and evidence; false returns grouped detail blocks") Boolean includeInstances,
            @ToolParam(required = false, description = "Optional instance limit used only when includeInstances is true") Integer limit
    ) {
        gatewayRecordFactory.requireCapability(engineAdapter, EngineCapability.FINDINGS_READ, "findings read");
        String normalizedBaseUrl = trimToEmpty(baseUrl);
        String normalizedPluginId = trimToEmpty(pluginId);
        String normalizedAlertName = trimToEmpty(alertName);
        TargetDescriptor target = gatewayRecordFactory.optionalTarget(normalizedBaseUrl, TargetDescriptor.Kind.WEB);
        String findingsDetails = Boolean.TRUE.equals(includeInstances)
                ? findingsService.getAlertInstances(normalizedBaseUrl, normalizedPluginId, normalizedAlertName, limit)
                : findingsService.getAlertDetails(normalizedBaseUrl, normalizedPluginId, normalizedAlertName);
        return formatFindingsDetails(
                targetScope(target),
                normalizedPluginId,
                normalizedAlertName,
                includeInstances,
                limit,
                findingsDetails
        );
    }

    @Tool(
            name = "zap_report_generate",
            description = "Generate a target or full-session report after passive analysis drains. For one completed run, supply only its operationId to retrieve its retained JSON report. "
                    + OPERATION_REPORT_HELP + " Unverified runs are unavailable."
    )
    public String generateReport(
            @ToolParam(required = false, description = "Optional absolute HTTP(S) origin or path prefix. Omit both baseUrl and operationId for the full session.") String baseUrl,
            @ToolParam(required = false, description = "Optional report format: html for human reading or json for machine processing") String format,
            @ToolParam(required = false, description = "Optional light/dark theme for full-session HTML. Target-scoped HTML uses the standard template's default appearance; JSON has no theme.") String theme,
            @ToolParam(required = false, description = "Signed operation ID for one completed active scan. Requires the report companion or previously retained evidence. Omit baseUrl and theme.") String operationId
    ) {
        gatewayRecordFactory.requireCapability(engineAdapter, EngineCapability.REPORT_GENERATE, "report generation");
        if (operationId != null) {
            if (baseUrl != null || theme != null || (format != null && !"json".equalsIgnoreCase(format.trim()))) {
                throw new IllegalArgumentException("An operation report requires JSON without baseUrl or theme");
            }
            var job = scanWorkflowService.completedReportJob(requireText(operationId, "operationId"));
            String location;
            if (job.hasDatabaseReport()) {
                reportService.requireDatabaseReport(job);
                location = "Storage: PostgreSQL";
            } else {
                location = "Path: " + reportService.retainedReport(job);
            }
            StringBuilder output = new StringBuilder("Retained report.\n").append(RetainedReportFormat.SCOPE)
                    .append("\nAn empty report does not prove full coverage.\nFormat: json\nScope: Job ")
                    .append(job.getId()).append('\n').append(location).append('\n').append(NEXT_ACTIONS_HEADER).append('\n');
            appendAction(output, "zap_report_read", "- Report readback: call zap_report_read with the original operationId.");
            appendChunkReadAction(output);
            return output.toString().trim();
        }
        String normalizedFormat = normalizeReportFormat(format);
        String normalizedTheme = hasText(theme) ? theme.trim() : "light";
        String normalizedBaseUrl = trimToEmpty(baseUrl);
        String displayedTheme = "json".equals(normalizedFormat) ? "not applicable"
                : hasText(normalizedBaseUrl) ? "engine default" : normalizedTheme;
        TargetDescriptor target = gatewayRecordFactory.optionalTarget(normalizedBaseUrl, TargetDescriptor.Kind.WEB);
        String reportPath = reportService.generateReport(
                reportTemplateFor(normalizedFormat),
                normalizedTheme,
                normalizedBaseUrl
        );
        ArtifactRecord artifact = gatewayRecordFactory.reportArtifact(engineAdapter, target, reportPath, normalizedFormat);
        return new StringBuilder()
                .append("Report generated.\n")
                .append("Format: ").append(normalizedFormat).append('\n')
                .append("Theme: ").append(displayedTheme).append('\n')
                .append("Scope: ").append(targetScope(artifact.target())).append('\n')
                .append("Path: ").append(artifact.location()).append('\n')
                .append(reportNextActions(targetScope(artifact.target())))
                .toString();
    }

    @Tool(
            name = "zap_report_read",
            description = "Preview a saved report. Supply exactly one of reportPath or the original operationId "
                    + "of a completed active scan. " + OPERATION_REPORT_HELP
                    + " An AVAILABLE report needs no generation step. Use zap_report_read_chunk for complete retrieval."
    )
    public String readReport(
            @ToolParam(required = false, description = "Report path returned by zap_report_generate") String reportPath,
            @ToolParam(required = false, description = "Maximum characters to return (optional, default: 20000, max: 200000)") Integer maxChars,
            @ToolParam(required = false, description = "Original MCP Operation ID for the saved per-run JSON report") String operationId
    ) {
        ScanJob job = resolveReadJob(reportPath, operationId);
        String location;
        String report;
        if (job != null && job.hasDatabaseReport()) {
            location = "Storage: PostgreSQL";
            report = reportService.readDatabaseReport(job, maxChars);
        } else {
            String path = job == null ? requireText(reportPath, "reportPath") : reportService.savedReportPath(job);
            location = "Path: " + path;
            report = reportService.readReport(path, maxChars);
        }
        StringBuilder output = new StringBuilder("Report readback.\n");
        if (job != null) output.append(RetainedReportFormat.SCOPE).append('\n');
        output.append(location).append('\n')
                .append("Use: review the generated artifact before attaching it to internal or customer-facing evidence.\n")
                .append(NEXT_ACTIONS_HEADER).append('\n');
        appendAction(output, "zap_report_read_chunk", "- Complete report: if truncated, call zap_report_read_chunk from offset 0, then follow nextOffset with the returned artifactSha256 until endOfFile is true.");
        appendAction(output, "zap_scan_history_release_evidence", "- Internal evidence: call zap_scan_history_release_evidence for the same target or evidence window.");
        appendAction(output, "zap_scan_history_customer_handoff", "- Customer summary: call zap_scan_history_customer_handoff only after reviewing report content and release-evidence warnings.");
        return output.append('\n').append(report).toString();
    }

    public String readReport(String reportPath, Integer maxChars) {
        return readReport(reportPath, maxChars, null);
    }

    @Tool(
            name = "zap_report_read_chunk",
            description = "Retrieve a saved UTF-8 report in bounded JSON pages by reportPath or original operationId. "
                    + "Supply exactly one and reuse it on each page. Append content in order, follow nextOffset until "
                    + "endOfFile=true, and supply the first page's artifactSha256 as expectedSha256 on later pages. "
                    + "Offsets and maxChars count Unicode code points. The SHA-256 identifies the full UTF-8 artifact (up to 50 MiB). "
                    + "PostgreSQL reports have no file path. " + OPERATION_REPORT_HELP
    )
    public ReportService.ReportChunk readReportChunk(
            @ToolParam(required = false, description = "Report path returned by zap_report_generate") String reportPath,
            @ToolParam(required = false, description = "Starting Unicode code point offset (default: 0)") Long offset,
            @ToolParam(required = false, description = "Maximum Unicode code points in this page (default: 20000, maximum: 200000)") Integer maxChars,
            @ToolParam(required = false, description = "Full artifact SHA-256 from the first page; subsequent pages reject a changed report") String expectedSha256,
            @ToolParam(required = false, description = "Original MCP Operation ID for the saved per-run JSON report") String operationId
    ) {
        ScanJob job = resolveReadJob(reportPath, operationId);
        if (job == null) {
            return reportService.readReportChunk(requireText(reportPath, "reportPath"), offset, maxChars, expectedSha256);
        }
        var page = job.hasDatabaseReport()
                ? reportService.readDatabaseReportChunk(job, offset, maxChars, expectedSha256)
                : reportService.readReportChunk(reportService.savedReportPath(job), offset, maxChars, expectedSha256);
        return page.forOperation();
    }

    public ReportService.ReportChunk readReportChunk(String reportPath, Long offset, Integer maxChars, String expectedSha256) {
        return readReportChunk(reportPath, offset, maxChars, expectedSha256, null);
    }

    private ScanJob resolveReadJob(String reportPath, String operationId) {
        if ((reportPath == null) == (operationId == null)) {
            throw new IllegalArgumentException("Supply exactly one of reportPath or operationId");
        }
        return operationId == null ? null : scanWorkflowService.completedReportJob(requireText(operationId, "operationId"));
    }

    private String importDefinition(String definitionType,
                                    String sourceKind,
                                    String source,
                                    String endpointUrl,
                                    String hostOverride) {
        return switch (definitionType) {
            case DEFINITION_TYPE_OPENAPI -> switch (sourceKind) {
                case "url" -> openApiService.importOpenApiSpec(source, hostOverride);
                case "file" -> openApiService.importOpenApiSpecFile(source, hostOverride);
                case SOURCE_KIND_CONTENT -> openApiService.importOpenApiContent(source, hostOverride);
                default -> throw new IllegalStateException("Unexpected OpenAPI source kind: " + sourceKind);
            };
            case "graphql" -> {
                String normalizedEndpointUrl = requireText(endpointUrl, "endpointUrl");
                yield switch (sourceKind) {
                    case "url" -> openApiService.importGraphqlSchemaUrl(normalizedEndpointUrl, source);
                    case "file" -> openApiService.importGraphqlSchemaFile(normalizedEndpointUrl, source);
                    default -> throw new IllegalStateException("Unexpected GraphQL source kind: " + sourceKind);
                };
            }
            case "soap" -> switch (sourceKind) {
                case "url" -> openApiService.importSoapWsdlUrl(source);
                case "file" -> openApiService.importSoapWsdlFile(source);
                default -> throw new IllegalStateException("Unexpected SOAP source kind: " + sourceKind);
            };
            default -> throw new IllegalStateException("Unexpected definition type: " + definitionType);
        };
    }

    private String formatImportMessage(String definitionType,
                                       String sourceKind,
                                       String delegateResponse) {
        return "Target import result.\nDefinition Type: " + definitionType + "\nSource Kind: " + sourceKind
                + (SOURCE_KIND_CONTENT.equals(sourceKind) ? "\nSource: client-supplied definition (contents withheld)" : "")
                + "\n\n" + delegateResponse;
    }

    private String formatFindingsSummary(String baseUrl, String delegateResponse) {
        StringBuilder output = new StringBuilder()
                .append("Findings summary.\n")
                .append("Scope: ").append(hasText(baseUrl) ? baseUrl : "All targets").append('\n')
                .append(FINDINGS_SCOPE_NOTICE).append('\n')
                .append("Use: first-pass triage before drilldown or report generation.\n")
                .append(NEXT_ACTIONS_HEADER).append('\n');
        appendAction(output, "zap_findings_details", "- Drill down: call zap_findings_details for one alert family or concrete instances when you need evidence.");
        appendAction(output, "zap_report_generate", "- Report: call zap_report_generate after the requested crawl or attack has finished and passive analysis has drained; alert counts do not establish completion.");
        return output.append('\n').append(delegateResponse).toString();
    }

    private String formatFindingsDetails(String baseUrl,
                                         String pluginId,
                                         String alertName,
                                         Boolean includeInstances,
                                         Integer limit,
                                         String delegateResponse) {
        StringBuilder output = new StringBuilder()
                .append("Findings details.\n")
                .append("Scope: ").append(hasText(baseUrl) ? baseUrl : "All targets").append('\n')
                .append(FINDINGS_SCOPE_NOTICE).append('\n')
                .append("Mode: ").append(Boolean.TRUE.equals(includeInstances) ? "raw instances" : "grouped details").append('\n');
        if (hasText(pluginId)) {
            output.append("Plugin ID Filter: ").append(pluginId).append('\n');
        }
        if (hasText(alertName)) {
            output.append("Alert Name Filter: ").append(alertName).append('\n');
        }
        if (Boolean.TRUE.equals(includeInstances) && limit != null) {
            output.append("Requested Limit: ").append(limit).append('\n');
        }
        output.append("Use: ")
                .append(Boolean.TRUE.equals(includeInstances)
                        ? "inspect concrete URLs, params, evidence, and attack samples."
                        : "inspect grouped detail before expanding into raw per-occurrence evidence.")
                .append('\n')
                .append(NEXT_ACTIONS_HEADER)
                .append('\n');
        appendAction(output, "zap_report_generate", "- Report: call zap_report_generate when you need a human-shareable artifact.");
        appendAction(output, "zap_scan_history_release_evidence", "- Handoff: after a report exists, call zap_scan_history_release_evidence for internal review.");
        appendAction(output, "zap_scan_history_customer_handoff", "- Customer summary: call zap_scan_history_customer_handoff for the curated external summary after reviewing the report and release-evidence warnings.");
        output.append('\n').append(delegateResponse);
        return output.toString();
    }

    private void appendReadActions(StringBuilder output) {
        appendAction(output, "zap_report_read", "- Report readback: call zap_report_read with the Path above before creating evidence or sharing the artifact.");
        appendChunkReadAction(output);
    }

    private void appendChunkReadAction(StringBuilder output) {
        appendAction(output, "zap_report_read_chunk", "- Large report: use zap_report_read_chunk when the preview is truncated; follow nextOffset with the first artifactSha256.");
    }

    private String reportNextActions(String scope) {
        String targetAdvice = hasText(scope) && !"All targets".equals(scope)
                ? " with target filter " + scope
                : " with a target filter when you need scoped evidence";
        StringBuilder output = new StringBuilder(NEXT_ACTIONS_HEADER).append('\n');
        appendReadActions(output);
        appendAction(output, "zap_scan_history_release_evidence", "- Internal evidence: call zap_scan_history_release_evidence" + targetAdvice + ".");
        appendAction(output, "zap_scan_history_customer_handoff", "- Customer summary: call zap_scan_history_customer_handoff after reviewing release-evidence warnings.");
        return output.toString().trim();
    }

    private void appendAction(StringBuilder output, String toolName, String action) {
        if (toolActionAvailability.canCall(toolName)) {
            output.append(action).append('\n');
        }
    }

    private String normalizeDefinitionType(String definitionType) {
        String normalized = requireText(definitionType, "definitionType").toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case DEFINITION_TYPE_OPENAPI, "graphql", "soap" -> normalized;
            default -> throw new IllegalArgumentException("definitionType must be one of: openapi, graphql, soap");
        };
    }

    private String normalizeSourceKind(String sourceKind) {
        String normalized = requireText(sourceKind, "sourceKind").toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "url", "file", SOURCE_KIND_CONTENT -> normalized;
            default -> throw new IllegalArgumentException("sourceKind must be one of: url, file, content");
        };
    }

    private String normalizeReportFormat(String format) {
        if (!hasText(format)) {
            return REPORT_FORMAT_HTML;
        }
        String normalized = format.trim().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case REPORT_FORMAT_HTML, REPORT_FORMAT_JSON -> normalized;
            default -> throw new IllegalArgumentException("format must be one of: html, json");
        };
    }

    private String reportTemplateFor(String reportFormat) {
        return REPORT_FORMAT_JSON.equals(reportFormat) ? "traditional-json-plus" : "traditional-html-plus";
    }

    private String trimToEmpty(String value) {
        return hasText(value) ? value.trim() : "";
    }

    private String targetScope(TargetDescriptor target) {
        if (target == null || !hasText(target.baseUrl())) {
            return "All targets";
        }
        return target.baseUrl();
    }

    private String requireText(String value, String fieldName) {
        if (!hasText(value)) {
            throw new IllegalArgumentException(fieldName + " cannot be null or blank");
        }
        return value.trim();
    }

    private boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }
}
