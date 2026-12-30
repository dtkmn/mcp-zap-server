package mcp.server.zap.addon;

import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Types;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;

/** A single bounded worker. Neither rendering nor report I/O occupies the observation executors. */
final class PostgresReportWriter implements AutoCloseable {
    private static final Logger LOGGER = Logger.getLogger(PostgresReportWriter.class.getName());
    private static final String SAVE = "SELECT mcp_zap_preserve_report(?, ?, ?, ?, ?, ?)";
    private final ObservationPostgresConfig config;
    private final PostgresObservationWriter.ConnectionFactory connections;
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(CrawlObservationTracker.MAX_TERMINAL_PENDING), task -> {
                Thread thread = new Thread(task, "mcpzap-report-writer");
                thread.setDaemon(true);
                return thread;
            });
    // Only the worker uses JDBC. Shutdown can take the handle once to abort an in-flight call.
    private final AtomicReference<Connection> active = new AtomicReference<>();

    @FunctionalInterface
    interface Renderer {
        StoredReport render() throws IOException;
    }

    PostgresReportWriter(ObservationPostgresConfig config) {
        this(config, PostgresObservationWriter.directDriverFactory());
    }

    PostgresReportWriter(ObservationPostgresConfig config, PostgresObservationWriter.ConnectionFactory connections) {
        this.config = config;
        this.connections = connections;
    }

    void submit(ObservationSample sample, NumericScanHandle live, Renderer renderer) {
        if ("ascan".equals(sample.component()) && sample.engineState() == ObservationSample.EngineState.FINISHED) {
            // Never run on the submitting thread. A full queue rejects back to the tracker's isolated callback.
            worker.execute(() -> preserve(sample, live, renderer));
        }
    }

    private void preserve(ObservationSample sample, NumericScanHandle live, Renderer renderer) {
        StoredReport payload = null;
        String failure = null;
        // A lost acknowledgement can be retried with the same immutable bytes and exact observation key.
        for (int attempt = 0; attempt < 2 && !worker.isShutdown(); attempt++) {
            try (Connection connection = PostgresObservationWriter.openConnection(
                    config, connections, "15", "mcpzap-reports")) {
                active.set(connection);
                if (worker.isShutdown() || !enabled(connection)) return;
                if (payload == null && failure == null) {
                    try {
                        requireFinished(live);
                        StoredReport rendered = renderer.render();
                        requireFinished(live);
                        payload = rendered;
                    } catch (StoredReport.TooLarge oversized) {
                        failure = "TOO_LARGE";
                    } catch (IOException | RuntimeException unavailable) {
                        failure = "FAILED";
                    }
                }
                if (worker.isShutdown()) return;
                save(connection, sample, payload, failure);
                return;
            } catch (SQLException unavailable) {
                if (attempt == 1 && !worker.isShutdown()) LOGGER.warning("Report storage unavailable");
            } catch (RuntimeException failureDuringSave) {
                LOGGER.warning("Report storage failed");
                return;
            } finally {
                active.set(null);
            }
        }
    }

    private static void requireFinished(NumericScanHandle handle) throws IOException {
        var snapshot = handle.poll();
        if (!snapshot.valid() || !snapshot.stopped() || !snapshot.confirmedCompleted()
                || snapshot.progressPercent() < 100) {
            throw new IOException("Completed scan binding unavailable");
        }
    }

    private static boolean enabled(Connection connection) throws SQLException {
        try (var statement = connection.prepareStatement("SELECT mcp_zap_report_saving()")) {
            statement.setQueryTimeout(2);
            try (var result = statement.executeQuery()) {
                return result.next() && result.getBoolean(1);
            }
        }
    }

    private static void save(Connection connection, ObservationSample sample, StoredReport report, String failure)
            throws SQLException {
        try (var statement = connection.prepareStatement(SAVE)) {
            statement.setQueryTimeout(10);
            statement.setString(1, sample.instanceId());
            statement.setString(2, sample.sessionId());
            statement.setString(3, sample.observationRunId());
            statement.setString(4, sample.nativeScanId());
            if (report == null) {
                statement.setNull(5, Types.BINARY);
                statement.setString(6, failure);
            } else {
                statement.setBinaryStream(5, report.openStream(), report.size());
                statement.setNull(6, Types.VARCHAR);
            }
            try (var result = statement.executeQuery()) {
                if (!result.next()) throw new SQLException("Missing report decision");
                switch (result.getString(1)) {
                    case "BUDGET_EXCEEDED" -> LOGGER.warning("PostgreSQL report storage budget exceeded");
                    case "SAVED", "DISABLED" -> { }
                    default -> LOGGER.warning("Completed report could not be preserved");
                }
            }
        }
    }

    @Override
    public void close() {
        worker.shutdownNow();
        Connection connection = active.getAndSet(null);
        if (connection != null) {
            try {
                connection.abort(Runnable::run);
            } catch (SQLException | RuntimeException ignored) {
                // Socket and statement timeouts still bound the in-flight operation.
            }
        }
    }
}
