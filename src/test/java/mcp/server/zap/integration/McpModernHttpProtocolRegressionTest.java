package mcp.server.zap.integration;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.zaproxy.clientapi.core.ClientApi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1",
        "spring.ai.mcp.server.protocol=MODERN",
        "spring.webflux.base-path=/checks",
        "spring.ai.mcp.server.modern.mcp-endpoint=/custom",
        "mcp.server.security.enabled=true",
        "mcp.server.security.mode=api-key",
        "mcp.server.auth.apiKeys[0].clientId=modern-client",
        "mcp.server.auth.apiKeys[0].key=modern-test-key",
        "mcp.server.auth.apiKeys[0].scopes[0]=mcp:tools:list",
        "mcp.server.auth.apiKeys[0].scopes[1]=zap:scan:read",
        "mcp.server.auth.apiKeys[1].clientId=list-only",
        "mcp.server.auth.apiKeys[1].key=list-only-key",
        "mcp.server.auth.apiKeys[1].scopes[0]=mcp:tools:list",
        "mcp.server.request.max-body-bytes=2048",
        "mcp.server.protection.enabled=false"
})
@ActiveProfiles("test")
@Import(McpStreamableHttpProtocolRegressionTest.MockZapConfig.class)
class McpModernHttpProtocolRegressionTest {
    // Both a WebFlux base path and an MCP endpoint override must reach the same filters.
    private static final String ENDPOINT = "/checks/custom";
    private static final String VERSION = "2026-07-28";
    private static final String STATUS = "zap_passive_scan_status";

    @LocalServerPort
    private int port;

    @Autowired
    private ClientApi zap;

    private WebTestClient client;

    @BeforeEach
    void prepareClient() {
        client = WebTestClient.bindToServer().baseUrl("http://127.0.0.1:" + port).build();
        clearInvocations(zap.pscan);
    }

    @Test
    void discoverListAndReadPassiveStatusWithoutInitializingASession() throws Exception {
        authenticated("server/discover")
                .jsonPath("$.result.supportedVersions").value((List<String> versions) -> assertThat(versions).contains(VERSION));
        authenticated("tools/list")
                .jsonPath("$.result.tools[*].name").value((List<String> tools) -> assertThat(tools).contains(STATUS));
        authenticated("tools/call")
                .jsonPath("$.result.content[0].text").value(String.class, text -> assertThat(text).contains("Records remaining: 0"));
        verify(zap.pscan).recordsToScan();
    }

    @Test
    void missingCredentialsAndInsufficientScopeAreRejectedBeforeDispatch() {
        request("tools/call").exchange().expectStatus().isUnauthorized();
        request("tools/call").header("X-API-Key", "list-only-key").exchange().expectStatus().isForbidden();
        verifyNoInteractions(zap.pscan);
    }

    @ParameterizedTest
    @ValueSource(strings = {ENDPOINT, ENDPOINT + ";v=1"})
    void requestLimitAppliesBeforeAuthentication(String path) {
        client.post().uri(path).contentType(MediaType.APPLICATION_JSON)
                .bodyValue(" ".repeat(2049)).exchange()
                .expectStatus().isEqualTo(413)
                .expectBody().jsonPath("$.error").isEqualTo("request_body_too_large");
    }

    private WebTestClient.BodyContentSpec authenticated(String method) {
        return request(method).header("X-API-Key", "modern-test-key").exchange()
                .expectStatus().isOk()
                .expectHeader().doesNotExist("Mcp-Session-Id")
                .expectBody().jsonPath("$.result.resultType").isEqualTo("complete");
    }

    private WebTestClient.RequestHeadersSpec<?> request(String method) {
        var request = client.post().uri(ENDPOINT).contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON, MediaType.TEXT_EVENT_STREAM)
                .header("Mcp-Method", method)
                .header("MCP-Protocol-Version", VERSION);
        Map<String, Object> params = new HashMap<>();
        params.put("_meta", Map.of("io.modelcontextprotocol/protocolVersion", VERSION,
                "io.modelcontextprotocol/clientCapabilities", Map.of()));
        if ("tools/call".equals(method)) {
            request.header("Mcp-Name", STATUS);
            params.put("name", STATUS);
            params.put("arguments", Map.of());
        }
        return request.bodyValue(Map.of("jsonrpc", "2.0", "id", 1, "method", method, "params", params));
    }
}
