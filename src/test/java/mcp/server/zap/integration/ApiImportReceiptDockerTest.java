package mcp.server.zap.integration;

import io.modelcontextprotocol.spec.McpSchema.TextContent;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import mcp.server.zap.core.bootstrap.PostgresLocalBootstrapper;
import mcp.server.zap.core.gateway.EngineApiImportAccess;
import mcp.server.zap.core.gateway.EngineApiImportAccess.FileImportRequest;
import mcp.server.zap.core.gateway.EngineApiImportAccess.ImportResult;
import mcp.server.zap.core.gateway.EngineReportAccess.ReportContext;
import mcp.server.zap.core.gateway.EngineRuntimeAccess;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext.HierarchyMode;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestContext;
import org.springframework.test.context.TestContextManager;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.zaproxy.clientapi.core.ClientApi;

import static mcp.server.zap.integration.McpReplicaTestSupport.call;
import static mcp.server.zap.integration.McpReplicaTestSupport.client;
import static mcp.server.zap.integration.McpReplicaTestSupport.port;
import static mcp.server.zap.integration.McpReplicaTestSupport.text;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;

@Tag("docker")
@Testcontainers
class ApiImportReceiptDockerTest {
    private static final String IMPORT = "zap_target_import";
    private static final String STATUS = "zap_operation_status";
    private static final String SOURCE = "/fixture/private-definition.yaml";
    private static final Map<String, Object> INPUT = Map.of(
            "definitionType", "openapi", "sourceKind", "file", "source", SOURCE);
    private static final ReportContext ORIGIN = new ReportContext(UUID.randomUUID(), UUID.randomUUID());

    @Container
    static final PostgreSQLContainer POSTGRES = McpReplicaTestSupport.postgres();

    @TempDir
    static Path temp;

    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
            "server.address=127.0.0.1",
            "spring.flyway.enabled=false",
            "spring.datasource.hikari.maximum-pool-size=3",
            "mcp.server.security.mode=api-key",
            "mcp.server.security.enabled=true",
            "mcp.server.security.authorization.mode=enforce",
            "mcp.server.guided.operation-signing-secret=shared-signing-key-for-import-handover-test"
    })
    @ActiveProfiles({"test", "postgres"})
    @MockitoBean(types = {ClientApi.class, EngineRuntimeAccess.class, EngineApiImportAccess.class})
    abstract static class Replica {
        @DynamicPropertySource
        static void storage(DynamicPropertyRegistry properties) {
            McpReplicaTestSupport.runtimeDatabase(properties, POSTGRES);
            properties.add("zap.report.directory", () -> temp.resolve("reports").toString());
        }
    }

    @TestPropertySource(properties = {
            "zap.scan.queue.coordinator.node-id=import-issuer",
            "mcp.server.auth.apiKeys[0].clientId=owner",
            "mcp.server.auth.apiKeys[0].workspaceId=shared",
            "mcp.server.auth.apiKeys[0].key=submit-test-key",
            "mcp.server.auth.apiKeys[0].scopes=mcp:tools:list,zap:api:import"
    })
    static class Issuer extends Replica {}

    @TestPropertySource(properties = {
            "zap.scan.queue.coordinator.node-id=import-reader",
            "mcp.server.auth.apiKeys[0].clientId=owner",
            "mcp.server.auth.apiKeys[0].workspaceId=shared",
            "mcp.server.auth.apiKeys[0].key=read-test-key",
            "mcp.server.auth.apiKeys[0].scopes=mcp:tools:list,zap:scan:read",
            "mcp.server.auth.apiKeys[1].clientId=peer",
            "mcp.server.auth.apiKeys[1].workspaceId=shared",
            "mcp.server.auth.apiKeys[1].key=peer-test-key",
            "mcp.server.auth.apiKeys[1].scopes=mcp:tools:list,zap:scan:read"
    })
    static class Reader extends Replica {}

    @Test
    void readOnlyOwnerResumesImportStatusAfterIssuerStopsWithoutReimporting() throws Exception {
        PostgresLocalBootstrapper.bootstrap(new PostgresLocalBootstrapper.Config(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword(),
                "mcp_migrator", "fixture-migrator", "mcp_runtime", "fixture-runtime",
                "mcp_zap_observer", "fixture-observer", null, null,
                Files.writeString(temp.resolve("instance-id"), ORIGIN.instanceId().toString())));

        TestContext issuer = new TestContextManager(Issuer.class).getTestContext();
        var first = (ConfigurableApplicationContext) issuer.getApplicationContext();
        String id;
        try (var submitter = client(issuer, "submit-test-key")) {
            var engine = first.getBean(EngineApiImportAccess.class);
            var request = new FileImportRequest(SOURCE, null);
            doReturn(new ImportResult(List.of(), true, ORIGIN)).when(engine).importOpenApiFile(request);
            String response = text(call(submitter, IMPORT, INPUT));
            assertThat(response.lines().filter(line -> line.startsWith("Status:"))).containsExactly("Status: COMPLETED");
            id = response.lines().filter(line -> line.startsWith("Operation ID: zop_"))
                    .map(line -> line.substring("Operation ID: ".length())).findFirst().orElseThrow();
            assertMissingScope(issuer, "submit-test-key", STATUS, Map.of("operationId", id), "zap:scan:read");
            verify(engine).importOpenApiFile(request);
            verifyNoMoreInteractions(engine);
        } finally {
            issuer.markApplicationContextDirty(HierarchyMode.CURRENT_LEVEL);
        }
        assertThat(first.isActive()).isFalse();

        TestContext reader = new TestContextManager(Reader.class).getTestContext();
        try (var owner = client(reader, "read-test-key"); var peer = client(reader, "peer-test-key")) {
            var second = reader.getApplicationContext();
            var engine = second.getBean(EngineApiImportAccess.class);
            var db = second.getBean(JdbcTemplate.class);
            assertThat(db.queryForObject("SELECT row_to_json(r)::text FROM api_import_receipts r", String.class))
                    .contains(ORIGIN.instanceId().toString(), ORIGIN.sessionId().toString())
                    .doesNotContain(SOURCE, "private-definition", "submit-test-key", id);

            assertMissingScope(reader, "read-test-key", IMPORT, INPUT, "zap:api:import");
            var denied = call(peer, STATUS, id);
            assertThat(denied.isError()).isTrue();
            assertThat(((TextContent) denied.content().getFirst()).text())
                    .contains("not visible").doesNotContainIgnoringCase("import", "openapi", "COMPLETED");
            verifyNoInteractions(engine);

            var changed = new ReportContext(ORIGIN.instanceId(), UUID.randomUUID());
            doReturn(ORIGIN, null, changed)
                    .when(engine).contextForReceipt(ORIGIN.instanceId());
            // Lost contact and a new session are distinct. Neither rewrites the recorded import outcome.
            for (String context : List.of("AVAILABLE", "UNKNOWN", "UNAVAILABLE")) {
                String response = text(call(owner, STATUS, id));
                assertThat(response.lines().filter(line -> line.startsWith("Status:"))).containsExactly("Status: COMPLETED");
                assertThat(response.lines()).contains("Operation ID: " + id, "Origin recorded: YES", "Original context: " + context);
                assertThat(response).doesNotContain(SOURCE, ORIGIN.instanceId().toString(), ORIGIN.sessionId().toString(),
                        changed.sessionId().toString(), "Progress:", "zap_operation_stop", "zap_report_generate");
            }
            verify(engine, times(3)).contextForReceipt(ORIGIN.instanceId());
            verifyNoMoreInteractions(engine);
            assertThat(db.queryForObject("SELECT count(*) FROM scan_jobs", Integer.class)).isZero();
        } finally {
            reader.markApplicationContextDirty(HierarchyMode.CURRENT_LEVEL);
        }
    }

    // Inspect HTTP denial directly so an unrelated transport exception cannot pass as a scope rejection.
    private static void assertMissingScope(TestContext replica, String key, String tool, Map<String, Object> input,
                                           String required) throws Exception {
        var http = new AbstractMcpProtectionIntegrationTest() {
            @Override
            protected WebTestClient client() {
                return WebTestClient.bindToServer().baseUrl("http://127.0.0.1:" + port(replica)).build();
            }
        };
        var result = http.callTool(key, http.initializeSession(key), tool, input);
        assertThat(result.getStatus().value()).isEqualTo(403);
        var body = McpReplicaTestSupport.JSON.readTree(result.getResponseBody());
        assertThat(body.path("error").asString()).isEqualTo("insufficient_scope");
        assertThat(body.path("requiredScopes").path(0).asString()).isEqualTo(required);
    }
}
