package mcp.server.zap.core.service.auth.bootstrap;

/**
 * SPI for gateway auth bootstrap preparation and validation.
 */
public interface AuthBootstrapProvider {

    String providerId();

    boolean supports(AuthBootstrapRequest request);

    AuthSessionPrepareResult prepare(AuthBootstrapRequest request);

    /** Rebuild the descriptor from the local profile without repeating preparation or resolving a secret. */
    PreparedAuthSession restore(AuthBootstrapRequest request, String sessionId, String contextId, String userId);

    AuthSessionValidationResult validate(PreparedAuthSession session);
}
