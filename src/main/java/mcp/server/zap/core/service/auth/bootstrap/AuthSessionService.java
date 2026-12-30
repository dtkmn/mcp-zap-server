package mcp.server.zap.core.service.auth.bootstrap;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import mcp.server.zap.core.gateway.EngineReportAccess;
import mcp.server.zap.core.gateway.EngineReportAccess.ReportContext;
import mcp.server.zap.core.model.ScanJobType;
import mcp.server.zap.core.service.queue.ScanJobParameterNames;
import org.springframework.stereotype.Service;

/**
 * Prepares and validates authentication sessions.
 */
@Service
public class AuthSessionService {
    private static final Pattern NESTED_ESCAPE = Pattern.compile("%[0-9a-fA-F]{2}");
    private final List<AuthBootstrapProvider> providers;
    private final PreparedAuthSessionRegistry preparedAuthSessionRegistry;
    private final AuthProfileResolver authProfileResolver;
    private final EngineReportAccess engineIdentity;

    public AuthSessionService(List<AuthBootstrapProvider> providers,
                              PreparedAuthSessionRegistry preparedAuthSessionRegistry,
                              AuthProfileResolver authProfileResolver,
                              EngineReportAccess engineIdentity) {
        this.providers = providers;
        this.preparedAuthSessionRegistry = preparedAuthSessionRegistry;
        this.authProfileResolver = authProfileResolver;
        this.engineIdentity = engineIdentity;
    }

    public String prepareSession(String profileId, String targetUrl) {
        AuthBootstrapRequest request = authProfileResolver.resolve(profileId, targetUrl);
        AuthBootstrapProvider provider = resolveProvider(request);
        var owner = preparedAuthSessionRegistry.currentOwner();
        String path = verificationPath(request);
        preparedAuthSessionRegistry.requireWritableStorage();
        ReportContext origin = engineBound(request) ? currentEngine() : null;
        AuthSessionPrepareResult result = provider.prepare(request);
        PreparedAuthSession session = result.session();
        verifyEngine(origin);
        preparedAuthSessionRegistry.save(owner, session, request.profileFingerprint(provider.providerId()), path, origin);

        StringBuilder output = new StringBuilder()
                .append("Auth session prepared.\n")
                .append("Session ID: ").append(session.sessionId()).append('\n')
                .append("Auth Profile: ").append(session.profileId()).append('\n')
                .append("Auth Kind: ").append(session.authKind().wireValue()).append('\n')
                .append("Provider: ").append(session.providerId()).append('\n')
                .append("Target URL: ").append(session.target().baseUrl()).append('\n')
                .append("Authorized Origin: ").append(session.authorizedOrigin()).append('\n')
                .append("Engine Binding: ").append(session.engineBound() ? "ZAP context/user ready" : "gateway contract only").append('\n');
        if (hasText(session.contextName())) {
            output.append("Context Name: ").append(session.contextName()).append('\n');
        }
        if (hasText(session.contextId())) {
            output.append("Context ID: ").append(session.contextId()).append('\n');
        }
        if (hasText(session.zapUserName())) {
            output.append("ZAP User Name: ").append(session.zapUserName()).append('\n');
        }
        if (hasText(session.userId())) {
            output.append("User ID: ").append(session.userId()).append('\n');
        }
        if (hasText(session.headerName())) {
            output.append("Header Name: ").append(session.headerName()).append('\n');
        }
        output.append(session.authKind() == AuthBootstrapKind.BROWSER
                ? "Next Step: call zap_auth_session_validate with this session ID, then zap_crawl_start with strategy=client and authSessionId."
                : "Next Step: call zap_auth_session_validate with this session ID before running authenticated crawl or attack flows.");

        appendWarnings(output, result.warnings());
        return output.toString();
    }

    public String validateSession(String sessionId) {
        var resolved = resolveSession(sessionId);
        PreparedAuthSession session = resolved.session();
        AuthSessionValidationResult result = resolved.provider().validate(session);
        verifyEngine(resolved.binding().engine());
        if (!resolved.binding().equals(preparedAuthSessionRegistry.require(session.sessionId()))) {
            throw new IllegalStateException("Auth session changed during validation. Prepare a new session.");
        }

        StringBuilder output = new StringBuilder()
                .append("Auth session validation complete.\n")
                .append("Session ID: ").append(session.sessionId()).append('\n')
                .append("Auth Kind: ").append(session.authKind().wireValue()).append('\n')
                .append("Provider: ").append(session.providerId()).append('\n')
                .append("Valid: ").append(result.valid()).append('\n')
                .append("Outcome: ").append(result.outcome()).append('\n');
        if (hasText(session.contextId())) {
            output.append("Context ID: ").append(session.contextId()).append('\n');
        }
        if (hasText(session.userId())) {
            output.append("User ID: ").append(session.userId()).append('\n');
        }
        if (!result.diagnostics().isEmpty()) {
            output.append("Diagnostics:\n");
            for (String diagnostic : result.diagnostics()) {
                output.append("- ").append(diagnostic).append('\n');
            }
        }
        return output.toString().trim();
    }

    public PreparedAuthSession getPreparedSession(String sessionId) {
        return resolveSession(sessionId).session();
    }

    /** Resolve caller-owned metadata for admission or replay without contacting the current primary. */
    public PreparedAuthSession getQueuedSession(String sessionId) {
        return resolveStoredSession(sessionId, preparedAuthSessionRegistry.currentOwner()).session();
    }

    /**
     * Check the persisted job owner and parameters against the unexpired preparation. The worker
     * must compare the returned binding with its verified destination before any engine mutation.
     */
    public ReportContext requireQueuedEngine(String sessionId, String requesterId, String workspaceId,
                                             ScanJobType type, Map<String, String> parameters) {
        var owner = preparedAuthSessionRegistry.checkedOwner(requesterId, workspaceId);
        var resolved = resolveStoredSession(sessionId, owner);
        var session = resolved.session();
        if (resolved.binding().engine() == null || !session.engineBound() || type == null || parameters == null
                || !matchesQueuedUser(session, type, parameters)
                || !matchesQueuedOrigin(session, parameters.get(ScanJobParameterNames.TARGET_URL))) {
            throw new IllegalArgumentException("Queued job does not match the prepared auth session.");
        }
        return resolved.binding().engine();
    }

    private boolean matchesQueuedOrigin(PreparedAuthSession session, String targetUrl) {
        try {
            return session.authorizedOrigin().matches(targetUrl);
        } catch (IllegalArgumentException invalidTarget) {
            // URI parsing exceptions may echo the full URL into a durable failure record.
            return false;
        }
    }

    private boolean matchesQueuedUser(PreparedAuthSession session, ScanJobType type, Map<String, String> parameters) {
        return switch (type) {
            case ACTIVE_SCAN_AS_USER, SPIDER_SCAN_AS_USER -> session.authKind() == AuthBootstrapKind.FORM
                    && session.contextId().equals(parameters.get(ScanJobParameterNames.CONTEXT_ID))
                    && session.userId().equals(parameters.get(ScanJobParameterNames.USER_ID))
                    && !parameters.containsKey(ScanJobParameterNames.CONTEXT_NAME)
                    && !parameters.containsKey(ScanJobParameterNames.USER_NAME);
            case CLIENT_SPIDER -> session.authKind() == AuthBootstrapKind.BROWSER
                    && session.contextName().equals(parameters.get(ScanJobParameterNames.CONTEXT_NAME))
                    && session.zapUserName().equals(parameters.get(ScanJobParameterNames.USER_NAME))
                    && !parameters.containsKey(ScanJobParameterNames.CONTEXT_ID)
                    && !parameters.containsKey(ScanJobParameterNames.USER_ID);
            default -> false;
        };
    }

    private record ResolvedSession(PreparedAuthSession session, AuthBootstrapProvider provider,
                                   PreparedAuthSessionRegistry.Binding binding) {}

    private ResolvedSession resolveSession(String sessionId) {
        var resolved = resolveStoredSession(sessionId, preparedAuthSessionRegistry.currentOwner());
        verifyEngine(resolved.binding().engine());
        return resolved;
    }

    private ResolvedSession resolveStoredSession(String sessionId, PreparedAuthSessionRegistry.Owner owner) {
        String id = requireText(sessionId, "sessionId");
        var binding = preparedAuthSessionRegistry.require(id, owner);
        String target = binding.origin() + (binding.verificationPath() == null ? "" : binding.verificationPath());
        AuthBootstrapRequest request = authProfileResolver.resolve(binding.profileId(), target);
        AuthBootstrapProvider provider = resolveProvider(request);
        if (!request.profileFingerprint(provider.providerId()).equals(binding.fingerprint())
                || !request.authKind().wireValue().equals(binding.kind())
                || !request.allowedOrigin().toString().equals(binding.origin())
                || !request.allowedOrigin().matches(target)
                || engineBound(request) != (binding.engine() != null)
                || !Objects.equals(verificationPath(request), binding.verificationPath())) {
            throw new IllegalArgumentException("Auth profile changed. Prepare a new session.");
        }
        var session = provider.restore(request, id, binding.contextId(), binding.userId());
        return new ResolvedSession(session, provider, binding);
    }

    private boolean engineBound(AuthBootstrapRequest request) {
        return request.authKind() == AuthBootstrapKind.FORM || request.authKind() == AuthBootstrapKind.BROWSER;
    }

    private ReportContext currentEngine() {
        ReportContext identity = engineIdentity.reportContext();
        if (identity == null || identity.instanceId() == null) {
            throw new IllegalStateException("Cannot verify the ZAP instance and session for authentication");
        }
        return identity;
    }

    private void verifyEngine(ReportContext expected) {
        if (expected != null && !expected.equals(currentEngine())) {
            throw new IllegalArgumentException("The original ZAP session is no longer available. Prepare a new session.");
        }
    }

    private String verificationPath(AuthBootstrapRequest request) {
        // Only browser validation needs the original page. Never persist query values or session parameters.
        if (request.authKind() != AuthBootstrapKind.BROWSER) return null;
        URI url;
        try {
            url = URI.create(request.targetUrl());
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("Invalid browser verification URL");
        }
        String path = url.getPath();
        if (url.getRawUserInfo() != null || url.getRawQuery() != null || url.getRawFragment() != null
                || path == null || path.contains(";") || path.contains("?") || path.contains("#")
                || path.contains("\\") || path.chars().anyMatch(Character::isISOControl)
                || NESTED_ESCAPE.matcher(path).find()) {
            throw new IllegalArgumentException("Use a non-sensitive browser verification path without credentials, "
                    + "query, fragment or session parameters");
        }
        return url.getRawPath();
    }

    Map<String, List<String>> capabilityMatrix() {
        Map<String, List<String>> matrix = new LinkedHashMap<>();
        for (AuthBootstrapProvider provider : providers) {
            matrix.put(provider.providerId(), List.of());
        }
        return matrix;
    }

    private AuthBootstrapProvider resolveProvider(AuthBootstrapRequest request) {
        return providers.stream()
                .filter(provider -> provider.supports(request))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException(
                        "No auth bootstrap provider is available for authKind=" + request.authKind().wireValue()
                ));
    }

    private void appendWarnings(StringBuilder output, List<String> warnings) {
        if (warnings == null || warnings.isEmpty()) {
            return;
        }
        output.append('\n').append("Warnings:\n");
        for (String warning : warnings) {
            output.append("- ").append(warning).append('\n');
        }
    }

    private String requireText(String value, String fieldName) {
        if (!hasText(value)) {
            throw new IllegalArgumentException(fieldName + " cannot be null or blank");
        }
        return value.trim();
    }

    private boolean hasText(String value) {
        return value != null && !value.isBlank();
    }
}
