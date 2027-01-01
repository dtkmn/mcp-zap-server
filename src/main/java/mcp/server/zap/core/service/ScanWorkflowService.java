package mcp.server.zap.core.service;

import static mcp.server.zap.core.service.authz.ToolScopeRegistry.OPERATION_STATUS;
import static mcp.server.zap.core.service.authz.ToolScopeRegistry.OPERATION_STOP;
import static mcp.server.zap.core.service.queue.ScanJobResponseFormatter.ORIGINAL_REPORT_PATH_ONLY;

import java.util.Locale;
import mcp.server.zap.core.gateway.EngineAdapter;
import mcp.server.zap.core.gateway.EngineCapability;
import mcp.server.zap.core.gateway.GatewayRecordFactory;
import mcp.server.zap.core.model.ScanJob;
import mcp.server.zap.core.service.auth.bootstrap.AuthBootstrapKind;
import mcp.server.zap.core.service.auth.bootstrap.AuthSessionService;
import mcp.server.zap.core.service.auth.bootstrap.PreparedAuthSession;
import mcp.server.zap.core.service.authz.ToolActionAvailability;
import org.springframework.stereotype.Service;

/**
 * Orchestrates queued crawls and active scans without exposing MCP transport details.
 */
@Service
public class ScanWorkflowService {
    private static final String EXECUTION_MODE_QUEUE = "queue";
    private static final String EXECUTION_MODE_DIRECT = "direct";
    private static final String STRATEGY_ACTIVE = "active";
    private static final String STRATEGY_AUTO = "auto";
    private static final String STRATEGY_BROWSER = "browser";
    private static final String STRATEGY_CLIENT = "client";
    private static final String STRATEGY_HTTP = "http";
    private static final String JOB_ID_PREFIX = "Job ID: ";
    private static final String AUTO_QUEUE_HTTP_NOTE =
            "Auto strategy selects the queued HTTP spider without automatic fallback.";
    private static final String BROWSER_DEPRECATION_NOTE =
            "Deprecation warning: strategy=browser (AJAX Spider) is deprecated for new crawls. "
                    + "Prefer explicit strategy=client (Client Spider) for future intentional crawls. "
                    + "Retain this operation ID and do not replace accepted or held work.";
    private static final String NEXT_ACTIONS_HEADER = "Next Actions:";
    private static final String TRACKING_LOST_GUIDANCE = NEXT_ACTIONS_HEADER
            + "\n- Capacity remains reserved. Keep this operation ID for reference and report the unknown outcome to the requester.";

    private final ScanJobQueueService scanJobQueueService;
    private final AuthSessionService authSessionService;
    private final EngineAdapter engineAdapter;
    private final GatewayRecordFactory gatewayRecordFactory;
    private final ToolActionAvailability toolActionAvailability;
    private final OperationIds operationIds;
    private final ApiImportReceipts importReceipts;

    public ScanWorkflowService(ScanJobQueueService scanJobQueueService,
                               AuthSessionService authSessionService,
                               EngineAdapter engineAdapter,
                               GatewayRecordFactory gatewayRecordFactory,
                               ToolActionAvailability toolActionAvailability,
                               OperationIds operationIds, ApiImportReceipts importReceipts) {
        this.scanJobQueueService = scanJobQueueService;
        this.authSessionService = authSessionService;
        this.engineAdapter = engineAdapter;
        this.gatewayRecordFactory = gatewayRecordFactory;
        this.toolActionAvailability = toolActionAvailability;
        this.operationIds = operationIds;
        this.importReceipts = importReceipts;
    }

    public String startCrawl(String targetUrl, String strategy, String idempotencyKey, String authSessionId) {
        String normalizedTargetUrl = requireText(targetUrl, "targetUrl");
        gatewayRecordFactory.requireCapability(engineAdapter, EngineCapability.CRAWL, "crawling");
        String normalizedStrategy = normalizeCrawlStrategy(strategy);
        PreparedAuthSession preparedAuthSession = resolvePreparedSession(authSessionId, normalizedTargetUrl,
                STRATEGY_CLIENT.equals(normalizedStrategy) ? AuthBootstrapKind.BROWSER : AuthBootstrapKind.FORM);
        return formatStartedOperation(
                normalizedTargetUrl,
                startCrawlOperation(
                        normalizedTargetUrl,
                        normalizedStrategy,
                        trimToNull(idempotencyKey),
                        preparedAuthSession
                )
        );
    }

    public String startAttack(String targetUrl, String recurse, String policy, String idempotencyKey, String authSessionId) {
        String normalizedTargetUrl = requireText(targetUrl, "targetUrl");
        gatewayRecordFactory.requireCapability(engineAdapter, EngineCapability.ACTIVE_SCAN, "active scanning");
        PreparedAuthSession preparedAuthSession = resolvePreparedSession(
                authSessionId, normalizedTargetUrl, AuthBootstrapKind.FORM);
        return formatStartedOperation(
                normalizedTargetUrl,
                startAttackOperation(normalizedTargetUrl, recurse, policy, trimToNull(idempotencyKey), preparedAuthSession)
        );
    }

    public String getOperationStatus(String operationId) {
        var verified = operationIds.verify(operationId);
        if (ApiImportReceipts.KIND.equals(verified.kind())) {
            return importReceipts.status(operationId, verified);
        }
        ScanOperation operation = requireScan(verified);
        return formatLifecycleMessage("status", operationId, operation,
                scanJobQueueService.getScanJobStatus(operation.backendId()));
    }

    public String stopOperation(String operationId) {
        ScanOperation operation = requireScan(operationIds.verify(operationId));
        String response = scanJobQueueService.cancelScanJob(operation.backendId());
        String stop = extractLineValue(queueHeader(response), stopField(operation) + ":");
        String action = switch (inferOperationState(response)) {
            case TRACKING_LOST -> "stop unavailable";
            case STOPPED, INTERRUPTED, SUCCEEDED, FINISHED, FAILED -> "status";
            case CANCELLED -> response.startsWith("Scan job " + operation.backendId() + " is already terminal ")
                    ? "status" : "stop requested";
            default -> (stop != null || heldQueueControl(response) == OperationState.TRACKING_LOST)
                    && !"pending".equals(stop) ? "stop unavailable" : "stop requested";
        };
        return formatLifecycleMessage(action, operationId, operation, response);
    }

    ScanJob completedReportJob(String operationId) {
        ScanOperation operation = requireScan(operationIds.verify(operationId));
        if (operation.kind() != OperationKind.ATTACK) {
            throw new IllegalArgumentException("operationId belongs to a different scan operation");
        }
        return scanJobQueueService.completedReportJob(operation.backendId());
    }

    private StartedOperation startCrawlOperation(String targetUrl,
                                                 String requestedStrategy,
                                                 String idempotencyKey,
                                                 PreparedAuthSession preparedAuthSession) {
        if (preparedAuthSession != null && STRATEGY_BROWSER.equals(requestedStrategy)) {
            throw new IllegalArgumentException(
                    "strategy=browser (AJAX Spider) does not support authSessionId."
            );
        }

        String effectiveStrategy = STRATEGY_AUTO.equals(requestedStrategy) ? STRATEGY_HTTP : requestedStrategy;
        String delegateResponse;
        if (preparedAuthSession != null && STRATEGY_CLIENT.equals(effectiveStrategy)) {
            delegateResponse = scanJobQueueService.queueClientSpiderScan(
                    targetUrl, null, preparedAuthSession.contextName(), preparedAuthSession.zapUserName(),
                    idempotencyKey, preparedAuthSession.sessionId()
            );
        } else if (preparedAuthSession != null) {
            delegateResponse = scanJobQueueService.queueSpiderScanAsUser(
                    preparedAuthSession.contextId(),
                    preparedAuthSession.userId(),
                    targetUrl,
                    null,
                    "true",
                    "false",
                    idempotencyKey,
                    preparedAuthSession.sessionId()
            );
            effectiveStrategy = STRATEGY_HTTP;
        } else {
            delegateResponse = switch (effectiveStrategy) {
                case STRATEGY_CLIENT -> scanJobQueueService.queueClientSpiderScan(targetUrl, null, idempotencyKey);
                case STRATEGY_BROWSER -> scanJobQueueService.queueAjaxSpiderScan(targetUrl, idempotencyKey);
                default -> scanJobQueueService.queueSpiderScan(targetUrl, idempotencyKey);
            };
        }
        String note = queuedCrawlNote(requestedStrategy, effectiveStrategy, preparedAuthSession);
        return startedOperation(
                OperationKind.CRAWL,
                effectiveStrategy,
                extractValueByPrefix(delegateResponse, JOB_ID_PREFIX),
                delegateResponse,
                note,
                preparedAuthSession
        );
    }

    private String queuedCrawlNote(String requestedStrategy,
                                   String effectiveStrategy,
                                   PreparedAuthSession preparedAuthSession) {
        if (preparedAuthSession == null) {
            if (STRATEGY_AUTO.equals(requestedStrategy)) {
                return AUTO_QUEUE_HTTP_NOTE;
            }
            if (STRATEGY_BROWSER.equals(effectiveStrategy)) {
                return BROWSER_DEPRECATION_NOTE;
            }
            return null;
        }
        if (STRATEGY_CLIENT.equals(effectiveStrategy)) {
            return "This crawl requires the prepared browser session.";
        }
        return "This crawl requires the prepared form-login session.";
    }

    private StartedOperation startAttackOperation(String targetUrl,
                                                  String recurse,
                                                  String policy,
                                                  String idempotencyKey,
                                                  PreparedAuthSession preparedAuthSession) {
        String delegateResponse = preparedAuthSession != null
                ? scanJobQueueService.queueActiveScanAsUser(
                        preparedAuthSession.contextId(),
                        preparedAuthSession.userId(),
                        targetUrl,
                        recurse,
                        policy,
                        idempotencyKey,
                        preparedAuthSession.sessionId()
                )
                : scanJobQueueService.queueActiveScan(targetUrl, recurse, policy, idempotencyKey);
        return startedOperation(
                OperationKind.ATTACK,
                STRATEGY_ACTIVE,
                extractValueByPrefix(delegateResponse, JOB_ID_PREFIX),
                delegateResponse,
                preparedAuthSession != null
                        ? "This active scan requires the prepared form-login session."
                        : null,
                preparedAuthSession
        );
    }

    private StartedOperation startedOperation(OperationKind kind,
                                              String strategy,
                                              String backendId,
                                              String delegateResponse,
                                              String note,
                                              PreparedAuthSession preparedAuthSession) {
        return new StartedOperation(
                new ScanOperation(kind, strategy, backendId),
                delegateResponse,
                note,
                preparedAuthSession
        );
    }

    private String formatStartedOperation(String targetUrl, StartedOperation started) {
        String operationId = encodeOperation(started.operation());
        StringBuilder output = new StringBuilder();
        OperationState state = inferOperationState(started.delegateResponse());
        boolean nativeStartConfirmed = state == OperationState.RUNNING
                && heldQueueControl(started.delegateResponse()) == null;
        output.append(started.operation().kind().displayName)
                .append(state == OperationState.FAILED ? " failed.\n"
                        : nativeStartConfirmed ? " started.\n" : " accepted.\n")
                .append("Operation ID: ").append(operationId).append('\n')
                .append("Execution Mode: ").append(EXECUTION_MODE_QUEUE).append('\n')
                .append("Strategy: ").append(started.operation().strategy()).append('\n')
                .append("Target URL: ").append(targetUrl).append('\n');
        if (started.preparedAuthSession() != null) {
            output.append("Authenticated Session: ").append(started.preparedAuthSession().sessionId()).append('\n')
                    .append("Context ID: ").append(started.preparedAuthSession().contextId()).append('\n')
                    .append("User ID: ").append(started.preparedAuthSession().userId()).append('\n');
        }
        if (hasText(started.note()) && (started.preparedAuthSession() == null || state != OperationState.FAILED)) {
            output.append("Note: ").append(started.note().trim()).append('\n');
        }
        output.append(nextActionsForStartedOperation(started, operationId))
                .append('\n')
                .append(sanitizeDelegateResponse(started.operation(), started.delegateResponse()));
        return output.toString();
    }

    private String formatLifecycleMessage(String action,
                                          String operationId,
                                          ScanOperation operation,
                                          String delegateResponse) {
        return new StringBuilder()
                .append(operation.kind().displayName).append(' ').append(action).append(".\n")
                .append("Operation ID: ").append(operationId).append('\n')
                .append("Execution Mode: ").append(EXECUTION_MODE_QUEUE).append('\n')
                .append("Strategy: ").append(operation.strategy()).append('\n')
                .append('\n')
                .append(nextActionsForLifecycle(action, operation, operationId, delegateResponse))
                .append('\n')
                .append(sanitizeDelegateResponse(operation, delegateResponse))
                .toString();
    }

    private String nextActionsForStartedOperation(StartedOperation started, String operationId) {
        ScanOperation operation = started.operation();
        String heldGuidance = nextActionsForUnsettledQueueOperation(operation, operationId, started.delegateResponse());
        if (heldGuidance != null) return heldGuidance;
        OperationState state = inferOperationState(started.delegateResponse());
        if (state == OperationState.SUCCEEDED || state == OperationState.STOPPED || state == OperationState.INTERRUPTED
                || state == OperationState.FAILED || state == OperationState.CANCELLED) {
            return nextActionsForStatus(operation, operationId, started.delegateResponse());
        }
        StringBuilder output = new StringBuilder(NEXT_ACTIONS_HEADER).append('\n');
        appendAction(output, OPERATION_STATUS,
                "- Poll: call " + OPERATION_STATUS + " with this operation ID: " + operationId);
        appendStopIfNeeded(output);
        if (started.preparedAuthSession() != null
                && started.preparedAuthSession().authKind() == AuthBootstrapKind.BROWSER) {
            appendAction(output, "zap_passive_scan_wait", "- When crawl stops: call zap_passive_scan_wait, then review crawl coverage.");
            output.append("- This browser session supports Client Spider only. Authenticated active testing currently requires a prepared form-login session.\n");
        } else if (operation.kind() == OperationKind.CRAWL
                && (STRATEGY_CLIENT.equals(operation.strategy()) || STRATEGY_BROWSER.equals(operation.strategy()))) {
            appendAction(output, "zap_passive_scan_wait", "- When crawl stops: call zap_passive_scan_wait, then review crawl coverage.");
            appendAction(output, "zap_attack_start", "- After the crawl stops and coverage is reviewed: call zap_attack_start only if active testing is approved.");
        } else if (operation.kind() == OperationKind.CRAWL) {
            appendAction(output, "zap_attack_start", "- When crawl is complete: call zap_attack_start if active testing is approved.");
            appendAction(output, "zap_passive_scan_wait", "- Crawl-only path: when the crawl is complete, call zap_passive_scan_wait before reviewing available evidence.");
        } else {
            appendAction(output, "zap_passive_scan_wait", "- When attack is complete: call zap_passive_scan_wait before reviewing available evidence.");
        }
        String completionPrerequisite = operation.kind() == OperationKind.CRAWL
                ? (STRATEGY_CLIENT.equals(operation.strategy()) || STRATEGY_BROWSER.equals(operation.strategy())
                        ? "the crawl has stopped" : "the crawl is complete")
                : "the attack is complete";
        appendEvidenceActions(output, completionPrerequisite + " and passive analysis has drained");
        return finishNextActions(output);
    }

    private String nextActionsForLifecycle(String action,
                                           ScanOperation operation,
                                           String operationId,
                                           String delegateResponse) {
        String heldGuidance = nextActionsForUnsettledQueueOperation(operation, operationId, delegateResponse);
        if (heldGuidance != null) return heldGuidance;
        if ("stop requested".equals(action)) {
            if (inferOperationState(delegateResponse) == OperationState.UNKNOWN) {
                return nextActionsForUnconfirmedQueueStop(operationId);
            }
            return nextActionsForStoppedOperation(operation, operationId);
        }
        if (!"status".equals(action)) {
            return "";
        }
        return nextActionsForStatus(operation, operationId, delegateResponse);
    }

    private boolean requiresQueueOutcomeGuidance(OperationState state) {
        return state == OperationState.STARTING || state == OperationState.START_OUTCOME_UNKNOWN
                || state == OperationState.CANCELLATION_PENDING;
    }

    private String nextActionsForUnsettledQueueOperation(ScanOperation operation, String operationId,
                                                        String delegateResponse) {
        OperationState state = inferOperationState(delegateResponse);
        if (state == OperationState.TRACKING_LOST) return TRACKING_LOST_GUIDANCE;
        OperationState heldControl = heldQueueControl(delegateResponse);
        String header = queueHeader(delegateResponse);
        if (state == OperationState.INTERRUPTED && extractLineValue(header, "queue control state:") != null) {
            StringBuilder output = new StringBuilder(NEXT_ACTIONS_HEADER).append('\n')
                    .append("- ZAP restarted before the original run reported a final outcome. "
                            + "Capacity remains held until the queue records the interruption. Do not retry.\n");
            appendStatusCheck(output, operationId);
            return finishNextActions(output);
        }
        String field = stopField(operation);
        String stop = extractLineValue(header, field + ":");
        // An expired intent may be renewed only if delivery was never reserved.
        boolean canRequest = ("available".equals(stop) || "unconfirmed".equals(stop))
                && extractLineValue(header, field + " delivery:") == null;
        if (heldControl != null
                && (state == OperationState.RUNNING || state == OperationState.FINISHED
                || state == OperationState.STOPPED || state == OperationState.UNKNOWN)) {
            StringBuilder output = new StringBuilder(NEXT_ACTIONS_HEADER).append('\n');
            if (heldControl == OperationState.TRACKING_LOST) {
                output.append("- The ZAP companion still reports this run as RUNNING.\n");
            } else if (state == OperationState.RUNNING) {
                output.append("- ZAP companion observations show this scan is currently RUNNING, while queue controller ownership remains unresolved (Queue Control State: START_OUTCOME_UNKNOWN).\n");
            } else if (state == OperationState.FINISHED) {
                output.append("- ZAP companion observations show this scan FINISHED in ZAP, while queue controller ownership remains unresolved (Queue Control State: START_OUTCOME_UNKNOWN).\n");
            } else if (state == OperationState.STOPPED) {
                output.append("- ZAP companion observations show this scan STOPPED in ZAP; the stop reason and successful completion remain unconfirmed (Queue Control State: START_OUTCOME_UNKNOWN).\n");
            } else {
                output.append("- Queue controller ownership remains unresolved (Queue Control State: START_OUTCOME_UNKNOWN).\n");
            }
            if (state == OperationState.RUNNING && stop != null && !STRATEGY_BROWSER.equals(operation.strategy())) {
                output.append("- Capacity remains held. Do not submit a replacement or retry this operation while control remains held.\n");
                if ("pending".equals(stop)) {
                    output.append("- A stop was requested. Wait for confirmation from the original run.\n");
                } else if ("unconfirmed".equals(stop)) {
                    output.append("- The previous stop is unconfirmed.\n");
                }
                if (canRequest) {
                    String subject = operation.kind() == OperationKind.ATTACK ? "scan" : "crawl";
                    appendAction(output, OPERATION_STOP,
                            "- To stop this " + subject + ", call " + OPERATION_STOP + " with operation ID: " + operationId);
                }
            } else {
                output.append("- Capacity remains held; this replica cannot adopt, cancel, or confirm completion of this scan. Do not submit a replacement or retry this operation while control remains held.\n");
            }
            appendStatusCheck(output, operationId);
            return finishNextActions(output);
        }
        if ((state == OperationState.RUNNING || state == OperationState.UNKNOWN) && stop != null && !canRequest) {
            if (state == OperationState.RUNNING && stop.startsWith("unavailable")) {
                StringBuilder output = new StringBuilder(NEXT_ACTIONS_HEADER).append('\n');
                appendStatusCheck(output, operationId);
                if (operation.kind() == OperationKind.CRAWL) {
                    appendAction(output, "zap_passive_scan_wait",
                            "- Once the crawl ends, call zap_passive_scan_wait before reviewing available evidence.");
                }
                return finishNextActions(output);
            }
            return nextActionsForUnconfirmedQueueStop(operationId);
        }
        if (!requiresQueueOutcomeGuidance(state)) return null;
        StringBuilder output = new StringBuilder(NEXT_ACTIONS_HEADER).append('\n');
        if (state == OperationState.START_OUTCOME_UNKNOWN) {
            if ("accepted".equals(extractLineValue(header, "launch:"))) {
                output.append("- ZAP accepted the run. Its current status is unconfirmed and capacity remains held.\n");
            } else {
                output.append("- Native launch outcome is unknown and capacity remains held. Report the unknown outcome to the requester.\n");
            }
            output.append("- Do not submit a replacement or retry this operation while ownership is unresolved.\n");
        } else if (state == OperationState.STARTING) {
            output.append("- Native dispatch is in progress. Keep this operation ID; do not submit a replacement.\n");
        } else {
            output.append("- Cancellation is not confirmed. Do not submit a replacement while the original scan may still be running.\n");
        }
        appendStatusCheck(output, operationId);
        return finishNextActions(output);
    }

    private String nextActionsForUnconfirmedQueueStop(String operationId) {
        StringBuilder output = new StringBuilder(NEXT_ACTIONS_HEADER).append('\n');
        output.append("- Confirm termination before submitting a replacement. A stop request alone cannot confirm that work has ended.\n");
        appendStatusCheck(output, operationId);
        return finishNextActions(output);
    }

    private String nextActionsForStatus(ScanOperation operation, String operationId, String delegateResponse) {
        OperationState state = inferOperationState(delegateResponse);
        if (state == OperationState.SUCCEEDED && operation.kind() == OperationKind.CRAWL
                && (STRATEGY_BROWSER.equals(operation.strategy()) || STRATEGY_CLIENT.equals(operation.strategy()))) {
            // Browser crawler APIs confirm termination, not successful coverage.
            state = OperationState.STOPPED;
        }
        StringBuilder output = new StringBuilder(NEXT_ACTIONS_HEADER).append('\n');
        if (state == OperationState.STOPPED) {
            output.append("- The scan is no longer running and successful completion is unconfirmed.\n");
        }
        String header = queueHeader(delegateResponse);
        if ((state == OperationState.SUCCEEDED || state == OperationState.STOPPED)
                && header.lines().anyMatch(ORIGINAL_REPORT_PATH_ONLY::equals)) {
            output.append("- This Operation ID has no linked report. A matching target alone cannot identify the original file.\n");
            appendAction(output, "zap_scan_history_list",
                    "- If a report was saved, check zap_scan_history_list with evidenceType=\"report_artifact\" for its Artifact path. Older entries may have expired.");
            appendAction(output, "zap_report_read",
                    "- If you know the original path, use zap_report_read with that reportPath to preview the file.");
            appendAction(output, "zap_report_read_chunk",
                    "- For the complete file, use zap_report_read_chunk with the original reportPath on every page.");
            return finishNextActions(output);
        }
        return switch (state) {
            case TRACKING_LOST -> TRACKING_LOST_GUIDANCE;
            case INTERRUPTED -> output.append("- ZAP restarted before the original run reported a final outcome. "
                    + "Completion is unconfirmed. The operation was not retried.").toString();
            case SUCCEEDED -> {
                String reportStatus = extractLineValue(header, "report status:");
                if (operation.kind() == OperationKind.ATTACK && reportStatus != null) {
                    if ("AVAILABLE".equals(reportStatus)) {
                        appendAction(output, "zap_report_read", "- Read the saved JSON with zap_report_read and this operation ID.");
                        appendAction(output, "zap_report_read_chunk", "- For complete retrieval, use zap_report_read_chunk with the same operation ID on every page.");
                    } else if ("PENDING_VERIFICATION".equals(reportStatus)
                            || "TEMPORARILY_UNAVAILABLE".equals(reportStatus)) {
                        appendStatusCheck(output, operationId);
                    }
                    yield finishNextActions(output);
                }
                if (operation.kind() == OperationKind.CRAWL) {
                    appendAction(output, "zap_attack_start", "- Continue security testing: call zap_attack_start for the same target if active testing is approved.");
                    appendAction(output, "zap_passive_scan_wait", "- Crawl-only path: call zap_passive_scan_wait before reviewing available evidence.");
                } else {
                    appendAction(output, "zap_passive_scan_wait", "- Settle passive analysis: call zap_passive_scan_wait.");
                }
                appendEvidenceActions(output);
                yield finishNextActions(output);
            }
            case STOPPED -> {
                String scope = operation.kind() == OperationKind.CRAWL ? "crawl coverage" : "scan coverage";
                appendAction(output, "zap_passive_scan_wait", "- Call zap_passive_scan_wait before reviewing available findings; check " + scope + " before continuing security testing.");
                appendEvidenceActions(output);
                yield finishNextActions(output);
            }
            case FINISHED -> {
                output.append("- ZAP reported the scan finished, but controller ownership remains unresolved.\n");
                appendStatusCheck(output, operationId);
                yield finishNextActions(output);
            }
            case FAILED, CANCELLED -> {
                output.append("- Review the status/error above before trusting this scan as evidence.\n")
                        .append("- Retry only after fixing target reachability, auth, policy, or scan configuration.");
                yield output.toString();
            }
            case RUNNING, QUEUED, UNKNOWN, STARTING, START_OUTCOME_UNKNOWN, CANCELLATION_PENDING -> {
                appendAction(output, OPERATION_STATUS,
                        "- Continue: call " + OPERATION_STATUS + " with this operation ID until the scan is complete: " + operationId);
                appendStopIfNeeded(output);
                yield finishNextActions(output);
            }
        };
    }

    private String nextActionsForStoppedOperation(ScanOperation operation, String operationId) {
        StringBuilder output = new StringBuilder(NEXT_ACTIONS_HEADER).append('\n');
        appendAction(output, OPERATION_STATUS,
                "- Confirm if needed: call " + OPERATION_STATUS + " with this operation ID: " + operationId);
        appendAction(output, "zap_" + operation.kind().wireValue() + "_start",
                "- Start a new " + operation.kind().displayName.toLowerCase(Locale.ROOT) + " only after the target and policy are ready.");
        return finishNextActions(output);
    }

    private void appendStatusCheck(StringBuilder output, String operationId) {
        appendAction(output, OPERATION_STATUS,
                "- Check this same operation: call " + OPERATION_STATUS + " with operation ID: " + operationId);
    }

    private void appendStopIfNeeded(StringBuilder output) {
        appendAction(output, OPERATION_STOP,
                "- Stop if needed: call " + OPERATION_STOP + " with the same operation ID.");
    }

    private void appendEvidenceActions(StringBuilder output) {
        appendEvidenceActions(output, "passive analysis has drained");
    }

    private void appendEvidenceActions(StringBuilder output, String prerequisite) {
        appendAction(output, "zap_findings_summary", "- Then review: call zap_findings_summary for the same target after " + prerequisite + ".");
        appendAction(output, "zap_report_generate", "- Report: call zap_report_generate after " + prerequisite + " when you need an artifact.");
    }

    private void appendAction(StringBuilder output, String toolName, String action) {
        if (toolActionAvailability.canCall(toolName)) {
            output.append(action).append('\n');
        }
    }

    private String finishNextActions(StringBuilder output) {
        if (output.toString().equals(NEXT_ACTIONS_HEADER + "\n")) {
            output.append("- No further actions are available for this client.");
        }
        return output.toString().trim();
    }

    private String extractLineValue(String response, String prefixLower) {
        if (!hasText(response)) {
            return null;
        }
        for (String line : response.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.toLowerCase(Locale.ROOT).startsWith(prefixLower)) {
                return trimmed.substring(prefixLower.length()).trim();
            }
        }
        return null;
    }

    private String stopField(ScanOperation operation) {
        return operation.kind() == OperationKind.ATTACK ? "scan stop" : "crawl stop";
    }

    // Later details such as idempotency keys can quote earlier control and stop lines.
    private String queueHeader(String delegateResponse) {
        if (!hasText(delegateResponse)) return "";
        int end = delegateResponse.indexOf("\nAttempts:");
        return end < 0 ? delegateResponse : delegateResponse.substring(0, end);
    }

    private OperationState heldQueueControl(String delegateResponse) {
        String header = queueHeader(delegateResponse);
        String controlState = extractLineValue(header, "queue control state:");
        if ("TRACKING_LOST".equalsIgnoreCase(controlState)
                && "RUNNING".equalsIgnoreCase(extractLineValue(header, "status:"))) {
            return OperationState.TRACKING_LOST;
        }
        if (controlState != null && controlState.toLowerCase(Locale.ROOT).startsWith("start_outcome_unknown")) {
            return OperationState.START_OUTCOME_UNKNOWN;
        }
        return null;
    }

    private OperationState inferOperationState(String delegateResponse) {
        if (!hasText(delegateResponse)) {
            return OperationState.UNKNOWN;
        }
        // Parse anchored primary "Status:" first so secondary control lines or "Progress: 100%"
        // can never override an explicit primary status.
        String primaryStatus = extractLineValue(delegateResponse, "status:");
        if (primaryStatus != null) {
            String lowerStatus = primaryStatus.toLowerCase(Locale.ROOT);
            if ("tracking_lost".equals(lowerStatus) || lowerStatus.startsWith("tracking_lost ")) {
                return OperationState.TRACKING_LOST;
            }
            // A confirmation reason can quote an earlier state after the queue records cancellation.
            if ("cancelled".equals(lowerStatus) || "canceled".equals(lowerStatus)
                    || lowerStatus.startsWith("cancelled ") || lowerStatus.startsWith("canceled ")) {
                return OperationState.CANCELLED;
            }
            if (lowerStatus.startsWith("start_outcome_unknown")) {
                return OperationState.START_OUTCOME_UNKNOWN;
            }
            if (lowerStatus.equals("interrupted")) {
                return OperationState.INTERRUPTED;
            }
            if (lowerStatus.equals("stopped") || lowerStatus.startsWith("stopped ")) {
                return OperationState.STOPPED;
            }
            if (lowerStatus.equals("unknown")) {
                return OperationState.UNKNOWN;
            }
            if (lowerStatus.equals("finished") || lowerStatus.startsWith("finished ")) {
                return OperationState.FINISHED;
            }
            if (lowerStatus.contains("cancellation pending") || lowerStatus.contains("cancellation unconfirmed")) {
                return OperationState.CANCELLATION_PENDING;
            }
            if (lowerStatus.startsWith("starting")) {
                return OperationState.STARTING;
            }
            if (lowerStatus.startsWith("failed")) {
                return OperationState.FAILED;
            }
            if (lowerStatus.startsWith("succeeded")) {
                String outcome = extractLineValue(delegateResponse, "outcome:");
                if (outcome != null && "unconfirmed".equalsIgnoreCase(outcome)) {
                    return OperationState.STOPPED;
                }
                return OperationState.SUCCEEDED;
            }
            if (lowerStatus.startsWith("queued")) {
                return OperationState.QUEUED;
            }
            if (lowerStatus.startsWith("running")) {
                return OperationState.RUNNING;
            }
        }

        // Fallback for compact status replies without an anchored "Status:" line.
        String normalized = delegateResponse.toLowerCase(Locale.ROOT);
        if (normalized.contains("status=start_outcome_unknown")) {
            return OperationState.START_OUTCOME_UNKNOWN;
        }
        if (normalized.contains("cancellation pending") || normalized.contains("cancellation unconfirmed")) {
            return OperationState.CANCELLATION_PENDING;
        }
        if (normalized.contains("status=starting")) {
            return OperationState.STARTING;
        }
        if (normalized.contains("status=cancelled") || normalized.contains("status=canceled")) {
            return OperationState.CANCELLED;
        }
        if (normalized.contains("status=failed")
                || normalized.contains("dead letter: true")
                || normalized.contains("dead-letter=true")) {
            return OperationState.FAILED;
        }
        if (normalized.contains("status=stopped")) {
            return OperationState.STOPPED;
        }
        if (normalized.contains("status=interrupted")) {
            return OperationState.INTERRUPTED;
        }
        if (normalized.contains("status=succeeded")) {
            return OperationState.SUCCEEDED;
        }
        if (normalized.contains("status=queued")) {
            return OperationState.QUEUED;
        }
        if (normalized.contains("status=running")) {
            return OperationState.RUNNING;
        }
        return OperationState.UNKNOWN;
    }

    private String sanitizeDelegateResponse(ScanOperation operation, String delegateResponse) {
        if (!hasText(delegateResponse)) {
            return "";
        }
        StringBuilder sanitized = new StringBuilder();
        String available = stopField(operation) + ": available";
        boolean inHeader = true;
        for (String line : delegateResponse.split("\\R")) {
            if (line.startsWith("Attempts:")) inHeader = false;
            if (inHeader && available.equalsIgnoreCase(line) && !toolActionAvailability.canCall(OPERATION_STOP)) {
                line = line.substring(0, line.indexOf(':')) + ": unavailable to this client";
            }
            if (isDelegateGuidanceLine(line)) {
                continue;
            }
            if (!sanitized.isEmpty()) {
                sanitized.append('\n');
            }
            sanitized.append(line);
        }
        return sanitized.toString().trim();
    }

    private boolean isDelegateGuidanceLine(String line) {
        if (!hasText(line)) {
            return false;
        }
        String normalized = line.trim().toLowerCase(Locale.ROOT);
        return normalized.startsWith("use 'zap_")
                || normalized.startsWith("run 'zap_")
                || normalized.startsWith("for durable")
                || normalized.startsWith("for retryable")
                || normalized.contains(" prefer 'zap_queue_");
    }

    private String normalizeCrawlStrategy(String strategy) {
        if (!hasText(strategy)) {
            return STRATEGY_AUTO;
        }
        String normalized = strategy.trim().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case STRATEGY_AUTO, STRATEGY_HTTP, STRATEGY_BROWSER, STRATEGY_CLIENT -> normalized;
            default -> throw new IllegalArgumentException("strategy must be one of: auto, http, browser, client");
        };
    }

    private String trimToNull(String value) {
        return hasText(value) ? value.trim() : null;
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

    private String extractValueByPrefix(String response, String prefix) {
        if (!hasText(response)) {
            throw new IllegalStateException("Tool response was blank while trying to extract " + prefix);
        }
        for (String line : response.split("\\R")) {
            if (line.startsWith(prefix)) {
                String value = line.substring(prefix.length()).trim();
                if (!value.isEmpty()) {
                    return value;
                }
                break;
            }
        }
        throw new IllegalStateException("Unable to extract value with prefix '" + prefix + "' from response: " + response);
    }

    private String encodeOperation(ScanOperation operation) {
        return operationIds.encode(operation.kind().wireValue(), EXECUTION_MODE_QUEUE,
                operation.strategy(), operation.backendId(), operationIds.currentOwner());
    }

    private ScanOperation requireScan(OperationIds.Verified verified) {
        if (ApiImportReceipts.KIND.equals(verified.kind())) {
            throw new IllegalArgumentException("operationId cannot be used for this operation");
        }
        requireQueuedExecutionMode(verified.mode());
        return new ScanOperation(OperationKind.fromWireValue(verified.kind()), verified.strategy(), verified.id());
    }

    private void requireQueuedExecutionMode(String executionMode) {
        String normalized = requireText(executionMode, "executionMode").toLowerCase(Locale.ROOT);
        if (EXECUTION_MODE_QUEUE.equals(normalized)) {
            return;
        }
        if (EXECUTION_MODE_DIRECT.equals(normalized)) {
            throw new IllegalArgumentException(
                    "Direct operation IDs were retired in v0.20.0. Start a new scan to receive a queued operation ID."
            );
        }
        throw new IllegalArgumentException("operationId has an unsupported execution mode");
    }

    private PreparedAuthSession resolvePreparedSession(String authSessionId, String targetUrl,
                                                      AuthBootstrapKind requiredKind) {
        if (!hasText(authSessionId)) {
            return null;
        }
        PreparedAuthSession session = authSessionService.getQueuedSession(authSessionId);
        if (session.authKind() != requiredKind) {
            if (requiredKind == AuthBootstrapKind.BROWSER) {
                throw new IllegalArgumentException(
                        "strategy=client requires a prepared browser authentication session. Use a profile with kind=browser."
                );
            }
            if (session.authKind() == AuthBootstrapKind.BROWSER) {
                throw new IllegalArgumentException("Prepared browser authentication sessions currently require strategy=client.");
            }
            throw new IllegalArgumentException(
                    "This operation currently supports form-login sessions only. Re-prepare a form session or omit authSessionId."
            );
        }
        if (!session.engineBound() || !hasText(session.contextId()) || !hasText(session.userId())) {
            throw new IllegalArgumentException(
                    "Prepared auth session is not bound to a reusable ZAP context/user. Re-run zap_auth_session_prepare."
            );
        }
        if (session.authorizedOrigin() == null) {
            throw new IllegalArgumentException(
                    "Prepared auth session has no authorized profile origin. Re-run zap_auth_session_prepare."
            );
        }
        if (!session.authorizedOrigin().matches(session.target().baseUrl())
                || !session.authorizedOrigin().matches(targetUrl)) {
            throw new IllegalArgumentException(
                    "authSessionId is not authorized for the requested targetUrl origin. Reuse the session only on its auth profile origin."
            );
        }
        if (requiredKind == AuthBootstrapKind.BROWSER
                && (!hasText(session.contextName()) || !hasText(session.zapUserName()))) {
            throw new IllegalArgumentException(
                    "Prepared browser session is missing ZAP context/user names. Re-run zap_auth_session_prepare."
            );
        }
        return session;
    }

    private record ScanOperation(
            OperationKind kind,
            String strategy,
            String backendId
    ) {
    }

    private record StartedOperation(
            ScanOperation operation,
            String delegateResponse,
            String note,
            PreparedAuthSession preparedAuthSession
    ) {
    }

    private enum OperationKind {
        CRAWL("crawl", "Crawl"),
        ATTACK("attack", "Active scan");

        private final String wireValue;
        private final String displayName;

        OperationKind(String wireValue, String displayName) {
            this.wireValue = wireValue;
            this.displayName = displayName;
        }

        private String wireValue() {
            return wireValue;
        }

        private static OperationKind fromWireValue(String wireValue) {
            String normalized = wireValue == null ? "" : wireValue.trim().toLowerCase(Locale.ROOT);
            return switch (normalized) {
                case "crawl" -> CRAWL;
                case "attack" -> ATTACK;
                default -> throw new IllegalArgumentException("operationId belongs to an unsupported scan operation");
            };
        }
    }

    private enum OperationState {
        QUEUED,
        STARTING,
        START_OUTCOME_UNKNOWN,
        TRACKING_LOST,
        CANCELLATION_PENDING,
        RUNNING,
        SUCCEEDED,
        FINISHED,
        FAILED,
        CANCELLED,
        STOPPED,
        INTERRUPTED,
        UNKNOWN
    }
}
