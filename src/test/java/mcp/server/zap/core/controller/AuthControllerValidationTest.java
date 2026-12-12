package mcp.server.zap.core.controller;

import mcp.server.zap.core.configuration.ApiKeyProperties;
import mcp.server.zap.core.exception.GlobalExceptionHandler;
import mcp.server.zap.core.model.TokenResponse;
import mcp.server.zap.core.service.JwtService;
import mcp.server.zap.core.service.TokenBlacklistService;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.reactive.server.WebTestClient;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class AuthControllerValidationTest {

    @LocalServerPort
    private int port;

    private WebTestClient webTestClient() {
        return WebTestClient.bindToServer().baseUrl("http://localhost:" + port).build();
    }

    private TokenResponse issueTokens() {
        TokenResponse tokens = webTestClient().post()
                .uri("/auth/token")
                .header("X-API-Key", "test-api-key")
                .exchange()
                .expectStatus().isOk()
                .expectBody(TokenResponse.class)
                .returnResult().getResponseBody();
        assertThat(tokens).isNotNull();
        return tokens;
    }

    private TokenResponse refreshWith(String refreshToken) {
        TokenResponse tokens = webTestClient().post()
                .uri("/auth/refresh")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("refreshToken", refreshToken))
                .exchange()
                .expectStatus().isOk()
                .expectBody(TokenResponse.class)
                .returnResult().getResponseBody();
        assertThat(tokens).isNotNull();
        return tokens;
    }

    @Test
    void refreshTokenRequiresNonBlankToken() {
        webTestClient().post()
                .uri("/auth/refresh")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{}")
                .exchange()
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.error").isEqualTo("Validation Error")
                .jsonPath("$.message").value(message ->
                        org.assertj.core.api.Assertions.assertThat((String) message)
                                .contains("refreshToken: Refresh token is required"));
    }

    @Test
    void generateTokenRequiresNonBlankApiKeyWhenBodyProvided() {
        webTestClient().post()
                .uri("/auth/token")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"apiKey\":\"\"}")
                .exchange()
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.error").isEqualTo("Validation Error")
                .jsonPath("$.message").value(message ->
                        org.assertj.core.api.Assertions.assertThat((String) message)
                                .contains("apiKey: API key is required"));
    }

    @Test
    void generateTokenAcceptsApiKeyFromHeaderWithoutBody() {
        webTestClient().post()
                .uri("/auth/token")
                .header("X-API-Key", "test-api-key")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.accessToken").isNotEmpty()
                .jsonPath("$.refreshToken").isNotEmpty()
                .jsonPath("$.tokenType").isEqualTo("Bearer");
    }

    @Test
    void revokeTokenRequiresNonBlankToken() {
        webTestClient().post()
                .uri("/auth/revoke")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{}")
                .exchange()
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.error").isEqualTo("Validation Error")
                .jsonPath("$.message").value(message ->
                        assertThat((String) message).contains("token: Token is required"));
    }

    @Test
    void revokeRefreshTokenBlocksFurtherRefresh() {
        TokenResponse tokens = issueTokens();

        webTestClient().post()
                .uri("/auth/revoke")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("token", tokens.getRefreshToken()))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.revoked").isEqualTo(true);

        webTestClient().post()
                .uri("/auth/refresh")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("refreshToken", tokens.getRefreshToken()))
                .exchange()
                .expectStatus().isUnauthorized();
    }

    @Test
    void refreshShouldRotateTokenAndRejectReplay() {
        TokenResponse initial = issueTokens();

        TokenResponse rotated = refreshWith(initial.getRefreshToken());
        assertThat(rotated.getRefreshToken()).isNotBlank();
        assertThat(rotated.getRefreshToken()).isNotEqualTo(initial.getRefreshToken());
        assertThat(rotated.getAccessToken()).isNotEqualTo(initial.getAccessToken());

        // Replay attempt using consumed refresh token must be rejected.
        webTestClient().post()
                .uri("/auth/refresh")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("refreshToken", initial.getRefreshToken()))
                .exchange()
                .expectStatus().isUnauthorized();

        // New refresh token remains valid (one-time use) and rotates again.
        TokenResponse rotatedAgain = refreshWith(rotated.getRefreshToken());
        assertThat(rotatedAgain.getRefreshToken()).isNotEqualTo(rotated.getRefreshToken());
    }

    @Test
    void validateTokenReportsRevokedAccessToken() {
        TokenResponse tokens = issueTokens();

        webTestClient().post()
                .uri("/auth/revoke")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("token", tokens.getAccessToken()))
                .exchange()
                .expectStatus().isOk();

        webTestClient().get()
                .uri("/auth/validate")
                .header("Authorization", "Bearer " + tokens.getAccessToken())
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.valid").isEqualTo(false)
                .jsonPath("$.error").isEqualTo("Token has been revoked");
    }

    @Test
    void validateTokenReportsMalformedTokenAsInvalid() {
        webTestClient().get()
                .uri("/auth/validate")
                .header("Authorization", "Bearer not-a-jwt")
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.valid").isEqualTo(false)
                .jsonPath("$.error").isEqualTo("Invalid or expired JWT token");
    }

    @Test
    void validateTokenReportsRevocationStoreFailureAsServerError() {
        JwtService jwtService = mock(JwtService.class);
        TokenBlacklistService blacklistService = mock(TokenBlacklistService.class);
        when(jwtService.getTokenId("valid-token")).thenReturn("token-id");
        when(blacklistService.isBlacklisted("token-id"))
                .thenThrow(new IllegalStateException("Revocation database unavailable"));

        WebTestClient.bindToController(new AuthController(jwtService, mock(ApiKeyProperties.class), blacklistService))
                .controllerAdvice(new GlobalExceptionHandler())
                .build()
                .get().uri("/auth/validate")
                .header("Authorization", "Bearer valid-token")
                .exchange()
                .expectStatus().is5xxServerError()
                .expectBody()
                .jsonPath("$.status").isEqualTo(500)
                .jsonPath("$.message").isEqualTo("The server could not complete the request.")
                .jsonPath("$.valid").doesNotExist();
    }

    @Test
    void validateEndpointRequiresAuthorizationHeader() {
        webTestClient().get()
                .uri("/auth/validate")
                .exchange()
                .expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.error").isEqualTo("Invalid Request")
                .jsonPath("$.message").value(message ->
                        assertThat((String) message).contains("Authorization"));
    }
}
