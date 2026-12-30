package mcp.server.zap.core.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.MeterRegistry;
import mcp.server.zap.core.gateway.EngineRuntimeAccess;
import mcp.server.zap.core.model.ScanEngineObservation.EngineState;
import mcp.server.zap.core.model.ScanJob;
import mcp.server.zap.core.service.jobstore.PostgresScanJobStore;
import mcp.server.zap.core.service.jobstore.ScanJobStore;
import mcp.server.zap.core.service.jobstore.TestPostgresJobStore;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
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
@SpringBootTest(properties = {
        "spring.datasource.hikari.maximum-pool-size=1",
        "spring.datasource.hikari.connection-timeout=2000"
})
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
    private HikariDataSource pool;

    @DynamicPropertySource
    static void jobStoreConnection(DynamicPropertyRegistry properties) {
        properties.add("zap.scan.jobs.store.postgres.url", POSTGRES::getJdbcUrl);
        properties.add("zap.scan.jobs.store.postgres.username", POSTGRES::getUsername);
        properties.add("zap.scan.jobs.store.postgres.password", POSTGRES::getPassword);
    }

    @Test
    void jobsAndHistoryReuseTheSamePooledConnection(@Autowired MeterRegistry metrics) {
        assertThat(pool.getMaximumPoolSize()).isOne();
        var borrows = metrics.get("hikaricp.connections.acquire").tag("pool", pool.getPoolName()).timer();
        var creations = metrics.get("hikaricp.connections.creation").tag("pool", pool.getPoolName()).timer();
        long opened = creations.count();
        long beforeJob = borrows.count();

        assertThat(jobStore.loadStrict("job-7")).isEmpty();
        assertThat(borrows.count()).isGreaterThan(beforeJob);
        long beforeHistory = borrows.count();
        assertThat(jobStore.historyStore().load("report:7")).isEmpty();
        assertThat(borrows.count()).isGreaterThan(beforeHistory);

        assertThat(creations.count()).isEqualTo(opened);
        assertThat(pool.getHikariPoolMXBean().getActiveConnections()).isZero();
    }

    @Override
    protected void observe(ScanJob job, EngineState state) {
        if (state == EngineState.RUNNING) {
            TestPostgresJobStore.saveObservation(pool, job, state, 35);
            return;
        }
        assertThat(new JdbcTemplate(pool).update("""
                UPDATE scan_engine_observations SET engine_state = ?, observed_seq = 2,
                    source_observed_at = CURRENT_TIMESTAMP WHERE observation_run_id = ? AND observed_seq = 1
                """, state.name(), job.acceptanceOrigin().observationRunId().toString())).isEqualTo(1);
    }

    @Override
    protected ScanJobStore newStore() throws Exception {
        try (var connection = pool.getConnection();
             var statement = connection.createStatement()) {
            statement.execute("DELETE FROM scan_jobs");
        }
        return jobStore;
    }
}
