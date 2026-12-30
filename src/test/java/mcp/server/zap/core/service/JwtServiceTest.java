package mcp.server.zap.core.service;

import mcp.server.zap.core.configuration.JwtProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.JwtException;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JwtServiceTest {

    private JwtService jwtService;
    private JwtProperties jwtProperties;

    @BeforeEach
    void setUp() {
        jwtProperties = new JwtProperties();
        jwtProperties.setSecret("test-secret-key-for-jwt-at-least-32-characters-long-required");
        jwtProperties.setIssuer("test-issuer");
        jwtProperties.setAccessTokenExpiry(3600); // 1 hour
        jwtProperties.setRefreshTokenExpiry(604800); // 7 days
        jwtProperties.setEnabled(true);

        jwtService = new JwtService(jwtProperties);
    }

    @Test
    void testGenerateAccessToken() {
        // Given
        String clientId = "test-client";
        List<String> scopes = Arrays.asList("scan:read", "scan:write");

        // When
        String token = jwtService.generateAccessToken(clientId, scopes);

        // Then
        assertThat(token).isNotNull().isNotEmpty();
        assertThat(jwtService.getClientIdFromToken(token)).isEqualTo(clientId);
        assertThat(jwtService.getScopesFromToken(token)).containsExactlyInAnyOrderElementsOf(scopes);
        assertThat(jwtService.getTokenType(token)).isEqualTo("access");
        assertThat(jwtService.isTokenExpired(token)).isFalse();
        assertThat(jwtService.getSecondsUntilExpiration(token)).isPositive();
    }

    @Test
    void testGenerateRefreshToken() {
        // Given
        String clientId = "test-client";

        // When
        String token = jwtService.generateRefreshToken(clientId, "shared",
                List.of(" mcp:tools:list ", "ZAP:REPORT:READ", "zap:report:read"));

        // Then
        assertThat(token).isNotNull().isNotEmpty();
        assertThat(jwtService.getClientIdFromToken(token)).isEqualTo(clientId);
        assertThat(jwtService.getTokenType(token)).isEqualTo("refresh");
        var claims = jwtService.validateToken(token).getClaims();
        assertThat(claims).containsEntry("grant_workspace", "shared")
                .containsEntry("grant_scopes", List.of("mcp:tools:list", "zap:report:read"))
                .containsOnlyKeys("sub", "iss", "iat", "exp", "jti", "type", "grant_workspace", "grant_scopes");
    }

    @Test
    void testValidateInvalidToken() {
        String invalidToken = "invalid.jwt.token";

        assertThatThrownBy(() -> jwtService.validateToken(invalidToken))
                .isInstanceOf(JwtException.class);
    }

    @Test
    void testValidateTamperedToken() {
        String token = jwtService.generateAccessToken("test-client", Arrays.asList("scan:read"));
        String tamperedToken = token.substring(0, token.length() - 5) + "12345";

        assertThatThrownBy(() -> jwtService.validateToken(tamperedToken))
                .isInstanceOf(JwtException.class);
    }

    @Test
    void testTokenIdIsUnique() {
        // Given
        String token1 = jwtService.generateAccessToken("test-client", Arrays.asList("scan:read"));
        String token2 = jwtService.generateAccessToken("test-client", Arrays.asList("scan:read"));

        // When
        String tokenId1 = jwtService.getTokenId(token1);
        String tokenId2 = jwtService.getTokenId(token2);

        // Then
        assertThat(tokenId1).isNotBlank();
        assertThat(tokenId2).isNotBlank().isNotEqualTo(tokenId1);
    }

    @Test
    void testExpiredToken() {
        Instant issuedAt = Instant.parse("2030-01-01T00:00:00Z");
        Clock issuanceClock = Clock.fixed(issuedAt, ZoneOffset.UTC);
        JwtService issuingService = new JwtService(jwtProperties, issuanceClock);
        String token = issuingService.generateAccessToken("test-client", Arrays.asList("scan:read"));

        assertThat(issuingService.isTokenExpired(token)).isFalse();

        Clock expiredClock = Clock.fixed(Instant.parse("2030-01-01T02:00:00Z"), ZoneOffset.UTC);
        JwtService expiredService = new JwtService(jwtProperties, expiredClock);

        assertThatThrownBy(() -> expiredService.validateToken(token))
                .isInstanceOf(JwtException.class);
        assertThat(expiredService.isTokenExpired(token)).isTrue();
        assertThat(expiredService.getSecondsUntilExpiration(token)).isEqualTo(0);
    }

    @Test
    void testInsufficientSecretKeyLength() {
        // Given
        JwtProperties invalidProps = new JwtProperties();
        invalidProps.setSecret("short-secret"); // Too short
        invalidProps.setIssuer("test-issuer");

        // When/Then
        assertThatThrownBy(() -> new JwtService(invalidProps))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("at least 256 bits");
    }

    @Test
    void testMissingOrBlankSecretKey() {
        for (String invalidSecret : new String[]{null, "", "   "}) {
            JwtProperties invalidProps = new JwtProperties();
            invalidProps.setSecret(invalidSecret);
            invalidProps.setIssuer("test-issuer");

            assertThatThrownBy(() -> new JwtService(invalidProps))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("not configured");
        }
    }

    @Test
    void refreshGrantDoesNotSupplyAccessTokenScopes() {
        // Given
        String token = jwtService.generateRefreshToken("test-client", "shared", List.of("*"));

        // When
        List<String> scopes = jwtService.getScopesFromToken(token);

        // Then
        assertThat(scopes).isEmpty();
    }
}
