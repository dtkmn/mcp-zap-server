package mcp.server.zap.integration;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import mcp.server.zap.core.gateway.EngineRuntimeAccess;
import mcp.server.zap.core.model.TokenResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext.HierarchyMode;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestContext;
import org.springframework.test.context.TestContextManager;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.zaproxy.clientapi.core.ClientApi;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verifyNoInteractions;

class RecordedRunMcpIntegrationTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String STATUS = "zap_recorded_run_status";
    private static final String REPORT = "zap_recorded_run_report_chunk";
    private static final String VERSION = "2025-11-25";

    @TempDir
    static Path temp;

    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
            "server.address=127.0.0.1",
            "mcp.server.security.enabled=true",
            "mcp.server.security.authorization.mode=enforce",
            "mcp.server.auth.apiKeys[0].clientId=owner",
            "mcp.server.auth.apiKeys[0].workspaceId=shared",
            "mcp.server.auth.apiKeys[0].key=owner-test-key",
            "mcp.server.auth.apiKeys[0].scopes=mcp:tools:list,zap:scan:read,zap:report:read",
            "mcp.server.auth.apiKeys[1].clientId=peer",
            "mcp.server.auth.apiKeys[1].workspaceId=shared",
            "mcp.server.auth.apiKeys[1].key=peer-test-key",
            "mcp.server.auth.apiKeys[1].scopes=mcp:tools:list,zap:scan:read",
            "mcp.server.auth.apiKeys[2].clientId=reporter",
            "mcp.server.auth.apiKeys[2].workspaceId=shared",
            "mcp.server.auth.apiKeys[2].key=reporter-test-key",
            "mcp.server.auth.apiKeys[2].scopes=mcp:tools:list,zap:report:read",
            "mcp.server.auth.apiKeys[3].clientId=peer",
            "mcp.server.auth.apiKeys[3].workspaceId=shared",
            "mcp.server.auth.apiKeys[3].key=peer-report-key",
            "mcp.server.auth.apiKeys[3].scopes=mcp:tools:list,zap:report:read",
            "zap.scan.jobs.launch-safety.tracking-lost-operator-client-ids="
    })
    @ActiveProfiles("test")
    @MockitoBean(types = {ClientApi.class, EngineRuntimeAccess.class})
    abstract static class Reader {
        @DynamicPropertySource
        static void storage(DynamicPropertyRegistry properties) {
            properties.add("zap.observations.directory", () -> temp.resolve("archive").toString());
        }
    }

    @TestPropertySource(properties = "mcp.server.security.mode=api-key")
    static class ApiKeyReader extends Reader {}

    @TestPropertySource(properties = "mcp.server.security.mode=jwt")
    static class JwtReader extends Reader {}

    @Test
    void independentSessionsReadTheSameSavedRunsWithoutConfusingReusedNativeIds() throws Exception {
        Files.createDirectory(temp.resolve("archive"));
        String first = save("owner", "alpha", "shared", "finished", "a🌍");
        String second = save("owner", "beta", "shared", "stopped", "second");
        String elsewhere = save("owner", "gamma", "other", "finished", "private");
        String peerRun = save("peer", "alpha", "shared", "finished", "peer report");
        String reportRun = save("reporter", "beta", "shared", "stopped", "only report allowed");
        TestContext api = new TestContextManager(ApiKeyReader.class).getTestContext();
        TestContext jwt = new TestContextManager(JwtReader.class).getTestContext();
        try {
            WebTestClient left = client(api);
            WebTestClient right = client(jwt);
            String token = right.post().uri("/auth/token").header("X-API-Key", "owner-test-key")
                    .exchange().expectStatus().isOk().expectBody(JsonNode.class).returnResult()
                    .getResponseBody().get("accessToken").asString();
            Session a = new Session(left, "X-API-Key", "owner-test-key");
            Session b = new Session(right, HttpHeaders.AUTHORIZATION, "Bearer " + token);
            assertThat(a.id).isNotEqualTo(b.id);
            for (Session reader : new Session[]{a, b}) {
                JsonNode tools = reader.request("tools/list", Map.of(), 200).get("result").get("tools");
                assertThat(tools.values()).extracting(tool -> tool.get("name").asString()).contains(STATUS, REPORT);
                assertStatus(reader, first, "alpha", "finished");
                assertStatus(reader, second, "beta", "stopped");
                assertThat(bytes(reader.call(REPORT, Map.of("runId", second))))
                        .isEqualTo("second".getBytes(StandardCharsets.UTF_8));
            }

            // The first page ends inside a UTF-8 code point. Resume on the other application.
            JsonNode start = a.call(REPORT, Map.of("runId", first, "limit", 2));
            assertThat(start.get("nextOffset").asInt()).isEqualTo(2);
            JsonNode end = b.call(REPORT, Map.of("runId", first, "offset", start.get("nextOffset").asInt()));
            assertThat(end.get("endOfFile").asBoolean()).isTrue();
            assertThat(end.get("reportSha256")).isEqualTo(start.get("reportSha256"));
            ByteArrayOutputStream joined = new ByteArrayOutputStream();
            joined.writeBytes(bytes(start));
            joined.writeBytes(bytes(end));
            assertThat(joined.toByteArray()).isEqualTo("a🌍".getBytes(StandardCharsets.UTF_8));

            Session peer = new Session(left, "X-API-Key", "peer-test-key");
            Session reporter = new Session(left, "X-API-Key", "reporter-test-key");
            JsonNode hidden = JSON.readTree("{\"ok\":false,\"error\":\"NOT_FOUND\"}");
            assertThat(peer.call(STATUS, Map.of("runId", first))).isEqualTo(hidden);
            assertThat(reporter.call(REPORT, Map.of("runId", first))).isEqualTo(hidden);
            assertThat(b.call(STATUS, Map.of("runId", elsewhere))).isEqualTo(hidden);
            assertThat(b.call(REPORT, Map.of("runId", elsewhere))).isEqualTo(hidden);
            assertSeparatePermissions(peer, new Session(left, "X-API-Key", "peer-report-key"), peerRun);
            assertSeparatePermissions(refreshedSession(right, "peer-test-key"),
                    refreshedSession(right, "peer-report-key"), peerRun);
            JsonNode page = reporter.call(REPORT, Map.of("runId", reportRun));
            assertThat(bytes(page)).isEqualTo("only report allowed".getBytes(StandardCharsets.UTF_8));
            assertThat(page.propertyNames()).doesNotContain("status", "observedAt", "owner", "workspace");
            reporter.assertDenied(STATUS, reportRun, "zap:scan:read");
            verifyNoInteractions(api.getApplicationContext().getBean(ClientApi.class),
                    jwt.getApplicationContext().getBean(ClientApi.class));
        } finally {
            jwt.markApplicationContextDirty(HierarchyMode.CURRENT_LEVEL);
            api.markApplicationContextDirty(HierarchyMode.CURRENT_LEVEL);
        }
    }

    private static Session refreshedSession(WebTestClient client, String key) {
        TokenResponse issued = client.post().uri("/auth/token").header("X-API-Key", key)
                .exchange().expectStatus().isOk().expectBody(TokenResponse.class).returnResult().getResponseBody();
        assertThat(issued).isNotNull();
        TokenResponse rotated = client.post().uri("/auth/refresh").contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("refreshToken", issued.getRefreshToken()))
                .exchange().expectStatus().isOk().expectBody(TokenResponse.class).returnResult().getResponseBody();
        assertThat(rotated).isNotNull();
        assertThat(rotated.getScopes()).isEqualTo(issued.getScopes());
        return new Session(client, HttpHeaders.AUTHORIZATION, "Bearer " + rotated.getAccessToken());
    }

    private static void assertSeparatePermissions(Session status, Session report, String runId) {
        assertStatus(status, runId, "alpha", "finished");
        status.assertDenied(REPORT, runId, "zap:report:read");
        assertThat(bytes(report.call(REPORT, Map.of("runId", runId))))
                .isEqualTo("peer report".getBytes(StandardCharsets.UTF_8));
        report.assertDenied(STATUS, runId, "zap:scan:read");
    }

    private static void assertStatus(Session reader, String runId, String instance, String status) {
        JsonNode result = reader.call(STATUS, Map.of("runId", runId));
        assertThat(result.get("runId").asString()).isEqualTo(runId);
        assertThat(result.get("instanceId").asString()).isEqualTo(instance);
        assertThat(result.get("sessionId").asString()).isEqualTo("session-" + instance);
        assertThat(result.get("nativeId").asString()).isEqualTo("7");
        assertThat(result.get("status").asString()).isEqualTo(status);
        assertThat(result.propertyNames()).doesNotContain("reportSha256", "reportSize", "contentBase64", "owner", "workspace");
    }

    private static byte[] bytes(JsonNode page) {
        return Base64.getDecoder().decode(page.get("contentBase64").asString());
    }

    private static String save(String owner, String instance, String workspace, String status, String text) throws Exception {
        Path archive = temp.resolve("archive");
        String id = UUID.randomUUID().toString();
        byte[] report = text.getBytes(StandardCharsets.UTF_8);
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(report));
        Files.write(archive.resolve(id + "-" + digest + ".report"), report);
        Files.writeString(archive.resolve(id + ".json"), JSON.createObjectNode()
                .put("schemaVersion", 1).put("runId", id).put("owner", owner).put("workspace", workspace)
                .put("instanceId", instance).put("sessionId", "session-" + instance).put("nativeId", "7")
                .put("status", status).put("observedAt", "2026-02-01T00:00:00Z")
                .put("reportSha256", digest).put("reportSize", report.length).toString());
        return id;
    }

    private static WebTestClient client(TestContext context) {
        int port = context.getApplicationContext().getEnvironment().getRequiredProperty("local.server.port", Integer.class);
        return WebTestClient.bindToServer().baseUrl("http://127.0.0.1:" + port).build();
    }

    private static final class Session {
        private final WebTestClient client;
        private final String id;
        private int nextId = 1;

        Session(WebTestClient server, String header, String credential) {
            WebTestClient authenticated = server.mutate().defaultHeader(header, credential)
                    .defaultHeader(HttpHeaders.ACCEPT, "application/json, text/event-stream")
                    .defaultHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE).build();
            var initialized = authenticated.post().uri("/mcp").bodyValue(Map.of(
                    "jsonrpc", "2.0", "id", 0, "method", "initialize", "params", Map.of(
                            "protocolVersion", VERSION, "capabilities", Map.of(),
                            "clientInfo", Map.of("name", "archive-reader", "version", "1"))))
                    .exchange().expectStatus().isOk().expectBody(String.class).returnResult();
            id = initialized.getResponseHeaders().getFirst("Mcp-Session-Id");
            assertThat(id).isNotBlank();
            client = authenticated.mutate().defaultHeader("Mcp-Session-Id", id)
                    .defaultHeader("MCP-Protocol-Version", VERSION).build();
            client.post().uri("/mcp").bodyValue(Map.of("jsonrpc", "2.0", "method", "notifications/initialized"))
                    .exchange().expectStatus().isAccepted().expectBody().isEmpty();
        }

        JsonNode call(String tool, Map<String, Object> arguments) {
            JsonNode result = request("tools/call", Map.of("name", tool, "arguments", arguments), 200).get("result");
            assertThat(result.path("isError").asBoolean()).isFalse();
            JsonNode payload = JSON.readTree(result.get("content").get(0).get("text").asString());
            assertThat(payload.isObject()).as("%s returns JSON in one decode", tool).isTrue();
            return payload;
        }

        void assertDenied(String tool, String runId, String scope) {
            JsonNode denied = request("tools/call", Map.of("name", tool, "arguments", Map.of("runId", runId)), 403);
            assertThat(denied.get("error").asString()).isEqualTo("insufficient_scope");
            assertThat(denied.get("requiredScopes").get(0).asString()).isEqualTo(scope);
        }

        JsonNode request(String method, Map<String, Object> params, int status) {
            EntityExchangeResult<String> response = client.post().uri("/mcp").bodyValue(Map.of(
                            "jsonrpc", "2.0", "id", nextId++, "method", method, "params", params))
                    .exchange().expectStatus().isEqualTo(status).expectBody(String.class).returnResult();
            String body = response.getResponseBody();
            if (MediaType.TEXT_EVENT_STREAM.isCompatibleWith(response.getResponseHeaders().getContentType())) {
                body = body.lines().filter(line -> line.startsWith("data:"))
                        .map(line -> line.substring(5).stripLeading()).collect(Collectors.joining("\n"));
            }
            return JSON.readTree(body);
        }
    }
}
