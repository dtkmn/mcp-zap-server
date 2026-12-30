package mcp.server.zap.core.service.authz;

import mcp.server.zap.core.service.policy.BasicPolicyBundleToolExecutionPolicyHook;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

/**
 * Filters suggestions by scope and explicit bundle denials for targetless operation and report lookups.
 * The request filter and policy providers still enforce permissions at call time.
 */
@Component
public class ToolActionAvailability {
    private final ToolAuthorizationService authorizationService;
    private final BasicPolicyBundleToolExecutionPolicyHook policyBundle;
    private final boolean securityEnabled;
    private final String securityMode;

    public ToolActionAvailability(ToolAuthorizationService authorizationService,
                                  BasicPolicyBundleToolExecutionPolicyHook policyBundle,
                                  @Value("${mcp.server.security.enabled:true}") boolean securityEnabled,
                                  @Value("${mcp.server.security.mode:api-key}") String securityMode) {
        this.authorizationService = authorizationService;
        this.policyBundle = policyBundle;
        this.securityEnabled = securityEnabled;
        this.securityMode = securityMode;
    }

    public boolean canCall(String toolName) {
        if (!hasRequiredScopes(toolName)) {
            return false;
        }
        return switch (toolName) {
            case ToolScopeRegistry.OPERATION_STATUS, ToolScopeRegistry.OPERATION_STOP,
                    "zap_scan_history_list", "zap_report_read", "zap_report_read_chunk" ->
                    !policyBundle.deniesSuggestion(toolName);
            default -> true;
        };
    }

    private boolean hasRequiredScopes(String toolName) {
        if (!securityEnabled || (securityMode != null && "none".equalsIgnoreCase(securityMode.trim()))
                || !authorizationService.isEnforced()) {
            return true;
        }
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        return authorizationService.callerHasScopes(authentication, toolName);
    }
}
