package mcp.server.zap.integration;

import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import java.net.http.HttpRequest;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import mcp.server.zap.core.gateway.EngineReportAccess;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.TestContext;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

final class McpReplicaTestSupport {
    static final JsonMapper JSON = JsonMapper.builder().build();

    private McpReplicaTestSupport() {}

    static PostgreSQLContainer postgres() {
        return new PostgreSQLContainer("postgres:16-alpine")
                .withReuse(false)
                .withCommand("postgres", "-c", "shared_buffers=32MB", "-c", "max_connections=30")
                .withCreateContainerCmdModifier(c -> c.getHostConfig()
                        .withMemory(256L * 1024 * 1024).withNanoCPUs(1_000_000_000L));
    }

    // V11 was the last PostgreSQL migration in v0.19. Keep the original owner and runtime login.
    static void installV11(PostgreSQLContainer postgres) throws SQLException {
        try (var admin = DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             var sql = admin.createStatement()) {
            sql.execute("CREATE ROLE mcp_migrator LOGIN PASSWORD 'fixture-migrator'");
            sql.execute("CREATE ROLE mcp_runtime LOGIN PASSWORD 'fixture-runtime'");
            sql.execute("ALTER SCHEMA public OWNER TO mcp_migrator");
            Flyway.configure().dataSource(postgres.getJdbcUrl(), "mcp_migrator", "fixture-migrator")
                    .locations("classpath:db/postgresql").target("11").load().migrate();
            sql.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON scan_jobs, scan_history_entries, "
                    + "jwt_token_revocation TO mcp_runtime");
        }
    }

    static void runtimeDatabase(DynamicPropertyRegistry properties, PostgreSQLContainer postgres) {
        properties.add("zap.scan.jobs.store.postgres.url", postgres::getJdbcUrl);
        properties.add("zap.scan.jobs.store.postgres.username", () -> "mcp_runtime");
        properties.add("zap.scan.jobs.store.postgres.password", () -> "fixture-runtime");
    }

    // Substitute the engine transport only. PostgreSQL checks the actual writer and reader logins.
    static void stubObserver(EngineReportAccess engine, JdbcTemplate writer) {
        doAnswer(call -> {
            EngineReportAccess.ReportContext expected = call.getArgument(0);
            UUID challenge = call.getArgument(1);
            return writer.queryForObject("SELECT mcp_zap_publish_observation_probe(?, ?, ?)", Boolean.class,
                    expected.instanceId().toString(), expected.sessionId().toString(), challenge.toString());
        }).when(engine).probeObservationWriter(any(EngineReportAccess.ReportContext.class), any(UUID.class));
    }

    static int port(TestContext replica) {
        return replica.getApplicationContext().getEnvironment().getRequiredProperty("local.server.port", Integer.class);
    }

    static McpSyncClient client(TestContext replica, String key) {
        var transport = HttpClientStreamableHttpTransport.builder("http://127.0.0.1:" + port(replica))
                .endpoint("/mcp").requestBuilder(HttpRequest.newBuilder().header("X-API-Key", key)).build();
        McpSyncClient client = McpClient.sync(transport).requestTimeout(Duration.ofSeconds(10)).build();
        client.initialize();
        return client;
    }

    static CallToolResult call(McpSyncClient client, String tool, String id) {
        return call(client, tool, Map.of("operationId", id));
    }

    static CallToolResult call(McpSyncClient client, String tool, Map<String, Object> arguments) {
        return client.callTool(CallToolRequest.builder(tool).arguments(arguments).build());
    }

    static String text(CallToolResult result) {
        return payload(result).asString();
    }

    static JsonNode payload(CallToolResult result) {
        assertThat(result.isError()).as("MCP tool result %s", result.content()).isNotEqualTo(true);
        return JSON.readTree(((TextContent) result.content().getFirst()).text());
    }
}
