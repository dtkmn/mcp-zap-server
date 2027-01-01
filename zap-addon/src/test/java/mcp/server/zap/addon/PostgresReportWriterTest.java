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
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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

    @Test
    void probeNeedsFreshWriterLoginAndTheSameLiveSessionThroughAcknowledgement() {
        var jdbc = new JdbcCalls(3);
        var config = new ObservationPostgresConfig(CONFIG.url() + "?sslmode=require", "observer", "example", 2000L);
        var logins = new AtomicInteger();
        var writer = new PostgresObservationWriter(config, (url, props) -> {
            assertEquals(config.url(), url);
            assertEquals(config.username(), props.getProperty("user"));
            assertEquals(config.password(), props.getProperty("password"));
            for (String timeout : List.of("loginTimeout", "connectTimeout", "socketTimeout")) {
                assertEquals("2", props.getProperty(timeout));
            }
            if (logins.incrementAndGet() == 4) throw new SQLException("access revoked");
            return jdbc.open(url, props);
        });
        String instance = sample.instanceId();
        String session = sample.sessionId();
        String challenge = UUID.randomUUID().toString();
        var tracker = new CrawlObservationTracker(instance, writer, (component, id) -> null,
                new AjaxRunAttribution(), Clock.systemUTC(), 2000L, 3000L, 16, false);
        try (tracker) {
            assertFalse(tracker.publishProbe(UUID.randomUUID().toString(), session, challenge, () -> true));
            assertFalse(tracker.publishProbe(instance, session, challenge, () -> false));
            assertFalse(tracker.publishProbe(instance, session, "1-1-1-1-1", () -> true));
            assertEquals(0, logins.get());

            assertTrue(tracker.publishProbe(instance, session, challenge, () -> true));
            assertEquals(1, jdbc.queries.size());
            assertTrue(jdbc.queries.get(0).startsWith("SELECT mcp_zap_publish_observation_probe("));
            assertEquals(List.of(List.of(instance, session, challenge)), jdbc.executions);
            assertEquals(List.of(2), jdbc.timeouts);
            var sessionCurrent = new AtomicBoolean(true);
            assertFalse(tracker.publishProbe(instance, session, UUID.randomUUID().toString(),
                    () -> sessionCurrent.getAndSet(false)), "Session rotated during the write");
            jdbc.enabled = false;
            assertFalse(tracker.publishProbe(instance, session, UUID.randomUUID().toString(), () -> true));
            jdbc.enabled = true;
            assertFalse(tracker.publishProbe(instance, session, UUID.randomUUID().toString(), () -> true));
            assertEquals(0, jdbc.closed.getCount());
            assertEquals(0, tracker.trackedRunCount());
        }
        assertFalse(tracker.publishProbe(instance, session, challenge, () -> true));
        assertEquals(4, logins.get());
    }

    @Test
    void probeRejectsMissingWriterAndOverridesBeforeConnecting() throws SQLException {
        for (String suffix : List.of("", "?user=another", "?password=other", "?loginTimeout=0",
                "?connectTimeout=0", "?socketTimeout=0")) {
            var config = new ObservationPostgresConfig(CONFIG.url() + suffix,
                    suffix.isEmpty() ? "" : "observer", "", 2000L);
            try (var writer = new PostgresObservationWriter(config, (url, props) -> {
                throw new AssertionError("Unexpected login");
            })) {
                assertFalse(writer.publishProbe(sample.instanceId(), sample.sessionId(), UUID.randomUUID().toString()));
            }
        }
    }

    @Test
    void onlyCompletePodAndBootIdentityCanBeStampedWithoutAssumingARestart() throws SQLException {
        String pod = UUID.randomUUID().toString();
        String boot = UUID.randomUUID().toString();
        record Origin(String podUid, String bootId, String previous, boolean stamped) {}
        for (var origin : List.of(
                new Origin(null, null, null, false),
                new Origin(pod, null, boot, false),
                new Origin("not-a-pod", boot, pod, false),
                new Origin(pod, "1-1-1-1-1", boot, false),
                new Origin(pod, boot, null, true),
                new Origin(pod, boot, "malformed", true),
                new Origin(pod, boot, boot, true))) {
            var jdbc = new JdbcCalls(1);
            var config = podConfig(origin.podUid(), origin.bootId(), origin.previous());
            try (var writer = new PostgresObservationWriter(config, jdbc)) {
                writer.interruptPreviousBoot(sample.instanceId());
                assertTrue(writer.write(sample));
            }
            assertEquals(1, jdbc.queries.size(), "No recovery query for " + origin);
            var expected = origin.stamped() ? List.of(pod, boot) : List.of("<NULL>", "<NULL>");
            assertEquals(expected, jdbc.executions.get(0).subList(10, 12));
        }
    }

    @Test
    void restartCheckRetriesWithTheExactPredecessorEvenWhenNoNewRunsExist() {
        String pod = UUID.randomUUID().toString();
        String boot = UUID.randomUUID().toString();
        String previous = UUID.randomUUID().toString();
        var jdbc = new JdbcCalls(2);
        var attempts = new AtomicInteger();
        var writer = new PostgresObservationWriter(podConfig(pod, boot, previous), (url, props) -> {
            if (attempts.incrementAndGet() == 1) throw new SQLException("grants not installed yet");
            return jdbc.open(url, props);
        });
        var tracker = new CrawlObservationTracker(sample.instanceId(), writer, (component, id) -> null,
                new AjaxRunAttribution(), Clock.systemUTC(), 2000L, 3000L, 16, false);
        try (tracker) {
            tracker.interruptPreviousBootSafe();
            tracker.interruptPreviousBootSafe();
            tracker.interruptPreviousBootSafe();
        }
        tracker.interruptPreviousBootSafe();
        assertEquals(3, attempts.get());
        assertEquals(0, jdbc.closed.getCount());
        assertEquals(List.of(2, 2), jdbc.timeouts);
        var expected = List.of(sample.instanceId(), pod, previous,
                Integer.toString(CrawlObservationTracker.MAX_TRACKED_RUNS), boot);
        assertEquals(List.of(expected, expected), jdbc.executions);
    }

    private static ObservationPostgresConfig podConfig(String pod, String boot, String previous) {
        var env = new HashMap<>(Map.of(ObservationPostgresConfig.ENV_URL, CONFIG.url(),
                ObservationPostgresConfig.ENV_USERNAME, "observer"));
        if (pod != null) env.put("MCPZAP_POD_UID", pod);
        if (boot != null) env.put("MCPZAP_BOOT_ID", boot);
        if (previous != null) env.put("MCPZAP_PREVIOUS_BOOT_ID", previous);
        return ObservationPostgresConfig.fromMap(env).orElseThrow();
    }

    /** Captures JDBC calls only. Admission, identity and retention are tested against PostgreSQL. */
    private static final class JdbcCalls implements PostgresObservationWriter.ConnectionFactory {
        private final List<List<String>> executions = new CopyOnWriteArrayList<>();
        private final List<String> queries = new CopyOnWriteArrayList<>();
        private final List<Integer> timeouts = new CopyOnWriteArrayList<>();
        private final CountDownLatch closed;
        private boolean loseFirstAck;
        private boolean enabled = true;

        JdbcCalls(int expectedConnections) {
            closed = new CountDownLatch(expectedConnections);
        }

        @Override
        public Connection open(String url, Properties props) {
            return proxy(Connection.class, (self, method, args) -> switch (method.getName()) {
                case "prepareStatement" -> {
                    queries.add((String) args[0]);
                    yield statement();
                }
                case "isClosed" -> false;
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
                    case "setQueryTimeout" -> timeouts.add((int) args[0]);
                    case "setString", "setObject", "setInt", "setLong" ->
                            bindings.add((int) args[0] - 1, args[1] == null ? "<NULL>" : args[1].toString());
                    case "executeUpdate" -> {
                        executions.add(bindings);
                        return 1;
                    }
                    case "setNull" -> bindings.add((int) args[0] - 1, "<NULL>");
                    case "setBinaryStream" -> bindings.add((int) args[0] - 1,
                            new String(((InputStream) args[1]).readNBytes((int) args[2]), StandardCharsets.UTF_8));
                    case "executeQuery" -> {
                        if (!bindings.isEmpty()) {
                            executions.add(bindings);
                            if (loseFirstAck && executions.size() == 1) throw new SQLException("lost ack");
                        }
                        var available = new AtomicBoolean(true);
                        return proxy(ResultSet.class, (rs, call, params) -> switch (call.getName()) {
                            case "next" -> available.getAndSet(false);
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
