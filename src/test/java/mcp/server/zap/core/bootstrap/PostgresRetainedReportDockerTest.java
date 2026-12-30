package mcp.server.zap.core.bootstrap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.SQLException;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import mcp.server.zap.core.service.jobstore.TestPostgresJobStore;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

@Tag("docker")
class PostgresRetainedReportDockerTest {
    private static final String INSTANCE_A = UUID.randomUUID().toString();
    private static final String INSTANCE_B = UUID.randomUUID().toString();
    private static final String SESSION = UUID.randomUUID().toString();
    private static final byte[] REPORT = "{\"scanId\":7,\"findings\":[]}".getBytes(StandardCharsets.UTF_8);
    private static final String SAVING = "SELECT mcp_zap_report_saving()";
    private static final String TAKE_WARNING = "SELECT mcp_zap_take_report_warning()";
    private static final String PRESERVE = "SELECT mcp_zap_preserve_report(?, ?, ?, ?, ?::bytea, ?::text)";
    private static JdbcTemplate admin;
    private static JdbcTemplate runtime;
    private static JdbcTemplate writerA;
    private static JdbcTemplate writerB;
    private static PostgresLocalBootstrapper.Config primary;

    @BeforeAll
    static void provisionSeparateDatabaseOnSharedContainer(@TempDir Path folder) throws Exception {
        var shared = TestPostgresJobStore.defaultProperties();
        String url;
        try (var connection = TestPostgresJobStore.dataSource().getConnection();
             var sql = connection.createStatement()) {
            sql.execute("CREATE DATABASE report_grants");
            url = shared.getJdbcUrl().replace("/" + connection.getCatalog(), "/report_grants");
        }
        assertThat(url).isNotEqualTo(shared.getJdbcUrl());
        admin = jdbc(url, shared.getUsername(), shared.getPassword());
        primary = provision(url, "report_observer_a", Files.writeString(folder.resolve("a"), INSTANCE_A));
        var secondary = provision(url, "report_observer_b", Files.writeString(folder.resolve("b"), INSTANCE_B));
        runtime = jdbc(url, primary.runtimeUser(), primary.runtimePassword());
        writerA = jdbc(url, primary.observerUser(), primary.observerPassword());
        writerB = jdbc(url, secondary.observerUser(), secondary.observerPassword());
        assertThat(writerA.queryForObject(SAVING, Boolean.class)).isFalse();
    }

    private static PostgresLocalBootstrapper.Config provision(String url, String observer, Path identity) {
        var shared = TestPostgresJobStore.defaultProperties();
        var config = new PostgresLocalBootstrapper.Config(url, shared.getUsername(), shared.getPassword(),
                "report_migrator", "fixture-migrator", "report_runtime", "fixture-runtime",
                observer, "fixture-observer", null, null, identity);
        PostgresLocalBootstrapper.bootstrap(config);
        return config;
    }

    private static JdbcTemplate jdbc(String url, String user, String password) {
        return new JdbcTemplate(new DriverManagerDataSource(url, user, password));
    }

    @BeforeEach
    void clearReservations() {
        admin.execute("TRUNCATE TABLE scan_engine_observations, mcp_zap_report_entries");
        admin.update("UPDATE mcp_zap_report_policy SET used_bytes = 0");
    }

    @Test
    void emptyLegacyDatabaseStaysOffAndFreshDefaultWaitsForConfiguration() {
        // Flyway uses non-public schemas for staged upgrade tests. Check that a
        // policy update in either schema never reaches the other installation.
        var fresh = Flyway.configure().dataSource(admin.getDataSource())
                .locations("classpath:db/postgresql").schemas("new_app").defaultSchema("new_app");
        fresh.load().migrate();
        var old = Flyway.configure().dataSource(admin.getDataSource())
                .locations("classpath:db/postgresql").schemas("old_app").defaultSchema("old_app");
        old.target("18").load().migrate();
        old.target("latest").load().migrate();
        assertThat(admin.queryForObject("SELECT new_app.mcp_zap_report_saving()", Boolean.class)).isFalse();
        assertThat(admin.queryForObject("SELECT new_app.mcp_zap_configure_reports(NULL,NULL,NULL)", Boolean.class)).isTrue();
        assertThat(admin.queryForObject("SELECT old_app.mcp_zap_configure_reports(NULL,NULL,NULL)", Boolean.class)).isFalse();
        assertThat(admin.queryForObject("SELECT retention_days = 7 AND budget_bytes = 1073741824 "
                + "FROM new_app.mcp_zap_report_policy", Boolean.class)).isTrue();
        assertThat(admin.queryForObject("SELECT old_app.mcp_zap_configure_reports(true, 3, 4096)", Boolean.class)).isTrue();
        assertThat(admin.queryForObject("SELECT new_app.mcp_zap_configure_reports(false,NULL,NULL)", Boolean.class)).isFalse();
        fresh.load().migrate();
        old.load().migrate();
        assertThat(admin.queryForObject("SELECT new_app.mcp_zap_configure_reports(NULL,NULL,NULL)", Boolean.class)).isFalse();
        assertThat(admin.queryForObject("SELECT old_app.mcp_zap_configure_reports(NULL,NULL,NULL)", Boolean.class)).isTrue();
        assertThat(admin.queryForObject("SELECT retention_days = 3 AND budget_bytes = 4096 "
                + "FROM old_app.mcp_zap_report_policy", Boolean.class)).isTrue();
    }

    @Test
    void onlyRegisteredLoginWithMatchingRecentFinishedObservationCanPublish() throws Exception {
        configure(true, 1024);
        String run = observation(writerA, INSTANCE_A, "ascan", "FINISHED", 0);
        assertThat(save(writerB, INSTANCE_A, run, REPORT, null)).isEqualTo("UNVERIFIED");
        assertThat(save(writerB, INSTANCE_B, run, REPORT, null)).isEqualTo("UNVERIFIED");
        assertThat(writerA.queryForObject(PRESERVE, String.class, INSTANCE_A, SESSION, run, "8", REPORT, null))
                .isEqualTo("UNVERIFIED");
        assertThat(writerA.queryForObject(PRESERVE, String.class, INSTANCE_A, UUID.randomUUID().toString(),
                run, "7", REPORT, null)).isEqualTo("UNVERIFIED");
        for (String rejected : List.of(observation(writerA, INSTANCE_A, "ascan", "RUNNING", 0),
                observation(writerA, INSTANCE_A, "spider", "FINISHED", 0),
                observation(writerA, INSTANCE_A, "ascan", "FINISHED", -360),
                observation(writerA, INSTANCE_A, "ascan", "FINISHED", 360))) {
            assertThat(save(writerA, INSTANCE_A, rejected, REPORT, null)).isEqualTo("UNVERIFIED");
        }
        try (var db = admin.getDataSource().getConnection()) {
            var impersonated = new JdbcTemplate(new SingleConnectionDataSource(db, true));
            impersonated.execute("SET ROLE report_observer_a");
            assertThat(save(impersonated, INSTANCE_A, run, REPORT, null)).isEqualTo("UNVERIFIED");
        }
        assertThat(runtime.queryForObject("SELECT count(*) FROM mcp_zap_reports", Integer.class)).isZero();
        try (var db = writerA.getDataSource().getConnection()) {
            var caller = new JdbcTemplate(new SingleConnectionDataSource(db, true));
            caller.execute("CREATE TEMPORARY TABLE mcp_zap_report_policy(dummy integer)");
            caller.execute("CREATE TEMPORARY TABLE scan_engine_observations(dummy integer)");
            assertThat(save(caller, INSTANCE_A, run, REPORT, null)).isEqualTo("SAVED");
        }
    }

    @Test
    void writersCannotReadPayloadsOrChangePolicyAndRuntimeCannotPublish() throws Exception {
        configure(true, 1024);
        String run = observation(writerA, INSTANCE_A, "ascan", "FINISHED", 0);
        assertThat(save(writerA, INSTANCE_A, run, REPORT, null)).isEqualTo("SAVED");
        for (var writer : List.of(writerA, writerB)) {
            denied(writer, "SELECT payload FROM mcp_zap_reports");
            denied(writer, "SELECT payload FROM mcp_zap_report_entries");
            denied(writer, "SELECT mcp_zap_configure_reports(true, 30, 1024)");
            denied(writer, "SELECT mcp_zap_purge_reports()");
            denied(writer, TAKE_WARNING);
        }
        denied(runtime, "SELECT mcp_zap_preserve_report(NULL,NULL,NULL,NULL,NULL,'FAILED')");
        denied(runtime, "UPDATE mcp_zap_report_policy SET enabled = true");
        denied(runtime, "SELECT * FROM mcp_zap_report_entries");
        denied(runtime, "UPDATE mcp_zap_reports SET native_scan_id = '8'");
        assertThat(runtime.queryForObject("SELECT recorded_by_role FROM mcp_zap_reports", String.class))
                .isEqualTo(primary.observerUser());
        assertThat(runtime.queryForObject("SELECT payload FROM mcp_zap_reports", byte[].class)).isEqualTo(REPORT);
        assertThat(runtime.queryForObject("SELECT sha256 FROM mcp_zap_reports", String.class))
                .isEqualTo(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(REPORT)));
        admin.execute("GRANT SELECT(payload) ON mcp_zap_reports TO report_observer_b");
        try {
            assertThatThrownBy(() -> PostgresLocalBootstrapper.bootstrap(primary))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("runtime and observer roles");
        } finally {
            admin.execute("REVOKE SELECT(payload) ON mcp_zap_reports FROM report_observer_b");
        }
    }

    @Test
    void failuresAndOversizeInputsNeverRetainBytesOrBlockSmallReports() {
        configure(true, REPORT.length);
        String run = observation(writerA, INSTANCE_A, "ascan", "FINISHED", 0);
        assertThat(save(writerA, INSTANCE_A, run, REPORT, "FAILED")).isEqualTo("INVALID");
        assertThat(save(writerA, INSTANCE_A, run, null, null)).isEqualTo("INVALID");
        assertThat(save(writerA, INSTANCE_A, run, null, "private detail")).isEqualTo("INVALID");
        assertThat(save(writerA, INSTANCE_A, run, null, "FAILED")).isEqualTo("FAILED");
        assertThat(save(writerA, INSTANCE_A, run, REPORT, null)).isEqualTo("CONFLICT");
        String large = observation(writerA, INSTANCE_A, "ascan", "FINISHED", 0);
        assertThat(writerA.queryForObject("""
                SELECT mcp_zap_preserve_report(?, ?, ?, '7', convert_to(repeat('x', ?), 'UTF8'), NULL)
                """, String.class, INSTANCE_A, SESSION, large, 50 * 1024 * 1024 + 1)).isEqualTo("TOO_LARGE");
        assertThat(runtime.queryForObject("""
                SELECT count(*) FROM mcp_zap_reports
                WHERE state IN ('FAILED', 'TOO_LARGE') AND payload IS NULL AND sha256 IS NULL
                """, Integer.class)).isEqualTo(2);
        String small = observation(writerB, INSTANCE_B, "ascan", "FINISHED", 0);
        assertThat(save(writerB, INSTANCE_B, small, REPORT, null)).isEqualTo("SAVED");
        assertThat(takeWarning()).isTrue();
    }

    @Test
    void concurrentWritersShareOneBudgetAndWarnOnlyAtTheCrossing() throws Exception {
        configure(true, 10);
        String first = observation(writerA, INSTANCE_A, "ascan", "FINISHED", 0);
        String second = observation(writerB, INSTANCE_B, "ascan", "FINISHED", 0);
        String third = observation(writerA, INSTANCE_A, "ascan", "FINISHED", 0);
        var start = new CyclicBarrier(3);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var a = workers.submit(() -> race(start, writerA, INSTANCE_A, first));
            var b = workers.submit(() -> race(start, writerB, INSTANCE_B, second));
            var c = workers.submit(() -> race(start, writerA, INSTANCE_A, third));
            assertThat(List.of(a.get(10, TimeUnit.SECONDS), b.get(10, TimeUnit.SECONDS), c.get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder("SAVED", "SAVED", "BUDGET_EXCEEDED");
            var readers = new CyclicBarrier(2);
            var firstReader = workers.submit(() -> {
                readers.await(5, TimeUnit.SECONDS);
                return takeWarning();
            });
            readers.await(5, TimeUnit.SECONDS);
            assertThat(List.of(takeWarning(), firstReader.get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(true, false);
        }
        assertThat(runtime.queryForObject("SELECT sum(octet_length(payload)) FROM mcp_zap_reports", Long.class)).isEqualTo(8L);
        assertThat(runtime.queryForObject("SELECT count(*) FROM mcp_zap_reports "
                + "WHERE state = 'BUDGET_EXCEEDED' AND payload IS NULL", Integer.class)).isOne();
        assertThat(admin.queryForObject("SELECT used_bytes FROM mcp_zap_report_policy", Long.class)).isEqualTo(8L);
    }

    @Test
    void budgetReductionCanRaiseAWarningAndRollbacksOrRetriesDoNotLoseIt() throws Exception {
        configure(true, 20);
        String run = observation(writerA, INSTANCE_A, "ascan", "FINISHED", 0);
        assertThat(save(writerA, INSTANCE_A, run, new byte[8], null)).isEqualTo("SAVED");
        assertThat(takeWarning()).isFalse();
        configure(true, 10);
        configure(true, 10);
        try (var db = runtime.getDataSource().getConnection()) {
            db.setAutoCommit(false);
            var claimant = new JdbcTemplate(new SingleConnectionDataSource(db, true));
            assertThat(claimant.queryForObject(TAKE_WARNING, Boolean.class)).isTrue();
            db.rollback();
        }
        assertThat(takeWarning()).isTrue();
        configure(true, 8);
        assertThat(takeWarning()).isFalse();
        configure(true, 20);
        configure(true, 10);
        assertThat(takeWarning()).isTrue();
        assertThat(takeWarning()).isFalse();
    }

    @Test
    void uncompressedLargePayloadSupportsExactByteSliceReads() {
        configure(true, 100_000);
        String run = observation(writerA, INSTANCE_A, "ascan", "FINISHED", 0);
        byte[] payload = (" ".repeat(32_768) + new String(REPORT, StandardCharsets.US_ASCII))
                .getBytes(StandardCharsets.US_ASCII);
        assertThat(save(writerA, INSTANCE_A, run, payload, null)).isEqualTo("SAVED");
        assertThat(admin.queryForObject("SELECT pg_column_compression(payload) IS NULL FROM mcp_zap_report_entries",
                Boolean.class)).isTrue();
        assertThat(runtime.queryForObject("SELECT substr(payload, 32769, ?) FROM mcp_zap_reports",
                byte[].class, REPORT.length)).isEqualTo(REPORT);
    }

    @Test
    void retriesCannotExtendExpiryAndDisabledRetentionStillPurgesExpiredBytes() {
        configure(true, REPORT.length);
        String run = observation(writerA, INSTANCE_A, "ascan", "FINISHED", 0);
        assertThat(save(writerA, INSTANCE_A, run, REPORT, null)).isEqualTo("SAVED");
        String expiry = runtime.queryForObject("SELECT expires_at::text FROM mcp_zap_reports", String.class);
        assertThat(runtime.queryForObject("SELECT expires_at - saved_at = interval '168 hours' FROM mcp_zap_reports",
                Boolean.class)).isTrue();
        assertThat(save(writerA, INSTANCE_A, run, REPORT, null)).isEqualTo("SAVED");
        assertThat(takeWarning()).isTrue();
        assertThat(save(writerA, INSTANCE_A, run, REPORT, null)).isEqualTo("SAVED");
        assertThat(takeWarning()).isFalse();
        assertThat(save(writerA, INSTANCE_A, run, new byte[]{1}, null)).isEqualTo("CONFLICT");
        assertThat(runtime.queryForObject("SELECT expires_at::text FROM mcp_zap_reports", String.class)).isEqualTo(expiry);
        configure(false, REPORT.length);
        String later = observation(writerA, INSTANCE_A, "ascan", "FINISHED", 0);
        assertThat(save(writerA, INSTANCE_A, later, REPORT, null)).isEqualTo("DISABLED");
        expireSavedReports();
        assertThat(runtime.queryForObject("""
                SELECT state = 'EXPIRED' AND payload IS NULL AND sha256 IS NULL FROM mcp_zap_reports
                """, Boolean.class)).isTrue();
        assertThat(runtime.queryForObject("SELECT mcp_zap_purge_reports()", Integer.class)).isOne();
        assertThat(runtime.queryForObject("SELECT mcp_zap_purge_reports()", Integer.class)).isZero();
        assertThat(admin.queryForObject("SELECT payload IS NULL FROM mcp_zap_report_entries", Boolean.class)).isTrue();
        assertThat(admin.queryForObject("SELECT used_bytes FROM mcp_zap_report_policy", Long.class)).isZero();
        configure(true, REPORT.length);
        assertThat(save(writerA, INSTANCE_A, run, REPORT, null)).isEqualTo("EXPIRED");
        assertThat(save(writerA, INSTANCE_A, later, REPORT, null)).isEqualTo("SAVED");
        expireSavedReports();
        assertThat(runtime.queryForObject("SELECT mcp_zap_purge_reports()", Integer.class)).isOne();
        assertThat(takeWarning()).isFalse();
        String last = observation(writerB, INSTANCE_B, "ascan", "FINISHED", 0);
        assertThat(save(writerB, INSTANCE_B, last, REPORT, null)).isEqualTo("SAVED");
        assertThat(takeWarning()).isTrue();
        expireSavedReports();
        String replacement = observation(writerB, INSTANCE_B, "ascan", "FINISHED", 0);
        assertThat(save(writerB, INSTANCE_B, replacement, REPORT, null)).isEqualTo("SAVED");
        assertThat(takeWarning()).isTrue();
    }

    private static boolean takeWarning() {
        return Boolean.TRUE.equals(runtime.queryForObject(TAKE_WARNING, Boolean.class));
    }

    private static void expireSavedReports() {
        admin.update("""
                UPDATE mcp_zap_report_entries SET saved_at = now() - interval '8 days',
                       expires_at = now() - interval '1 day' WHERE state = 'SAVED'
                """);
    }

    private static String race(CyclicBarrier barrier, JdbcTemplate writer, String instance, String run) throws Exception {
        barrier.await(5, TimeUnit.SECONDS);
        return save(writer, instance, run, new byte[4], null);
    }

    private static void denied(JdbcTemplate caller, String sql) throws SQLException {
        try (var db = caller.getDataSource().getConnection(); var stmt = db.createStatement()) {
            assertThatThrownBy(() -> stmt.execute(sql)).isInstanceOf(SQLException.class)
                    .extracting(e -> ((SQLException) e).getSQLState()).isEqualTo("42501");
        }
    }

    private static void configure(boolean enabled, long budget) {
        assertThat(runtime.queryForObject("SELECT mcp_zap_configure_reports(?,7,?)",
                Boolean.class, enabled, budget)).isEqualTo(enabled);
        assertThat(writerA.queryForObject(SAVING, Boolean.class)).isEqualTo(enabled);
    }

    private static String observation(JdbcTemplate writer, String instance, String component, String state, int age) {
        String run = UUID.randomUUID().toString();
        writer.update("""
                INSERT INTO scan_engine_observations
                    (instance_id, session_id, observation_run_id, component, native_scan_id, engine_state,
                     observed_seq, source_observed_at)
                VALUES (?, ?, ?, ?, '7', ?, 1, statement_timestamp() + ? * interval '1 second')
                """, instance, SESSION, run, component, state, age);
        return run;
    }

    private static String save(JdbcTemplate writer, String instance, String run, byte[] payload, String failure) {
        return writer.queryForObject(PRESERVE, String.class, instance, SESSION, run, "7", payload, failure);
    }
}
