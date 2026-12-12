package mcp.server.zap.core.service;

import javax.crypto.SecretKey;
import mcp.server.zap.core.gateway.EngineRuntimeAccess;
import mcp.server.zap.core.service.jobstore.PostgresScanJobStore;
import mcp.server.zap.core.service.jobstore.ScanJobStore;
import org.junit.jupiter.api.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** MCP initializes a fresh PostgreSQL database before the shared queue tests use its job store. */
@Tag("docker")
@Testcontainers
@SpringBootTest(properties = "mcp.server.guided.operation-signing-secret=synthetic-shared-operation-key-for-testing")
@ActiveProfiles({"test", "postgres"})
@DirtiesContext
// The inherited tests drive their own queue and fake engine against the application's real store.
@MockitoBean(types = {ScanJobQueueService.class, EngineRuntimeAccess.class})
class PostgresQueuedScanIntegrationTest extends QueuedScanIntegrationTest {
    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine")
            .withReuse(false)
            .withCommand("postgres", "-c", "shared_buffers=32MB", "-c", "max_connections=30")
            .withCreateContainerCmdModifier(command -> command.getHostConfig()
                    .withMemory(256L * 1024 * 1024).withNanoCPUs(1_000_000_000L));

    @Autowired
    private PostgresScanJobStore jobStore;

    @Autowired
    private SecretKey operationSigningKey;

    @Override
    protected SecretKey operationSigningKey() {
        return operationSigningKey;
    }

    @DynamicPropertySource
    static void jobStoreConnection(DynamicPropertyRegistry properties) {
        properties.add("zap.scan.jobs.store.postgres.url", POSTGRES::getJdbcUrl);
        properties.add("zap.scan.jobs.store.postgres.username", POSTGRES::getUsername);
        properties.add("zap.scan.jobs.store.postgres.password", POSTGRES::getPassword);
    }

    @Override
    protected ScanJobStore newStore() throws Exception {
        try (var connection = POSTGRES.createConnection("");
             var statement = connection.createStatement()) {
            statement.execute("DELETE FROM scan_jobs");
        }
        return jobStore;
    }
}
