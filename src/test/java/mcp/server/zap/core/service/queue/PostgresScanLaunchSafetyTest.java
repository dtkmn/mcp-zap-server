package mcp.server.zap.core.service.queue;

import com.zaxxer.hikari.HikariDataSource;
import mcp.server.zap.core.configuration.ScanJobStoreProperties;
import mcp.server.zap.core.gateway.EngineReportAccess;
import mcp.server.zap.core.model.ScanEngineObservation.EngineState;
import mcp.server.zap.core.model.ScanJob;
import mcp.server.zap.core.model.ScanJobStatus;
import mcp.server.zap.core.model.ScanJobType;
import mcp.server.zap.core.service.jobstore.PostgresScanJobStore;
import mcp.server.zap.core.service.jobstore.TestPostgresJobStore;
import mcp.server.zap.core.service.PostgresRetainedReports;
import mcp.server.zap.core.service.protection.ClientWorkspaceResolver;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.mockito.Mockito.mock;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("docker")
@Testcontainers
class PostgresScanLaunchSafetyTest {
    private static final long FIXTURE_MEMORY_BYTES = 256L * 1024 * 1024;
    private static final int WAIT_SECONDS = 10;

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine")
            .withReuse(false)
            .withCommand("postgres", "-c", "shared_buffers=32MB", "-c", "max_connections=30")
            .withCreateContainerCmdModifier(command -> command.getHostConfig()
                    .withMemory(FIXTURE_MEMORY_BYTES)
                    .withNanoCPUs(1_000_000_000L));

    @AutoClose
    private static final HikariDataSource pool = new HikariDataSource();

    @BeforeAll
    static void migrateSchema() {
        pool.setJdbcUrl(POSTGRES.getJdbcUrl());
        pool.setUsername(POSTGRES.getUsername());
        pool.setPassword(POSTGRES.getPassword());
        pool.setMaximumPoolSize(4);
        Flyway.configure()
                .dataSource(pool)
                .locations("classpath:db/postgresql")
                .load()
                .migrate();
    }

    @BeforeEach
    void clearJobs() throws Exception {
        try (Connection connection = connection(); Statement statement = connection.createStatement()) {
            statement.execute("DELETE FROM scan_jobs");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void reportChoiceTravelsWithTheLaunchEvenIfThePolicyChangesBeforeAcknowledgement(boolean enabled) throws Exception {
        var store = newStore();
        var origin = TestPostgresJobStore.newOrigin();
        var intent = new ScanJob.RoutingIntent(origin.instanceId(), origin.sessionId(), null, "workspace");
        var job = job("report", ScanJobType.ACTIVE_SCAN).restoreRoutingIntent(intent);
        var clients = mock(ClientWorkspaceResolver.class);
        var reports = new PostgresRetainedReports(pool, store, clients, String.valueOf(!enabled), null, null);
        try (var safety = safety(store, "worker-a")) {
            safety.configureDatabaseReports(reports);
            safety.configureReports(mock(EngineReportAccess.class), clients, true);
            var claimed = claim(store, job, "worker-a");
            var target = new ScanJobStartTarget(job.getId(), job.getType(),
                    job.getParameters(), claimed.claimToken(), job.getRequesterId(), intent);
            // Only the accepted attempt's policy belongs to this operation.
            var rejected = safety.newAttempt(target);
            rejected.beforeDispatch();
            assertEquals(!enabled, rejected.preserveReport());
            rejected.rejected();
            rejected.finished();
            var sql = new JdbcTemplate(pool);
            sql.queryForObject("SELECT mcp_zap_configure_reports(?,NULL,NULL)", Boolean.class, enabled);
            var launch = safety.newAttempt(target);
            launch.beforeDispatch();
            assertEquals(enabled, launch.preserveReport());
            sql.queryForObject("SELECT mcp_zap_configure_reports(?,NULL,NULL)", Boolean.class, !enabled);
            launch.accepted("7", origin);
            launch.finished();
            ScanJob saved = newStore().loadStrict(job.getId()).orElseThrow();
            assertEquals(enabled, saved.hasDatabaseReport());
            assertEquals(enabled ? null : ScanJob.ReportSkipReason.DISABLED, saved.getLaunchAttempt().reportSkipReason());
            var binding = saved.getLaunchAttempt().report();
            assertEquals(enabled ? ScanJob.ReportStorage.POSTGRESQL : ScanJob.ReportStorage.FILE, binding.storage());
            assertEquals(intent.workspaceId(), binding.workspaceId());
            assertEquals(origin.instanceId(), binding.instanceId());
            assertEquals(origin.sessionId(), binding.sessionId());
        }
    }

    @Test
    void malformedTrackingLossRowIsRejectedOnLoad() throws Exception {
        PostgresScanJobStore store = newStore();
        ScanJob held = job("held", ScanJobType.SPIDER_SCAN);
        held.markRunning("7");
        held.updateProgress(35);
        held.markTrackingLost();
        store.upsertAll(List.of(held));
        assertEquals("7", store.load("held").orElseThrow().getZapScanId());

        try (Connection connection = connection(); Statement statement = connection.createStatement()) {
            assertEquals(1, statement.executeUpdate("UPDATE scan_jobs SET zap_scan_id = NULL WHERE job_id = 'held'"));
        }
        var failure = assertThrows(IllegalStateException.class, () -> store.load("held"));
        assertInstanceOf(IllegalArgumentException.class, failure.getCause());
    }

    @Test
    void trackingLossRequiresExactClaimAndIdAndSurvivesControllerReplacement() throws Exception {
        PostgresScanJobStore store = newStore();
        ScanJob.LaunchAttempt receipt;
        try (ScanJobLaunchSafety safety = safety(store, "worker-a")) {
            ScanJobLaunchSafety.StartAttempt start = safety.newAttempt(claim(store, job("original", ScanJobType.ACTIVE_SCAN), "worker-a"));
            start.beforeDispatch();
            var origin = TestPostgresJobStore.newOrigin();
            start.accepted("7", origin);
            start.finished();
            ScanJob running = store.load("original").orElseThrow();
            receipt = running.getLaunchAttempt();
            ScanJobClaimToken token = ScanJobClaimToken.from(running);
            ScanJobPollTarget scan7 = new ScanJobPollTarget(running.getId(), running.getType(), "7", token, origin);
            ScanJobPollTarget scan8 = new ScanJobPollTarget(running.getId(), running.getType(), "8", token, origin);
            ScanJobPollTarget scan7WithStaleClaim = new ScanJobPollTarget(running.getId(), running.getType(), "7",
                    new ScanJobClaimToken("worker-a", "expired-claim"), origin);
            ScanJobResultApplier applier = applier(store, "worker-a");
            TestPostgresJobStore.saveObservation(pool, running, EngineState.RUNNING, 42);
            assertStateAfterPoll(store, applier, scan7, ScanJobStatus.RUNNING, 42);
            TestPostgresJobStore.advanceObservation(pool, origin, EngineState.MISSING);
            assertStateAfterPoll(store, applier, scan8, ScanJobStatus.RUNNING, 42);
            assertStateAfterPoll(store, applier, scan7WithStaleClaim, ScanJobStatus.RUNNING, 42);
            assertStateAfterPoll(store, applier, scan7, ScanJobStatus.TRACKING_LOST, 42);
            assertStateAfterPoll(store, applier, scan7, ScanJobStatus.TRACKING_LOST, 42);

            store.admitQueuedJob(job("waiting", ScanJobType.ACTIVE_SCAN));
            assertNoActiveAdmission(store, "other-worker");
        }

        PostgresScanJobStore reopened = newStore();
        try (ScanJobLaunchSafety replacement = safety(reopened, "replacement")) {
            replacement.refreshHolds();
            ScanJob held = reopened.load("original").orElseThrow();
            assertEquals(ScanJobStatus.TRACKING_LOST, held.getStatus());
            assertEquals(42, held.getLastKnownProgress());
            assertEquals("7", held.getZapScanId());
            assertEquals(receipt, held.getLaunchAttempt());
            assertNull(held.getCompletedAt());
            assertNull(held.getClaimOwnerId());
            assertTrue(reopened.claimRunningJobs("replacement", now(), now().plusSeconds(60)).isEmpty());
            assertNoActiveAdmission(reopened, "replacement");
        }
    }

    @Test
    void reservationFencesConcurrentOperatorReviewUntilNewerEvidenceSettlesTheRun() throws Exception {
        PostgresScanJobStore firstStore = newStore();
        PostgresScanJobStore secondStore = newStore();
        var origin = TestPostgresJobStore.newOrigin();
        var confirmation = new ScanJob.StopConfirmation("operator-b", "Execution stopped");
        var jdbc = new JdbcTemplate(pool);
        var reservationLocked = new CountDownLatch(1);
        var allowCommit = new CountDownLatch(1);
        try (ScanJobLaunchSafety first = safety(firstStore, "worker-a")) {
            ScanJobLaunchSafety.StartAttempt start = first.newAttempt(
                    claim(firstStore, job("running", ScanJobType.ACTIVE_SCAN), "worker-a"));
            start.beforeDispatch();
            start.accepted("7", origin);
            start.finished();
            String attemptId = firstStore.loadStrict("running").orElseThrow().getLaunchAttempt().id();
            firstStore.updateLaunchAttempt("running", attemptId, 0, current -> {
                current.markTrackingLost();
                current.requestCancellation(now(), now().plusSeconds(120));
                return current;
            }).orElseThrow();
            firstStore.admitQueuedJob(job("waiting", ScanJobType.ACTIVE_SCAN));
            jdbc.update("""
                    INSERT INTO scan_engine_observation_writers (writer_role, instance_id) VALUES (SESSION_USER, ?)
                    ON CONFLICT (writer_role) DO UPDATE SET instance_id = EXCLUDED.instance_id
                    """, origin.instanceId().toString());
            String publish = """
                    INSERT INTO scan_engine_observations
                        (instance_id, session_id, observation_run_id, component, native_scan_id,
                         engine_state, progress_percent, observed_seq, source_observed_at)
                    VALUES (?, ?, ?, 'ascan', '7', ?, ?, ?, CURRENT_TIMESTAMP)
                    """;
            String run = origin.observationRunId().toString();
            jdbc.update(publish, origin.instanceId().toString(), origin.sessionId().toString(), run, "RUNNING", 35, 1);

            try (ScanJobLaunchSafety second = safety(secondStore, "operator-b");
                 var threads = Executors.newFixedThreadPool(2)) {
                ScanJob held = firstStore.loadStrict("running").orElseThrow();
                var saving = threads.submit(() -> firstStore.updateObservedCrawlStop(held, locked -> {
                    var running = firstStore.loadEngineObservationStrict(locked).orElseThrow();
                    locked.reserveCrawlStop(running, "replacement", "worker-b", now());
                    reservationLocked.countDown();
                    await(allowCommit);
                }));
                try {
                    assertTrue(reservationLocked.await(WAIT_SECONDS, TimeUnit.SECONDS));
                    var reviewing = threads.submit(() -> assertThrows(IllegalStateException.class,
                            () -> second.confirmTrackingLostStopped("running", attemptId, 0, confirmation, ignored -> {})));
                    assertTrue(awaitScanJobLockWait(), "Operator review must serialize with the reservation commit");
                    allowCommit.countDown();
                    assertTrue(reviewing.get(WAIT_SECONDS, TimeUnit.SECONDS).getMessage().contains("version changed"));
                } finally {
                    allowCommit.countDown();
                }
                ScanJob reserved = saving.get(WAIT_SECONDS, TimeUnit.SECONDS).orElseThrow();
                assertEquals(new ScanJob.CrawlStop(1, false), reserved.getLaunchAttempt().crawlStop());
                assertEquals(reserved.getLaunchAttempt(), secondStore.loadStrict("running").orElseThrow().getLaunchAttempt());
                assertTrue(secondStore.updateObservedCrawlStop(held, ignored -> {
                    throw new AssertionError("A stale controller entered the delivery callback");
                }).isEmpty());

                // After commit there is no transport lock. The receipt itself must prevent premature release.
                assertEquals(1, jdbc.update("DELETE FROM scan_engine_observations WHERE observation_run_id = ?", run));
                var blocked = assertThrows(IllegalStateException.class,
                        () -> second.confirmTrackingLostStopped("running", attemptId, 1, confirmation, ignored -> {}));
                assertTrue(blocked.getMessage().contains("delivery may still be in flight"));
                ScanJob pending = firstStore.loadStrict("running").orElseThrow();
                assertEquals(ScanJobStatus.TRACKING_LOST, pending.getStatus());
                assertEquals(reserved.getLaunchAttempt(), pending.getLaunchAttempt());
                assertNull(pending.getCompletedAt());
                assertTrue(secondStore.claimQueuedJobs("worker-b", now(), now().plusSeconds(60), 1, 0).isEmpty());

                jdbc.update(publish, origin.instanceId().toString(), origin.sessionId().toString(), run, "FINISHED", 100, 2);
                ScanJob result = second.confirmTrackingLostStopped("running", attemptId, 1, confirmation, ignored -> {});
                assertEquals(ScanJobStatus.SUCCEEDED, result.getStatus());
                assertEquals(2, result.getLaunchAttempt().resolutionVersion());
                assertNull(result.stopConfirmation());
                assertTrue(firstStore.updateObservedCrawlStop(reserved, ScanJob::acknowledgeCrawlStop).isEmpty());
                assertEquals(result.getLaunchAttempt(), newStore().loadStrict("running").orElseThrow().getLaunchAttempt());
                assertEquals(List.of("waiting"), firstStore.claimQueuedJobs("worker-b", now(), now().plusSeconds(60), 1, 0)
                        .stream().map(ScanJob::getId).toList());
            }
        }
    }

    @Test
    void expiredLegacyClaimIsHeldWhileUnclaimedWorkRemainsDistinct() throws Exception {
        PostgresScanJobStore store = newStore();
        ScanJob legacy = job("legacy-claimed", ScanJobType.ACTIVE_SCAN);
        Instant past = now().minusSeconds(60);
        legacy.claim("departed-worker", past, past);
        store.upsertAll(List.of(legacy));
        store.admitQueuedJob(job("waiting-active", ScanJobType.ACTIVE_SCAN));
        store.admitQueuedJob(job("unclaimed-spider", ScanJobType.SPIDER_SCAN));

        try (ScanJobLaunchSafety replacement = safety(newStore(), "replacement-worker")) {
            ScanJob restored = newStore().load(legacy.getId()).orElseThrow();
            assertEquals(ScanJobStatus.START_OUTCOME_UNKNOWN, restored.getStatus());
            assertNotNull(restored.getLaunchAttempt());
            assertEquals("legacy-unverified", restored.getLaunchAttempt().controllerId());
            assertNull(restored.getZapScanId());
            assertEquals(0, restored.getAttempts());
            List<ScanJob> claims = newStore().claimQueuedJobs("replacement-worker", now(), now().plusSeconds(60), 1, 1);
            assertEquals(List.of("unclaimed-spider"), claims.stream().map(ScanJob::getId).toList());
            assertEquals(ScanJobStatus.START_OUTCOME_UNKNOWN, newStore().load(legacy.getId()).orElseThrow().getStatus());
            assertEquals(ScanJobStatus.QUEUED, newStore().load("waiting-active").orElseThrow().getStatus());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void legacyIncarnationJsonPreservesUnresolvedOwnershipAcrossRecoveryAndUpdates(boolean hasNativeId) throws Exception {
        String jobId = "legacy-json";
        String attemptId = "legacy-attempt";
        Instant dispatchedAt = Instant.parse("2026-01-01T00:00:00Z");
        String nativeId = hasNativeId ? "native-42" : null;
        ScanJob original = job(jobId, ScanJobType.ACTIVE_SCAN);
        original.beginLaunch(new ScanJob.LaunchAttempt(attemptId, "departed-controller", dispatchedAt, 7));
        if (hasNativeId) original.markRunning(nativeId);
        original.markLaunchUnknown("Outstanding legacy launch");
        Instant expired = now().minusSeconds(60);
        original.claim("departed-worker", expired, expired);
        PostgresScanJobStore originalStore = newStore();
        originalStore.upsertAll(List.of(original));
        originalStore.admitQueuedJob(job("waiting-active", ScanJobType.ACTIVE_SCAN));

        // Use the old on-disk JSON directly; the current serializer cannot generate this legacy field.
        String legacyJson = """
                {"id":"legacy-attempt","controllerId":"departed-controller",
                 "engineIncarnation":"legacy-operator-label-is-not-engine-proof",
                 "dispatchedAt":"2026-01-01T00:00:00Z","resolutionVersion":7}
                """;
        try (Connection connection = connection();
             var statement = connection.prepareStatement("UPDATE scan_jobs SET launch_attempt_json = ? WHERE job_id = ?")) {
            statement.setString(1, legacyJson);
            statement.setString(2, jobId);
            assertEquals(1, statement.executeUpdate());
        }

        PostgresScanJobStore reopened = newStore();
        ScanJob loaded = reopened.load(jobId).orElseThrow();
        assertEquals(original.getLaunchAttempt(), loaded.getLaunchAttempt());
        assertEquals("scan-client", loaded.getRequesterId());
        assertEquals(nativeId, loaded.getZapScanId());
        assertEquals(ScanJobStatus.START_OUTCOME_UNKNOWN, loaded.getStatus());

        try (ScanJobLaunchSafety replacement = safety(reopened, "replacement-worker")) {
            ScanJob recovered = reopened.load(jobId).orElseThrow();
            assertEquals(original.getLaunchAttempt(), recovered.getLaunchAttempt());
            assertEquals(1, recovered.getAttempts());
            assertEquals(nativeId, recovered.getZapScanId());
            assertEquals(ScanJobStatus.START_OUTCOME_UNKNOWN, recovered.getStatus());
            assertNoActiveAdmission(reopened, "replacement-worker");
            assertTrue(reopened.claimRunningJobs("replacement-worker", now(), now().plusSeconds(60)).isEmpty());

            reopened.updateLaunchAttempt(jobId, attemptId, 7, current -> {
                current.requestCancellation(now(), now().plusSeconds(60));
                return current;
            }).orElseThrow();
            assertFalse(new ObjectMapper().readTree(storedLaunchJson(jobId)).has("engineIncarnation"));

            AtomicInteger staleUpdates = new AtomicInteger();
            for (String candidateId : List.of(attemptId, "different-attempt")) {
                long candidateVersion = candidateId.equals(attemptId) ? 6 : 7;
                assertTrue(reopened.updateLaunchAttempt(jobId, candidateId, candidateVersion, current -> {
                    staleUpdates.incrementAndGet();
                    current.markCancelled();
                    return current;
                }).isEmpty());
            }
            assertEquals(0, staleUpdates.get());

            PostgresScanJobStore currentFormatStore = newStore();
            ScanJob reloaded = currentFormatStore.load(jobId).orElseThrow();
            assertEquals(original.getLaunchAttempt(), reloaded.getLaunchAttempt());
            assertTrue(reloaded.isCancellationRequested());
            assertEquals(ScanJobStatus.START_OUTCOME_UNKNOWN, reloaded.getStatus());
            assertEquals(nativeId, reloaded.getZapScanId());
            assertEquals("scan-client", reloaded.getRequesterId());
            assertEquals(1, reloaded.getAttempts());
            assertNoActiveAdmission(currentFormatStore, "another-worker");
            assertEquals(ScanJobStatus.QUEUED, currentFormatStore.load("waiting-active").orElseThrow().getStatus());
        }
    }

    private PostgresScanJobStore newStore() {
        ScanJobStoreProperties.Postgres properties = new ScanJobStoreProperties.Postgres();
        properties.setUrl(POSTGRES.getJdbcUrl());
        properties.setUsername(POSTGRES.getUsername());
        properties.setPassword(POSTGRES.getPassword());
        properties.setFailFast(true);
        return new PostgresScanJobStore(pool, properties, new ObjectMapper());
    }

    private ScanJobLaunchSafety safety(PostgresScanJobStore store, String worker) throws Exception {
        ScanJobLaunchSafety safety = new ScanJobLaunchSafety(store, mock(ScanJobRouting.class));
        safety.configureWorker(worker, 60_000);
        safety.recover();
        return safety;
    }

    private ScanJob job(String id, ScanJobType type) {
        return new ScanJob(id, type, Map.of("targetUrl", "https://example.invalid/", "recurse", "true", "policy", ""),
                now(), 3, "scan-client", id);
    }

    private ScanJobStartTarget claim(PostgresScanJobStore store, ScanJob job, String worker) {
        store.admitQueuedJob(job);
        ScanJob claimed = store.claimQueuedJobs(worker, now(), now().plusSeconds(60), 1, 1).getFirst();
        return new ScanJobStartTarget(claimed.getId(), claimed.getType(), claimed.getParameters(), ScanJobClaimToken.from(claimed));
    }

    private void assertStateAfterPoll(PostgresScanJobStore store, ScanJobResultApplier applier, ScanJobPollTarget target,
                                      ScanJobStatus expectedStatus, int expectedProgress) {
        applier.applyObservation(target, now().plusSeconds(60));
        ScanJob saved = store.load(target.jobId()).orElseThrow();
        assertEquals(expectedStatus, saved.getStatus());
        assertEquals(expectedProgress, saved.getLastKnownProgress());
    }

    private void assertNoActiveAdmission(PostgresScanJobStore store, String worker) {
        for (int cycle = 0; cycle < 3; cycle++) {
            Instant afterLease = now().plusSeconds(120 + cycle);
            assertTrue(store.claimQueuedJobs(worker, afterLease, afterLease.plusSeconds(60), 1, 0).isEmpty());
        }
    }

    private ScanJobResultApplier applier(PostgresScanJobStore store, String worker) {
        ScanJobRetryPolicy retry = new ScanJobRetryPolicy(3, 0, 0, 1);
        return new ScanJobResultApplier(store, worker,
                new ScanJobClaimManager(store, worker, null), retry, retry);
    }

    private static Connection connection() throws Exception {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    private String storedLaunchJson(String jobId) throws Exception {
        try (Connection connection = connection();
             var statement = connection.prepareStatement("SELECT launch_attempt_json FROM scan_jobs WHERE job_id = ?")) {
            statement.setString(1, jobId);
            try (var result = statement.executeQuery()) {
                assertTrue(result.next());
                return result.getString(1);
            }
        }
    }

    private boolean awaitScanJobLockWait() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
        try (Connection connection = connection(); Statement statement = connection.createStatement()) {
            while (System.nanoTime() < deadline) {
                try (var result = statement.executeQuery("SELECT EXISTS (SELECT 1 FROM pg_stat_activity "
                        + "WHERE datname = current_database() AND pid <> pg_backend_pid() "
                        + "AND wait_event_type = 'Lock' AND query LIKE '%scan_jobs%')")) {
                    result.next();
                    if (result.getBoolean(1)) return true;
                }
                Thread.sleep(10);
            }
        }
        return false;
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(WAIT_SECONDS, TimeUnit.SECONDS), "Timed out waiting for the controlled test interleaving");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MICROS);
    }
}
