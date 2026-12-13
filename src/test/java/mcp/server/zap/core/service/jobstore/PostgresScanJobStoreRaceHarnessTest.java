package mcp.server.zap.core.service.jobstore;

import com.zaxxer.hikari.HikariDataSource;
import tools.jackson.databind.ObjectMapper;
import mcp.server.zap.core.configuration.ScanJobStoreProperties;
import mcp.server.zap.core.configuration.TokenRevocationStoreProperties;
import mcp.server.zap.core.gateway.TargetDescriptor;
import mcp.server.zap.core.model.ScanJob;
import mcp.server.zap.core.model.ScanJobStatus;
import mcp.server.zap.core.model.ScanJobType;
import mcp.server.zap.core.service.queue.ScanJobClaimToken;
import mcp.server.zap.core.service.queue.ScanJobLaunchSafety;
import mcp.server.zap.core.service.postgres.PostgresSchemaReadinessValidator;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.BeanCreationException;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("docker")
@Testcontainers
class PostgresScanJobStoreRaceHarnessTest {

    private static final int RACE_ROUNDS = 8;
    private static final int CLAIM_TIMEOUT_SECONDS = 10;
    private static final Instant BASE_TIME = Instant.parse("2026-05-06T00:00:00Z");

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine")
            .withReuse(false)
            .withCommand("postgres", "-c", "shared_buffers=32MB", "-c", "max_connections=30")
            .withCreateContainerCmdModifier(command -> command.getHostConfig()
                    .withMemory(256L * 1024 * 1024)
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
    void setUp() throws Exception {
        clearScanJobs();
    }

    @Test
    void generatedCountPreservesStoreFailureAndPostgresSqlState() {
        var properties = storeProperties(false);
        properties.setTableName("missing_scan_jobs");
        var store = new PostgresScanJobStore(pool, properties, new ObjectMapper());

        var failure = assertThrows(IllegalStateException.class, () -> store.countByStatus(ScanJobStatus.RUNNING));

        assertEquals("Cannot count Postgres scan jobs", failure.getMessage());
        assertEquals("42P01", assertInstanceOf(SQLException.class, failure.getCause()).getSQLState());
    }

    @Test
    void insertsUpdatesAndRejectsHistoryWritesInConfiguredTableWithFailFastOff() throws Exception {
        try (var db = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var sql = db.createStatement()) {
            sql.execute("CREATE TABLE tenant_history (LIKE scan_history_entries INCLUDING ALL)");
            try {
                sql.execute("""
                        CREATE FUNCTION pg_temp.ignore_report() RETURNS trigger LANGUAGE plpgsql AS
                        $$ BEGIN RETURN NULL; END $$
                        """);
                sql.execute("""
                        CREATE TRIGGER ignore_new_report BEFORE INSERT ON tenant_history FOR EACH ROW
                        WHEN (NEW.ledger_id = 'report:8' AND NEW.status = 'ignored') EXECUTE FUNCTION pg_temp.ignore_report()
                        """);
                sql.execute("""
                        CREATE TRIGGER ignore_revised_report BEFORE UPDATE ON tenant_history FOR EACH ROW
                        WHEN (NEW.ledger_id = 'report:7' AND NEW.status = 'ignored') EXECUTE FUNCTION pg_temp.ignore_report()
                        """);
                var jobs = new PostgresScanJobStore(pool, storeProperties(false), new ObjectMapper(), "tenant_history");
                var emptyTargetOnRead = new TargetDescriptor(TargetDescriptor.Kind.WEB, null, null);
                ScanJobMappingCompatibility.checkHistoryWrites(jobs.historyStore(),
                        Instant.parse("2026-01-02T03:04:05.123456Z"), emptyTargetOnRead,
                        failure -> assertEquals("23502", failure.getSQLState()));
            } finally {
                sql.execute("DROP TABLE tenant_history");
            }
        }
    }

    @Test
    void loadsHistoryEntryByIdFromConfiguredTable() throws Exception {
        try (var db = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var sql = db.createStatement()) {
            sql.execute("CREATE TABLE lookup_history (LIKE scan_history_entries INCLUDING ALL)");
            try {
                var store = new PostgresScanJobStore(pool, storeProperties(true), new ObjectMapper(), " Lookup_History ");
                ScanJobMappingCompatibility.checkHistoryLookup(store.historyStore(), sql, "lookup_history",
                        Instant.parse("2026-01-02T03:04:05.123456Z"), TargetDescriptor.Kind.WEB);
            } finally {
                sql.execute("DROP TABLE lookup_history");
            }
        }
    }

    @Test
    void reportHistoryPreservesMicrosecondRetentionBoundariesInConfiguredTable() throws Exception {
        try (var db = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var sql = db.createStatement()) {
            sql.execute("CREATE TABLE retention_history (LIKE scan_history_entries INCLUDING ALL)");
            try {
                var store = new PostgresScanJobStore(pool, storeProperties(true), new ObjectMapper(), "retention_history");
                ScanJobMappingCompatibility.checkHistoryRetention(store.historyStore(), ChronoUnit.MICROS);
            } finally {
                sql.execute("DROP TABLE retention_history");
            }
        }
    }

    @Test
    void listsHistoryWithLiteralFiltersOrderingAndLimit() {
        ScanJobMappingCompatibility.checkHistoryList(newStore().historyStore());
    }

    @Test
    void historyPagesOnlyMapTheRequestedJobs() throws Exception {
        try (var db = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var sql = db.createStatement()) {
            ScanJobMappingCompatibility.checkBoundedHistoryPages(newStore(), sql);
        }
    }

    @Test
    void retainedScanTargetsOutliveTheHistoryDisplayWindow() {
        ScanJobMappingCompatibility.checkRetainedScanEvidence(newStore());
    }

    @Test
    void directlyMapsLegacyRowsInTheConfiguredPostgresTable() throws Exception {
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE tenant_jobs (LIKE scan_jobs INCLUDING ALL)");
            try {
                var properties = storeProperties(true);
                properties.setTableName("Tenant_Jobs");
                var store = new PostgresScanJobStore(pool, properties, new ObjectMapper());
                ScanJobMappingCompatibility.checkLegacyRow(store, connection, "tenant_jobs", "2026-01-02T03:04:05.123456Z");
                assertTrue(newStore().list().isEmpty());
            } finally {
                statement.execute("DROP TABLE tenant_jobs");
            }
        }
    }

    @Test
    void mixedWriterRowsRemainOrderedAndHoldUpdatesPreserveAnAddedColumnAcrossConnections() throws Exception {
        try (var db = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var sql = db.createStatement()) {
            sql.execute("CREATE TABLE evolution_jobs (LIKE scan_jobs INCLUDING ALL)");
            try {
                var properties = storeProperties(true);
                properties.setTableName("evolution_jobs");
                ScanJobMappingCompatibility.seedOlderWriterAndFutureColumn(db, "evolution_jobs");
                ScanJobMappingCompatibility.saveAroundLegacyTimestamp(
                        new PostgresScanJobStore(pool, properties, new ObjectMapper()), db, "evolution_jobs");
                ScanJobMappingCompatibility.checkReopenedHoldAndFutureColumn(
                        new PostgresScanJobStore(pool, properties, new ObjectMapper()), db, "evolution_jobs");
            } finally {
                sql.execute("DROP TABLE evolution_jobs");
            }
        }
    }

    @ParameterizedTest
    @CsvSource({"40001, 2", "22000, 1"})
    void failedSecondWriteRollsBackTheFirstAndRetriesOnlyRetryableSqlStates(String sqlState, int expectedAttempts)
            throws Exception {
        var store = newStore();
        store.upsertAll(List.of(queuedJob("first", "urn:test:first"), queuedJob("second", "urn:test:second")));
        try (var db = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var sql = db.createStatement()) {
            sql.execute("""
                    CREATE FUNCTION fail_second_write() RETURNS trigger LANGUAGE plpgsql AS $$
                    BEGIN
                        IF (SELECT last_error FROM scan_jobs WHERE job_id = 'first') IS DISTINCT FROM NEW.last_error THEN
                            RAISE EXCEPTION 'First write was not visible to the second';
                        END IF;
                        RAISE EXCEPTION USING ERRCODE = TG_ARGV[0], MESSAGE = 'Synthetic write failure';
                    END;
                    $$
                    """);
            try {
                sql.execute("""
                        CREATE TRIGGER fail_second_write AFTER UPDATE ON scan_jobs FOR EACH ROW
                        WHEN (NEW.job_id = 'second' AND NEW.last_error = 'attempt 1')
                        EXECUTE FUNCTION fail_second_write('%s')
                        """.formatted(sqlState));
                var attempts = new AtomicInteger();
                Supplier<List<ScanJob>> update = () -> store.updateUnfinished(jobs -> {
                    int attempt = attempts.incrementAndGet();
                    assertEquals(List.of("first", "second"), jobs.stream().map(ScanJob::getId).toList());
                    for (ScanJob job : jobs) {
                        assertNull(job.getLastError(), "Retry must start from rolled-back rows");
                        job.recordTransientError("attempt " + attempt);
                    }
                    return jobs;
                });
                if (expectedAttempts == 2) {
                    assertEquals(List.of("attempt 2", "attempt 2"), update.get().stream().map(ScanJob::getLastError).toList());
                } else {
                    var failure = assertThrows(IllegalStateException.class, update::get);
                    var cause = assertInstanceOf(SQLException.class, NestedExceptionUtils.getMostSpecificCause(failure));
                    assertEquals(sqlState, cause.getSQLState());
                }
                assertEquals(expectedAttempts, attempts.get());
                String expectedError = expectedAttempts == 2 ? "attempt 2" : null;
                for (String id : List.of("first", "second")) {
                    assertEquals(expectedError, newStore().loadStrict(id).orElseThrow().getLastError());
                }
            } finally {
                sql.execute("DROP TRIGGER IF EXISTS fail_second_write ON scan_jobs");
                sql.execute("DROP FUNCTION fail_second_write()");
            }
        }
    }

    @Test
    void retryableSqlStateAfterCommitDoesNotReplayACommittedMutation() {
        var store = newStore();
        store.upsertAll(List.of(queuedJob("committed-once", "urn:test:commit")));
        var calls = new AtomicInteger();
        var failure = assertThrows(IllegalStateException.class, () -> store.updateUnfinished(jobs -> {
            jobs.getFirst().recordTransientError("committed attempt " + calls.incrementAndGet());
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    throw new IllegalStateException(new SQLException("Synthetic post-commit failure", "40001"));
                }
            });
            return jobs;
        }));
        var cause = assertInstanceOf(SQLException.class, NestedExceptionUtils.getMostSpecificCause(failure));
        assertEquals("40001", cause.getSQLState());
        assertEquals(1, calls.get());
        assertEquals("committed attempt 1", newStore().loadStrict("committed-once").orElseThrow().getLastError());
    }

    @Test
    void unfinishedTransactionsAndCleanupLookupLeaveTerminalHistoryAlone() throws Exception {
        var store = newStore();
        var archived = queuedJob("archive", "https://example.invalid/old");
        archived.markSucceeded(100);
        var held = queuedJob("held", "https://example.invalid/held");
        held.markRunning("7");
        held.markTrackingLost();
        var linked = new ScanJob("linked", ScanJobType.ACTIVE_SCAN,
                Map.of(ScanJob.CLEANUP_OF_JOB_ID, "archive"), BASE_TIME, 1);
        var unrelated = new ScanJob("other", ScanJobType.ACTIVE_SCAN,
                Map.of(ScanJob.CLEANUP_OF_JOB_ID, "other-source"), BASE_TIME, 1);
        var closed = new ScanJob("closed", ScanJobType.ACTIVE_SCAN,
                Map.of(ScanJob.CLEANUP_OF_JOB_ID, "archive"), BASE_TIME, 1);
        closed.markCancelled();
        store.upsertAll(List.of(archived, held, linked, unrelated, closed));

        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var sql = connection.createStatement()) {
            sql.executeUpdate("""
                    INSERT INTO scan_jobs (job_id, job_type, parameters_json, status, attempt_count, max_attempts,
                                           created_at, completed_at, last_known_progress, updated_at)
                    SELECT 'archived-' || n, job_type, parameters_json, status, attempt_count, max_attempts,
                           created_at, completed_at, last_known_progress, updated_at
                    FROM scan_jobs CROSS JOIN generate_series(1, 9999) AS n WHERE job_id = 'archive'
                    """);
            sql.executeUpdate("UPDATE scan_jobs SET job_type = 'UNKNOWN_TO_THIS_VERSION' WHERE job_id = 'closed'");
        }
        assertEquals(List.of("linked"), store.listUnresolvedCleanupJobs("archive").stream().map(ScanJob::getId).toList());
        var unfinished = store.updateUnfinished(jobs -> {
            assertEquals(Set.of("held", "linked", "other"), ids(jobs));
            jobs.stream().filter(job -> job.getId().equals("linked")).findFirst().orElseThrow().markCancelled();
            return jobs;
        });
        assertEquals(Set.of("held", "other"), ids(unfinished));
        assertEquals(Set.of("held", "other"), ids(store.listUnfinished()));
        assertTrue(store.listUnresolvedCleanupJobs("archive").isEmpty());
        assertEquals(ScanJobStatus.CANCELLED, store.load("linked").orElseThrow().getStatus());
        assertEquals(ScanJobStatus.SUCCEEDED, store.load("archive").orElseThrow().getStatus());
        assertEquals(10_000L, store.countByStatus(ScanJobStatus.SUCCEEDED));
    }

    @Test
    void strictReadDistinguishesMissingJobsFromUnreadableStoredRowsEvenInFailSoftMode() throws Exception {
        var store = newStore(false);
        store.upsertAll(List.of(queuedJob("future-job", "https://example.invalid")));
        try (var connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var sql = connection.createStatement()) {
            sql.executeUpdate("UPDATE scan_jobs SET status = 'FUTURE_HOLD' WHERE job_id = 'future-job'");
        }

        assertTrue(store.loadStrict("missing-job").isEmpty());
        assertThrows(IllegalStateException.class, () -> store.loadStrict("future-job"));
        assertTrue(store.load("future-job").isEmpty());
        try (var safety = new ScanJobLaunchSafety(store)) {
            assertThrows(IllegalStateException.class, safety::recover);
        }
    }

    private static Set<String> ids(List<ScanJob> jobs) {
        return jobs.stream().map(ScanJob::getId).collect(Collectors.toSet());
    }

    @Test
    void startupRequiresArtifactLocationInConfiguredHistoryTable() throws Exception {
        var jobs = new ScanJobStoreProperties();
        jobs.getPostgres().setUrl(POSTGRES.getJdbcUrl());
        jobs.getPostgres().setUsername(POSTGRES.getUsername());
        jobs.getPostgres().setPassword(POSTGRES.getPassword());
        try (var db = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             var sql = db.createStatement()) {
            sql.execute("CREATE TABLE readiness_history (LIKE scan_history_entries INCLUDING ALL)");
            try {
                startReadinessContext(jobs);
                sql.execute("ALTER TABLE readiness_history DROP COLUMN artifact_location");
                var failure = assertThrows(BeanCreationException.class, () -> startReadinessContext(jobs));
                assertTrue(assertInstanceOf(IllegalStateException.class, failure.getCause()).getMessage()
                        .contains("readiness_history"));
                var cause = assertInstanceOf(SQLException.class, NestedExceptionUtils.getMostSpecificCause(failure));
                assertEquals("42703", cause.getSQLState());
                assertTrue(cause.getMessage().contains("artifact_location"));
            } finally {
                sql.execute("DROP TABLE readiness_history");
            }
        }
    }

    private void startReadinessContext(ScanJobStoreProperties jobs) {
        try (var context = new AnnotationConfigApplicationContext()) {
            context.registerBean(ScanJobStore.class,
                    () -> new PostgresScanJobStore(pool, jobs.getPostgres(), new ObjectMapper(), "readiness_history"));
            context.registerBean(JdbcTemplate.class, () -> new JdbcTemplate(pool));
            context.register(TokenRevocationStoreProperties.class, PostgresSchemaReadinessValidator.class);
            context.refresh();
        }
    }

    @Test
    void readinessRequiresCancellationRetryMigration() throws Exception {
        String schema = "before_cancellation_retry";
        String url = POSTGRES.getJdbcUrl() + (POSTGRES.getJdbcUrl().contains("?") ? "&" : "?")
                + "currentSchema=" + schema;
        var migration = Flyway.configure()
                .dataSource(url, POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/postgresql")
                .schemas(schema)
                .defaultSchema(schema);
        try {
            migration.target("7").load().migrate();
            ScanJobStoreProperties properties = new ScanJobStoreProperties();
            properties.getPostgres().setUrl(url);
            properties.getPostgres().setUsername(POSTGRES.getUsername());
            properties.getPostgres().setPassword(POSTGRES.getPassword());
            var source = new DriverManagerDataSource(url, POSTGRES.getUsername(), POSTGRES.getPassword());
            var store = new PostgresScanJobStore(source, properties.getPostgres(), new ObjectMapper());
            var validator = new PostgresSchemaReadinessValidator(store, Optional.of(new JdbcTemplate(source)),
                    new TokenRevocationStoreProperties());

            IllegalStateException error = assertThrows(IllegalStateException.class, validator::afterPropertiesSet);
            assertTrue(error.getMessage().contains("Apply Flyway migrations"));
            assertTrue(error.getMessage().contains("busy_wait_started_at"));
            assertTrue(error.getMessage().contains("busy_wait_count"));
            assertTrue(error.getMessage().contains("cancel_requested_at"));
            assertTrue(error.getMessage().contains("cancel_deadline_at"));
            assertTrue(error.getMessage().contains("cancel_next_attempt_at"));
            assertTrue(error.getMessage().contains("cancel_attempt_count"));

            migration.target("latest").load().migrate();
            assertDoesNotThrow(validator::afterPropertiesSet);
        } finally {
            try (Connection connection = DriverManager.getConnection(
                    POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
                 Statement statement = connection.createStatement()) {
                statement.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            }
        }
    }

    @Test
    void engineBusyDeferralsSurviveReloadAndClaimByAnotherWorker() {
        ScanJob job = queuedJob("job-engine-busy", "http://example.com/waiting");
        Instant firstWaitAt = BASE_TIME.plusSeconds(1);
        Instant firstRetryAt = firstWaitAt.plusSeconds(10);
        job.markWaitingForEngine(firstWaitAt, firstRetryAt, "Engine is busy");
        newStore().admitQueuedJob(job);

        ScanJob restored = newStore().load(job.getId()).orElseThrow();
        assertEquals(ScanJobStatus.QUEUED, restored.getStatus());
        assertEquals(firstWaitAt, restored.getBusyWaitStartedAt());
        assertEquals(1, restored.getBusyWaitCount());
        assertEquals(0, restored.getAttempts());
        assertEquals(firstRetryAt, restored.getNextAttemptAt());
        assertEquals("Engine is busy", restored.getLastError());
        assertTrue(newStore().claimQueuedJobs(
                "node-a", firstRetryAt.minusSeconds(1), firstRetryAt.plusSeconds(30), 1, 1
        ).isEmpty());

        ScanJob claimed = newStore().claimQueuedJobs(
                "node-a", firstRetryAt, firstRetryAt.plusSeconds(30), 1, 1
        ).getFirst();
        Instant nextRetryAt = firstRetryAt.plusSeconds(20);
        newStore().updateClaimedJob(job.getId(), ScanJobClaimToken.from(claimed), firstRetryAt, current -> {
            current.markWaitingForEngine(firstRetryAt, nextRetryAt, "Engine is still busy");
            return current;
        }).orElseThrow();

        ScanJob reclaimed = newStore().claimQueuedJobs(
                "node-b", nextRetryAt, nextRetryAt.plusSeconds(30), 1, 1
        ).getFirst();
        assertEquals("node-b", reclaimed.getClaimOwnerId());
        assertEquals(ScanJobStatus.QUEUED, reclaimed.getStatus());
        assertEquals(firstWaitAt, reclaimed.getBusyWaitStartedAt());
        assertEquals(2, reclaimed.getBusyWaitCount());
        assertEquals(0, reclaimed.getAttempts());
        assertEquals(nextRetryAt, reclaimed.getNextAttemptAt());
        assertEquals("Engine is still busy", reclaimed.getLastError());
    }

    @Test
    void cancellationStateSurvivesReloadAndKeepsAjaxSlotUntilConfirmed() {
        ScanJob job = new ScanJob("job-cancelling", ScanJobType.AJAX_SPIDER,
                Map.of("targetUrl", "http://example.com/cancelling"), BASE_TIME, 2);
        Instant requestedAt = BASE_TIME.plusSeconds(1);
        Instant deadline = requestedAt.plusSeconds(30);
        Instant retryAt = requestedAt.plusSeconds(10);
        job.claim("node-old", BASE_TIME, BASE_TIME.plusSeconds(5));
        job.requestCancellation(requestedAt, deadline);
        job.scheduleCancellationRetry(retryAt, "Stop not yet accepted");
        job.requestCancellation(requestedAt.plusSeconds(2), deadline.plusSeconds(30));
        newStore().admitQueuedJob(job);
        ScanJob nextJob = new ScanJob("job-next-ajax", ScanJobType.AJAX_SPIDER,
                Map.of("targetUrl", "http://example.com/next"), BASE_TIME.plusSeconds(2), 2);
        newStore().admitQueuedJob(nextJob);

        ScanJob restored = newStore().load(job.getId()).orElseThrow();
        assertTrue(restored.isCancellationPending());
        assertEquals(requestedAt, restored.getCancelRequestedAt());
        assertEquals(deadline, restored.getCancelDeadlineAt());
        assertEquals(retryAt, restored.getCancelNextAttemptAt());
        assertEquals(1, restored.getCancelAttemptCount());
        assertEquals("Stop not yet accepted", restored.getLastError());
        assertEquals(0, restored.getAttempts());
        assertTrue(newStore().claimQueuedJobs("node-b", retryAt, retryAt.plusSeconds(30), 1, 3).isEmpty(),
                "Expired launch claims with cancellation intent must not be restarted or release the AJAX slot");

        restored.markRunning("AJAX");
        newStore().upsertAll(List.of(restored));
        ScanJob claimed = newStore().claimRunningJobs("node-b", retryAt, retryAt.plusSeconds(30)).getFirst();
        assertTrue(claimed.isCancellationPending(), "A late start must retain the cancellation request");
        newStore().updateClaimedJob(job.getId(), ScanJobClaimToken.from(claimed), retryAt, current -> {
            current.scheduleCancellationRetry(retryAt.plusSeconds(10), "Still starting");
            return current;
        }).orElseThrow();
        ScanJob pending = newStore().load(job.getId()).orElseThrow();
        assertEquals(2, pending.getCancelAttemptCount());
        assertEquals(requestedAt, pending.getCancelRequestedAt());
        assertEquals(deadline, pending.getCancelDeadlineAt());

        pending.recordCancellationFailure("Unable to confirm cancellation");
        newStore().upsertAll(List.of(pending));
        ScanJob unconfirmed = newStore().load(job.getId()).orElseThrow();
        assertTrue(unconfirmed.isCancellationRequested());
        assertFalse(unconfirmed.isCancellationPending());
        assertEquals(2, unconfirmed.getCancelAttemptCount());
        assertNull(unconfirmed.getCancelNextAttemptAt());
        assertTrue(newStore().claimQueuedJobs("node-c", deadline, deadline.plusSeconds(30), 1, 3).isEmpty());

        unconfirmed.markCancelled();
        newStore().upsertAll(List.of(unconfirmed));
        ScanJob cancelled = newStore().load(job.getId()).orElseThrow();
        assertFalse(cancelled.isCancellationRequested());
        assertNull(cancelled.getLastError());
        assertNull(cancelled.getCancelNextAttemptAt());
        assertEquals(List.of(nextJob.getId()), newStore()
                .claimQueuedJobs("node-c", deadline, deadline.plusSeconds(30), 1, 3)
                .stream().map(ScanJob::getId).toList());
    }

    @Test
    void ajaxLifecycleLockExcludesOtherWorkersWithoutBlockingQueueStateUpdates() {
        PostgresScanJobStore firstStore = newStore();
        PostgresScanJobStore secondStore = newStore();
        firstStore.admitQueuedJob(queuedJob("job-before-lock", "http://example.com/before"));
        AtomicInteger competingActions = new AtomicInteger();

        assertEquals("first", firstStore.tryWithAjaxLifecycleLock(snapshot -> {
            assertEquals(List.of("job-before-lock"), snapshot.stream().map(ScanJob::getId).toList());
            assertTrue(secondStore.tryWithAjaxLifecycleLock(otherSnapshot -> {
                competingActions.incrementAndGet();
                return "competing";
            }).isEmpty());
            secondStore.admitQueuedJob(queuedJob("job-during-lock", "http://example.com/during"));
            return "first";
        }).orElseThrow());
        assertEquals(0, competingActions.get());
        assertEquals(2, secondStore.tryWithAjaxLifecycleLock(List::size).orElseThrow());
    }

    @ParameterizedTest
    @EnumSource(value = ScanJobType.class, names = {"ACTIVE_SCAN", "SPIDER_SCAN", "CLIENT_SPIDER"})
    void cleanupBlocksSourceRetryAcrossWorkersWhileOtherJobsUseRemainingCapacity(ScanJobType type) {
        ScanJob source = new ScanJob("source", type, Map.of(), BASE_TIME, 3);
        ScanJob cleanup = new ScanJob("cleanup", type,
                Map.of(ScanJob.CLEANUP_OF_JOB_ID, source.getId()), BASE_TIME, 1);
        cleanup.markRunning("late-scan");
        cleanup.requestCancellation(BASE_TIME, BASE_TIME.plusSeconds(30));
        cleanup.deferCancellationAttempt(BASE_TIME.plusSeconds(5));
        cleanup.recordCancellationFailure("Cancellation unconfirmed");
        ScanJob queuedCleanup = new ScanJob("queued-cleanup", type,
                Map.of(ScanJob.CLEANUP_OF_JOB_ID, "another-source"), BASE_TIME, 1);
        ScanJob unrelated = new ScanJob("unrelated", type, Map.of(), BASE_TIME.plusSeconds(1), 3);
        ScanJob overflow = new ScanJob("overflow", type, Map.of(), BASE_TIME.plusSeconds(2), 3);
        ScanJob otherFamily = new ScanJob("other-family",
                type.isActiveFamily() ? ScanJobType.SPIDER_SCAN : ScanJobType.ACTIVE_SCAN,
                Map.of(), BASE_TIME, 3);
        newStore().upsertAll(List.of(source, cleanup, queuedCleanup, unrelated, overflow, otherFamily));

        ScanJob restored = newStore().load(cleanup.getId()).orElseThrow();
        assertTrue(restored.isCleanupJob());
        assertEquals(source.getId(), restored.getCleanupOfJobId());
        assertTrue(restored.isCancellationRequested());
        assertFalse(restored.isCancellationPending());
        assertEquals(0, restored.getCancelAttemptCount());

        Set<String> claimed = newStore()
                .claimQueuedJobs("worker-1", BASE_TIME, BASE_TIME.plusSeconds(60), 2, 2)
                .stream().map(ScanJob::getId).collect(Collectors.toSet());

        assertEquals(Set.of(unrelated.getId(), otherFamily.getId()), claimed);
        assertEquals(ScanJobStatus.QUEUED, newStore().load(source.getId()).orElseThrow().getStatus());
        assertEquals(ScanJobStatus.QUEUED, newStore().load(queuedCleanup.getId()).orElseThrow().getStatus());
        newStore().updateAndGet(jobs -> {
            jobs.stream().filter(job -> cleanup.getId().equals(job.getId()))
                    .findFirst().orElseThrow().markCancelled();
            return jobs;
        });

        assertEquals(List.of(source.getId()), newStore()
                .claimQueuedJobs("worker-2", BASE_TIME.plusSeconds(1), BASE_TIME.plusSeconds(60), 2, 2)
                .stream().map(ScanJob::getId).toList());
    }

    @Test
    void ajaxLifecycleActionIsNotRetriedAndLockIsReleasedAfterFailure() {
        AtomicInteger actionCalls = new AtomicInteger();
        IllegalStateException expected = new IllegalStateException("Action failed",
                new SQLException("Must not retry an engine side effect", "40001"));
        IllegalStateException actual = assertThrows(IllegalStateException.class, () -> newStore()
                .tryWithAjaxLifecycleLock(snapshot -> {
                    actionCalls.incrementAndGet();
                    throw expected;
                }));

        assertSame(expected, actual);
        assertEquals(1, actionCalls.get());
        assertEquals("recovered", newStore().tryWithAjaxLifecycleLock(snapshot -> "recovered").orElseThrow());
    }

    @Test
    void ajaxLifecycleSnapshotFailureNeverCallsActionEvenWithFailSoftStore() {
        ScanJobStoreProperties.Postgres properties = new ScanJobStoreProperties.Postgres();
        properties.setUrl(POSTGRES.getJdbcUrl());
        properties.setUsername(POSTGRES.getUsername());
        properties.setPassword(POSTGRES.getPassword());
        properties.setTableName("missing_ajax_scan_jobs");
        properties.setFailFast(false);
        PostgresScanJobStore store = new PostgresScanJobStore(pool, properties, new ObjectMapper());
        AtomicInteger actionCalls = new AtomicInteger();

        assertThrows(IllegalStateException.class, () -> store.tryWithAjaxLifecycleLock(snapshot -> {
            actionCalls.incrementAndGet();
            return "unsafe";
        }));
        assertEquals(0, actionCalls.get());
    }

    @Test
    void repeatedConcurrentQueuedClaimsNeverExceedActiveCapacity() throws Exception {
        for (int round = 0; round < RACE_ROUNDS; round++) {
            int currentRound = round;
            clearScanJobs();
            String firstJobId = "job-race-active-" + currentRound + "-1";
            String secondJobId = "job-race-active-" + currentRound + "-2";
            PostgresScanJobStore store = newStore();
            store.admitQueuedJob(queuedJob(firstJobId, "http://example.com/race/" + currentRound + "/1"));
            store.admitQueuedJob(queuedJob(secondJobId, "http://example.com/race/" + currentRound + "/2"));

            Instant claimAt = BASE_TIME.plusSeconds(currentRound * 60L);
            List<ScanJob> claimedJobs = runConcurrentClaims(
                    () -> newStore().claimQueuedJobs("node-a-" + currentRound, claimAt, claimAt.plusSeconds(30), 1, 1),
                    () -> newStore().claimQueuedJobs("node-b-" + currentRound, claimAt, claimAt.plusSeconds(30), 1, 1)
            );
            List<ScanJob> persistedJobs = newStore().list();
            assertEquals(Set.of(firstJobId, secondJobId),
                    persistedJobs.stream().map(ScanJob::getId).collect(Collectors.toSet()));
            List<ScanJob> liveClaims = persistedJobs.stream()
                    .filter(job -> job.hasLiveClaim(claimAt.plusSeconds(1)))
                    .toList();

            assertEquals(1, claimedJobs.size(), "round " + currentRound + " should return one claimed job");
            assertEquals(1, liveClaims.size(), "round " + currentRound + " should persist one live active claim");
            assertEquals(ScanJobType.ACTIVE_SCAN, liveClaims.getFirst().getType());
            assertEquals(ScanJobStatus.QUEUED, liveClaims.getFirst().getStatus());
            assertEquals(claimedJobs.getFirst().getId(), liveClaims.getFirst().getId());
            assertNotNull(liveClaims.getFirst().getClaimFenceId());
            assertEquals(ScanJobClaimToken.from(claimedJobs.getFirst()), ScanJobClaimToken.from(liveClaims.getFirst()));
        }
    }

    @Test
    void lateProgressForNativeSevenCannotOverwriteAHoldAfterAnotherWorkerClaimsIt() throws Exception {
        PostgresScanJobStore originalStore = newStore();
        ScanJob job = queuedJob("job-7", "https://example.invalid");
        job.markRunning("7");
        job.updateProgress(41);
        job.claim("former-owner", BASE_TIME, BASE_TIME.plusSeconds(5));
        originalStore.upsertAll(List.of(job));
        ScanJobClaimToken expired = ScanJobClaimToken.from(job);
        Instant now = BASE_TIME.plusSeconds(10);
        List<ScanJob> claimed = runConcurrentClaims(
                () -> newStore().claimRunningJobs("candidate-a", now, now.plusSeconds(30)),
                () -> newStore().claimRunningJobs("candidate-b", now, now.plusSeconds(30)));
        assertEquals(1, claimed.size());
        assertEquals("7", claimed.getFirst().getZapScanId());
        ScanJobClaimToken current = ScanJobClaimToken.from(claimed.getFirst());
        assertNotEquals(expired, current);
        assertTrue(newStore().updateClaimedJob("job-7", current, now.plusSeconds(1), active -> {
            active.markTrackingLost();
            return active;
        }).isPresent());
        assertTrue(originalStore.updateClaimedJob("job-7", expired, now.plusSeconds(2), stale -> {
            stale.updateProgress(99);
            return stale;
        }).isEmpty());
        ScanJob held = newStore().loadStrict("job-7").orElseThrow();
        assertEquals(ScanJobStatus.TRACKING_LOST, held.getStatus());
        assertEquals("7", held.getZapScanId());
        assertEquals(41, held.getLastKnownProgress());
        assertNull(held.getClaimOwnerId());
    }

    @Test
    void repeatedConcurrentExpiredRunningRecoveryNeverCreatesTwoOwners() throws Exception {
        for (int round = 0; round < RACE_ROUNDS; round++) {
            int currentRound = round;
            clearScanJobs();
            String jobId = "job-race-running-" + currentRound;
            Instant expiredAt = BASE_TIME.plusSeconds(currentRound * 60L);
            ScanJob runningJob = queuedJob(jobId, "http://example.com/running/" + currentRound);
            runningJob.incrementAttempts();
            runningJob.markRunning("A-running-" + currentRound);
            runningJob.claim("node-old", expiredAt, expiredAt.plusSeconds(5));
            newStore().upsertAll(List.of(runningJob));

            Instant reclaimAt = expiredAt.plusSeconds(10);
            List<ScanJob> claimedJobs = runConcurrentClaims(
                    () -> newStore().claimRunningJobs("node-a-" + currentRound, reclaimAt, reclaimAt.plusSeconds(30)),
                    () -> newStore().claimRunningJobs("node-b-" + currentRound, reclaimAt, reclaimAt.plusSeconds(30))
            );
            ScanJob persistedJob = newStore().load(jobId).orElseThrow();

            assertEquals(1, claimedJobs.size(), "round " + currentRound + " should return one recovered running job");
            assertEquals(ScanJobStatus.RUNNING, persistedJob.getStatus());
            assertEquals("A-running-" + currentRound, persistedJob.getZapScanId());
            assertEquals(claimedJobs.getFirst().getClaimOwnerId(), persistedJob.getClaimOwnerId());
            assertEquals(ScanJobClaimToken.from(claimedJobs.getFirst()), ScanJobClaimToken.from(persistedJob));
        }
    }

    @Test
    void repeatedSameWorkerReclaimRotatesFenceAfterRenewalExpiry() throws Exception {
        for (int round = 0; round < RACE_ROUNDS; round++) {
            int currentRound = round;
            clearScanJobs();
            String jobId = "job-race-reclaim-" + currentRound;
            PostgresScanJobStore store = newStore();
            store.admitQueuedJob(queuedJob(jobId, "http://example.com/reclaim/" + currentRound));

            Instant firstClaimAt = BASE_TIME.plusSeconds(currentRound * 60L);
            ScanJob firstClaim = store.claimQueuedJobs(
                    "node-a",
                    firstClaimAt,
                    firstClaimAt.plusSeconds(10),
                    1,
                    1
            ).getFirst();
            ScanJobClaimToken firstToken = ScanJobClaimToken.from(firstClaim);

            Instant renewAt = firstClaimAt.plusSeconds(5);
            assertEquals(1, store.renewClaims("node-a", List.of(jobId), renewAt, renewAt.plusSeconds(10)));
            assertEquals(firstToken, ScanJobClaimToken.from(store.load(jobId).orElseThrow()));

            Instant reclaimAt = renewAt.plusSeconds(15);
            ScanJob secondClaim = store.claimQueuedJobs(
                    "node-a",
                    reclaimAt,
                    reclaimAt.plusSeconds(30),
                    1,
                    1
            ).getFirst();
            ScanJobClaimToken secondToken = ScanJobClaimToken.from(secondClaim);

            assertNotEquals(firstToken, secondToken);
            assertTrue(store.updateClaimedJob(jobId, firstToken, reclaimAt.plusSeconds(1), job -> {
                job.markRunning("A-stale-" + currentRound);
                return job;
            }).isEmpty());
            assertTrue(store.updateClaimedJob(jobId, secondToken, reclaimAt.plusSeconds(1), job -> {
                job.markRunning("A-current-" + currentRound);
                return job;
            }).isPresent());

            ScanJob persistedJob = store.load(jobId).orElseThrow();
            assertEquals(ScanJobStatus.RUNNING, persistedJob.getStatus());
            assertEquals("A-current-" + currentRound, persistedJob.getZapScanId());
            assertEquals(secondToken, ScanJobClaimToken.from(persistedJob));
        }
    }

    private PostgresScanJobStore newStore() {
        return newStore(true);
    }

    private PostgresScanJobStore newStore(boolean failFast) {
        return new PostgresScanJobStore(pool, storeProperties(failFast), new ObjectMapper());
    }

    private ScanJobStoreProperties.Postgres storeProperties(boolean failFast) {
        ScanJobStoreProperties.Postgres properties = new ScanJobStoreProperties.Postgres();
        properties.setUrl(POSTGRES.getJdbcUrl());
        properties.setUsername(POSTGRES.getUsername());
        properties.setPassword(POSTGRES.getPassword());
        properties.setFailFast(failFast);
        return properties;
    }

    @Test
    void concurrentCleanupInsertionPreservesTheFirstCompletedCleanupAndDeadline() throws Exception {
        ScanJob source = queuedJob("source-job", "http://example.com/late-start");
        newStore().upsertAll(List.of(source));
        CountDownLatch firstUpdateEntered = new CountDownLatch(1);
        CountDownLatch releaseFirstUpdate = new CountDownLatch(1);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Future<List<ScanJob>> firstUpdate = workers.submit(() -> newStore().updateAndGet(jobs -> {
                ScanJob cleanup = new ScanJob("cleanup-job", ScanJobType.ACTIVE_SCAN,
                        Map.of(ScanJob.CLEANUP_OF_JOB_ID, source.getId()), BASE_TIME, 0);
                cleanup.markRunning("123");
                cleanup.requestCancellation(BASE_TIME, BASE_TIME.plusSeconds(30));
                cleanup.markCancelled();
                jobs.add(cleanup);
                firstUpdateEntered.countDown();
                try {
                    assertTrue(releaseFirstUpdate.await(CLAIM_TIMEOUT_SECONDS, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
                return jobs;
            }));
            assertTrue(firstUpdateEntered.await(CLAIM_TIMEOUT_SECONDS, TimeUnit.SECONDS));
            Future<List<ScanJob>> duplicateUpdate = workers.submit(() -> newStore().updateAndGet(jobs -> {
                if (jobs.stream().noneMatch(job -> "cleanup-job".equals(job.getId()))) {
                    ScanJob cleanup = new ScanJob("cleanup-job", ScanJobType.ACTIVE_SCAN,
                            Map.of(ScanJob.CLEANUP_OF_JOB_ID, source.getId()), BASE_TIME.plusSeconds(1), 0);
                    cleanup.markRunning("123");
                    cleanup.requestCancellation(BASE_TIME.plusSeconds(1), BASE_TIME.plusSeconds(31));
                    jobs.add(cleanup);
                }
                return jobs;
            }));

            // Confirm the second transaction is waiting in PostgreSQL, rather than relying
            // on thread timing to ensure its old snapshot would miss the concurrent insert.
            assertTrue(awaitScanJobLockWait());
            releaseFirstUpdate.countDown();
            firstUpdate.get(CLAIM_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            duplicateUpdate.get(CLAIM_TIMEOUT_SECONDS, TimeUnit.SECONDS);

            ScanJob persisted = newStore().load("cleanup-job").orElseThrow();
            assertEquals(ScanJobStatus.CANCELLED, persisted.getStatus());
            assertEquals(BASE_TIME, persisted.getCancelRequestedAt());
            assertEquals(BASE_TIME.plusSeconds(30), persisted.getCancelDeadlineAt());
            assertFalse(persisted.isCancellationPending());
        } finally {
            releaseFirstUpdate.countDown();
            workers.shutdownNow();
        }
    }

    private boolean awaitScanJobLockWait() throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(CLAIM_TIMEOUT_SECONDS);
        try (Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             Statement statement = connection.createStatement()) {
            while (System.nanoTime() < deadline) {
                try (var result = statement.executeQuery("SELECT EXISTS (SELECT 1 FROM pg_stat_activity "
                        + "WHERE datname = current_database() AND pid <> pg_backend_pid() "
                        + "AND wait_event_type = 'Lock' AND query LIKE '%scan_jobs%')")) {
                    result.next();
                    if (result.getBoolean(1)) {
                        return true;
                    }
                }
                Thread.sleep(10);
            }
        }
        return false;
    }

    private ScanJob queuedJob(String id, String targetUrl) {
        return new ScanJob(
                id,
                ScanJobType.ACTIVE_SCAN,
                Map.of("targetUrl", targetUrl, "recurse", "true", "policy", ""),
                BASE_TIME,
                3,
                "client-a",
                id
        );
    }

    private List<ScanJob> runConcurrentClaims(ClaimCallable firstClaim, ClaimCallable secondClaim) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            CyclicBarrier barrier = new CyclicBarrier(2);
            Future<List<ScanJob>> firstResult = executor.submit(() -> {
                barrier.await();
                return firstClaim.call();
            });
            Future<List<ScanJob>> secondResult = executor.submit(() -> {
                barrier.await();
                return secondClaim.call();
            });

            ArrayList<ScanJob> claimedJobs = new ArrayList<>();
            claimedJobs.addAll(firstResult.get(CLAIM_TIMEOUT_SECONDS, TimeUnit.SECONDS));
            claimedJobs.addAll(secondResult.get(CLAIM_TIMEOUT_SECONDS, TimeUnit.SECONDS));
            return claimedJobs;
        } finally {
            executor.shutdownNow();
        }
    }

    private void clearScanJobs() throws Exception {
        try (Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(),
                POSTGRES.getUsername(),
                POSTGRES.getPassword()
        ); Statement statement = connection.createStatement()) {
            statement.execute("DELETE FROM scan_jobs");
        }
    }

    @FunctionalInterface
    private interface ClaimCallable {
        List<ScanJob> call() throws Exception;
    }
}
