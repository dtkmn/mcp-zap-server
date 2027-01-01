package mcp.server.zap.core.bootstrap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import mcp.server.zap.core.gateway.EngineReportAccess.ReportContext;
import mcp.server.zap.core.service.ApiImportReceiptStore;
import mcp.server.zap.core.service.ApiImportReceiptStore.Outcome;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Verifies {@link PostgresLocalBootstrapper} installs/upgrades the companion add-on, preserves the
 * canonical ZAP instance ID, provisions non-superuser NOBYPASSRLS roles, applies Flyway migrations,
 * enforces RLS isolation, and is idempotent on reruns.
 */
@Tag("docker")
@Testcontainers
class PostgresLocalBootstrapperDockerTest {

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine")
            .withDatabaseName("mcp_zap")
            .withUsername("postgres")
            .withPassword("admin-secret")
            .withReuse(false)
            .withCommand("postgres", "-c", "shared_buffers=32MB", "-c", "max_connections=35")
            .withCreateContainerCmdModifier(c -> c.getHostConfig()
                    .withMemory(256L * 1024 * 1024).withNanoCPUs(1_000_000_000L));

    @TempDir
    Path tempDir;

    @Test
    void installsCompanionProvisionsLeastPrivilegeRolesEnforcesRlsAndIsIdempotent() throws Exception {
        Path addonDir = Files.createDirectory(tempDir.resolve("addons"));
        Path zapHome = tempDir.resolve("zap-home");
        Files.writeString(addonDir.resolve("mcpzap-alpha-0.3.0.zap"), "fake-zap-v1", StandardCharsets.UTF_8);

        var env = new HashMap<>(Map.of(
                PostgresLocalBootstrapper.ENV_URL, POSTGRES.getJdbcUrl(),
                PostgresLocalBootstrapper.ENV_ADMIN_PASSWORD, "admin-secret",
                PostgresLocalBootstrapper.ENV_MIGRATOR_PASSWORD, "mig-pass-1",
                PostgresLocalBootstrapper.ENV_RUNTIME_PASSWORD, "run-pass-1",
                PostgresLocalBootstrapper.ENV_OBSERVER_PASSWORD, "obs-pass-1",
                PostgresLocalBootstrapper.ENV_ZAP_HOME, zapHome.toString(),
                PostgresLocalBootstrapper.ENV_ADDON_DIR, addonDir.toString()
        ));
        var config = PostgresLocalBootstrapper.Config.fromEnvironment(env);
        try (Connection admin = POSTGRES.createConnection(""); Statement sql = admin.createStatement()) {
            sql.execute("CREATE TABLE public.unrelated_data (id integer)");
            assertThatThrownBy(() -> PostgresLocalBootstrapper.bootstrap(config))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("empty public schema");
            assertThat(zapHome).doesNotExist();
            sql.execute("DROP TABLE public.unrelated_data");
        }
        PostgresLocalBootstrapper.bootstrap(config);

        assertThat(zapHome.resolve("plugin/mcpzap-alpha-0.3.0.zap")).hasContent("fake-zap-v1");
        // The installer must prepare this parent before Kubernetes mounts an individual policy file.
        Path policy = zapHome.resolve("policies/operator.policy");
        Files.writeString(policy, "<configuration/>", StandardCharsets.UTF_8);
        String instanceIdStr = Files.readString(zapHome.resolve("mcpzap-state/instance-id"), StandardCharsets.UTF_8);
        assertThat(instanceIdStr).hasSize(36);
        UUID instanceId = UUID.fromString(instanceIdStr);

        // 1. All three runtime/migrator/observer roles are strictly NOSUPERUSER NOBYPASSRLS.
        try (Connection admin = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "postgres", "admin-secret");
             Statement stmt = admin.createStatement();
             ResultSet rs = stmt.executeQuery(
                     "SELECT rolname, rolsuper, rolbypassrls FROM pg_roles "
                             + "WHERE rolname IN ('mcp_migrator', 'mcp_runtime', 'mcp_zap_observer') ORDER BY rolname")) {
            int count = 0;
            while (rs.next()) {
                count++;
                assertThat(rs.getBoolean("rolsuper")).as("rolsuper for %s", rs.getString("rolname")).isFalse();
                assertThat(rs.getBoolean("rolbypassrls")).as("rolbypassrls for %s", rs.getString("rolname")).isFalse();
            }
            assertThat(count).isEqualTo(3);
        }

        // 2. Observer can publish for its bound instance_id, cannot publish for another, and cannot touch scan_jobs.
        UUID sessionId = UUID.randomUUID();
        UUID runId = UUID.randomUUID();
        try (Connection obs = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "mcp_zap_observer", "obs-pass-1")) {
            insertObservation(obs, instanceId, sessionId, runId);
            assertThatThrownBy(() -> insertObservation(obs, UUID.randomUUID(), sessionId, UUID.randomUUID()))
                    .isInstanceOf(SQLException.class)
                    .extracting(e -> ((SQLException) e).getSQLState()).isEqualTo("42501");
            try (Statement s = obs.createStatement()) {
                assertThatThrownBy(() -> s.executeQuery("SELECT COUNT(*) FROM scan_jobs"))
                        .isInstanceOf(SQLException.class)
                        .extracting(e -> ((SQLException) e).getSQLState()).isEqualTo("42501");
                assertThatThrownBy(() -> s.executeQuery("SELECT * FROM prepared_auth_sessions"))
                        .isInstanceOf(SQLException.class)
                        .extracting(e -> ((SQLException) e).getSQLState()).isEqualTo("42501");
                assertThatThrownBy(() -> s.executeQuery("SELECT * FROM api_import_receipts"))
                        .isInstanceOf(SQLException.class)
                        .extracting(e -> ((SQLException) e).getSQLState()).isEqualTo("42501");
            }
        }

        // 3. Runtime role can read observations and access scan_jobs/scan_history_entries/jwt_token_revocation,
        //    but CANNOT insert into scan_engine_observations.
        try (Connection runtime = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "mcp_runtime", "run-pass-1")) {
            try (Statement s = runtime.createStatement();
                 ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM scan_engine_observations")) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(1);
            }
            try (Statement s = runtime.createStatement()) {
                s.executeQuery("SELECT COUNT(*) FROM scan_jobs").close();
                s.executeQuery("SELECT COUNT(*) FROM scan_history_entries").close();
                s.executeQuery("SELECT COUNT(*) FROM jwt_token_revocation").close();
                assertThat(s.executeUpdate("""
                        INSERT INTO prepared_auth_sessions
                            (auth_session_id, requester_id, workspace_id, profile_id, profile_fingerprint,
                             auth_kind, authorized_origin, expires_at)
                        VALUES (gen_random_uuid(), 'owner', 'workspace', 'fixture', repeat('a', 64),
                                'api-key', 'https://fixture.example', statement_timestamp() + INTERVAL '1 minute')
                        """)).isOne();
                assertThatThrownBy(() -> s.executeUpdate(
                        "UPDATE prepared_auth_sessions SET requester_id = 'another'"))
                        .isInstanceOf(SQLException.class)
                        .extracting(e -> ((SQLException) e).getSQLState()).isEqualTo("42501");
                assertThat(s.executeUpdate("DELETE FROM prepared_auth_sessions WHERE requester_id = 'owner'")).isOne();
                var receipts = new ApiImportReceiptStore(new JdbcTemplate(new SingleConnectionDataSource(runtime, true)));
                var pending = receipts.begin("owner", "workspace", "openapi", "file");
                var origin = new ReportContext(instanceId, sessionId);
                receipts.finish(pending, Outcome.COMPLETED, origin);
                assertThat(receipts.require(pending.id(), "owner", "workspace").context()).isEqualTo(origin);
                assertThatThrownBy(() -> s.executeUpdate("UPDATE api_import_receipts SET requester_id = 'another'"))
                        .isInstanceOf(SQLException.class)
                        .extracting(e -> ((SQLException) e).getSQLState()).isEqualTo("42501");
                assertThatThrownBy(() -> s.executeUpdate("DELETE FROM api_import_receipts"))
                        .isInstanceOf(SQLException.class)
                        .extracting(e -> ((SQLException) e).getSQLState()).isEqualTo("42501");
            }
            assertThatThrownBy(() -> insertObservation(runtime, instanceId, sessionId, UUID.randomUUID()))
                    .isInstanceOf(SQLException.class)
                    .extracting(e -> ((SQLException) e).getSQLState()).isEqualTo("42501");
        }

        // 4. Misconfigured upgrades must leave the existing database and companion untouched.
        Files.delete(addonDir.resolve("mcpzap-alpha-0.3.0.zap"));
        Files.writeString(addonDir.resolve("mcpzap-alpha-0.4.0.zap"), "fake-zap-v2", StandardCharsets.UTF_8);
        for (String options : List.of("?UsEr=", "?connectTimeout=5&password=", "?ApplicationName=test\n&requireAuth=")) {
            var override = new HashMap<>(env);
            override.put(PostgresLocalBootstrapper.ENV_URL, POSTGRES.getJdbcUrl() + options + "private-value");
            assertThatThrownBy(() -> PostgresLocalBootstrapper.Config.fromEnvironment(override))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("must not override bootstrap authentication")
                    .hasMessageNotContaining("private-value");
        }
        env.put(PostgresLocalBootstrapper.ENV_JOB_STORE_URL, "jdbc:postgresql://other/private-db");
        assertThatThrownBy(() -> PostgresLocalBootstrapper.Config.fromEnvironment(env))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(PostgresLocalBootstrapper.ENV_JOB_STORE_URL)
                .hasMessageNotContaining("jdbc:postgresql:").hasMessageNotContaining("private-db");
        env.put(PostgresLocalBootstrapper.ENV_JOB_STORE_URL, POSTGRES.getJdbcUrl());
        verifyRoleChangesRefused(env);
        for (String password : List.of(PostgresLocalBootstrapper.ENV_ADMIN_PASSWORD,
                PostgresLocalBootstrapper.ENV_MIGRATOR_PASSWORD, PostgresLocalBootstrapper.ENV_RUNTIME_PASSWORD,
                PostgresLocalBootstrapper.ENV_OBSERVER_PASSWORD)) {
            var changed = new HashMap<>(env);
            changed.put(password, "incorrect-password");
            assertThatThrownBy(() -> PostgresLocalBootstrapper.bootstrap(
                    PostgresLocalBootstrapper.Config.fromEnvironment(changed)))
                    .as("existing credentials for %s", password)
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("credentials")
                    .hasMessageNotContaining("incorrect-password");
        }
        Path identity = zapHome.resolve("mcpzap-state/instance-id");
        Files.delete(identity);
        assertThatThrownBy(() -> PostgresLocalBootstrapper.bootstrap(config))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("original ZAP instance identity");
        assertThat(identity).doesNotExist();
        Files.writeString(identity, UUID.randomUUID().toString());
        assertThatThrownBy(() -> PostgresLocalBootstrapper.bootstrap(config))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("original ZAP instance identity");
        Files.writeString(identity, instanceIdStr);
        assertThat(zapHome.resolve("plugin/mcpzap-alpha-0.3.0.zap")).hasContent("fake-zap-v1");
        assertThat(zapHome.resolve("plugin/mcpzap-alpha-0.4.0.zap")).doesNotExist();

        // 5. A matching upgrade preserves the old observation, logins and instance authorization.
        PostgresLocalBootstrapper.bootstrap(PostgresLocalBootstrapper.Config.fromEnvironment(env));
        assertThat(zapHome.resolve("plugin/mcpzap-alpha-0.3.0.zap")).doesNotExist();
        assertThat(zapHome.resolve("plugin/mcpzap-alpha-0.4.0.zap")).hasContent("fake-zap-v2");
        assertThat(policy).hasContent("<configuration/>");
        assertThat(Files.readString(zapHome.resolve("mcpzap-state/instance-id"), StandardCharsets.UTF_8))
                .isEqualTo(instanceIdStr);
        try (Connection runtime = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "mcp_runtime", "run-pass-1");
             Connection observer = DriverManager.getConnection(POSTGRES.getJdbcUrl(), "mcp_zap_observer", "obs-pass-1")) {
            UUID newRun = UUID.randomUUID();
            insertObservation(observer, instanceId, sessionId, newRun);
            assertThatThrownBy(() -> insertObservation(observer, UUID.randomUUID(), sessionId, UUID.randomUUID()))
                    .isInstanceOf(SQLException.class)
                    .extracting(e -> ((SQLException) e).getSQLState()).isEqualTo("42501");
            try (Statement stmt = runtime.createStatement();
                 ResultSet rows = stmt.executeQuery("SELECT observation_run_id FROM scan_engine_observations")) {
                var ids = new ArrayList<String>();
                while (rows.next()) {
                    ids.add(rows.getString(1));
                }
                assertThat(ids).containsExactlyInAnyOrder(runId.toString(), newRun.toString());
            }
        }
    }

    @Test
    void observationProbeRequiresLivePrivilegesAndConsumesOnlyTheExactFreshChallenge() throws Exception {
        try (Connection admin = POSTGRES.createConnection(""); Statement sql = admin.createStatement()) {
            sql.execute("CREATE DATABASE probe_roles");
        }
        String instance = UUID.randomUUID().toString();
        String session = UUID.randomUUID().toString();
        String first = UUID.randomUUID().toString();
        String second = UUID.randomUUID().toString();
        var config = fixtureConfig("probe_roles", "probe_reader", "probe_writer",
                Files.writeString(tempDir.resolve("instance-id"), instance));
        PostgresLocalBootstrapper.bootstrap(config);
        try (Connection admin = DriverManager.getConnection(config.jdbcUrl(), config.adminUser(), config.adminPassword());
             Statement sql = admin.createStatement();
             Connection reader = DriverManager.getConnection(config.jdbcUrl(), config.runtimeUser(), config.runtimePassword());
             Connection writer = DriverManager.getConnection(config.jdbcUrl(), config.observerUser(), config.observerPassword());
             Connection other = DriverManager.getConnection(config.jdbcUrl(), config.observerUser(), config.observerPassword())) {
            String publish = "SELECT mcp_zap_publish_observation_probe(?, ?, ?)";
            String consume = "SELECT mcp_zap_consume_observation_probe(?, ?, ?)";
            assertThatThrownBy(() -> probe(reader, publish, instance, session, first))
                    .isInstanceOf(SQLException.class).extracting(e -> ((SQLException) e).getSQLState()).isEqualTo("42501");
            assertThatThrownBy(() -> probe(writer, consume, instance, session, first))
                    .isInstanceOf(SQLException.class).extracting(e -> ((SQLException) e).getSQLState()).isEqualTo("42501");
            assertThat(probe(writer, publish, second, session, first)).isFalse();
            assertThat(probe(writer, publish, instance, session, "invalid")).isFalse();

            // A slow publisher cannot block a second MCP replica's independent probe.
            writer.setAutoCommit(false);
            assertThat(probe(writer, publish, instance, session, first)).isTrue();
            try (Statement limit = other.createStatement()) {
                limit.execute("SET lock_timeout = '2s'");
                assertThat(probe(other, publish, instance, session, second)).isTrue();
            }
            assertThat(probe(reader, consume, instance, session, first)).isFalse();
            writer.commit();
            writer.setAutoCommit(true);
            assertThat(probe(writer, publish, instance, session, first)).isFalse();
            assertThat(probe(reader, consume, second, session, first)).isFalse();
            assertThat(probe(reader, consume, instance, second, first)).isFalse();
            assertThat(probe(reader, consume, instance, session, second)).isTrue();
            assertThat(probe(reader, consume, instance, session, first)).isTrue();
            assertThat(probe(reader, consume, instance, session, first)).isFalse();

            assertThat(probe(writer, publish, instance, session, first)).isTrue();
            sql.execute("REVOKE UPDATE ON scan_engine_observations FROM probe_writer");
            assertThat(probe(writer, publish, instance, session, second)).isFalse();
            assertThat(probe(reader, consume, instance, session, first)).isFalse();
            sql.execute("GRANT UPDATE ON scan_engine_observations TO probe_writer");
            sql.execute("GRANT UPDATE (status) ON scan_jobs TO probe_writer");
            assertThat(probe(writer, publish, instance, session, second)).isFalse();
            sql.execute("REVOKE UPDATE (status) ON scan_jobs FROM probe_writer");
            String custom = "SELECT mcp_zap_consume_observation_probe(?, ?, ?, 'custom_jobs'::regclass)";
            sql.execute("CREATE TABLE custom_jobs (LIKE scan_jobs)");
            sql.execute("GRANT UPDATE (status) ON custom_jobs TO probe_writer");
            assertThat(probe(reader, custom, instance, session, first)).isFalse();
            sql.execute("REVOKE UPDATE (status) ON custom_jobs FROM probe_writer");
            assertThat(probe(reader, custom, instance, session, first)).isTrue();
            assertThat(probe(writer, publish, instance, session, first)).isTrue();
            sql.execute("ALTER ROLE probe_writer BYPASSRLS");
            assertThat(probe(writer, publish, instance, session, second)).isFalse();
            sql.execute("ALTER ROLE probe_writer NOBYPASSRLS");
            sql.execute("GRANT probe_reader TO probe_writer WITH INHERIT FALSE, SET TRUE");
            assertThat(probe(writer, publish, instance, session, second)).isFalse();
            sql.execute("REVOKE probe_reader FROM probe_writer");
            sql.execute("GRANT UPDATE (instance_id) ON scan_engine_observation_writers TO probe_writer");
            assertThat(probe(writer, publish, instance, session, second)).isFalse();
            sql.execute("REVOKE UPDATE (instance_id) ON scan_engine_observation_writers FROM probe_writer");
            sql.execute("GRANT probe_writer TO probe_reader WITH INHERIT FALSE, SET TRUE");
            assertThat(probe(reader, consume, instance, session, first)).isFalse();
            sql.execute("REVOKE probe_writer FROM probe_reader");
            sql.execute("DELETE FROM scan_engine_observation_readers");
            assertThat(probe(reader, consume, instance, session, first)).isFalse();
            sql.execute("INSERT INTO scan_engine_observation_readers VALUES ('probe_reader')");
            assertThat(probe(reader, consume, instance, session, first)).isTrue();

            assertThat(probe(writer, publish, instance, session, first)).isTrue();
            assertThat(probe(writer, publish, instance, session, second)).isTrue();
            assertThat(sql.executeUpdate("UPDATE mcp_zap_observation_probes SET expires_at = clock_timestamp()")).isEqualTo(2);
            assertThat(probe(reader, consume, instance, session, first)).isFalse();
            assertThat(probe(writer, publish, instance, session, UUID.randomUUID().toString())).isTrue();
            assertThat(hasRow(sql, "SELECT FROM mcp_zap_observation_probes WHERE expires_at <= clock_timestamp()")).isFalse();
            assertThat(hasRow(sql, "SELECT FROM scan_engine_observations UNION ALL SELECT FROM scan_jobs")).isFalse();

            // Moving the installation must not redirect the guards or their ACL checks to public.
            sql.execute("ALTER SCHEMA public RENAME TO probe_installation");
            try (Statement writePath = writer.createStatement(); Statement readPath = reader.createStatement()) {
                writePath.execute("SET search_path TO probe_installation");
                readPath.execute("SET search_path TO probe_installation");
                assertThat(probe(writer, publish, instance, session, first)).isTrue();
                assertThat(probe(reader, consume, instance, session, first)).isTrue();
            }
        }
    }

    private static boolean probe(Connection connection, String query, String instance, String session, String challenge)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(query)) {
            statement.setString(1, instance);
            statement.setString(2, session);
            statement.setString(3, challenge);
            try (ResultSet rows = statement.executeQuery()) {
                assertThat(rows.next()).isTrue();
                return rows.getBoolean(1);
            }
        }
    }

    @Test
    void refusesReplacementOfCustomLoginsBeforeAndAfterBindingAnInstance() throws Exception {
        // Isolate the installation while sharing the existing PostgreSQL container.
        try (Connection admin = POSTGRES.createConnection(""); Statement sql = admin.createStatement()) {
            sql.execute("CREATE DATABASE custom_roles");
            sql.execute("CREATE ROLE spare_runtime LOGIN PASSWORD 'fixture-runtime'");
            sql.execute("CREATE ROLE spare_observer LOGIN PASSWORD 'fixture-observer'");
        }
        var standalone = customConfig("custom_runtime", "custom_observer", null);
        PostgresLocalBootstrapper.bootstrap(standalone);
        PostgresLocalBootstrapper.bootstrap(standalone);
        refuseCustomReplacements(null);
        verifyReceiptGrants(standalone);

        UUID instance = UUID.randomUUID();
        Path identity = Files.writeString(tempDir.resolve("instance-id"), instance.toString());
        var bound = customConfig(standalone.runtimeUser(), standalone.observerUser(), identity);
        PostgresLocalBootstrapper.bootstrap(bound);
        PostgresLocalBootstrapper.bootstrap(bound);
        refuseCustomReplacements(identity);
        refuseCustomReplacements(null);

        try (Connection admin = DriverManager.getConnection(bound.jdbcUrl(), bound.adminUser(), bound.adminPassword());
             Statement sql = admin.createStatement();
             ResultSet rows = sql.executeQuery("""
                     SELECT reader_role, writer_role, instance_id,
                            to_regrole('new_runtime'), to_regrole('new_observer'),
                            has_table_privilege('spare_runtime', 'public.scan_jobs', 'SELECT,INSERT,UPDATE,DELETE'),
                            has_table_privilege('spare_observer', 'public.scan_engine_observations', 'SELECT,INSERT,UPDATE')
                     FROM scan_engine_observation_readers CROSS JOIN scan_engine_observation_writers
                     """)) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getString(1)).isEqualTo(bound.runtimeUser());
            assertThat(rows.getString(2)).isEqualTo(bound.observerUser());
            assertThat(rows.getString(3)).isEqualTo(instance.toString());
            assertThat(rows.getString(4)).isNull();
            assertThat(rows.getString(5)).isNull();
            assertThat(rows.getBoolean(6)).isFalse();
            assertThat(rows.getBoolean(7)).isFalse();
            assertThat(rows.next()).isFalse();
        }

        // Both alternatives can authenticate. Authorization must still fail.
        var spare = customConfig("spare_runtime", "spare_observer", identity);
        try (Connection runtime = DriverManager.getConnection(spare.jdbcUrl(), spare.runtimeUser(), spare.runtimePassword());
             Connection observer = DriverManager.getConnection(spare.jdbcUrl(), spare.observerUser(), spare.observerPassword());
             Statement sql = runtime.createStatement()) {
            assertThatThrownBy(() -> sql.executeQuery("SELECT COUNT(*) FROM public.scan_jobs"))
                    .isInstanceOf(SQLException.class)
                    .extracting(e -> ((SQLException) e).getSQLState()).isEqualTo("42501");
            assertThatThrownBy(() -> insertObservation(observer, instance, UUID.randomUUID(), UUID.randomUUID()))
                    .isInstanceOf(SQLException.class)
                    .extracting(e -> ((SQLException) e).getSQLState()).isEqualTo("42501");
        }

        // Use the original credentials without a repairing bootstrap in between.
        try (Connection observer = DriverManager.getConnection(bound.jdbcUrl(), bound.observerUser(), bound.observerPassword());
             Connection runtime = DriverManager.getConnection(bound.jdbcUrl(), bound.runtimeUser(), bound.runtimePassword());
             Statement sql = runtime.createStatement()) {
            insertObservation(observer, instance, UUID.randomUUID(), UUID.randomUUID());
            sql.executeQuery("SELECT COUNT(*) FROM scan_jobs").close();
            try (ResultSet rows = sql.executeQuery("SELECT instance_id FROM scan_engine_observations")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString(1)).isEqualTo(instance.toString());
            }
        }

        // Old setups could already have two writers for one instance. A standalone rerun
        // must flag the ambiguity without choosing which account to revoke.
        try (Connection admin = DriverManager.getConnection(bound.jdbcUrl(), bound.adminUser(), bound.adminPassword());
             Statement sql = admin.createStatement()) {
            sql.execute("GRANT USAGE ON SCHEMA public TO spare_observer");
            sql.execute("GRANT SELECT, INSERT, UPDATE ON scan_engine_observations TO spare_observer");
            sql.execute("""
                    INSERT INTO scan_engine_observation_writers (writer_role, instance_id)
                    SELECT 'spare_observer', instance_id FROM scan_engine_observation_writers
                    """);
            assertThatThrownBy(() -> PostgresLocalBootstrapper.bootstrap(standalone))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("runtime and observer roles");
            try (var rows = sql.executeQuery("SELECT count(*) FROM scan_engine_observation_writers")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getInt(1)).isEqualTo(2);
            }
        }
    }

    @Test
    void competingWriterCannotProvisionWhileFirstRegistrationIsMigrating() throws Exception {
        try (var admin = POSTGRES.createConnection(""); var sql = admin.createStatement()) {
            sql.execute("CREATE DATABASE concurrent_roles");
        }
        Path original = Files.writeString(tempDir.resolve("original"), UUID.randomUUID().toString());
        Path another = Files.writeString(tempDir.resolve("another"), UUID.randomUUID().toString());
        // A valid login that is also a SQL keyword must be quoted in both grant transactions.
        var incumbent = fixtureConfig("concurrent_roles", "select", "original_writer", original);
        PostgresLocalBootstrapper.bootstrap(incumbent);
        var first = fixtureConfig("concurrent_roles", incumbent.runtimeUser(), "first_writer", another);
        var second = fixtureConfig("concurrent_roles", incumbent.runtimeUser(), "second_writer", another);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor();
             var admin = DriverManager.getConnection(first.jdbcUrl(), first.adminUser(), first.adminPassword());
             var sql = admin.createStatement()) {
            // Force the interval after CREATE ROLE commits and before the writer binding is visible.
            admin.setAutoCommit(false);
            sql.execute("LOCK TABLE public.flyway_schema_history IN ACCESS EXCLUSIVE MODE");
            var winner = workers.submit(() -> PostgresLocalBootstrapper.bootstrap(first));
            await().atMost(Duration.ofSeconds(15)).until(() ->
                    hasRow(sql, "SELECT 1 FROM pg_roles WHERE rolname = 'first_writer'"));
            var contender = workers.submit(() -> PostgresLocalBootstrapper.bootstrap(second));
            await().atMost(Duration.ofSeconds(15)).until(() -> hasRow(sql, """
                    SELECT 1 FROM pg_roles WHERE rolname = 'second_writer'
                    UNION ALL
                    SELECT 1 FROM pg_locks WHERE locktype = 'advisory' AND NOT granted
                        AND database = (SELECT oid FROM pg_database WHERE datname = current_database())
                    """));
            assertThat(hasRow(sql, "SELECT 1 FROM pg_roles WHERE rolname = 'second_writer'"))
                    .as("a competing setup created a second login before migration finished").isFalse();
            admin.commit();

            winner.get(35, TimeUnit.SECONDS);
            assertThatThrownBy(() -> contender.get(35, TimeUnit.SECONDS))
                    .hasRootCauseInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("runtime and observer roles");
            assertThat(hasRow(sql, "SELECT 1 FROM pg_roles WHERE rolname = 'second_writer'")).isFalse();
            assertThat(hasRow(sql, "SELECT 1 FROM scan_engine_observation_writers WHERE writer_role = 'first_writer'"))
                    .isTrue();
        }
    }

    private static boolean hasRow(Statement statement, String query) throws SQLException {
        try (var rows = statement.executeQuery(query)) {
            return rows.next();
        }
    }

    private static void verifyReceiptGrants(PostgresLocalBootstrapper.Config config) throws SQLException {
        try (var admin = DriverManager.getConnection(config.jdbcUrl(), config.adminUser(), config.adminPassword());
             var sql = admin.createStatement();
             var runtime = DriverManager.getConnection(config.jdbcUrl(), config.runtimeUser(), config.runtimePassword())) {
            // A partial external grant must block the import before even a pending receipt is issued.
            var receipts = new ApiImportReceiptStore(new JdbcTemplate(new SingleConnectionDataSource(runtime, true)));
            sql.execute("REVOKE UPDATE (session_id) ON api_import_receipts FROM custom_runtime");
            assertThatThrownBy(() -> receipts.begin("owner", "workspace", "openapi", "url"))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("runtime grants");
            assertThat(hasRow(sql, "SELECT 1 FROM api_import_receipts")).isFalse();
            sql.execute("GRANT UPDATE (session_id) ON api_import_receipts TO custom_runtime");

            // A previous login can retain access through a table grant or just a single column.
            for (String privilege : List.of("SELECT", "UPDATE (outcome)")) {
                sql.execute("GRANT " + privilege + " ON api_import_receipts TO spare_runtime");
                assertThatThrownBy(() -> PostgresLocalBootstrapper.bootstrap(config))
                        .isInstanceOf(IllegalStateException.class).hasMessageContaining("runtime and observer roles");
                sql.execute("REVOKE " + privilege + " ON api_import_receipts FROM spare_runtime");
            }
        }
    }

    private static PostgresLocalBootstrapper.Config customConfig(String runtime, String observer, Path identity) {
        return fixtureConfig("custom_roles", runtime, observer, identity);
    }

    private static PostgresLocalBootstrapper.Config fixtureConfig(
            String database, String runtime, String observer, Path identity) {
        String url = POSTGRES.getJdbcUrl().replace("/" + POSTGRES.getDatabaseName(), "/" + database);
        return new PostgresLocalBootstrapper.Config(url, POSTGRES.getUsername(), POSTGRES.getPassword(),
                database + "_migrator", "fixture-migrator", runtime, "fixture-runtime", observer, "fixture-observer",
                null, null, identity);
    }

    private static void refuseCustomReplacements(Path identity) {
        for (String prefix : List.of("new_", "spare_")) {
            var runtime = customConfig(prefix + "runtime", "custom_observer", identity);
            var observer = customConfig("custom_runtime", prefix + "observer", identity);
            assertThatThrownBy(() -> PostgresLocalBootstrapper.bootstrap(runtime))
                    .as("runtime %s, bound file %s", runtime.runtimeUser(), identity != null)
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("runtime and observer roles");
            assertThatThrownBy(() -> PostgresLocalBootstrapper.bootstrap(observer))
                    .as("observer %s, bound file %s", observer.observerUser(), identity != null)
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("runtime and observer roles");
        }
    }

    private static void verifyRoleChangesRefused(Map<String, String> env) throws SQLException {
        var renamed = new HashMap<>(env);
        renamed.put(PostgresLocalBootstrapper.ENV_MIGRATOR_USER, "replacement_migrator");
        assertThatThrownBy(() -> PostgresLocalBootstrapper.bootstrap(
                PostgresLocalBootstrapper.Config.fromEnvironment(renamed)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("original migrator");

        var swapped = new HashMap<>(env);
        swapped.put(PostgresLocalBootstrapper.ENV_RUNTIME_USER, "mcp_zap_observer");
        swapped.put(PostgresLocalBootstrapper.ENV_RUNTIME_PASSWORD, env.get(PostgresLocalBootstrapper.ENV_OBSERVER_PASSWORD));
        swapped.put(PostgresLocalBootstrapper.ENV_OBSERVER_USER, "mcp_runtime");
        swapped.put(PostgresLocalBootstrapper.ENV_OBSERVER_PASSWORD, env.get(PostgresLocalBootstrapper.ENV_RUNTIME_PASSWORD));
        assertThatThrownBy(() -> PostgresLocalBootstrapper.bootstrap(
                PostgresLocalBootstrapper.Config.fromEnvironment(swapped)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("runtime and observer roles");

        try (Connection admin = POSTGRES.createConnection(""); Statement sql = admin.createStatement();
             ResultSet rows = sql.executeQuery("""
                     SELECT to_regrole('replacement_migrator'), pg_get_userbyid(nspowner),
                            has_table_privilege('mcp_zap_observer', 'public.scan_jobs', 'SELECT'),
                            has_table_privilege('mcp_runtime', 'public.scan_engine_observations', 'INSERT')
                     FROM pg_namespace WHERE nspname = 'public'
                     """)) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getString(1)).isNull();
            assertThat(rows.getString(2)).isEqualTo("mcp_migrator");
            assertThat(rows.getBoolean(3)).isFalse();
            assertThat(rows.getBoolean(4)).isFalse();
        }
    }

    private static void insertObservation(Connection conn, UUID instanceId, UUID sessionId, UUID runId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO public.scan_engine_observations "
                        + "(instance_id, session_id, observation_run_id, component, native_scan_id, "
                        + "engine_state, progress_percent, observed_seq, source_observed_at, db_recorded_at, recorded_by_role) "
                        + "VALUES (?, ?, ?, 'ascan', '1', 'RUNNING', 25, 1, ?, CURRENT_TIMESTAMP, SESSION_USER)")) {
            ps.setString(1, instanceId.toString());
            ps.setString(2, sessionId.toString());
            ps.setString(3, runId.toString());
            ps.setObject(4, OffsetDateTime.ofInstant(Instant.now(), ZoneOffset.UTC));
            ps.executeUpdate();
        }
    }
}
