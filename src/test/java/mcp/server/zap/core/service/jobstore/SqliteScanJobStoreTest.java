package mcp.server.zap.core.service.jobstore;

import mcp.server.zap.core.model.ScanJob;
import mcp.server.zap.core.model.ScanJobStatus;
import mcp.server.zap.core.model.ScanJobType;
import mcp.server.zap.core.service.queue.ScanJobClaimToken;
import mcp.server.zap.core.service.queue.ScanJobLaunchSafety;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;

class SqliteScanJobStoreTest {
    @TempDir Path temp;

    private Path database() throws IOException {
        return temp.toRealPath().resolve("state space #1").resolve("jobs.sqlite");
    }

    private static SqliteScanJobStore open(Path file) {
        return new SqliteScanJobStore(file, JsonMapper.builder().build());
    }

    private ScanJob job(String id) {
        return new ScanJob(id, ScanJobType.ACTIVE_SCAN, Map.of("target", "sample"),
                Instant.parse("2026-01-02T03:04:05.123456789Z"), 3, "requester", "same-request");
    }

    @Test
    void loadsHistoryEntryById() throws Exception {
        Path file = database();
        try (var store = open(file);
             var db = DriverManager.getConnection("jdbc:sqlite:" + file.toUri());
             var sql = db.createStatement()) {
            ScanJobMappingCompatibility.checkHistoryLookup(store.historyStore(), sql, "scan_history_entries",
                    Instant.parse("2026-01-02T03:04:05.123456789Z"), null);
        }
    }

    @Test
    void listsHistoryWithLiteralFiltersOrderingAndLimit() throws Exception {
        try (var store = open(database())) {
            ScanJobMappingCompatibility.checkHistoryList(store.historyStore());
        }
    }

    @Test
    void historyPagesOnlyMapTheRequestedJobs() throws Exception {
        Path file = database();
        try (var store = open(file);
             var db = DriverManager.getConnection("jdbc:sqlite:" + file.toUri());
             var sql = db.createStatement()) {
            ScanJobMappingCompatibility.checkBoundedHistoryPages(store, sql);
        }
    }

    @Test
    void retainedScanTargetsOutliveTheHistoryDisplayWindow() throws Exception {
        try (var store = open(database())) {
            ScanJobMappingCompatibility.checkRetainedScanEvidence(store);
        }
    }

    @Test
    void reportHistoryPreservesNanosecondRetentionBoundaries() throws Exception {
        try (var store = open(database())) {
            ScanJobMappingCompatibility.checkHistoryRetention(store.historyStore(), ChronoUnit.NANOS);
        }
    }

    @Test
    void insertsUpdatesAndRejectsHistoryWrites() throws Exception {
        Path file = database();
        try (var store = open(file);
             var db = DriverManager.getConnection("jdbc:sqlite:" + file.toUri());
             var sql = db.createStatement()) {
            sql.execute("""
                    CREATE TRIGGER ignore_new_report BEFORE INSERT ON scan_history_entries
                    WHEN NEW.ledger_id = 'report:8' AND NEW.status = 'ignored'
                    BEGIN SELECT RAISE(IGNORE); END
                    """);
            sql.execute("""
                    CREATE TRIGGER ignore_revised_report BEFORE UPDATE ON scan_history_entries
                    WHEN NEW.ledger_id = 'report:7' AND NEW.status = 'ignored'
                    BEGIN SELECT RAISE(IGNORE); END
                    """);
            ScanJobMappingCompatibility.checkHistoryWrites(store.historyStore(),
                    Instant.parse("2026-01-02T03:04:05.123456789Z"), null,
                    failure -> assertTrue(failure.getMessage().contains("NOT NULL")));
        }
    }

    @Test
    void generatedQueriesPreserveStoreErrorsAndTheirSqlCauses() throws Exception {
        Path file = database();
        try (var store = open(file);
             var connection = DriverManager.getConnection("jdbc:sqlite:" + file.toUri());
             var statement = connection.createStatement()) {
            statement.execute("ALTER TABLE scan_jobs RENAME TO unavailable_jobs");

            var readFailure = assertThrows(IllegalStateException.class, () -> store.loadStrict("job-7"));
            assertEquals("Cannot read SQLite scan jobs", readFailure.getMessage());
            assertInstanceOf(SQLException.class, readFailure.getCause());
            var countFailure = assertThrows(IllegalStateException.class, () -> store.countByStatus(ScanJobStatus.RUNNING));
            assertEquals("Cannot count SQLite scan jobs", countFailure.getMessage());
            assertInstanceOf(SQLException.class, countFailure.getCause());
        }
    }

    @Test
    void reopeningRetainsJobFieldsAndPreciseTimestamps() throws Exception {
        Path file = database();
        Instant t = job("seed").getCreatedAt();
        var held = ScanJob.restore("job-7", ScanJobType.ACTIVE_SCAN, Map.of("target", "sample"), t, 3, "requester",
                "same-request", ScanJobStatus.TRACKING_LOST, 2, "7", "unknown", t, null, null, 46, 0,
                null, null, null, null, t, 1, null, null, null, 0)
                .restoreLaunchAttempt(new ScanJob.LaunchAttempt("intent", "controller", t, 2));
        try (var store = open(file)) {
            store.upsertAll(List.of(held));
            assertThrows(IllegalStateException.class, () -> open(file));
            held.markFailed("mutated after commit");
        }
        try (var store = open(file)) {
            var row = store.loadByRequesterAndIdempotencyKey("requester", "same-request").orElseThrow();
            assertEquals("job-7", row.getId());
            assertEquals(Map.of("target", "sample"), row.getParameters());
            assertEquals(t, row.getCreatedAt());
            assertEquals(t, row.getStartedAt());
            assertEquals(t, row.getBusyWaitStartedAt());
            assertEquals(1, row.getBusyWaitCount());
            assertEquals(2, row.getAttempts());
            assertEquals("7", row.getZapScanId());
            assertEquals(46, row.getLastKnownProgress());
            assertEquals(ScanJobStatus.TRACKING_LOST, row.getStatus());
            assertEquals(2, row.getLaunchAttempt().resolutionVersion());
            assertTrue(store.updateLaunchAttempt(row.getId(), "intent", 1, j -> fail("stale version")).isEmpty());
            assertTrue(store.claimRunningJobs("worker", t, t.plusSeconds(30)).isEmpty());
        }
        assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(file));
    }

    @Test
    void preFlywayQueueIsRefusedWithoutReplacingItsJobs() throws Exception {
        Path file = database();
        try (var store = open(file)) {
            store.admitQueuedJob(job("existing-job"));
        }
        try (var db = DriverManager.getConnection("jdbc:sqlite:" + file.toUri());
             var sql = db.createStatement()) {
            // The unreleased schema used SQLite's version marker and had no Flyway history.
            sql.execute("DROP TABLE flyway_schema_history");
            sql.execute("PRAGMA user_version = 1");
        }

        var failure = assertThrows(IllegalStateException.class, () -> open(file));
        assertTrue(failure.getMessage().contains("configure a fresh private state directory"));

        try (var db = DriverManager.getConnection("jdbc:sqlite:" + file.toUri());
             var sql = db.createStatement();
             var jobs = sql.executeQuery("SELECT job_id FROM scan_jobs")) {
            assertTrue(jobs.next());
            assertEquals("existing-job", jobs.getString(1));
        }
    }

    @Test
    void snapshotCallbacksCanEditListMembershipInPlace() throws Exception {
        try (var store = open(database())) {
            store.admitQueuedJob(job("kept"));
            store.updateUnfinished(jobs -> {
                jobs.clear();
                return jobs;
            });
            assertTrue(store.loadStrict("kept").isPresent());
            store.updateAndGet(jobs -> {
                jobs.clear();
                return jobs;
            });
            assertTrue(store.loadStrict("kept").isEmpty());
        }
    }

    @Test
    void mixedWriterRowsRemainOrderedAndHoldUpdatesPreserveAnAddedColumnAcrossRestart() throws Exception {
        Path file = database();
        try (var store = open(file); var db = DriverManager.getConnection("jdbc:sqlite:" + file.toUri())) {
            ScanJobMappingCompatibility.seedOlderWriterAndFutureColumn(db, "scan_jobs");
            ScanJobMappingCompatibility.saveAroundLegacyTimestamp(store, db, "scan_jobs");
        }
        try (var store = open(file); var db = DriverManager.getConnection("jdbc:sqlite:" + file.toUri())) {
            ScanJobMappingCompatibility.checkReopenedHoldAndFutureColumn(store, db, "scan_jobs");
        }
    }

    @Test
    void directlyMapsRowsWrittenInTheExistingSqliteFormat() throws Exception {
        Path file = database();
        try (var store = open(file); var connection = DriverManager.getConnection("jdbc:sqlite:" + file.toUri())) {
            ScanJobMappingCompatibility.checkLegacyRow(store, connection, "scan_jobs", "2026-01-02T03:04:05.123456789Z");
        }
    }

    @Test
    void startupRefusesToIgnoreAnUnrecognizedStoredStatus() throws Exception {
        Path file = database();
        try (var store = open(file)) {
            store.admitQueuedJob(job("future-job"));
        }
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + file.toUri());
             var sql = connection.createStatement()) {
            sql.executeUpdate("UPDATE scan_jobs SET status = 'FUTURE_HOLD' WHERE job_id = 'future-job'");
        }
        try (var reopened = open(file); var safety = new ScanJobLaunchSafety(reopened)) {
            assertThrows(IllegalStateException.class, safety::recover);
        }
    }

    @Test
    void missingControllerLockCannotBeSilentlyRecreatedForAnExistingDatabase() throws Exception {
        Path file = database();
        try (var store = open(file)) {
            store.admitQueuedJob(job("existing-job"));
        }
        Path lock = file.resolveSibling("controller.lock");
        Files.delete(lock);
        assertThrows(IllegalStateException.class, () -> open(file));
        assertTrue(Files.notExists(lock));
    }

    @Test
    void concurrentAdmissionsForOneRequestReturnOneDurableJob() throws Exception {
        Path file = database();
        try (var store = open(file); var threads = Executors.newFixedThreadPool(4)) {
            List<Future<String>> replies = new ArrayList<>();
            for (int i = 0; i < 12; i++) {
                var candidate = job("candidate-" + i);
                replies.add(threads.submit(() -> store.admitQueuedJob(candidate).getId()));
            }
            var first = replies.getFirst().get();
            for (var reply : replies) assertEquals(first, reply.get());
            assertEquals(1, store.list().size());
        }
        try (var store = open(file)) {
            assertEquals(1, store.list().getFirst().getQueuePosition());
        }
    }

    @Test
    void failedSnapshotAndStaleClaimCannotChangeDurableRows() throws Exception {
        Path file = database();
        try (var store = open(file)) {
            var row = store.admitQueuedJob(job("job"));
            assertThrows(IllegalStateException.class, () -> store.updateAndGet(jobs -> {
                jobs.getFirst().markFailed("should roll back");
                return List.of(jobs.getFirst(), job("conflicting-request-key"));
            }));
            assertThrows(IllegalArgumentException.class, () -> store.updateAndGet(jobs -> {
                jobs.getFirst().markFailed("rollback on caller exception");
                throw new IllegalArgumentException("aborted");
            }));
            var now = row.getCreatedAt();
            var claim = store.claimQueuedJobs("worker", now, now.plusSeconds(60), 1, 1).getFirst();
            assertEquals(1, store.renewClaims("worker", List.of(row.getId()), now, now.plusSeconds(90)));
            assertTrue(store.updateClaimedJob(row.getId(), ScanJobClaimToken.from(claim), now.plusSeconds(90),
                    j -> fail("expired claim")).isEmpty());
            assertEquals(ScanJobStatus.QUEUED, store.load(row.getId()).orElseThrow().getStatus());
            store.updateAndGet(jobs -> List.of());
        }
        try (var store = open(file)) {
            assertTrue(store.list().isEmpty());
        }
    }

    @Test
    void legacyJournalLeavesTheExistingDatabaseAndItsIdentityUntouched() throws Exception {
        Path db = database();
        try (var store = open(db)) {
            store.admitQueuedJob(job("existing-job"));
        }
        Path lock = db.resolveSibling("controller.lock");
        byte[] databaseBytes = Files.readAllBytes(db);
        byte[] identityBytes = Files.readAllBytes(lock);
        Path journal = Files.writeString(db.resolveSibling("launches.properties"), "outstanding receipt");
        assertThrows(IllegalStateException.class, () -> open(db));
        assertArrayEquals(databaseBytes, Files.readAllBytes(db));
        assertArrayEquals(identityBytes, Files.readAllBytes(lock));
        assertEquals("outstanding receipt", Files.readString(journal));
        Files.delete(journal);
        try (var store = open(db)) {
            assertTrue(store.load("existing-job").isPresent());
        }
    }

    @Test
    void aDanglingJournalSymlinkBlocksCreationOfAnySQLiteState() throws Exception {
        var db = database();
        Files.createDirectory(db.getParent());
        Path journal = db.resolveSibling("launches.properties");
        Files.createSymbolicLink(journal, Path.of("missing-target"));
        var failure = assertThrows(IllegalStateException.class, () -> open(db));
        assertTrue(failure.getMessage().contains("launches.properties"));
        assertTrue(Files.isSymbolicLink(journal));
        assertTrue(Files.notExists(db));
        assertTrue(Files.notExists(db.resolveSibling("controller.lock")));
    }

    @Test
    void anUnreadableStateDirectoryCannotBeAssumedJournalFree() throws Exception {
        Path db = database();
        Path directory = Files.createDirectory(db.getParent());
        var permissions = Files.getPosixFilePermissions(directory);
        try {
            Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("---------"));
            Assumptions.assumeFalse(Files.isExecutable(directory), "Requires an account subject to directory permissions");
            var failure = assertThrows(IllegalStateException.class, () -> open(db));
            assertTrue(failure.getMessage().contains("launches.properties"));
        } finally {
            Files.setPosixFilePermissions(directory, permissions);
        }
        try (var entries = Files.list(directory)) {
            assertEquals(0, entries.count());
        }
    }

    @Test
    void losingAnInitializedDatabaseRefusesToCreateAnEmptyQueue() throws Exception {
        var db = database();
        try (var store = open(db)) {
            store.admitQueuedJob(job("existing-job"));
        }
        Files.delete(db);
        assertThrows(IllegalStateException.class, () -> open(db));
        assertTrue(Files.notExists(db));
    }

    @ParameterizedTest
    @ValueSource(strings = {"jobs.sqlite-journal", "jobs.sqlite-wal", "jobs.sqlite-shm"})
    void partialRestorationCannotInitializeAnEmptyQueue(String remnant) throws Exception {
        var db = database();
        var dir = Files.createDirectory(db.getParent(),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Files.createFile(dir.resolve(remnant), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        assertThrows(IllegalStateException.class, () -> open(db));
        assertFalse(Files.exists(db));
    }

    @Test
    void linkedStateFilesAndUnsafePermissionsAreRejected() throws Exception {
        var db = database();
        var dir = Files.createDirectory(db.getParent(),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        var unrelated = Files.createFile(temp.resolve("unrelated"));
        Files.createSymbolicLink(dir.resolve("controller.lock"), unrelated);
        assertThrows(IllegalStateException.class, () -> open(db));
        Files.delete(dir.resolve("controller.lock"));
        Files.createLink(db, unrelated);
        assertThrows(IllegalStateException.class, () -> open(db));
        assertEquals(0, Files.size(unrelated));
    }
}
