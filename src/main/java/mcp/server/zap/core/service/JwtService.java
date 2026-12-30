package mcp.server.zap.core.service;

import lombok.extern.slf4j.Slf4j;
import mcp.server.zap.core.configuration.ApiKeyProperties;
import mcp.server.zap.core.configuration.JwtProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.stereotype.Service;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Service for JWT token generation, validation, and parsing.
 */
@Slf4j
@Service
@ConditionalOnProperty(prefix = "mcp.server.auth.jwt", name = "enabled", havingValue = "true")
public class JwtService {
    private static final String GRANT_WORKSPACE = "grant_workspace";
    private static final String GRANT_SCOPES = "grant_scopes";

    private final JwtProperties jwtProperties;
    private final JwtEncoder jwtEncoder;
    private final JwtDecoder jwtDecoder;
    private final Clock clock;

    @Autowired
    public JwtService(JwtProperties jwtProperties) {
        this(jwtProperties, Clock.systemUTC());
    }

    JwtService(JwtProperties jwtProperties, Clock clock) {
        this.jwtProperties = jwtProperties;
        this.clock = clock == null ? Clock.systemUTC() : clock;
        
        // Initialize secret key
        if (jwtProperties.getSecret() == null || jwtProperties.getSecret().trim().isEmpty()) {
            throw new IllegalStateException("JWT secret is not configured. Please set mcp.server.auth.jwt.secret");
        }
        
        // Ensure secret is at least 256 bits
        byte[] keyBytes = jwtProperties.getSecret().getBytes(StandardCharsets.UTF_8);
        if (keyBytes.length < 32) {
            throw new IllegalStateException("JWT secret must be at least 256 bits (32 characters)");
        }
        
        SecretKey secretKey = new SecretKeySpec(keyBytes, "HmacSHA256");
        
        // Initialize JWT encoder and decoder
        this.jwtEncoder = new NimbusJwtEncoder(new com.nimbusds.jose.jwk.source.ImmutableSecret<>(secretKey));
        NimbusJwtDecoder decoder = NimbusJwtDecoder.withSecretKey(secretKey)
                .macAlgorithm(MacAlgorithm.HS256)
                .build();
        JwtTimestampValidator timestampValidator = new JwtTimestampValidator(JwtTokenLifetime.CLOCK_SKEW);
        timestampValidator.setAllowEmptyExpiryClaim(false);
        timestampValidator.setClock(this.clock);
        decoder.setJwtValidator(JwtValidators.createDefaultWithValidators(List.of(timestampValidator)));
        this.jwtDecoder = decoder;
        
        log.info("JWT service initialized with issuer: {}", jwtProperties.getIssuer());
    }

    /**
     * Generate an access token for a client.
     *
     * @param clientId Client identifier
     * @param scopes List of scopes/permissions
     * @return JWT access token
     */
    public String generateAccessToken(String clientId, List<String> scopes) {
        Instant now = clock.instant();
        Instant expiry = now.plusSeconds(jwtProperties.getAccessTokenExpiry());

        JwtClaimsSet claims = JwtClaimsSet.builder()
                .subject(clientId)
                .issuer(jwtProperties.getIssuer())
                .issuedAt(now)
                .expiresAt(expiry)
                .id(UUID.randomUUID().toString())
                .claim("scopes", scopes)
                .claim("type", "access")
                .build();

        JwtEncoderParameters parameters = JwtEncoderParameters.from(
                JwsHeader.with(MacAlgorithm.HS256).type("JWT").build(),
                claims
        );

        return jwtEncoder.encode(parameters).getTokenValue();
    }

    /** Keep the original grant separate from the access token's scopes claim. */
    public String generateRefreshToken(String clientId, String workspaceId, List<String> scopes) {
        if (!canonicalId(clientId) || !canonicalId(workspaceId)) {
            throw new IllegalArgumentException("A refresh token requires a client and workspace");
        }
        Instant now = clock.instant();
        Instant expiry = now.plusSeconds(jwtProperties.getRefreshTokenExpiry());

        JwtClaimsSet claims = JwtClaimsSet.builder()
                .subject(clientId)
                .issuer(jwtProperties.getIssuer())
                .issuedAt(now)
                .expiresAt(expiry)
                .id(UUID.randomUUID().toString())
                .claim("type", "refresh")
                .claim(GRANT_WORKSPACE, workspaceId)
                .claim(GRANT_SCOPES, List.copyOf(ApiKeyProperties.normalizedScopes(scopes)))
                .build();

        JwtEncoderParameters parameters = JwtEncoderParameters.from(
                JwsHeader.with(MacAlgorithm.HS256).type("JWT").build(),
                claims
        );

        return jwtEncoder.encode(parameters).getTokenValue();
    }

    public record RefreshGrant(String clientId, String workspaceId, List<String> scopes) {}

    /** Read only the exact claim shapes emitted by this issuer. Never infer a missing grant. */
    public Optional<RefreshGrant> refreshGrant(Jwt token) {
        var claims = token.getClaims();
        if (!"refresh".equals(claims.get("type"))
                || !(claims.get("sub") instanceof String clientId) || !canonicalId(clientId)
                || !(claims.get(GRANT_WORKSPACE) instanceof String workspaceId) || !canonicalId(workspaceId)
                || !(claims.get(GRANT_SCOPES) instanceof List<?> rawScopes)) {
            return Optional.empty();
        }
        var scopes = new ArrayList<String>(rawScopes.size());
        for (Object value : rawScopes) {
            if (!(value instanceof String scope)) {
                return Optional.empty();
            }
            scopes.add(scope);
        }
        var normalized = List.copyOf(ApiKeyProperties.normalizedScopes(scopes));
        if (!normalized.equals(scopes)) {
            return Optional.empty();
        }
        return Optional.of(new RefreshGrant(clientId, workspaceId, normalized));
    }

    private static boolean canonicalId(String value) {
        return value != null && !value.isBlank() && value.equals(value.trim());
    }

    /**
     * Validate and parse a JWT token.
     *
     * @param token JWT token string
     * @return Parsed JWT
     * @throws JwtException if token is invalid
     */
    public Jwt validateToken(String token) {
        try {
            return jwtDecoder.decode(token);
        } catch (JwtException e) {
            log.warn("JWT validation failed");
            throw e;
        }
    }

    /**
     * Extract client ID from token.
     *
     * @param token JWT token
     * @return Client ID
     */
    public String getClientIdFromToken(String token) {
        Jwt jwt = validateToken(token);
        return jwt.getSubject();
    }

    /**
     * Extract scopes from token.
     *
     * @param token JWT token
     * @return List of scopes
     */
    @SuppressWarnings("unchecked")
    public List<String> getScopesFromToken(String token) {
        Jwt jwt = validateToken(token);
        Object scopesClaim = jwt.getClaim("scopes");
        if (scopesClaim instanceof List) {
            return (List<String>) scopesClaim;
        }
        return List.of();
    }

    /**
     * Get token type (access or refresh).
     *
     * @param token JWT token
     * @return Token type
     */
    public String getTokenType(String token) {
        Jwt jwt = validateToken(token);
        return jwt.getClaim("type");
    }

    /**
     * Get token ID (jti claim) for blacklist tracking.
     *
     * @param token JWT token
     * @return Token ID
     */
    public String getTokenId(String token) {
        Jwt jwt = validateToken(token);
        return jwt.getId();
    }

    /**
     * Check if token is expired.
     *
     * @param token JWT token
     * @return true if expired
     */
    public boolean isTokenExpired(String token) {
        try {
            Jwt jwt = validateToken(token);
            return jwt.getExpiresAt() != null && jwt.getExpiresAt().isBefore(clock.instant());
        } catch (JwtException e) {
            return true;
        }
    }

    /**
     * Get seconds until token expiration.
     *
     * @param token JWT token
     * @return Seconds until expiration, or 0 if expired
     */
    public long getSecondsUntilExpiration(String token) {
        try {
            Jwt jwt = validateToken(token);
            Instant expiry = jwt.getExpiresAt();
            if (expiry == null) {
                return 0;
            }
            Instant now = clock.instant();
            long seconds = expiry.getEpochSecond() - now.getEpochSecond();
            return Math.max(0, seconds);
        } catch (JwtException e) {
            return 0;
        }
    }
}
