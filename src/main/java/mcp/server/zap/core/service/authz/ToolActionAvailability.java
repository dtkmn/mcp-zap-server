package mcp.server.zap.core.service.authz;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

/**
 * Keeps follow-up suggestions consistent with the caller's effective tool permissions.
 * This is presentation guidance; the request filter remains the enforcement boundary.
 */
@Component
public class ToolActionAvailability {
    private final ToolAuthorizationService authorizationService;
    private final boolean securityEnabled;
    private final String securityMode;

    public ToolActionAvailability(ToolAuthorizationService authorizationService,
                                  @Value("${mcp.server.security.enabled:true}") boolean securityEnabled,
                                  @Value("${mcp.server.security.mode:api-key}") String securityMode) {
        this.authorizationService = authorizationService;
        this.securityEnabled = securityEnabled;
        this.securityMode = securityMode;
    }

    public boolean canCall(String toolName) {
        if (!securityEnabled || (securityMode != null && "none".equalsIgnoreCase(securityMode.trim()))
                || !authorizationService.isEnforced()) {
            return true;
        }
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        return authorizationService.callerHasScopes(authentication, toolName);
    }
}
