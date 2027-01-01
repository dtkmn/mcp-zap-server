package mcp.server.zap.core.service.jobstore;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;
import javax.sql.DataSource;
import mcp.server.zap.core.configuration.ScanJobStoreProperties;
import mcp.server.zap.core.model.ScanEngineObservation;
import mcp.server.zap.core.model.ScanJob;
import mcp.server.zap.core.model.ScanJobType;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

/**
 * Shared {@code postgres:16-alpine} Testcontainer for unit and integration tests that exercise
 * real queue, launch-safety, history, or report-pinning persistence. Started once per test JVM
 * (~1.2s) and truncated (~2ms) between tests instead of maintaining a fake in-memory store.
 */
public final class TestPostgresJobStore {
    private static PostgreSQLContainer container;
    private static HikariDataSource dataSource;

    private TestPostgresJobStore() {}

    public static synchronized DataSource dataSource() {
        if (dataSource == null) {
            container = new PostgreSQLContainer("postgres:16-alpine")
                    .withDatabaseName("mcp_zap_test")
                    .withUsername("postgres")
                    .withPassword("postgres")
                    .withReuse(false)
                    .withCommand("postgres", "-c", "shared_buffers=32MB", "-c", "max_connections=40")
                    .withCreateContainerCmdModifier(cmd -> cmd.getHostConfig()
                            .withMemory(256L * 1024 * 1024)
                            .withNanoCPUs(1_000_000_000L));
            container.start();

            HikariConfig config = new HikariConfig();
            config.setJdbcUrl(container.getJdbcUrl());
            config.setUsername(container.getUsername());
            config.setPassword(container.getPassword());
            config.setMaximumPoolSize(10);
            config.setPoolName("test-postgres-job-store");
            dataSource = new HikariDataSource(config);

            Flyway.configure()
                    .dataSource(dataSource)
                    .locations("classpath:db/postgresql")
                    .load()
                    .migrate();

            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                try {
                    if (dataSource != null) {
                        dataSource.close();
                    }
                } finally {
                    if (container != null) {
                        container.stop();
                    }
                }
            }, "test-postgres-job-store-shutdown"));
        }
        return dataSource;
    }

    public static ScanJobStoreProperties.Postgres defaultProperties() {
        dataSource();
        ScanJobStoreProperties.Postgres props = new ScanJobStoreProperties.Postgres();
        props.setUrl(container.getJdbcUrl());
        props.setUsername(container.getUsername());
        props.setPassword(container.getPassword());
        return props;
    }

    public static void truncate() {
        try (Connection connection = dataSource().getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("TRUNCATE TABLE scan_jobs, scan_history_entries, scan_engine_observations");
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to truncate shared test PostgreSQL tables", e);
        }
    }

    public static ScanJob.AcceptanceOrigin newOrigin() {
        return new ScanJob.AcceptanceOrigin(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
    }

    /** Publish a second sample for the same run. Tests of out-of-order evidence set the sequence explicitly. */
    public static void advanceObservation(ScanJob.AcceptanceOrigin origin, ScanEngineObservation.EngineState state) {
        advanceObservation(dataSource(), origin, state);
    }

    public static void advanceObservation(DataSource source, ScanJob.AcceptanceOrigin origin,
                                          ScanEngineObservation.EngineState state) {
        int changed = new JdbcTemplate(source).update("""
                UPDATE scan_engine_observations SET engine_state = ?, observed_seq = 2,
                    progress_percent = CASE WHEN ? = 'FINISHED' THEN 100 ELSE progress_percent END,
                    source_observed_at = CURRENT_TIMESTAMP
                WHERE instance_id = ? AND session_id = ? AND observation_run_id = ?
                    AND engine_state = 'RUNNING' AND observed_seq = 1
                """, state.name(), state.name(), origin.instanceId().toString(), origin.sessionId().toString(),
                origin.observationRunId().toString());
        if (changed != 1) throw new AssertionError("Expected a single first RUNNING sample for " + state);
    }

    public static void saveObservation(ScanJob job, ScanEngineObservation.EngineState state, Integer progress) {
        saveObservation(dataSource(), job, state, progress);
    }

    public static void saveObservation(DataSource source, ScanJob job,
                                       ScanEngineObservation.EngineState state, Integer progress) {
        var jdbc = new JdbcTemplate(source);
        var origin = job.getLaunchAttempt().acceptanceOrigin();
        jdbc.update("""
                INSERT INTO scan_engine_observation_writers (writer_role, instance_id) VALUES (SESSION_USER, ?)
                ON CONFLICT (writer_role) DO UPDATE SET instance_id = EXCLUDED.instance_id
                """, origin.instanceId().toString());
        boolean interrupted = state == ScanEngineObservation.EngineState.INTERRUPTED;
        jdbc.update("""
                INSERT INTO scan_engine_observations
                    (instance_id, session_id, observation_run_id, component, native_scan_id,
                     engine_state, progress_percent, observed_seq, source_observed_at, pod_uid, boot_id)
                VALUES (?, ?, ?, ?, ?, ?, ?, 1, CURRENT_TIMESTAMP, ?, ?)
                """, origin.instanceId().toString(), origin.sessionId().toString(), origin.observationRunId().toString(),
                ScanEngineObservation.expectedComponent(job.getType()),
                job.getType() == ScanJobType.AJAX_SPIDER ? null : job.getZapScanId(),
                interrupted ? "RUNNING" : state.name(), progress,
                interrupted ? UUID.randomUUID() : null, interrupted ? UUID.randomUUID() : null);
        if (interrupted) {
            int changed = jdbc.update("""
                    UPDATE scan_engine_observations SET engine_state = 'INTERRUPTED', interrupted_by_boot_id = ?
                    WHERE instance_id = ? AND session_id = ? AND observation_run_id = ?
                    """, UUID.randomUUID(), origin.instanceId().toString(), origin.sessionId().toString(),
                    origin.observationRunId().toString());
            if (changed != 1) throw new AssertionError("Expected one previous-boot observation");
        }
    }

    /** Truncates all scan tables and returns a fresh real {@link PostgresScanJobStore}. */
    public static PostgresScanJobStore freshStore() {
        truncate();
        return sameDatabaseStore();
    }

    /** Returns another real {@link PostgresScanJobStore} handle against the same test database without truncating. */
    public static PostgresScanJobStore sameDatabaseStore() {
        return new PostgresScanJobStore(dataSource(), defaultProperties(), new ObjectMapper());
    }
}
