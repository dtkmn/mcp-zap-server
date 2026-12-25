package mcp.server.zap.addon;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.Properties;
import org.postgresql.Driver;

/**
 * Direct-driver PostgreSQL writer for the fixed {@code scan_engine_observations} table.
 * Instantiates {@link Driver} directly (never via {@code DriverManager}) so ZAP's
 * {@code AddOnClassLoader} isolates bundled pgjdbc cleanly without touching global JDBC state.
 */
final class PostgresObservationWriter implements AutoCloseable {

    interface ObservationSink extends AutoCloseable {
        void write(ObservationSample sample) throws SQLException;

        @Override
        default void close() {}
    }

    @FunctionalInterface
    interface ConnectionFactory {
        Connection open(String url, Properties props) throws SQLException;
    }

    private static final String CONNECT_TIMEOUT_SECONDS = "2";
    private static final String SOCKET_TIMEOUT_SECONDS = "2";
    private static final String LOGIN_TIMEOUT_SECONDS = "2";
    static final String UPSERT_SQL = buildUpsertSql();

    private final ObservationPostgresConfig config;
    private final ConnectionFactory connectionFactory;
    private Connection connection;
    private boolean closed;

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
                + "WHERE " + table + ".component = EXCLUDED.component "
                + "AND " + table + ".native_scan_id IS NOT DISTINCT FROM EXCLUDED.native_scan_id "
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

    ObservationSink asSink() {
        return new ObservationSink() {
            @Override
            public void write(ObservationSample sample) throws SQLException {
                PostgresObservationWriter.this.write(sample);
            }

            @Override
            public void close() {
                PostgresObservationWriter.this.close();
            }
        };
    }

    synchronized void write(ObservationSample sample) throws SQLException {
        if (closed) {
            return;
        }
        Objects.requireNonNull(sample, "sample");
        Connection conn = ensureConnection();
        try (PreparedStatement statement = conn.prepareStatement(UPSERT_SQL)) {
            statement.setQueryTimeout(2);
            statement.setString(1, sample.instanceId());
            statement.setString(2, sample.sessionId());
            statement.setString(3, sample.observationRunId());
            statement.setString(4, sample.component());
            if (sample.nativeScanId() == null) {
                statement.setNull(5, Types.VARCHAR);
            } else {
                statement.setString(5, sample.nativeScanId());
            }
            statement.setString(6, sample.engineState().name());
            if (sample.progressPercent() == null) {
                statement.setNull(7, Types.INTEGER);
            } else {
                statement.setInt(7, sample.progressPercent());
            }
            if (sample.activityCount() == null) {
                statement.setNull(8, Types.INTEGER);
            } else {
                statement.setInt(8, sample.activityCount());
            }
            statement.setLong(9, sample.observedSeq());
            statement.setObject(10, OffsetDateTime.ofInstant(sample.sourceObservedAt(), ZoneOffset.UTC));
            statement.executeUpdate();
        } catch (SQLException failure) {
            closeQuietly();
            throw failure;
        }
    }

    private Connection ensureConnection() throws SQLException {
        if (connection != null && !connection.isClosed()) {
            return connection;
        }
        closeQuietly();
        Properties props = new Properties();
        if (!config.username().isEmpty()) {
            props.setProperty("user", config.username());
        }
        if (!config.password().isEmpty()) {
            props.setProperty("password", config.password());
        }
        props.setProperty("connectTimeout", CONNECT_TIMEOUT_SECONDS);
        props.setProperty("socketTimeout", SOCKET_TIMEOUT_SECONDS);
        props.setProperty("loginTimeout", LOGIN_TIMEOUT_SECONDS);
        props.setProperty("tcpKeepAlive", "true");
        props.setProperty("ApplicationName", "mcpzap-observer");
        Connection opened = connectionFactory.open(config.url(), props);
        opened.setAutoCommit(true);
        connection = opened;
        return opened;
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
