package mcp.server.zap.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.mock;

import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import mcp.server.zap.core.configuration.ScanJobStoreProperties;
import mcp.server.zap.core.model.ScanEngineObservation;
import mcp.server.zap.core.model.ScanEngineObservation.EngineState;
import mcp.server.zap.core.model.ScanJob;
import mcp.server.zap.core.model.ScanJobStatus;
import mcp.server.zap.core.model.ScanJobType;
import mcp.server.zap.core.service.jobstore.PostgresScanJobStore;
import mcp.server.zap.core.service.queue.ScanJobLaunchSafety;
import mcp.server.zap.core.service.queue.ScanJobRouting;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

/**
 * Real PostgreSQL verification of V12 scan_engine_observations schema using genuinely distinct
 * non-superuser logins (migrator, per-instance observers, revoked/unbound observers, authorized and
 * unregistered MCP readers), proving SESSION_USER SECURITY DEFINER authority, fail-closed reads,
 * cross-instance rejection, role isolation, monotonic/terminal-immutable upserts, and CHECK guards.
 */
@Tag("docker")
@Testcontainers
class ScanEngineObservationDockerTest {
    private static final UUID INSTANCE_A = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa");
    private static final UUID INSTANCE_B = UUID.fromString("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb");
    private static final UUID INSTANCE_C = UUID.fromString("cccccccc-cccc-4ccc-8ccc-cccccccccccc");

    private static final String MIGRATOR_ROLE = "mcp_migrator";
    private static final String OBSERVER_A = "mcp_zap_observer_a";
    private static final String OBSERVER_B = "mcp_zap_observer_b";
    private static final String OBSERVER_REVOKED = "mcp_zap_observer_revoked";
    private static final String OBSERVER_UNBOUND = "mcp_zap_observer_unbound";
    private static final String RUNTIME_ROLE = "mcp_runtime";
    private static final String RUNTIME_UNREGISTERED = "mcp_runtime_unregistered";
    private static final String NO_OBS_ROLE = "mcp_runtime_no_obs";
    private static final String TEST_PASS = "test-role-pass";

    private static final String UPSERT_SQL =
            "INSERT INTO scan_engine_observations ("
                    + "instance_id, session_id, observation_run_id, component, native_scan_id, "
                    + "engine_state, progress_percent, activity_count, observed_seq, "
                    + "source_observed_at, db_recorded_at, recorded_by_role"
                    + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CURRENT_TIMESTAMP, SESSION_USER) "
                    + "ON CONFLICT (instance_id, session_id, observation_run_id) DO UPDATE SET "
                    + "engine_state = EXCLUDED.engine_state, "
                    + "progress_percent = EXCLUDED.progress_percent, "
                    + "activity_count = EXCLUDED.activity_count, "
                    + "observed_seq = EXCLUDED.observed_seq, "
                    + "source_observed_at = EXCLUDED.source_observed_at, "
                    + "db_recorded_at = CURRENT_TIMESTAMP, "
                    + "recorded_by_role = SESSION_USER "
                    + "WHERE scan_engine_observations.component = EXCLUDED.component "
                    + "AND scan_engine_observations.native_scan_id IS NOT DISTINCT FROM EXCLUDED.native_scan_id "
                    + "AND EXCLUDED.observed_seq > scan_engine_observations.observed_seq "
                    + "AND EXCLUDED.source_observed_at >= scan_engine_observations.source_observed_at "
                    + "AND scan_engine_observations.engine_state = 'RUNNING' "
                    + "AND (scan_engine_observations.progress_percent IS NULL "
                    + "OR (EXCLUDED.progress_percent IS NOT NULL "
                    + "AND EXCLUDED.progress_percent >= scan_engine_observations.progress_percent)) "
                    + "AND (scan_engine_observations.activity_count IS NULL "
                    + "OR (EXCLUDED.activity_count IS NOT NULL "
                    + "AND EXCLUDED.activity_count >= scan_engine_observations.activity_count))";

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine")
            .withReuse(false)
            .withCommand("postgres", "-c", "shared_buffers=32MB", "-c", "max_connections=35")
            .withCreateContainerCmdModifier(c -> c.getHostConfig()
                    .withMemory(256L * 1024 * 1024).withNanoCPUs(1_000_000_000L));

    private static HikariDataSource migratorPool;
    private static HikariDataSource runtimePool;
    private static HikariDataSource unregisteredRuntimePool;
    private static HikariDataSource noObsPool;
    private static PostgresScanJobStore runtimeStore;
    private static PostgresScanJobStore unregisteredRuntimeStore;
    private static PostgresScanJobStore noObsStore;

    @BeforeAll
    static void setupSchemaAndRoles() throws Exception {
        // Bootstrap genuinely distinct non-superuser roles using the container admin login only for CREATE ROLE.
        try (Connection bootstrap = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             Statement stmt = bootstrap.createStatement()) {
            for (String role : new String[]{
                    MIGRATOR_ROLE, OBSERVER_A, OBSERVER_B, OBSERVER_REVOKED,
                    OBSERVER_UNBOUND, RUNTIME_ROLE, RUNTIME_UNREGISTERED, NO_OBS_ROLE}) {
                stmt.execute("CREATE ROLE " + role + " LOGIN NOSUPERUSER NOBYPASSRLS PASSWORD '" + TEST_PASS + "'");
            }
            stmt.execute("ALTER SCHEMA public OWNER TO " + MIGRATOR_ROLE);
            stmt.execute("GRANT USAGE, CREATE ON SCHEMA public TO " + MIGRATOR_ROLE);
        }

        // Flyway borrows a third connection for beforeMigrate while holding its two migration
        // connections. Only the non-superuser migrator needs this. Runtime pools stay at two.
        migratorPool = dataSource(MIGRATOR_ROLE, TEST_PASS);
        migratorPool.setMaximumPoolSize(3);
        Flyway.configure()
                .dataSource(migratorPool)
                .locations("classpath:db/postgresql")
                .load()
                .migrate();

        try (Connection conn = migratorPool.getConnection(); Statement stmt = conn.createStatement()) {
            stmt.execute("REVOKE ALL ON ALL TABLES IN SCHEMA public FROM PUBLIC");
            stmt.execute("GRANT USAGE ON SCHEMA public TO "
                    + String.join(", ", OBSERVER_A, OBSERVER_B, OBSERVER_REVOKED,
                    OBSERVER_UNBOUND, RUNTIME_ROLE, RUNTIME_UNREGISTERED, NO_OBS_ROLE));

            // Writer roles get ONLY observation table DML, zero privileges on scan_jobs or authority tables.
            stmt.execute("GRANT SELECT, INSERT, UPDATE ON TABLE scan_engine_observations TO "
                    + String.join(", ", OBSERVER_A, OBSERVER_B, OBSERVER_REVOKED, OBSERVER_UNBOUND));

            // Explicit per-instance writer bindings (leave OBSERVER_UNBOUND unregistered!).
            try (PreparedStatement writers = conn.prepareStatement(
                    "INSERT INTO scan_engine_observation_writers (writer_role, instance_id) VALUES (?, ?), (?, ?), (?, ?)")) {
                writers.setString(1, OBSERVER_A);
                writers.setString(2, INSTANCE_A.toString());
                writers.setString(3, OBSERVER_B);
                writers.setString(4, INSTANCE_B.toString());
                writers.setString(5, OBSERVER_REVOKED);
                writers.setString(6, INSTANCE_C.toString());
                assertThat(writers.executeUpdate()).isEqualTo(3);
            }

            // Explicit authorized MCP runtime reader role: DML on scan_jobs, SELECT ONLY on observations, registered in readers table.
            stmt.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE scan_jobs TO "
                    + RUNTIME_ROLE + ", " + RUNTIME_UNREGISTERED + ", " + NO_OBS_ROLE);
            stmt.execute("GRANT SELECT ON TABLE scan_engine_observations TO "
                    + RUNTIME_ROLE + ", " + RUNTIME_UNREGISTERED);
            stmt.execute("INSERT INTO scan_engine_observation_readers (reader_role) VALUES ('" + RUNTIME_ROLE + "')");
        }

        runtimePool = dataSource(RUNTIME_ROLE, TEST_PASS);
        unregisteredRuntimePool = dataSource(RUNTIME_UNREGISTERED, TEST_PASS);
        noObsPool = dataSource(NO_OBS_ROLE, TEST_PASS);
        runtimeStore = new PostgresScanJobStore(runtimePool, new ScanJobStoreProperties().getPostgres(), new ObjectMapper());
        unregisteredRuntimeStore = new PostgresScanJobStore(unregisteredRuntimePool, new ScanJobStoreProperties().getPostgres(), new ObjectMapper());
        noObsStore = new PostgresScanJobStore(noObsPool, new ScanJobStoreProperties().getPostgres(), new ObjectMapper());
    }

    @AfterAll
    static void tearDownPools() {
        if (noObsPool != null) noObsPool.close();
        if (unregisteredRuntimePool != null) unregisteredRuntimePool.close();
        if (runtimePool != null) runtimePool.close();
        if (migratorPool != null) migratorPool.close();
    }

    @BeforeEach
    void resetRowsAndBindings() throws Exception {
        try (Connection conn = migratorPool.getConnection();
             Statement stmt = conn.createStatement();
             PreparedStatement restore = conn.prepareStatement(
                     "INSERT INTO scan_engine_observation_writers (writer_role, instance_id) VALUES (?, ?) ON CONFLICT DO NOTHING")) {
            stmt.execute("TRUNCATE TABLE scan_engine_observations, scan_jobs");
            restore.setString(1, OBSERVER_REVOKED);
            restore.setString(2, INSTANCE_C.toString());
            restore.executeUpdate();
        }
    }

    @Test
    void enforcesPerInstanceAuthorityRevokedAndUnregisteredFailClosedAndControlTableIsolation() throws Exception {
        UUID sessA = UUID.randomUUID();
        UUID sessB = UUID.randomUUID();
        UUID sessC = UUID.randomUUID();
        UUID runA = UUID.randomUUID();
        UUID runB = UUID.randomUUID();
        UUID runC = UUID.randomUUID();
        Instant now = Instant.parse("2026-12-20T12:00:00Z");

        // Distinct non-superuser observers publish cleanly for their own registered instances only.
        try (Connection obsA = openRole(OBSERVER_A);
             Connection obsB = openRole(OBSERVER_B);
             Connection obsRevoked = openRole(OBSERVER_REVOKED)) {
            assertThat(upsert(obsA, INSTANCE_A, sessA, runA, "spider", "1", "RUNNING", 20, null, 1L, now)).isEqualTo(1);
            assertThat(upsert(obsB, INSTANCE_B, sessB, runB, "spider", "1", "RUNNING", 30, null, 1L, now)).isEqualTo(1);
            assertThat(upsert(obsRevoked, INSTANCE_C, sessC, runC, "spider", "1", "RUNNING", 15, null, 1L, now)).isEqualTo(1);

            // Cross-instance INSERT and UPSERT rejected by PostgreSQL (42501).
            assertThatThrownBy(() -> upsert(obsA, INSTANCE_B, sessB, UUID.randomUUID(), "spider", "2", "RUNNING", 10, null, 1L, now))
                    .isInstanceOf(SQLException.class)
                    .extracting(e -> ((SQLException) e).getSQLState()).isEqualTo("42501");
            assertThatThrownBy(() -> upsert(obsA, INSTANCE_B, sessB, runB, "spider", "1", "RUNNING", 99, null, 2L, now.plusSeconds(2)))
                    .isInstanceOf(SQLException.class)
                    .extracting(e -> ((SQLException) e).getSQLState()).isEqualTo("42501");

            // Raw cross-instance UPDATE exercises the distinct FOR UPDATE RLS policy path:
            // must affect 0 rows and leave INSTANCE_B's runtime snapshot unchanged!
            try (PreparedStatement ps = obsA.prepareStatement(
                    "UPDATE scan_engine_observations SET progress_percent = 99 WHERE instance_id = ?")) {
                ps.setString(1, INSTANCE_B.toString());
                assertThat(ps.executeUpdate()).isZero();
            }
            ScanEngineObservation untouchedB = runtimeStore.loadEngineObservation(
                    job(ScanJobType.SPIDER_SCAN, "1", INSTANCE_B, sessB, runB, now)).orElseThrow();
            assertThat(untouchedB.progressPercent()).isEqualTo(30);
            assertThat(untouchedB.observedSeq()).isEqualTo(1L);
            assertThat(untouchedB.recordedByRole()).isEqualTo(OBSERVER_B);

            // Observer A SELECT sees ONLY INSTANCE_A rows via RLS (never INSTANCE_B or INSTANCE_C).
            try (Statement s = obsA.createStatement(); ResultSet rs = s.executeQuery("SELECT instance_id FROM scan_engine_observations")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getString(1)).isEqualTo(INSTANCE_A.toString());
                assertThat(rs.next()).isFalse();
            }

            // Observer A has zero SELECT/INSERT/UPDATE/DELETE access to scan_jobs or authority registries.
            try (Statement s = obsA.createStatement()) {
                for (String forbiddenQuery : new String[]{
                        "SELECT COUNT(*) FROM scan_jobs",
                        "SELECT * FROM scan_engine_observation_writers",
                        "SELECT * FROM scan_engine_observation_readers"}) {
                    assertThatThrownBy(() -> s.executeQuery(forbiddenQuery))
                            .isInstanceOf(SQLException.class)
                            .extracting(e -> ((SQLException) e).getSQLState()).isEqualTo("42501");
                }
                for (String forbiddenDml : new String[]{
                        "UPDATE scan_jobs SET status = 'FAILED'",
                        "DELETE FROM scan_jobs",
                        "INSERT INTO scan_engine_observation_writers (writer_role, instance_id) VALUES ('evil', '" + INSTANCE_B + "')",
                        "UPDATE scan_engine_observation_writers SET instance_id = '" + INSTANCE_B + "'",
                        "INSERT INTO scan_engine_observation_readers (reader_role) VALUES ('" + OBSERVER_A + "')",
                        "UPDATE scan_engine_observation_readers SET reader_role = '" + OBSERVER_A + "'"}) {
                    assertThatThrownBy(() -> s.executeUpdate(forbiddenDml))
                            .isInstanceOf(SQLException.class)
                            .extracting(e -> ((SQLException) e).getSQLState()).isEqualTo("42501");
                }
            }

            // Forged recorded_by_role / backdated db_recorded_at neutralized by trigger + RLS (SESSION_USER enforced).
            UUID runSpoof = UUID.randomUUID();
            try (PreparedStatement ps = obsA.prepareStatement(
                    "INSERT INTO scan_engine_observations (instance_id, session_id, observation_run_id, component, native_scan_id, "
                            + "engine_state, progress_percent, observed_seq, source_observed_at, db_recorded_at, recorded_by_role) "
                            + "VALUES (?, ?, ?, 'spider', '5', 'RUNNING', 10, 1, ?, '2020-01-01T00:00:00Z', 'forged_role')")) {
                ps.setString(1, INSTANCE_A.toString());
                ps.setString(2, sessA.toString());
                ps.setString(3, runSpoof.toString());
                ps.setObject(4, OffsetDateTime.ofInstant(now, ZoneOffset.UTC));
                ps.executeUpdate();
            }
            ScanEngineObservation loadedSpoof = runtimeStore.loadEngineObservation(
                    job(ScanJobType.SPIDER_SCAN, "5", INSTANCE_A, sessA, runSpoof, now)).orElseThrow();
            assertThat(loadedSpoof.recordedByRole()).isEqualTo(OBSERVER_A);
            assertThat(loadedSpoof.dbRecordedAt()).isAfter(Instant.parse("2025-01-01T00:00:00Z"));

            // Revoke OBSERVER_REVOKED by deleting ONLY its writer-map row while keeping table SELECT/INSERT/UPDATE grants!
            try (Connection mig = migratorPool.getConnection(); Statement ms = mig.createStatement()) {
                ms.executeUpdate("DELETE FROM scan_engine_observation_writers WHERE writer_role = '" + OBSERVER_REVOKED + "'");
            }
            // Revoked observer MUST immediately lose BOTH write AND read visibility (0 rows across ALL instances, never expands!).
            assertThatThrownBy(() -> upsert(obsRevoked, INSTANCE_C, sessC, runC, "spider", "1", "RUNNING", 50, null, 2L, now.plusSeconds(3)))
                    .isInstanceOf(SQLException.class)
                    .extracting(e -> ((SQLException) e).getSQLState()).isEqualTo("42501");
            try (Statement s = obsRevoked.createStatement(); ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM scan_engine_observations")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }
        }

        // Unbound observer (even with table SELECT/INSERT/UPDATE grants) fails closed on BOTH reads (0 rows) and writes (42501).
        try (Connection unbound = openRole(OBSERVER_UNBOUND)) {
            assertThatThrownBy(() -> upsert(unbound, INSTANCE_A, sessA, UUID.randomUUID(), "spider", "9", "RUNNING", 10, null, 1L, now))
                    .isInstanceOf(SQLException.class)
                    .extracting(e -> ((SQLException) e).getSQLState()).isEqualTo("42501");
            try (Statement s = unbound.createStatement(); ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM scan_engine_observations")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isZero();
            }
        }

        // Registered MCP runtime reader cannot write (42501) yet reads authorized observations across INSTANCE_A and INSTANCE_B.
        try (Connection runtime = openRole(RUNTIME_ROLE)) {
            assertThatThrownBy(() -> upsert(runtime, INSTANCE_A, sessA, UUID.randomUUID(), "spider", "1", "RUNNING", 10, null, 1L, now))
                    .isInstanceOf(SQLException.class)
                    .extracting(e -> ((SQLException) e).getSQLState()).isEqualTo("42501");
        }
        assertThat(runtimeStore.loadEngineObservation(job(ScanJobType.SPIDER_SCAN, "1", INSTANCE_A, sessA, runA, now)))
                .isPresent().get().extracting(ScanEngineObservation::recordedByRole).isEqualTo(OBSERVER_A);
        assertThat(runtimeStore.loadEngineObservation(job(ScanJobType.SPIDER_SCAN, "1", INSTANCE_B, sessB, runB, now)))
                .isPresent().get().extracting(ScanEngineObservation::recordedByRole).isEqualTo(OBSERVER_B);

        // Unregistered runtime login (has GRANT SELECT but NOT in scan_engine_observation_readers) fails closed with empty reads!
        assertThat(unregisteredRuntimeStore.loadEngineObservation(job(ScanJobType.SPIDER_SCAN, "1", INSTANCE_A, sessA, runA, now)))
                .isEmpty();
    }

    @Test
    void enforcesMonotonicOrderingTerminalImmutabilityAndCheckConstraints() throws Exception {
        UUID sessionId = UUID.randomUUID();
        UUID runId = UUID.randomUUID();
        Instant t1 = Instant.parse("2026-12-20T12:00:01Z");
        Instant t2 = Instant.parse("2026-12-20T12:00:03Z");
        Instant t3 = Instant.parse("2026-12-20T12:00:05Z");

        try (Connection observer = openRole(OBSERVER_A)) {
            assertThat(upsert(observer, INSTANCE_A, sessionId, runId, "spider", "7", "RUNNING", 20, null, 1L, t1)).isEqualTo(1);
            assertThat(upsert(observer, INSTANCE_A, sessionId, runId, "spider", "7", "RUNNING", 55, null, 2L, t2)).isEqualTo(1);

            assertThat(upsert(observer, INSTANCE_A, sessionId, runId, "spider", "7", "RUNNING", 80, null, 1L, t3)).isZero();
            assertThat(upsert(observer, INSTANCE_A, sessionId, runId, "spider", "7", "RUNNING", 80, null, 2L, t3)).isZero();
            assertThat(upsert(observer, INSTANCE_A, sessionId, runId, "spider", "7", "RUNNING", 80, null, 3L, t1)).isZero();
            assertThat(upsert(observer, INSTANCE_A, sessionId, runId, "spider", "7", "RUNNING", 40, null, 3L, t3)).isZero();
            assertThat(upsert(observer, INSTANCE_A, sessionId, runId, "spider", "7", "RUNNING", null, null, 3L, t3)).isZero();
            assertThat(upsert(observer, INSTANCE_A, sessionId, runId, "spider", "99", "RUNNING", 80, null, 3L, t3)).isZero();

            assertThat(upsert(observer, INSTANCE_A, sessionId, runId, "spider", "7", "FINISHED", 100, null, 3L, t3)).isEqualTo(1);
            assertThat(upsert(observer, INSTANCE_A, sessionId, runId, "spider", "7", "RUNNING", 100, null, 4L, t3.plusSeconds(2))).isZero();
            assertThat(upsert(observer, INSTANCE_A, sessionId, runId, "spider", "7", "MISSING", 100, null, 5L, t3.plusSeconds(3))).isZero();

            assertThatThrownBy(() -> upsert(observer, INSTANCE_A, sessionId, UUID.randomUUID(),
                    "ajaxSpider", "0", "RUNNING", null, null, 1L, t1))
                    .isInstanceOf(SQLException.class)
                    .extracting(e -> ((SQLException) e).getSQLState()).isEqualTo("23514");
            assertThatThrownBy(() -> upsert(observer, INSTANCE_A, sessionId, UUID.randomUUID(),
                    "ajaxSpider", null, "RUNNING", 50, null, 1L, t1))
                    .isInstanceOf(SQLException.class)
                    .extracting(e -> ((SQLException) e).getSQLState()).isEqualTo("23514");
            assertThatThrownBy(() -> upsert(observer, INSTANCE_A, sessionId, UUID.randomUUID(),
                    "spider", null, "RUNNING", 10, null, 1L, t1))
                    .isInstanceOf(SQLException.class)
                    .extracting(e -> ((SQLException) e).getSQLState()).isEqualTo("23514");
            assertThatThrownBy(() -> upsert(observer, INSTANCE_A, sessionId, UUID.randomUUID(),
                    "ascan", null, "RUNNING", 10, null, 1L, t1))
                    .isInstanceOf(SQLException.class)
                    .extracting(e -> ((SQLException) e).getSQLState()).isEqualTo("23514");
        }

        ScanJob job = job(ScanJobType.SPIDER_SCAN, "7", INSTANCE_A, sessionId, runId, t1);
        ScanEngineObservation loaded = runtimeStore.loadEngineObservation(job).orElseThrow();
        assertThat(loaded.engineState()).isEqualTo(EngineState.FINISHED);
        assertThat(loaded.progressPercent()).isEqualTo(100);
        assertThat(loaded.observedSeq()).isEqualTo(3L);
        assertThat(loaded.sourceObservedAt()).isEqualTo(t3);
        assertThat(loaded.recordedByRole()).isEqualTo(OBSERVER_A);
    }

    @Test
    void onlyHttpSpiderCanRecordConfirmedCancellationAndItCannotBeOverwritten() throws Exception {
        UUID session = UUID.randomUUID();
        UUID run = UUID.randomUUID();
        Instant start = Instant.parse("2026-12-20T12:00:01Z");
        try (Connection writer = openRole(OBSERVER_A)) {
            assertThat(upsert(writer, INSTANCE_A, session, run, "spider", "7",
                    "RUNNING", 35, null, 1L, start)).isEqualTo(1);
            assertThat(upsert(writer, INSTANCE_A, session, run, "spider", "7",
                    "CANCELLED", 35, null, 2L, start.plusSeconds(1))).isEqualTo(1);
            assertThat(upsert(writer, INSTANCE_A, session, run, "spider", "7",
                    "FINISHED", 100, null, 3L, start.plusSeconds(2))).isZero();
            for (String component : List.of("clientSpider", "ajaxSpider", "ascan")) {
                boolean ajax = component.equals("ajaxSpider");
                assertThatThrownBy(() -> upsert(writer, INSTANCE_A, session, UUID.randomUUID(),
                        component, ajax ? null : "7", "CANCELLED", ajax ? null : 35, null, 1L, start))
                        .isInstanceOf(SQLException.class)
                        .hasMessageContaining("scan_engine_observations_state_chk")
                        .extracting(e -> ((SQLException) e).getSQLState()).isEqualTo("23514");
            }
        }
        ScanJob job = job(ScanJobType.SPIDER_SCAN, "7", INSTANCE_A, session, run, start);
        ScanEngineObservation result = runtimeStore.loadEngineObservationStrict(job).orElseThrow();
        assertThat(result.engineState()).isEqualTo(EngineState.CANCELLED);
        assertThat(result.progressPercent()).isEqualTo(35);
    }

    @Test
    void loadsMatchingObservationsSeparatelyForHttpClientAjaxAndActiveScanRejectsMismatchesAndFailsSoftOnPermissionLoss() throws Exception {
        UUID sessionId = UUID.randomUUID();
        UUID httpRun = UUID.randomUUID();
        UUID clientRun = UUID.randomUUID();
        UUID ajaxRun = UUID.randomUUID();
        UUID activeRun = UUID.randomUUID();
        Instant now = Instant.parse("2026-12-20T12:05:00Z");

        try (Connection observer = openRole(OBSERVER_A)) {
            upsert(observer, INSTANCE_A, sessionId, httpRun, "spider", "4", "RUNNING", 64, null, 4L, now);
            upsert(observer, INSTANCE_A, sessionId, clientRun, "clientSpider", "4", "STOPPED_OUTCOME_UNKNOWN", 100, null, 5L, now);
            upsert(observer, INSTANCE_A, sessionId, ajaxRun, "ajaxSpider", null, "RUNNING", null, null, 2L, now);
            upsert(observer, INSTANCE_A, sessionId, activeRun, "ascan", "11", "FINISHED", 100, null, 6L, now);
        }

        ScanJob httpJob = job(ScanJobType.SPIDER_SCAN, "4", INSTANCE_A, sessionId, httpRun, now);
        ScanJob clientJob = job(ScanJobType.CLIENT_SPIDER, "4", INSTANCE_A, sessionId, clientRun, now);
        ScanJob ajaxJob = job(ScanJobType.AJAX_SPIDER, "ajax-spider:local", INSTANCE_A, sessionId, ajaxRun, now);
        ScanJob activeJob = job(ScanJobType.ACTIVE_SCAN, "11", INSTANCE_A, sessionId, activeRun, now);

        assertThat(runtimeStore.loadEngineObservation(httpJob)).isPresent().get()
                .satisfies(o -> {
                    assertThat(o.component()).isEqualTo("spider");
                    assertThat(o.progressPercent()).isEqualTo(64);
                    assertThat(o.recordedByRole()).isEqualTo(OBSERVER_A);
                });
        assertThat(runtimeStore.loadEngineObservation(clientJob)).isPresent().get()
                .satisfies(o -> {
                    assertThat(o.component()).isEqualTo("clientSpider");
                    assertThat(o.engineState()).isEqualTo(EngineState.STOPPED_OUTCOME_UNKNOWN);
                });
        assertThat(runtimeStore.loadEngineObservation(ajaxJob)).isPresent().get()
                .satisfies(o -> {
                    assertThat(o.component()).isEqualTo("ajaxSpider");
                    assertThat(o.nativeScanId()).isNull();
                    assertThat(o.progressPercent()).isNull();
                    assertThat(o.activityCount()).isNull();
                });
        assertThat(runtimeStore.loadEngineObservation(activeJob)).isPresent().get()
                .satisfies(o -> {
                    assertThat(o.component()).isEqualTo("ascan");
                    assertThat(o.engineState()).isEqualTo(EngineState.FINISHED);
                    assertThat(o.progressPercent()).isEqualTo(100);
                    assertThat(o.recordedByRole()).isEqualTo(OBSERVER_A);
                });

        assertThat(runtimeStore.loadEngineObservation(job(ScanJobType.SPIDER_SCAN, "4", INSTANCE_A, sessionId, clientRun, now))).isEmpty();
        assertThat(runtimeStore.loadEngineObservation(job(ScanJobType.SPIDER_SCAN, "5", INSTANCE_A, sessionId, httpRun, now))).isEmpty();
        assertThat(runtimeStore.loadEngineObservation(job(ScanJobType.SPIDER_SCAN, "4", INSTANCE_A, UUID.randomUUID(), httpRun, now))).isEmpty();
        assertThat(runtimeStore.loadEngineObservation(job(ScanJobType.SPIDER_SCAN, "4", INSTANCE_A, sessionId, null, now))).isEmpty();

        assertThat(noObsStore.loadEngineObservation(httpJob)).isEmpty();
        // A decision to issue a stop cannot proceed on a read that failed for lack of permission.
        assertThatThrownBy(() -> noObsStore.loadEngineObservationStrict(httpJob))
                .hasRootCauseInstanceOf(SQLException.class);
        httpJob.markSucceeded(100);
        assertThatThrownBy(() -> noObsStore.loadEngineObservation(httpJob))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Unable to verify the recorded scan outcome");

        try (Connection conn = migratorPool.getConnection();
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM scan_jobs")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isZero();
        }
    }

    @Test
    void aHiddenStopCannotCertifySuccessEvenWhenTheLoginHasSelectPermission() throws Exception {
        UUID session = UUID.randomUUID();
        UUID run = UUID.randomUUID();
        Instant start = Instant.now().minusSeconds(10);
        ScanJob saved = job(ScanJobType.ACTIVE_SCAN, "7", INSTANCE_A, session, run, start);
        saved.markSucceeded(100);
        // The authorized reader really can see the instance, even before there is a sample.
        assertThat(runtimeStore.loadEngineObservationStrict(saved)).isEmpty();
        try (Connection writer = openRole(OBSERVER_A)) {
            assertThat(upsert(writer, INSTANCE_A, session, run, "ascan", "7",
                    "STOPPED_OUTCOME_UNKNOWN", 35, null, 1, Instant.now())).isOne();
        }

        assertThatThrownBy(() -> unregisteredRuntimeStore.loadEngineObservation(saved))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("Unable to verify the recorded scan outcome");
        assertThatThrownBy(() -> unregisteredRuntimeStore.loadEngineObservationStrict(saved))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("observation access");
        assertThat(runtimeStore.loadEngineObservation(saved)).isPresent().get().satisfies(sample -> {
            assertThat(sample.engineState()).isEqualTo(EngineState.STOPPED_OUTCOME_UNKNOWN);
            assertThat(sample.progressPercent()).isEqualTo(35);
        });
    }

    @Test
    void operatorCannotReleaseTrackingLostWithInvisibleOrUnreadableEvidence() throws Exception {
        UUID session = UUID.randomUUID();
        UUID run = UUID.randomUUID();
        ScanJob held = job(ScanJobType.ACTIVE_SCAN, "7", INSTANCE_A, session, run, Instant.now());
        held.markTrackingLost();
        runtimeStore.upsertAll(List.of(held));
        try (Connection writer = openRole(OBSERVER_A)) {
            assertThat(upsert(writer, INSTANCE_A, session, run, "ascan", "7", "RUNNING", 70, null, 1, Instant.now()))
                    .isEqualTo(1);
        }
        assertThat(runtimeStore.loadEngineObservationStrict(held)).isPresent();
        // Both logins can update jobs. One lacks SELECT, the other sees zero rows under RLS.
        assertThatThrownBy(() -> reconcile(noObsStore, held))
                .isInstanceOf(IllegalStateException.class).hasRootCauseInstanceOf(SQLException.class)
                .hasMessageNotContaining("SELECT").hasMessageNotContaining("scan_engine_observations");
        assertThatThrownBy(() -> reconcile(unregisteredRuntimeStore, held))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("observation access");
        assertThat(runtimeStore.loadStrict(held.getId()).orElseThrow().getStatus())
                .isEqualTo(ScanJobStatus.TRACKING_LOST);

        // Same run and native numbers on another instance do not veto an independent recovery.
        ScanJob unrelated = job(ScanJobType.ACTIVE_SCAN, "7", INSTANCE_B, session, run, Instant.now());
        unrelated.markTrackingLost();
        runtimeStore.upsertAll(List.of(unrelated));
        assertThat(reconcile(runtimeStore, unrelated).getStatus()).isEqualTo(ScanJobStatus.CANCELLED);
    }

    @Test
    void conflictingNativeIdentityForTheSameRunCannotMasqueradeAsAnAbsentObservation() throws Exception {
        UUID session = UUID.randomUUID();
        UUID run = UUID.randomUUID();
        ScanJob held = job(ScanJobType.SPIDER_SCAN, "7", INSTANCE_A, session, run, Instant.now());
        held.markTrackingLost();
        runtimeStore.upsertAll(List.of(held));
        try (Connection writer = openRole(OBSERVER_A)) {
            assertThat(upsert(writer, INSTANCE_A, session, run, "spider", "8", "RUNNING", 70, null, 1, Instant.now()))
                    .isEqualTo(1);
        }
        assertThatThrownBy(() -> reconcile(runtimeStore, held))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("does not match");
        assertThat(runtimeStore.loadStrict(held.getId()).orElseThrow().getStatus())
                .isEqualTo(ScanJobStatus.TRACKING_LOST);
    }

    @Test
    void reconciliationCannotCommitIndependentlyOfAnOuterQueueTransaction() {
        ScanJob held = job(ScanJobType.SPIDER_SCAN, "7", INSTANCE_A, UUID.randomUUID(), UUID.randomUUID(), Instant.now());
        held.markTrackingLost();
        runtimeStore.upsertAll(List.of(held));

        var outer = new TransactionTemplate(new DataSourceTransactionManager(runtimePool));
        outer.executeWithoutResult(status -> {
            assertThatThrownBy(() -> reconcile(runtimeStore, held))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("existing queue transaction");
            status.setRollbackOnly();
        });
        assertThat(runtimeStore.loadStrict(held.getId()).orElseThrow().getStatus()).isEqualTo(ScanJobStatus.TRACKING_LOST);
    }

    @ParameterizedTest
    @ValueSource(strings = {"TRANSACTION_READ_COMMITTED", "TRANSACTION_REPEATABLE_READ", "TRANSACTION_SERIALIZABLE"})
    void operatorSeesRunningSampleCommittedWhileWaitingForTheJobLock(String isolation) throws Exception {
        UUID session = UUID.randomUUID();
        UUID run = UUID.randomUUID();
        ScanJob held = job(ScanJobType.SPIDER_SCAN, "7", INSTANCE_A, session, run, Instant.now());
        held.markTrackingLost();
        runtimeStore.upsertAll(List.of(held));
        try (var operatorPool = dataSource(RUNTIME_ROLE, TEST_PASS);
             var executor = Executors.newVirtualThreadPerTaskExecutor();
             Connection blocker = runtimePool.getConnection();
             Statement lock = blocker.createStatement();
             Connection writer = openRole(OBSERVER_A)) {
            operatorPool.setTransactionIsolation(isolation);
            operatorPool.setMaximumPoolSize(1);
            var operatorStore = new PostgresScanJobStore(operatorPool,
                    new ScanJobStoreProperties().getPostgres(), new ObjectMapper());
            assertSessionIsolation(operatorPool, isolation);
            blocker.setAutoCommit(false);
            lock.execute("SELECT job_id FROM scan_jobs FOR UPDATE");
            var decision = executor.submit(() -> reconcile(operatorStore, held));
            try {
                await().atMost(5, TimeUnit.SECONDS).until(() -> {
                    try (ResultSet rs = lock.executeQuery("""
                            SELECT EXISTS (SELECT FROM pg_locks
                            WHERE NOT granted AND pg_backend_pid() = ANY(pg_blocking_pids(pid)))
                            """)) {
                        return rs.next() && rs.getBoolean(1);
                    }
                });
                assertThat(upsert(writer, INSTANCE_A, session, run, "spider", "7", "RUNNING", 70, null, 1, Instant.now()))
                        .isEqualTo(1);
            } finally {
                blocker.rollback();
            }
            assertThatThrownBy(() -> decision.get(5, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(IllegalStateException.class).hasMessageContaining("still RUNNING");
            assertSessionIsolation(operatorPool, isolation);
        }
        assertThat(runtimeStore.loadStrict(held.getId()).orElseThrow().stopConfirmation()).isNull();
    }

    private static void assertSessionIsolation(HikariDataSource pool, String isolation) throws SQLException {
        try (Connection connection = pool.getConnection();
             Statement query = connection.createStatement();
             ResultSet result = query.executeQuery("SHOW transaction_isolation")) {
            assertThat(result.next()).isTrue();
            assertThat(result.getString(1)).isEqualToIgnoringCase(isolation.substring("TRANSACTION_".length()).replace('_', ' '));
        }
    }

    private static ScanJob reconcile(PostgresScanJobStore store, ScanJob job) {
        try (var safety = new ScanJobLaunchSafety(store, mock(ScanJobRouting.class))) {
            return safety.confirmTrackingLostStopped(job.getId(), job.getLaunchAttempt().id(), 0,
                    new ScanJob.StopConfirmation("operator", "Confirmed stopped"), ignored -> {});
        }
    }

    private static ScanJob job(ScanJobType type, String scanId,
                               UUID instanceId, UUID sessionId, UUID runId, Instant now) {
        ScanJob job = new ScanJob("job-" + UUID.randomUUID(), type, Map.of("targetUrl", "http://fixture.invalid"), now, 2);
        job.beginLaunch(new ScanJob.LaunchAttempt("attempt-" + UUID.randomUUID(), "mcp-a", now, 0)
                .withAcceptanceOrigin(new ScanJob.AcceptanceOrigin(instanceId, sessionId, runId)));
        job.markRunning(scanId);
        return job;
    }

    private static int upsert(Connection conn, UUID instanceId, UUID sessionId, UUID runId,
                              String component, String nativeScanId, String state,
                              Integer progress, Integer activity, long seq, Instant sourceAt) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(UPSERT_SQL)) {
            ps.setString(1, instanceId.toString());
            ps.setString(2, sessionId.toString());
            ps.setString(3, runId.toString());
            ps.setString(4, component);
            if (nativeScanId == null) ps.setNull(5, Types.VARCHAR); else ps.setString(5, nativeScanId);
            ps.setString(6, state);
            if (progress == null) ps.setNull(7, Types.INTEGER); else ps.setInt(7, progress);
            if (activity == null) ps.setNull(8, Types.INTEGER); else ps.setInt(8, activity);
            ps.setLong(9, seq);
            ps.setObject(10, OffsetDateTime.ofInstant(sourceAt, ZoneOffset.UTC));
            return ps.executeUpdate();
        }
    }

    private static Connection openRole(String user) throws SQLException {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), user, TEST_PASS);
    }

    private static HikariDataSource dataSource(String user, String pass) {
        HikariDataSource ds = new HikariDataSource();
        ds.setJdbcUrl(POSTGRES.getJdbcUrl());
        ds.setUsername(user);
        ds.setPassword(pass);
        ds.setMaximumPoolSize(2);
        return ds;
    }
}
