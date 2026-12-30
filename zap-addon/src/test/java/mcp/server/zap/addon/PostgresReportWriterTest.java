package mcp.server.zap.addon;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import mcp.server.zap.addon.ObservationSample.EngineState;
import mcp.server.zap.report.RetainedReportFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class PostgresReportWriterTest {
    private static final ObservationPostgresConfig CONFIG =
            new ObservationPostgresConfig("jdbc:postgresql://localhost/test", "", "", 2000L);
    private static final NumericScanHandle FINISHED = () -> NumericScanHandle.Snapshot.active(true, 100, true);
    private final ObservationSample sample = new ObservationSample(UUID.randomUUID().toString(),
            UUID.randomUUID().toString(), UUID.randomUUID().toString(), "ascan", "7", EngineState.FINISHED,
            100, null, 1, Instant.now());

    @Test
    void rendersOffThreadAndReplaysIdenticalBytesAndObservationKeyOnLostAcknowledgement() throws Exception {
        var jdbc = new JdbcCalls(2);
        jdbc.loseFirstAck = true;
        var renders = new AtomicInteger();
        var rendererThread = new AtomicReference<Thread>();
        try (var writer = new PostgresReportWriter(CONFIG, jdbc)) {
            writer.submit(sample, FINISHED, () -> {
                renders.incrementAndGet();
                rendererThread.set(Thread.currentThread());
                return new StoredReport(7, List.of(), Set.of());
            });
            assertTrue(jdbc.closed.await(5, TimeUnit.SECONDS));
        }
        assertEquals(1, renders.get());
        assertNotSame(Thread.currentThread(), rendererThread.get());
        var args = List.of(sample.instanceId(), sample.sessionId(), sample.observationRunId(), "7",
                "{\"scanId\":7,\"schemaVersion\":2,\"scope\":\"" + RetainedReportFormat.SCOPE
                        + "\",\"findings\":[]}", "<NULL>");
        assertEquals(List.of(args, args), jdbc.executions);
    }

    @Test
    void optOutSkipsBothRenderingAndUpload() throws Exception {
        var jdbc = new JdbcCalls(1);
        jdbc.enabled = false;
        var rendered = new AtomicBoolean();
        try (var writer = new PostgresReportWriter(CONFIG, jdbc)) {
            writer.submit(sample, FINISHED, () -> {
                rendered.set(true);
                return new StoredReport(7, List.of(), Set.of());
            });
            assertTrue(jdbc.closed.await(5, TimeUnit.SECONDS));
        }
        assertFalse(rendered.get());
        assertTrue(jdbc.executions.isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"REPLACED_BEFORE", "REPLACED_DURING", "INTERRUPTED", "FAILED", "TOO_LARGE"})
    void changedBindingOrFailedProjectionCanSubmitOnlyAnAllowlistedFailure(String reason) throws Exception {
        var jdbc = new JdbcCalls(1);
        var bound = new AtomicBoolean(!reason.equals("REPLACED_BEFORE"));
        var rendered = new AtomicBoolean();
        NumericScanHandle live = () -> bound.get()
                ? NumericScanHandle.Snapshot.active(true, 100, !reason.equals("INTERRUPTED"))
                : NumericScanHandle.Snapshot.invalid();
        try (var writer = new PostgresReportWriter(CONFIG, jdbc)) {
            writer.submit(sample, live, () -> {
                rendered.set(true);
                if (reason.equals("TOO_LARGE")) throw new StoredReport.TooLarge();
                if (reason.equals("FAILED")) throw new IOException("sensitive diagnostic");
                bound.set(false);
                return new StoredReport(7, List.of(), Set.of());
            });
            assertTrue(jdbc.closed.await(5, TimeUnit.SECONDS));
        }
        assertEquals(!Set.of("REPLACED_BEFORE", "INTERRUPTED").contains(reason), rendered.get());
        assertEquals(List.of(List.of(sample.instanceId(), sample.sessionId(), sample.observationRunId(), "7",
                "<NULL>", reason.equals("TOO_LARGE") ? "TOO_LARGE" : "FAILED")), jdbc.executions);
    }

    @Test
    void queueNeverRunsOnCallerAndUnloadDropsPendingAndInFlightWrites() throws Exception {
        var jdbc = new JdbcCalls(1);
        var entered = new CountDownLatch(1);
        var renders = new AtomicInteger();
        PostgresReportWriter.Renderer renderer = () -> {
            renders.incrementAndGet();
            entered.countDown();
            try {
                new CountDownLatch(1).await(5, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            return new StoredReport(7, List.of(), Set.of());
        };
        try (var writer = new PostgresReportWriter(CONFIG, jdbc)) {
            writer.submit(sample, FINISHED, renderer);
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            for (int i = 0; i < CrawlObservationTracker.MAX_TERMINAL_PENDING; i++) {
                writer.submit(sample, FINISHED, renderer);
            }
            assertThrows(RejectedExecutionException.class, () -> writer.submit(sample, FINISHED, renderer));
        }
        assertTrue(jdbc.closed.await(5, TimeUnit.SECONDS));
        assertEquals(1, renders.get());
        assertTrue(jdbc.executions.isEmpty());
    }

    /** Captures JDBC calls only. Admission, identity and retention are tested against PostgreSQL. */
    private static final class JdbcCalls implements PostgresObservationWriter.ConnectionFactory {
        private final List<List<String>> executions = new CopyOnWriteArrayList<>();
        private final CountDownLatch closed;
        private boolean loseFirstAck;
        private boolean enabled = true;

        JdbcCalls(int expectedConnections) {
            closed = new CountDownLatch(expectedConnections);
        }

        @Override
        public Connection open(String url, Properties props) {
            return proxy(Connection.class, (self, method, args) -> switch (method.getName()) {
                case "prepareStatement" -> statement();
                case "close" -> {
                    closed.countDown();
                    yield null;
                }
                default -> null;
            });
        }

        private PreparedStatement statement() {
            var bindings = new ArrayList<String>();
            return proxy(PreparedStatement.class, (self, method, args) -> {
                switch (method.getName()) {
                    case "setString" -> bindings.add((int) args[0] - 1, (String) args[1]);
                    case "setNull" -> bindings.add((int) args[0] - 1, "<NULL>");
                    case "setBinaryStream" -> bindings.add((int) args[0] - 1,
                            new String(((InputStream) args[1]).readNBytes((int) args[2]), StandardCharsets.UTF_8));
                    case "executeQuery" -> {
                        if (!bindings.isEmpty()) {
                            executions.add(bindings);
                            if (loseFirstAck && executions.size() == 1) throw new SQLException("lost ack");
                        }
                        return proxy(ResultSet.class, (rs, call, params) -> switch (call.getName()) {
                            case "next" -> true;
                            case "getBoolean" -> enabled;
                            case "getString" -> "SAVED";
                            default -> null;
                        });
                    }
                    default -> { }
                }
                return null;
            });
        }

        private static <T> T proxy(Class<T> type, InvocationHandler handler) {
            return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
        }
    }
}
