package mcp.server.zap.core.configuration;

import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Lazy;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Set;

/**
 * Enforces a safer default posture for networked deployments while still allowing
 * explicit local/dev overrides to stay lightweight.
 */
@Component
@Lazy(false)
public class SecurityStartupValidator implements InitializingBean {
    private static final Logger log = LoggerFactory.getLogger(SecurityStartupValidator.class);

    private static final Set<String> PLACEHOLDER_PROFILES = Set.of("local", "dev", "test");

    private static final Set<String> PLACEHOLDER_API_KEYS = Set.of(
            "changeme-default-key",
            "changeme-mcp-api-key",
            "your-secure-mcp-api-key-here",
            "__REPLACE_MCP_API_KEY__"
    );

    private static final Set<String> PLACEHOLDER_JWT_SECRETS = Set.of(
            "jwt-secret-key-please-change-this-to-a-secure-random-value",
            "your-jwt-secret-key-at-least-32-bytes-here",
            "__REPLACE_JWT_SECRET__"
    );

    private final ApiKeyProperties apiKeyProperties;
    private final Environment environment;
    private final String securityModeConfig;
    private final boolean securityEnabled;
    private final boolean allowPlaceholderApiKey;
    private final boolean jwtEnabled;
    private final String jwtSecret;

    public SecurityStartupValidator(ApiKeyProperties apiKeyProperties,
                                    Environment environment,
                                    @Value("${mcp.server.security.mode:api-key}") String securityModeConfig,
                                    @Value("${mcp.server.security.enabled:true}") boolean securityEnabled,
                                    @Value("${mcp.server.security.allowPlaceholderApiKey:false}") boolean allowPlaceholderApiKey,
                                    @Value("${mcp.server.auth.jwt.enabled:false}") boolean jwtEnabled,
                                    @Value("${mcp.server.auth.jwt.secret:}") String jwtSecret) {
        this.apiKeyProperties = apiKeyProperties;
        this.environment = environment;
        this.securityModeConfig = securityModeConfig;
        this.securityEnabled = securityEnabled;
        this.allowPlaceholderApiKey = allowPlaceholderApiKey;
        this.jwtEnabled = jwtEnabled;
        this.jwtSecret = jwtSecret;
    }

    @Override
    public void afterPropertiesSet() {
        String removedApiKey = Binder.get(environment).bind("mcp.server.api-key", String.class).orElse("");
        if (!removedApiKey.isBlank()) {
            throw new IllegalStateException(
                    "mcp.server.apiKey is no longer supported. Remove it and register the key in "
                            + "mcp.server.auth.apiKeys with an explicit clientId and scopes. "
                            + "MCP_API_KEY still configures the packaged default client."
            );
        }

        // The JWT token endpoint can consume registered clients independently of the MCP filter.
        List<ApiKeyProperties.ApiKeyClient> clients = apiKeyProperties.getApiKeys();
        validateClientWorkspaces(clients);

        SecurityConfig.SecurityMode mode = resolveMode();
        if (!securityEnabled || mode == SecurityConfig.SecurityMode.NONE) {
            return;
        }

        if (mode != SecurityConfig.SecurityMode.API_KEY && mode != SecurityConfig.SecurityMode.JWT) {
            return;
        }

        var configuredClients = clients.stream()
                .filter(client -> ApiKeyProperties.hasApiKey(client.getKey()))
                .toList();

        if (configuredClients.isEmpty()) {
            throw new IllegalStateException(
                    "MCP security mode '" + securityModeConfig + "' requires at least one API key. "
                            + "Set MCP_API_KEY or mcp.server.auth.apiKeys[].key."
            );
        }

        if (configuredClients.stream().anyMatch(client -> client.getClientId().isBlank())) {
            throw new IllegalStateException(
                    "Each configured key in mcp.server.auth.apiKeys requires a nonblank clientId.");
        }

        if (configuredClients.stream().noneMatch(client -> isPlaceholderApiKey(client.getKey().trim()))) {
            validateJwtConfiguration(mode);
            return;
        }

        String activeProfiles = Arrays.toString(environment.getActiveProfiles());
        String message = "Placeholder MCP API key detected while security mode '" + mode.name().toLowerCase()
                + "' is enabled. Replace MCP_API_KEY / mcp.server.auth.apiKeys[].key with a real secret "
                + "before exposing this service. Active profiles=" + activeProfiles;

        if (allowPlaceholderApiKey && hasOnlyPlaceholderProfiles()) {
            log.warn(message);
            log.warn("Placeholder API keys are explicitly allowed for local/dev/test use in this environment.");
            validateJwtConfiguration(mode);
            return;
        }

        throw new IllegalStateException(message + ". Placeholder API keys require explicit opt-in and "
                + "one or more deployment profiles chosen only from local, dev, and test. "
                + "The postgres storage profile may accompany them.");
    }

    private static void validateClientWorkspaces(List<ApiKeyProperties.ApiKeyClient> clients) {
        var workspaces = new HashMap<String, String>();
        for (var client : clients) {
            String workspace = client.effectiveWorkspaceId();
            String previous = workspaces.putIfAbsent(client.getClientId(), workspace);
            if (previous != null && !previous.equals(workspace)) {
                throw new IllegalStateException(
                        "Conflicting workspaceId assignments for the same clientId in mcp.server.auth.apiKeys. "
                                + "Use one workspace per clientId or assign distinct client IDs. "
                                + "A missing or blank workspaceId defaults to the clientId.");
            }
        }
    }

    private boolean hasOnlyPlaceholderProfiles() {
        var deploymentProfiles = Arrays.stream(environment.getActiveProfiles())
                .filter(profile -> !"postgres".equals(profile))
                .toList();
        return !deploymentProfiles.isEmpty() && PLACEHOLDER_PROFILES.containsAll(deploymentProfiles);
    }

    /** Check the effective key, including the JWT fallback in API-key deployments. */
    public static void requireOperationSigningSecret(String key) {
        if (key.isBlank() || PLACEHOLDER_JWT_SECRETS.contains(key) || PLACEHOLDER_API_KEYS.contains(key)
                || (key.startsWith("your-secure-") && key.endsWith("-here"))) {
            throw new IllegalStateException(
                    "Operation IDs require a persistent signing key. Set MCP_SERVER_GUIDED_OPERATION_SIGNING_SECRET "
                            + "on every replica or leave it unset to preserve an existing JWT_SECRET.");
        }
    }

    private void validateJwtConfiguration(SecurityConfig.SecurityMode mode) {
        if (mode != SecurityConfig.SecurityMode.JWT) {
            return;
        }

        if (!jwtEnabled) {
            throw new IllegalStateException(
                    "MCP security mode 'jwt' requires JWT_ENABLED=true."
            );
        }

        String configuredJwtSecret = jwtSecret == null ? "" : jwtSecret.trim();
        if (configuredJwtSecret.isEmpty()) {
            throw new IllegalStateException(
                    "MCP security mode 'jwt' requires a non-empty JWT secret. Set JWT_SECRET or mcp.server.auth.jwt.secret."
            );
        }

        if (PLACEHOLDER_JWT_SECRETS.contains(configuredJwtSecret)) {
            throw new IllegalStateException(
                    "Placeholder JWT secret detected while JWT security mode is enabled. Replace JWT_SECRET / mcp.server.auth.jwt.secret with a real secret before exposing this service."
            );
        }

        if (configuredJwtSecret.length() < 32) {
            throw new IllegalStateException(
                    "JWT secret must be at least 32 characters when JWT security mode is enabled."
            );
        }
    }

    private SecurityConfig.SecurityMode resolveMode() {
        try {
            return SecurityConfig.SecurityMode.valueOf(securityModeConfig.toUpperCase().replace("-", "_"));
        } catch (IllegalArgumentException e) {
            log.warn("Invalid security mode '{}' during startup validation, treating it as API_KEY", securityModeConfig);
            return SecurityConfig.SecurityMode.API_KEY;
        }
    }

    private boolean isPlaceholderApiKey(String apiKey) {
        return PLACEHOLDER_API_KEYS.contains(apiKey);
    }
}
