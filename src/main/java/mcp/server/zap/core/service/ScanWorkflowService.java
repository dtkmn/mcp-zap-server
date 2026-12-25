package mcp.server.zap.core.service;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.Locale;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import mcp.server.zap.core.gateway.EngineAdapter;
import mcp.server.zap.core.gateway.EngineCapability;
import mcp.server.zap.core.gateway.GatewayRecordFactory;
import mcp.server.zap.core.model.ScanJob;
import mcp.server.zap.core.service.auth.bootstrap.AuthBootstrapKind;
import mcp.server.zap.core.service.auth.bootstrap.AuthSessionService;
import mcp.server.zap.core.service.auth.bootstrap.PreparedAuthSession;
import mcp.server.zap.core.service.authz.ToolActionAvailability;
import mcp.server.zap.core.service.protection.ClientWorkspaceResolver;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Orchestrates crawls and active scans without exposing MCP transport details.
 */
@Service
public class ScanWorkflowService {
    private static final String PREFIX_OPERATION_ID = "zop_";
    private static final byte[] PROCESS_OPERATION_SIGNING_SECRET =
            UUID.randomUUID().toString().getBytes(StandardCharsets.UTF_8);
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

    private final SpiderScanService spiderScanService;
    private final AjaxSpiderService ajaxSpiderService;
    private final ClientSpiderService clientSpiderService;
    private final ActiveScanService activeScanService;
    private final ScanJobQueueService scanJobQueueService;
    private final AuthSessionService authSessionService;
    private final EngineAdapter engineAdapter;
    private final GatewayRecordFactory gatewayRecordFactory;
    private final ToolActionAvailability toolActionAvailability;
    private ClientWorkspaceResolver clientWorkspaceResolver;

    @Value("${mcp.server.guided.operation-signing-secret:${JWT_SECRET:}}")
    private String operationSigningSecret;

    public ScanWorkflowService(SpiderScanService spiderScanService,
                               AjaxSpiderService ajaxSpiderService,
                               ClientSpiderService clientSpiderService,
                               ActiveScanService activeScanService,
                               ScanJobQueueService scanJobQueueService,
                               AuthSessionService authSessionService,
                               EngineAdapter engineAdapter,
                               GatewayRecordFactory gatewayRecordFactory,
                               ToolActionAvailability toolActionAvailability) {
        this.spiderScanService = spiderScanService;
        this.ajaxSpiderService = ajaxSpiderService;
        this.clientSpiderService = clientSpiderService;
        this.activeScanService = activeScanService;
        this.scanJobQueueService = scanJobQueueService;
        this.authSessionService = authSessionService;
        this.engineAdapter = engineAdapter;
        this.gatewayRecordFactory = gatewayRecordFactory;
        this.toolActionAvailability = toolActionAvailability;
    }

    @Autowired(required = false)
    void setClientWorkspaceResolver(ClientWorkspaceResolver clientWorkspaceResolver) {
        this.clientWorkspaceResolver = clientWorkspaceResolver;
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

    public String getCrawlStatus(String operationId) {
        return formatStatusMessage(operationId, OperationKind.CRAWL);
    }

    public String stopCrawl(String operationId) {
        return formatStopMessage(operationId, OperationKind.CRAWL);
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

    public String getAttackStatus(String operationId) {
        return formatStatusMessage(operationId, OperationKind.ATTACK);
    }

    ScanJob completedReportJob(String operationId) {
        ScanOperation operation = decodeOperation(operationId, OperationKind.ATTACK);
        if (operation.executionMode() != ScanExecutionMode.QUEUE) {
            throw new IllegalArgumentException("A retained report requires a queued active scan operation");
        }
        return scanJobQueueService.completedReportJob(operation.backendId());
    }

    public String stopAttack(String operationId) {
        return formatStopMessage(operationId, OperationKind.ATTACK);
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
                    targetUrl, null, preparedAuthSession.contextName(), preparedAuthSession.zapUserName(), idempotencyKey
            );
        } else if (preparedAuthSession != null) {
            delegateResponse = scanJobQueueService.queueSpiderScanAsUser(
                    preparedAuthSession.contextId(),
                    preparedAuthSession.userId(),
                    targetUrl,
                    null,
                    "true",
                    "false",
                    idempotencyKey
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
                ScanExecutionMode.QUEUE,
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
            return "Authenticated crawl applied the prepared browser session via ZAP context/user routing.";
        }
        return "Authenticated crawl applied the prepared form-login session via ZAP context/user routing.";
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
                        idempotencyKey
                )
                : scanJobQueueService.queueActiveScan(targetUrl, recurse, policy, idempotencyKey);
        return startedOperation(
                OperationKind.ATTACK,
                ScanExecutionMode.QUEUE,
                STRATEGY_ACTIVE,
                extractValueByPrefix(delegateResponse, JOB_ID_PREFIX),
                delegateResponse,
                preparedAuthSession != null
                        ? "Authenticated active scan applied the prepared form-login session via ZAP context/user routing."
                        : null,
                preparedAuthSession
        );
    }

    private StartedOperation startedOperation(OperationKind kind,
                                              ScanExecutionMode executionMode,
                                              String strategy,
                                              String backendId,
                                              String delegateResponse,
                                              String note,
                                              PreparedAuthSession preparedAuthSession) {
        return new StartedOperation(
                new ScanOperation(kind, executionMode, strategy, backendId),
                delegateResponse,
                note,
                preparedAuthSession
        );
    }

    private String getOperationStatus(ScanOperation operation) {
        return switch (operation.kind()) {
            case CRAWL -> switch (operation.executionMode()) {
                case QUEUE -> scanJobQueueService.getScanJobStatus(operation.backendId());
                case DIRECT -> switch (operation.strategy()) {
                    case STRATEGY_CLIENT -> clientSpiderService.getClientSpiderStatus(operation.backendId());
                    case STRATEGY_BROWSER -> ajaxSpiderService.getAjaxSpiderStatus();
                    default -> spiderScanService.getSpiderScanStatus(operation.backendId());
                };
            };
            case ATTACK -> operation.executionMode() == ScanExecutionMode.QUEUE
                    ? scanJobQueueService.getScanJobStatus(operation.backendId())
                    : activeScanService.getActiveScanStatus(operation.backendId());
        };
    }

    private String stopOperation(ScanOperation operation) {
        return switch (operation.kind()) {
            case CRAWL -> switch (operation.executionMode()) {
                case QUEUE -> scanJobQueueService.cancelScanJob(operation.backendId());
                case DIRECT -> switch (operation.strategy()) {
                    case STRATEGY_CLIENT -> clientSpiderService.stopClientSpider(operation.backendId());
                    case STRATEGY_BROWSER -> ajaxSpiderService.stopAjaxSpider();
                    default -> spiderScanService.stopSpiderScan(operation.backendId());
                };
            };
            case ATTACK -> operation.executionMode() == ScanExecutionMode.QUEUE
                    ? scanJobQueueService.cancelScanJob(operation.backendId())
                    : activeScanService.stopActiveScan(operation.backendId());
        };
    }

    private String formatStartedOperation(String targetUrl, StartedOperation started) {
        String operationId = encodeOperation(started.operation());
        StringBuilder output = new StringBuilder();
        boolean nativeStartConfirmed = inferOperationState(started.delegateResponse()) == OperationState.RUNNING
                && !hasHeldQueueControl(started.delegateResponse());
        output.append(started.operation().kind().displayName)
                .append(nativeStartConfirmed ? " started.\n" : " accepted.\n")
                .append("Operation ID: ").append(operationId).append('\n')
                .append("Execution Mode: ").append(formatExecutionMode(started.operation().executionMode())).append('\n')
                .append("Strategy: ").append(started.operation().strategy()).append('\n')
                .append("Target URL: ").append(targetUrl).append('\n');
        if (started.preparedAuthSession() != null) {
            output.append("Authenticated Session: ").append(started.preparedAuthSession().sessionId()).append('\n')
                    .append("Context ID: ").append(started.preparedAuthSession().contextId()).append('\n')
                    .append("User ID: ").append(started.preparedAuthSession().userId()).append('\n');
        }
        if (hasText(started.note())) {
            output.append("Note: ").append(started.note().trim()).append('\n');
        }
        output.append(nextActionsForStartedOperation(started, operationId))
                .append('\n')
                .append(sanitizeDelegateResponse(started.delegateResponse()));
        return output.toString();
    }

    private String formatStatusMessage(String operationId, OperationKind expectedKind) {
        ScanOperation operation = decodeOperation(operationId, expectedKind);
        return formatLifecycleMessage("status", operationId, operation, getOperationStatus(operation));
    }

    private String formatStopMessage(String operationId, OperationKind expectedKind) {
        ScanOperation operation = decodeOperation(operationId, expectedKind);
        String response = stopOperation(operation);
        String action = inferOperationState(response) == OperationState.TRACKING_LOST ? "stop unavailable" : "stop requested";
        return formatLifecycleMessage(action, operationId, operation, response);
    }

    private String formatLifecycleMessage(String action,
                                          String operationId,
                                          ScanOperation operation,
                                          String delegateResponse) {
        return new StringBuilder()
                .append(operation.kind().displayName).append(' ').append(action).append(".\n")
                .append("Operation ID: ").append(operationId).append('\n')
                .append("Execution Mode: ").append(formatExecutionMode(operation.executionMode())).append('\n')
                .append("Strategy: ").append(operation.strategy()).append('\n')
                .append('\n')
                .append(nextActionsForLifecycle(action, operation, operationId, delegateResponse))
                .append('\n')
                .append(sanitizeDelegateResponse(delegateResponse))
                .toString();
    }

    private String nextActionsForStartedOperation(StartedOperation started, String operationId) {
        ScanOperation operation = started.operation();
        String heldGuidance = nextActionsForUnsettledQueueOperation(operation, operationId, started.delegateResponse());
        if (heldGuidance != null) return heldGuidance;
        String statusTool = statusToolFor(operation.kind());
        String stopTool = stopToolFor(operation.kind());
        StringBuilder output = new StringBuilder(NEXT_ACTIONS_HEADER).append('\n');
        appendAction(output, statusTool, "- Poll: call " + statusTool + " with this operation ID: " + operationId);
        appendAction(output, stopTool, "- Stop if needed: call " + stopTool + " with the same operation ID.");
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
            if (operation.executionMode() == ScanExecutionMode.QUEUE
                    && inferOperationState(delegateResponse) == OperationState.UNKNOWN) {
                return nextActionsForUnconfirmedQueueStop(operation, operationId);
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
        if (operation.executionMode() != ScanExecutionMode.QUEUE) return null;
        OperationState state = inferOperationState(delegateResponse);
        if (state == OperationState.TRACKING_LOST) return TRACKING_LOST_GUIDANCE;
        boolean heldControl = hasHeldQueueControl(delegateResponse);
        if (heldControl && (state == OperationState.RUNNING || state == OperationState.FINISHED
                || state == OperationState.STOPPED || state == OperationState.UNKNOWN)) {
            StringBuilder output = new StringBuilder(NEXT_ACTIONS_HEADER).append('\n');
            if (state == OperationState.RUNNING) {
                output.append("- ZAP companion observations show this scan is currently RUNNING, while queue controller ownership remains unresolved (Queue Control State: START_OUTCOME_UNKNOWN).\n");
            } else if (state == OperationState.FINISHED) {
                output.append("- ZAP companion observations show this scan FINISHED in ZAP, while queue controller ownership remains unresolved (Queue Control State: START_OUTCOME_UNKNOWN).\n");
            } else if (state == OperationState.STOPPED) {
                output.append("- ZAP companion observations show this scan STOPPED in ZAP; the stop reason and successful completion remain unconfirmed (Queue Control State: START_OUTCOME_UNKNOWN).\n");
            } else {
                output.append("- Queue controller ownership remains unresolved (Queue Control State: START_OUTCOME_UNKNOWN).\n");
            }
            output.append("- Capacity remains held; this replica cannot adopt, cancel, or confirm completion of this scan. Do not submit a replacement or retry this operation while control remains held.\n");
            String statusTool = statusToolFor(operation.kind());
            appendAction(output, statusTool, "- Check this same operation: call " + statusTool + " with operation ID: " + operationId);
            return finishNextActions(output);
        }
        if (!requiresQueueOutcomeGuidance(state)) return null;
        StringBuilder output = new StringBuilder(NEXT_ACTIONS_HEADER).append('\n');
        if (state == OperationState.START_OUTCOME_UNKNOWN) {
            output.append("- Native launch outcome is unknown and capacity remains held. Report the unknown outcome to the requester.\n")
                    .append("- Do not submit a replacement or retry this operation while ownership is unresolved.\n");
        } else if (state == OperationState.STARTING) {
            output.append("- Native dispatch is in progress. Keep this operation ID; do not submit a replacement.\n");
        } else {
            output.append("- Cancellation is not confirmed. Do not submit a replacement while the original scan may still be running.\n");
        }
        String statusTool = statusToolFor(operation.kind());
        appendAction(output, statusTool, "- Check this same operation: call " + statusTool + " with operation ID: " + operationId);
        return finishNextActions(output);
    }

    private String nextActionsForUnconfirmedQueueStop(ScanOperation operation, String operationId) {
        StringBuilder output = new StringBuilder(NEXT_ACTIONS_HEADER).append('\n');
        output.append("- Confirm termination before submitting a replacement; a stop request alone does not confirm native work has ended.\n");
        String statusTool = statusToolFor(operation.kind());
        appendAction(output, statusTool, "- Check this same operation: call " + statusTool + " with operation ID: " + operationId);
        return finishNextActions(output);
    }

    private String nextActionsForStatus(ScanOperation operation, String operationId, String delegateResponse) {
        OperationState state = inferOperationState(delegateResponse);
        if (state == OperationState.SUCCEEDED && operation.kind() == OperationKind.CRAWL
                && (STRATEGY_BROWSER.equals(operation.strategy()) || STRATEGY_CLIENT.equals(operation.strategy()))) {
            // Browser crawler APIs confirm termination, not successful coverage.
            state = OperationState.STOPPED;
        }
        String statusTool = statusToolFor(operation.kind());
        String stopTool = stopToolFor(operation.kind());
        StringBuilder output = new StringBuilder(NEXT_ACTIONS_HEADER).append('\n');
        return switch (state) {
            case TRACKING_LOST -> TRACKING_LOST_GUIDANCE;
            case SUCCEEDED -> {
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
                output.append("- The scan is no longer running; successful completion is unconfirmed.\n");
                appendAction(output, "zap_passive_scan_wait", "- Call zap_passive_scan_wait before reviewing available findings; check " + scope + " before continuing security testing.");
                appendEvidenceActions(output);
                yield finishNextActions(output);
            }
            case FINISHED -> {
                output.append("- ZAP reported the scan finished, but controller ownership remains unresolved.\n");
                appendAction(output, statusTool, "- Check this same operation: call " + statusTool + " with operation ID: " + operationId);
                yield finishNextActions(output);
            }
            case FAILED, CANCELLED -> {
                output.append("- Review the status/error above before trusting this scan as evidence.\n")
                        .append("- Retry only after fixing target reachability, auth, policy, or scan configuration.");
                yield output.toString();
            }
            case RUNNING, QUEUED, UNKNOWN, STARTING, START_OUTCOME_UNKNOWN, CANCELLATION_PENDING -> {
                appendAction(output, statusTool, "- Continue: call " + statusTool + " with this operation ID until the scan is complete: " + operationId);
                appendAction(output, stopTool, "- Stop if needed: call " + stopTool + " with the same operation ID.");
                yield finishNextActions(output);
            }
        };
    }

    private String nextActionsForStoppedOperation(ScanOperation operation, String operationId) {
        StringBuilder output = new StringBuilder(NEXT_ACTIONS_HEADER).append('\n');
        String statusTool = statusToolFor(operation.kind());
        appendAction(output, statusTool, "- Confirm if needed: call " + statusTool + " with this operation ID: " + operationId);
        appendAction(output, "zap_" + operation.kind().wireValue() + "_start",
                "- Start a new " + operation.kind().displayName.toLowerCase(Locale.ROOT) + " only after the target and policy are ready.");
        return finishNextActions(output);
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

    private boolean hasHeldQueueControl(String delegateResponse) {
        String controlState = extractLineValue(delegateResponse, "queue control state:");
        return controlState != null && controlState.toLowerCase(Locale.ROOT).startsWith("start_outcome_unknown");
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
            if (lowerStatus.equals("stopped") || lowerStatus.startsWith("stopped ")) {
                return OperationState.STOPPED;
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

        // Fallback for direct-mode or compact status replies without an anchored "Status:" line.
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
        if (normalized.contains("ajax spider status: stopped")) {
            return OperationState.STOPPED;
        }
        if (normalized.contains("status=succeeded")
                || normalized.contains("completed: yes")
                || (!hasHeldQueueControl(delegateResponse)
                        && normalized.lines().map(String::trim).anyMatch("progress: 100%"::equals))
                || normalized.contains("scan completed.")) {
            return OperationState.SUCCEEDED;
        }
        if (normalized.contains("status=queued")) {
            return OperationState.QUEUED;
        }
        if (normalized.contains("status=running")
                || normalized.contains("scan is in progress")
                || normalized.contains("completed: no")) {
            return OperationState.RUNNING;
        }
        return OperationState.UNKNOWN;
    }

    private String sanitizeDelegateResponse(String delegateResponse) {
        if (!hasText(delegateResponse)) {
            return "";
        }
        StringBuilder sanitized = new StringBuilder();
        for (String line : delegateResponse.split("\\R")) {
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

    private String statusToolFor(OperationKind kind) {
        return "zap_" + kind.wireValue() + "_status";
    }

    private String stopToolFor(OperationKind kind) {
        return "zap_" + kind.wireValue() + "_stop";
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

    private String formatExecutionMode(ScanExecutionMode executionMode) {
        return executionMode.name().toLowerCase(Locale.ROOT);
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
        String payload = String.join("|",
                "v2",
                encodePart(operation.kind().wireValue()),
                encodePart(formatExecutionMode(operation.executionMode())),
                encodePart(operation.strategy()),
                encodePart(operation.backendId()),
                encodePart(currentClientId()),
                encodePart(currentWorkspaceId()),
                encodePart(UUID.randomUUID().toString()));
        String signedPayload = payload + "|" + signPayload(payload);
        return PREFIX_OPERATION_ID + Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(signedPayload.getBytes(StandardCharsets.UTF_8));
    }

    private ScanOperation decodeOperation(String operationId, OperationKind expectedKind) {
        String normalizedOperationId = requireText(operationId, "operationId");
        if (!normalizedOperationId.startsWith(PREFIX_OPERATION_ID)) {
            throw new IllegalArgumentException("Use the operationId returned by zap_crawl_start or zap_attack_start");
        }
        String payload;
        try {
            payload = new String(
                    Base64.getUrlDecoder().decode(normalizedOperationId.substring(PREFIX_OPERATION_ID.length())),
                    StandardCharsets.UTF_8
            );
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("operationId is malformed", e);
        }

        String[] parts = payload.split("\\|", -1);
        if (parts.length != 9 || !"v2".equals(parts[0])) {
            throw new IllegalArgumentException("operationId has an unsupported format");
        }
        String signedPayload = String.join("|",
                parts[0],
                parts[1],
                parts[2],
                parts[3],
                parts[4],
                parts[5],
                parts[6],
                parts[7]
        );
        if (!MessageDigest.isEqual(
                signPayload(signedPayload).getBytes(StandardCharsets.UTF_8),
                parts[8].getBytes(StandardCharsets.UTF_8))) {
            throw new IllegalArgumentException("operationId signature is invalid");
        }

        String operationClientId = decodePart(parts[5], "clientId");
        String operationWorkspaceId = decodePart(parts[6], "workspaceId");
        if (!operationClientId.equals(currentClientId()) || !operationWorkspaceId.equals(currentWorkspaceId())) {
            throw new IllegalArgumentException("operationId is not visible to the current requester");
        }

        ScanOperation operation = new ScanOperation(
                OperationKind.fromWireValue(decodePart(parts[1], "operationKind")),
                parseExecutionMode(decodePart(parts[2], "executionMode")),
                decodePart(parts[3], "strategy"),
                decodePart(parts[4], "backendId")
        );
        if (operation.kind() != expectedKind) {
            throw new IllegalArgumentException("operationId belongs to a different scan operation");
        }
        return operation;
    }

    private String encodePart(String value) {
        return Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString((value == null ? "" : value).getBytes(StandardCharsets.UTF_8));
    }

    private String decodePart(String value, String fieldName) {
        try {
            return new String(Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("operationId has malformed " + fieldName, e);
        }
    }

    private String signPayload(String payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(operationSigningSecretBytes(), "HmacSHA256"));
            return Base64.getUrlEncoder()
                    .withoutPadding()
                    .encodeToString(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Unable to sign the scan operation ID", e);
        }
    }

    private byte[] operationSigningSecretBytes() {
        if (hasText(operationSigningSecret)) {
            return operationSigningSecret.trim().getBytes(StandardCharsets.UTF_8);
        }
        return PROCESS_OPERATION_SIGNING_SECRET;
    }

    private String currentClientId() {
        if (clientWorkspaceResolver == null) {
            return "anonymous";
        }
        String clientId = clientWorkspaceResolver.resolveCurrentClientId();
        return hasText(clientId) ? clientId.trim() : "anonymous";
    }

    private String currentWorkspaceId() {
        if (clientWorkspaceResolver == null) {
            return "default-workspace";
        }
        String workspaceId = clientWorkspaceResolver.resolveCurrentWorkspaceId();
        return hasText(workspaceId) ? workspaceId.trim() : "default-workspace";
    }

    private ScanExecutionMode parseExecutionMode(String executionMode) {
        try {
            return ScanExecutionMode.valueOf(
                    requireText(executionMode, "executionMode").toUpperCase(Locale.ROOT)
            );
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("operationId has an unsupported execution mode", e);
        }
    }

    private PreparedAuthSession resolvePreparedSession(String authSessionId, String targetUrl,
                                                      AuthBootstrapKind requiredKind) {
        if (!hasText(authSessionId)) {
            return null;
        }
        PreparedAuthSession session = authSessionService.getPreparedSession(authSessionId);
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
            ScanExecutionMode executionMode,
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
        UNKNOWN
    }
}
