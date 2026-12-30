package mcp.server.zap.core.service;

import lombok.RequiredArgsConstructor;
import mcp.server.zap.core.configuration.ScanLaunchSafetyProperties;
import mcp.server.zap.core.configuration.ToolAuthorizationProperties;
import mcp.server.zap.core.service.authz.ToolScopeRegistry;
import mcp.server.zap.core.service.protection.RequestIdentityHolder;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.core.env.Environment;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

@Service
@RequiredArgsConstructor
public class ScanJobReconciliationMcpToolsService {
    private final ScanJobQueueService queue;
    private final ScanLaunchSafetyProperties launchSafety;
    private final ToolAuthorizationProperties authorization;
    private final Environment environment;

    public boolean isEnabled() {
        String mode = environment.getProperty("mcp.server.security.mode", "api-key");
        return environment.getProperty("mcp.server.security.enabled", Boolean.class, true)
                && ("api-key".equalsIgnoreCase(mode) || "jwt".equalsIgnoreCase(mode))
                && authorization.getMode() == ToolAuthorizationProperties.Mode.ENFORCE
                && launchSafety.getTrackingLostOperatorClientIds().stream().anyMatch(StringUtils::hasText);
    }

    @Tool(name = "zap_scan_job_reconcile", description = "Operator-only. Use after independently confirming that a "
            + "TRACKING_LOST or START_OUTCOME_UNKNOWN job has stopped. A recent RUNNING observation blocks release. "
            + "A verified final result resolves TRACKING_LOST directly. For START_OUTCOME_UNKNOWN with a final "
            + "result, check status instead. Otherwise manual confirmation records CANCELLED with an unknown "
            + "outcome and releases the slot. Sends no request to ZAP.")
    public String reconcile(
            @ToolParam(description = "MCP job ID from the held job's status") String jobId,
            @ToolParam(description = "Launch attempt ID from that job's status") String launchAttemptId,
            @ToolParam(description = "Reconciliation version shown for that attempt") Long expectedResolutionVersion,
            @ToolParam(description = "How you verified the original execution stopped, up to 512 characters") String reason) {
        String operator = requireOperator();
        if (expectedResolutionVersion == null || expectedResolutionVersion < 0) {
            throw new IllegalArgumentException("A nonnegative expectedResolutionVersion is required.");
        }
        return queue.confirmTrackingLostStopped(jobId, launchAttemptId, expectedResolutionVersion, operator, reason);
    }

    private String requireOperator() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        String operator = RequestIdentityHolder.currentClientId();
        if (!isEnabled() || authentication == null || !authentication.isAuthenticated()
                || operator == null || !operator.equals(authentication.getName())
                || RequestIdentityHolder.currentWorkspaceId() == null
                || !launchSafety.getTrackingLostOperatorClientIds().contains(operator)
                || authentication.getAuthorities().stream().noneMatch(authority ->
                        ("SCOPE_" + ToolScopeRegistry.RECONCILE_SCOPE).equals(authority.getAuthority()))) {
            throw new AccessDeniedException("Reconciliation requires an approved operator with the exact reconciliation scope.");
        }
        return operator;
    }
}
