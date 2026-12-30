package mcp.server.zap.integration;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import mcp.server.zap.RetiredExpertTools;
import mcp.server.zap.core.service.ZapInitializationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.zaproxy.clientapi.core.ClientApi;
import reactor.core.publisher.Flux;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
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
        "mcp.server.auth.apiKeys[0].scopes[2]=zap:report:generate",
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

    @MockitoBean
    private ZapInitializationService initialization;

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
                .jsonPath("$.result.tools[*].name").value((List<String> tools) -> assertThat(tools)
                        .contains(STATUS, "zap_operation_status", "zap_operation_stop")
                        .doesNotContainAnyElementsOf(RetiredExpertTools.NAMES));
        authenticated("tools/call")
                .jsonPath("$.result.content[0].text").value(String.class, text -> assertThat(text).contains("Records remaining: 0"));
        verify(zap.pscan).recordsToScan();
    }

    @Test
    void setupDoctorVerifiesModernServerThroughItsPublicHealthRoute(@TempDir Path temp) throws Exception {
        assumeTrue(Files.isExecutable(Path.of("/bin/bash")) && Files.isExecutable(Path.of("/usr/bin/curl")),
                "The local doctor requires Bash and curl");
        String base = "http://127.0.0.1:" + port;
        Path env = Files.writeString(temp.resolve("doctor.env"), "MCP_API_KEY=modern-test-key\n");
        Path output = temp.resolve("doctor.log");
        var doctor = new ProcessBuilder("/bin/bash", "bin/self-serve-doctor.sh", "--skip-docker",
                "--env-file", env.toString(), "--protocol-version", VERSION,
                "--health-url", base + "/checks/actuator/health", "--server-url", base + ENDPOINT)
                .redirectErrorStream(true).redirectOutput(output.toFile());
        doctor.environment().clear();
        doctor.environment().putAll(Map.of("PATH", "/usr/bin:/bin", "HOME", temp.toString(), "TMPDIR", temp.toString()));

        Process process = doctor.start();
        try {
            assertThat(process.waitFor(30, TimeUnit.SECONDS)).as("doctor completed").isTrue();
            assertThat(process.exitValue()).as("Doctor output%n%s", Files.readString(output)).isZero();
            verify(initialization).ensureInitialized();
            verify(zap.pscan).recordsToScan();
        } finally {
            process.destroyForcibly();
        }
    }

    @Test
    void explicitNullOperationCannotBecomeAFullSessionReport() {
        request("tools/call", "zap_report_generate", Collections.singletonMap("operationId", null))
                .header("X-API-Key", "modern-test-key").exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.result.isError").isEqualTo(true)
                .jsonPath("$.result.content[0].text").value(String.class,
                        message -> assertThat(message).contains("Invalid arguments", "operationId"));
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

    @ParameterizedTest(name = "request size boundary, chunked={0}")
    @ValueSource(booleans = {false, true})
    void requestLimitAllowsExactSizeAndRejectsOneExtraByteBeforeAuthentication(boolean chunked) {
        sizedListRequest(2048, chunked).exchange().expectStatus().isUnauthorized();
        sizedListRequest(2048, chunked).header("X-API-Key", "modern-test-key").exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$.id").isEqualTo(17)
                .jsonPath("$.result.tools[*].name").value((List<String> tools) -> assertThat(tools).contains(STATUS));

        String correlationId = chunked ? "chunked-over-limit" : "declared-over-limit";
        sizedListRequest(2049, chunked).header("X-Correlation-Id", correlationId).exchange()
                .expectStatus().isEqualTo(413)
                .expectHeader().contentTypeCompatibleWith(MediaType.APPLICATION_JSON)
                .expectBody().jsonPath("$.status").isEqualTo(413)
                .jsonPath("$.error").isEqualTo("request_body_too_large")
                .jsonPath("$.maxBodyBytes").isEqualTo(2048)
                .jsonPath("$.correlationId").isEqualTo(correlationId)
                .jsonPath("$.requestId").isNotEmpty();
    }

    private WebTestClient.RequestHeadersSpec<?> sizedListRequest(int size, boolean chunked) {
        // Keep the closing brace at the boundary so a truncated replay is invalid JSON.
        String prefix = """
                {"jsonrpc":"2.0","id":17,"method":"tools/list","params":{"_meta":{
                "io.modelcontextprotocol/protocolVersion":"%s","io.modelcontextprotocol/clientCapabilities":{}}}
                """.formatted(VERSION);
        byte[] body = (prefix + " ".repeat(size - prefix.length() - 1) + "}").getBytes(StandardCharsets.UTF_8);
        assertThat(body).hasSize(size);
        var request = client.post().uri(ENDPOINT).contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON, MediaType.TEXT_EVENT_STREAM)
                .header("Mcp-Method", "tools/list")
                .header("MCP-Protocol-Version", VERSION);
        if (!chunked) {
            return request.contentLength(size).bodyValue(body);
        }
        return request.body(Flux.just(Arrays.copyOf(body, size - 1), new byte[]{body[size - 1]}), byte[].class);
    }

    private WebTestClient.BodyContentSpec authenticated(String method) {
        return request(method).header("X-API-Key", "modern-test-key").exchange()
                .expectStatus().isOk()
                .expectHeader().doesNotExist("Mcp-Session-Id")
                .expectBody().jsonPath("$.result.resultType").isEqualTo("complete");
    }

    private WebTestClient.RequestHeadersSpec<?> request(String method) {
        return request(method, STATUS, Map.of());
    }

    private WebTestClient.RequestHeadersSpec<?> request(String method, String tool, Map<String, Object> arguments) {
        var request = client.post().uri(ENDPOINT).contentType(MediaType.APPLICATION_JSON)
                .accept(MediaType.APPLICATION_JSON, MediaType.TEXT_EVENT_STREAM)
                .header("Mcp-Method", method)
                .header("MCP-Protocol-Version", VERSION);
        Map<String, Object> params = new HashMap<>();
        params.put("_meta", Map.of("io.modelcontextprotocol/protocolVersion", VERSION,
                "io.modelcontextprotocol/clientCapabilities", Map.of()));
        if ("tools/call".equals(method)) {
            request.header("Mcp-Name", tool);
            params.put("name", tool);
            params.put("arguments", arguments);
        }
        return request.bodyValue(Map.of("jsonrpc", "2.0", "id", 1, "method", method, "params", params));
    }
}
