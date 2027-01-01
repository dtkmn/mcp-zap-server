package mcp.server.zap.addon;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.Properties;
import java.util.concurrent.Semaphore;
import org.postgresql.Driver;

/**
 * Direct-driver PostgreSQL writer for the fixed {@code scan_engine_observations} table.
 * Instantiates {@link Driver} directly (never via {@code DriverManager}) so ZAP's
 * {@code AddOnClassLoader} isolates bundled pgjdbc cleanly without touching global JDBC state.
 */
final class PostgresObservationWriter implements CrawlObservationTracker.ObservationSink {

    @FunctionalInterface
    interface ConnectionFactory {
        Connection open(String url, Properties props) throws SQLException;
    }

    private static final String CONNECT_TIMEOUT_SECONDS = "2";
    private static final String SOCKET_TIMEOUT_SECONDS = "2";
    private static final String LOGIN_TIMEOUT_SECONDS = "2";
    // Do not fall through a pre-upgrade observation schema to another installation's function.
    private static final String PUBLISH_PROBE_SQL = """
            SELECT mcp_zap_publish_observation_probe(?, ?, ?)
            FROM pg_catalog.pg_proc p
            JOIN pg_catalog.pg_class t ON t.relnamespace = p.pronamespace
            WHERE p.oid = 'mcp_zap_publish_observation_probe(text,text,text)'::regprocedure
              AND t.oid = 'scan_engine_observations'::regclass
              AND (SELECT count(*) FROM pg_catalog.pg_attribute
                   WHERE attrelid = t.oid AND NOT attisdropped AND atttypid = 'uuid'::regtype
                     AND attname IN ('pod_uid', 'boot_id', 'interrupted_by_boot_id')) = 3
            """;
    // Only the immediately preceding boot in this same Pod is known to have stopped.
    // Skip locked rows so a genuine final observation in flight can commit first.
    private static final String INTERRUPT_PREDECESSOR_SQL = """
            WITH predecessor AS (
                SELECT instance_id, session_id, observation_run_id FROM scan_engine_observations
                WHERE instance_id = ? AND pod_uid = ? AND boot_id = ?
                  AND recorded_by_role = SESSION_USER AND CURRENT_USER = SESSION_USER
                  AND engine_state IN ('RUNNING', 'MISSING')
                  AND observed_seq < 9223372036854775807
                LIMIT ? FOR UPDATE SKIP LOCKED
            )
            UPDATE scan_engine_observations o
            SET engine_state = 'INTERRUPTED', interrupted_by_boot_id = ?
            FROM predecessor p
            WHERE (o.instance_id, o.session_id, o.observation_run_id)
                = (p.instance_id, p.session_id, p.observation_run_id)
            """;
    static final String UPSERT_SQL = buildUpsertSql();
    private static final String MATCH_COMMITTED_SQL = "SELECT 1 FROM " + ObservationPostgresConfig.OBSERVATION_TABLE
            + " WHERE instance_id = ? AND session_id = ? AND observation_run_id = ? AND component = ?"
            + " AND native_scan_id = ? AND engine_state = ? AND progress_percent IS NOT DISTINCT FROM ?"
            + " AND activity_count IS NOT DISTINCT FROM ? AND observed_seq = ? AND source_observed_at = ?"
            + " AND recorded_by_role = SESSION_USER"
            + " AND pod_uid IS NOT DISTINCT FROM ? AND boot_id IS NOT DISTINCT FROM ?";

    private final ObservationPostgresConfig config;
    private final ConnectionFactory connectionFactory;
    private final Semaphore probeSlots = new Semaphore(CrawlObservationTracker.MAX_TRACKED_RUNS);
    private Connection connection;
    private volatile boolean closed;

    PostgresObservationWriter(ObservationPostgresConfig config) {
        this(config, directDriverFactory());
    }

    PostgresObservationWriter(ObservationPostgresConfig config, ConnectionFactory connectionFactory) {
        this.config = Objects.requireNonNull(config, "config");
        this.connectionFactory = Objects.requireNonNull(connectionFactory, "connectionFactory");
    }

    static ConnectionFactory directDriverFactory() {
        Driver driver = new Driver();
        return (url, props) -> {
            Connection conn = driver.connect(url, props);
            if (conn == null) {
                throw new SQLException("PostgreSQL driver rejected observation JDBC URL");
            }
            return conn;
        };
    }

    static String buildUpsertSql() {
        String table = ObservationPostgresConfig.OBSERVATION_TABLE;
        return "INSERT INTO " + table + " ("
                + "instance_id, session_id, observation_run_id, component, native_scan_id, "
                + "engine_state, progress_percent, activity_count, observed_seq, "
                + "source_observed_at, pod_uid, boot_id, db_recorded_at, recorded_by_role"
                + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CURRENT_TIMESTAMP, SESSION_USER) "
                + "ON CONFLICT (instance_id, session_id, observation_run_id) DO UPDATE SET "
                + "engine_state = EXCLUDED.engine_state, "
                + "progress_percent = EXCLUDED.progress_percent, "
                + "activity_count = EXCLUDED.activity_count, "
                + "observed_seq = EXCLUDED.observed_seq, "
                + "source_observed_at = EXCLUDED.source_observed_at, "
                + "db_recorded_at = CURRENT_TIMESTAMP, "
                + "recorded_by_role = SESSION_USER "
                + "WHERE " + table + ".component = EXCLUDED.component "
                + "AND " + table + ".native_scan_id IS NOT DISTINCT FROM EXCLUDED.native_scan_id "
                + "AND " + table + ".pod_uid IS NOT DISTINCT FROM EXCLUDED.pod_uid "
                + "AND " + table + ".boot_id IS NOT DISTINCT FROM EXCLUDED.boot_id "
                + "AND EXCLUDED.observed_seq > " + table + ".observed_seq "
                + "AND EXCLUDED.source_observed_at >= " + table + ".source_observed_at "
                + "AND " + table + ".engine_state = 'RUNNING' "
                + "AND (" + table + ".progress_percent IS NULL "
                + "OR (EXCLUDED.progress_percent IS NOT NULL "
                + "AND EXCLUDED.progress_percent >= " + table + ".progress_percent)) "
                + "AND (" + table + ".activity_count IS NULL "
                + "OR (EXCLUDED.activity_count IS NOT NULL "
                + "AND EXCLUDED.activity_count >= " + table + ".activity_count))";
    }

    private boolean hasBoundedLogin() {
        // pgjdbc gives URL options precedence over the supplied credentials and timeouts.
        Properties options = Driver.parseURL(config.url(), null);
        return !config.username().isEmpty() && options != null
                && !options.containsKey("user") && !options.containsKey("password")
                && !options.containsKey("connectTimeout") && !options.containsKey("loginTimeout")
                && !options.containsKey("socketTimeout");
    }

    @Override
    public void interruptPreviousBoot(String instanceId) throws SQLException {
        if (closed || config.previousBootId() == null || !hasBoundedLogin()) return;
        try (Connection fresh = openConnection(config, connectionFactory, SOCKET_TIMEOUT_SECONDS, "mcpzap-observer");
             PreparedStatement statement = fresh.prepareStatement(INTERRUPT_PREDECESSOR_SQL)) {
            statement.setQueryTimeout(2);
            statement.setString(1, instanceId);
            statement.setObject(2, config.podUid());
            statement.setObject(3, config.previousBootId());
            statement.setInt(4, CrawlObservationTracker.MAX_TRACKED_RUNS);
            statement.setObject(5, config.bootId());
            if (!closed) statement.executeUpdate();
        }
    }

    @Override
    public boolean publishProbe(String instanceId, String sessionId, String challenge) throws SQLException {
        // A pooled or previously authenticated session could hide a revoked login. Never borrow
        // the observation connection or wait for its monitor while checking current credentials.
        if (closed || !probeSlots.tryAcquire()) return false;
        try {
            if (!hasBoundedLogin()) return false;
            try (Connection probe = openConnection(config, connectionFactory, SOCKET_TIMEOUT_SECONDS, "mcpzap-observer");
                 PreparedStatement statement = probe.prepareStatement(PUBLISH_PROBE_SQL)) {
                statement.setQueryTimeout(2);
                statement.setString(1, instanceId);
                statement.setString(2, sessionId);
                statement.setString(3, challenge);
                try (var result = statement.executeQuery()) {
                    return result.next() && result.getBoolean(1) && !result.next() && !closed;
                }
            }
        } finally {
            probeSlots.release();
        }
    }

    @Override
    public synchronized boolean write(ObservationSample sample) throws SQLException {
        if (closed) {
            return false;
        }
        Objects.requireNonNull(sample, "sample");
        Connection conn = ensureConnection();
        try (PreparedStatement statement = conn.prepareStatement(UPSERT_SQL)) {
            bind(statement, sample);
            int rows = statement.executeUpdate();
            if (rows != 0 || !"ascan".equals(sample.component())
                    || sample.engineState() != ObservationSample.EngineState.FINISHED) {
                return rows == 1;
            }
            // A retry after a lost acknowledgement cannot overwrite a terminal observation.
            // Only the identical sample already recorded by this login can authorize a report.
            try (PreparedStatement check = conn.prepareStatement(MATCH_COMMITTED_SQL)) {
                bind(check, sample);
                try (var result = check.executeQuery()) {
                    return result.next();
                }
            }
        } catch (SQLException failure) {
            closeQuietly();
            throw failure;
        }
    }

    private void bind(PreparedStatement statement, ObservationSample sample) throws SQLException {
        statement.setQueryTimeout(2);
        statement.setString(1, sample.instanceId());
        statement.setString(2, sample.sessionId());
        statement.setString(3, sample.observationRunId());
        statement.setString(4, sample.component());
        statement.setString(5, sample.nativeScanId());
        statement.setString(6, sample.engineState().name());
        statement.setObject(7, sample.progressPercent(), Types.INTEGER);
        statement.setObject(8, sample.activityCount(), Types.INTEGER);
        statement.setLong(9, sample.observedSeq());
        statement.setObject(10, OffsetDateTime.ofInstant(sample.sourceObservedAt(), ZoneOffset.UTC));
        statement.setObject(11, config.podUid());
        statement.setObject(12, config.bootId());
    }

    private Connection ensureConnection() throws SQLException {
        if (connection != null && !connection.isClosed()) {
            return connection;
        }
        closeQuietly();
        connection = openConnection(config, connectionFactory, SOCKET_TIMEOUT_SECONDS, "mcpzap-observer");
        return connection;
    }

    static Connection openConnection(ObservationPostgresConfig config, ConnectionFactory connectionFactory,
                                     String socketTimeout, String appName) throws SQLException {
        Properties props = new Properties();
        if (!config.username().isEmpty()) {
            props.setProperty("user", config.username());
        }
        if (!config.password().isEmpty()) {
            props.setProperty("password", config.password());
        }
        props.setProperty("connectTimeout", CONNECT_TIMEOUT_SECONDS);
        props.setProperty("socketTimeout", socketTimeout);
        props.setProperty("loginTimeout", LOGIN_TIMEOUT_SECONDS);
        props.setProperty("tcpKeepAlive", "true");
        props.setProperty("ApplicationName", appName);
        Connection opened = connectionFactory.open(config.url(), props);
        try {
            opened.setAutoCommit(true);
            return opened;
        } catch (SQLException failure) {
            opened.close();
            throw failure;
        }
    }

    private void closeQuietly() {
        if (connection != null) {
            try {
                connection.close();
            } catch (SQLException ignored) {
                // Best-effort connection cleanup.
            } finally {
                connection = null;
            }
        }
    }

    @Override
    public synchronized void close() {
        closed = true;
        closeQuietly();
    }
}
