package mcp.server.zap.core.configuration;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;

/**
 * Configuration properties for API key clients.
 */
@Configuration
@ConfigurationProperties(prefix = "mcp.server.auth")
public class ApiKeyProperties {
    public static final String ANONYMOUS_CLIENT_ID = "anonymous";
    private static final String DEFAULT_WORKSPACE_ID = "default-workspace";

    /**
     * List of registered API key clients.
     */
    private List<ApiKeyClient> apiKeys = new ArrayList<>();

    public List<ApiKeyClient> getApiKeys() {
        return List.copyOf(apiKeys);
    }

    public void setApiKeys(List<ApiKeyClient> apiKeys) {
        this.apiKeys = apiKeys == null ? new ArrayList<>() : new ArrayList<>(apiKeys);
    }

    static boolean hasApiKey(String key) {
        return key != null && !key.trim().isBlank();
    }

    public Optional<ApiKeyClient> findByApiKey(String key) {
        return apiKeys.stream()
                .filter(ApiKeyClient::hasCredentials)
                .filter(client -> client.getKey().equals(key))
                .findFirst();
    }

    public static Set<String> normalizedScopes(List<String> scopes) {
        var normalized = new LinkedHashSet<String>();
        if (scopes != null) {
            scopes.stream()
                    .filter(scope -> scope != null && !scope.isBlank())
                    .map(scope -> scope.trim().toLowerCase(Locale.ROOT))
                    .forEach(normalized::add);
        }
        return normalized;
    }

    public boolean hasActiveGrant(String clientId, String workspaceId, List<String> scopes) {
        Set<String> expected = Set.copyOf(scopes);
        return apiKeys.stream()
                .filter(ApiKeyClient::hasCredentials)
                .anyMatch(client -> client.getClientId().equals(clientId)
                        && client.effectiveWorkspaceId().equals(workspaceId)
                        && normalizedScopes(client.getScopes()).equals(expected));
    }

    private static String normalizeId(String value) {
        String trimmed = value == null ? "" : value.trim();
        return trimmed.isBlank() ? "" : trimmed;
    }

    public String resolveWorkspaceId(String clientId) {
        String id = normalizeId(clientId);
        if (id.isEmpty()) {
            return DEFAULT_WORKSPACE_ID;
        }
        // Startup guarantees all keys for this client resolve to the same workspace.
        for (ApiKeyClient client : apiKeys) {
            if (id.equals(client.getClientId())) {
                return client.effectiveWorkspaceId();
            }
        }
        return ANONYMOUS_CLIENT_ID.equals(id) ? DEFAULT_WORKSPACE_ID : id;
    }

    @Data
    public static class ApiKeyClient {
        /**
         * The API key value.
         */
        private String key;

        /**
         * Client identifier.
         */
        private String clientId = "";

        public void setClientId(String clientId) {
            this.clientId = normalizeId(clientId);
        }

        /**
         * Scopes/permissions granted to this client.
         * Use "*" for all permissions.
         */
        private List<String> scopes = List.of("*");

        /**
         * Optional workspace identifier shared by one or more clients.
         * When omitted, the clientId becomes the effective workspace boundary.
         */
        private String workspaceId;

        public boolean hasCredentials() {
            return !clientId.isEmpty() && hasApiKey(key);
        }

        public String effectiveWorkspaceId() {
            String workspace = normalizeId(workspaceId);
            return workspace.isEmpty() ? clientId : workspace;
        }
    }
}
