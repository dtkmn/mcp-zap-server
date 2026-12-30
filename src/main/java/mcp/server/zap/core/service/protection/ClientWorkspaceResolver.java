package mcp.server.zap.core.service.protection;

import mcp.gateway.core.context.GatewayExecutionContext;
import mcp.gateway.core.context.GatewayToolExecutionContext;
import mcp.gateway.core.invocation.McpToolInvocation;
import mcp.server.zap.core.configuration.ApiKeyProperties;
import mcp.server.zap.extension.api.protection.WorkspaceIdentityResolver;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;

import java.util.HashSet;
import java.util.Set;

import static mcp.server.zap.core.configuration.ApiKeyProperties.ANONYMOUS_CLIENT_ID;

/**
 * Resolves client and workspace identity from authentication plus configured client metadata.
 */
@Service
public class ClientWorkspaceResolver implements WorkspaceIdentityResolver {
    private final ApiKeyProperties apiKeyProperties;

    public ClientWorkspaceResolver(ApiKeyProperties apiKeyProperties) {
        this.apiKeyProperties = apiKeyProperties;
    }

    public String resolveCurrentClientId() {
        if (hasText(RequestIdentityHolder.currentClientId())) {
            return RequestIdentityHolder.currentClientId().trim();
        }
        return resolveClientId(SecurityContextHolder.getContext().getAuthentication());
    }

    @Override
    public String resolveCurrentWorkspaceId() {
        if (hasText(RequestIdentityHolder.currentWorkspaceId())) {
            return RequestIdentityHolder.currentWorkspaceId().trim();
        }
        return resolveWorkspaceId(resolveCurrentClientId());
    }

    public String resolveClientId(Authentication authentication) {
        if (authentication == null || !hasText(authentication.getName())) {
            return ANONYMOUS_CLIENT_ID;
        }
        return authentication.getName().trim();
    }

    @Override
    public String resolveWorkspaceId(String clientId) {
        return apiKeyProperties.resolveWorkspaceId(clientId);
    }

    /** Queue rows store requester IDs, while ledger entries already carry the resolved workspace. */
    public Set<String> requesterIdsForWorkspace(String workspaceId) {
        Set<String> candidates = new HashSet<>();
        candidates.add(workspaceId);
        candidates.add(ANONYMOUS_CLIENT_ID);
        for (var client : apiKeyProperties.getApiKeys()) {
            if (hasText(client.getClientId()) && workspaceId.equals(client.effectiveWorkspaceId())) {
                candidates.add(client.getClientId());
            }
        }
        candidates.removeIf(id -> !workspaceId.equals(resolveWorkspaceId(id)));
        return candidates;
    }

    public GatewayExecutionContext resolveExecutionContext(Authentication authentication, String correlationId) {
        String clientId = resolveClientId(authentication);
        return GatewayExecutionContext.of(clientId, resolveWorkspaceId(clientId), correlationId);
    }

    public GatewayExecutionContext resolveCurrentExecutionContext(String correlationId) {
        String clientId = resolveCurrentClientId();
        return GatewayExecutionContext.of(clientId, resolveWorkspaceId(clientId), correlationId);
    }

    public GatewayToolExecutionContext resolveToolExecutionContext(Authentication authentication,
                                                                   String correlationId,
                                                                   McpToolInvocation invocation,
                                                                   String target) {
        return GatewayToolExecutionContext.of(resolveExecutionContext(authentication, correlationId), invocation, target);
    }

    private boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }
}
