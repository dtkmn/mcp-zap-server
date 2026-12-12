package mcp.server.zap.core.service.jobstore;

import io.arconia.data.jdbc.sqlite.dialect.JdbcSqliteDialect;
import mcp.server.zap.core.configuration.ScanHistoryLedgerProperties;
import mcp.server.zap.core.history.ScanHistoryStore;
import mcp.server.zap.core.model.ScanJob;
import mcp.server.zap.core.model.ScanJobStatus;
import mcp.server.zap.core.model.ScanJobType;
import mcp.server.zap.core.service.queue.ScanJobClaimToken;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.CoreErrorCode;
import org.flywaydb.core.api.FlywayException;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

import static mcp.server.zap.core.service.jobstore.SpringScanJobRows.WHERE_UNFINISHED;

/**
 * Stores scan jobs in SQLite for a queue managed by one MCP controller. Queue changes run
 * on a single connection. For example, checking capacity and claiming queued jobs happen
 * in one transaction, so two workers cannot reserve the same free slot.
 *
 * <p>{@link SpringScanJobRows} maps jobs to rows. When the database is on disk,
 * {@link SqliteJobStoreFiles} holds the state-directory lock for the lifetime of this store.
 */
public class SqliteScanJobStore implements ScanJobStore, AutoCloseable {
    private static final String TABLE = "scan_jobs";
    private static final String SELECT = "SELECT * FROM scan_jobs ";
    private static final String ORDER = " ORDER BY created_at, job_id";
    private static final String SIGNING_KEY_HASH = "operation_signing_key_sha256";

    private final SpringScanJobRows rows;
    private final ScanHistoryStore history;
    private final Connection database;
    private final SqliteJobStoreFiles files;
    private final ReentrantLock ajaxLock = new ReentrantLock();
    private boolean closed;

    public SqliteScanJobStore(Path databaseFile, ObjectMapper mapper) {
        this(databaseFile, mapper, false);
    }

    protected SqliteScanJobStore() {
        this(null, JsonMapper.builder().build(), true);
    }

    /** Opens a fresh SQLite database whose contents are discarded when this store closes. */
    public static SqliteScanJobStore inMemory() {
        return new SqliteScanJobStore();
    }

    private SqliteScanJobStore(Path databaseFile, ObjectMapper mapper, boolean memory) {

        SqliteJobStoreFiles owned = null;
        Connection opened = null;
        try {
            if (!memory) owned = new SqliteJobStoreFiles(Objects.requireNonNull(databaseFile));
            String jdbcUrl = memory ? "jdbc:sqlite::memory:" : "jdbc:sqlite:" + databaseFile.toUri();
            opened = DriverManager.getConnection(jdbcUrl);
            database = opened;
            var source = new SingleConnectionDataSource(database, true);
            rows = new SpringScanJobRows(TABLE, ScanHistoryLedgerProperties.DEFAULT_TABLE, source,
                    JdbcSqliteDialect.INSTANCE, mapper);
            files = owned;
            initialize(source);
            history = rows.historyStore(this::withHistoryConnection);
        } catch (Exception e) {
            closeAfterFailure(opened, e);
            closeAfterFailure(owned, e);
            throw new IllegalStateException("Cannot open local SQLite scan-job store: " + e.getMessage(), e);
        }
    }

    private void initialize(SingleConnectionDataSource source) throws Exception {
        try (var sql = database.createStatement()) {
            // EXTRA syncs the containing directory after removing a rollback journal.
            sql.execute("PRAGMA synchronous = EXTRA");
            sql.execute("PRAGMA temp_store = MEMORY");
        }
        String identity = files == null || files.isNewDatabase() ? UUID.randomUUID().toString() : readDatabaseId();
        if (files != null) files.verifyIdentity(identity);
        try {
            Flyway.configure()
                    .dataSource(source)
                    .locations("classpath:db/sqlite")
                    .failOnMissingLocations(true)
                    .baselineOnMigrate(false)
                    .ignoreMigrationPatterns(new String[0]) // Reject schema versions newer than this store.
                    .placeholders(Map.of("databaseId", identity))
                    .load().migrate();
        } catch (FlywayException e) {
            if (e.getErrorCode() == CoreErrorCode.NON_EMPTY_SCHEMA_WITHOUT_SCHEMA_HISTORY_TABLE) {
                throw new IllegalStateException("SQLite database has no Flyway migration history. "
                        + "Preserve this directory and configure a fresh private state directory.", e);
            }
            throw e;
        }
        String storedId = readDatabaseId();
        if (!identity.equals(storedId)) throw new SQLException("SQLite database identity changed during migration");
        if (files != null) files.bindIdentity(storedId);
    }

    public boolean isFileBacked() {
        return files != null;
    }

    /** Pin only the key's fingerprint in SQLite so a lost or replaced key cannot silently invalidate old IDs. */
    public synchronized SecretKey operationSigningKey() {
        if (closed || files == null) throw new IllegalStateException("Operation signing requires an open SQLite state directory");
        try {
            String expected = readMetadata(SIGNING_KEY_HASH);
            byte[] key = files.operationSigningKey(expected == null);
            String fingerprint = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(key));
            if (expected == null) {
                try (var insert = database.prepareStatement("INSERT INTO metadata (name, value) VALUES (?, ?)")) {
                    insert.setString(1, SIGNING_KEY_HASH);
                    insert.setString(2, fingerprint);
                    insert.executeUpdate();
                }
            } else if (!expected.equals(fingerprint)) {
                throw new IllegalStateException("SQLite operation signing key does not match the database");
            }
            return new SecretKeySpec(key, "HmacSHA256");
        } catch (FileAlreadyExistsException e) {
            // A first startup can stop between writing the key and committing its fingerprint.
            throw new IllegalStateException("Unpaired SQLite operation signing key. Preserve the state directory "
                    + "and restore a matching backup or set MCP_SERVER_GUIDED_OPERATION_SIGNING_SECRET.", e);
        } catch (IOException | SQLException | NoSuchAlgorithmException e) {
            throw new IllegalStateException("Cannot load the SQLite operation signing key. Check the private state directory.", e);
        }
    }

    /** Ledger operations share this store's locked database and serialize with queue transactions and close. */
    @Override
    public ScanHistoryStore historyStore() {
        return history;
    }

    private synchronized <T> T withHistoryConnection(ConnectionCallback<T> operation) throws SQLException {
        return operation.doInConnection(database);
    }

    private String readDatabaseId() throws SQLException {
        String identity = readMetadata("database_id");
        if (identity == null) throw new SQLException("Missing SQLite database identity");
        UUID.fromString(identity);
        return identity;
    }

    private String readMetadata(String name) throws SQLException {
        try (var query = database.prepareStatement("SELECT value FROM metadata WHERE name = ?")) {
            query.setString(1, name);
            try (var result = query.executeQuery()) {
                return result.next() ? result.getString(1) : null;
            }
        }
    }

    @Override
    public <T> Optional<T> tryWithAjaxLifecycleLock(Function<List<ScanJob>, T> action) {
        if (!ajaxLock.tryLock()) return Optional.empty();
        try {
            // Release the database monitor before invoking the caller.
            return Optional.of(action.apply(listUnfinished()));
        } finally {
            ajaxLock.unlock();
        }
    }

    @Override
    public ScanJob admitQueuedJob(ScanJob candidate) {
        return transaction(() -> {
            var existing = loadByRequesterAndIdempotencyKey(candidate.getRequesterId(), candidate.getIdempotencyKey());
            if (existing.isPresent()) return existing.get();
            candidate.assignQueuePosition(nextQueuePosition());
            rows.insert(candidate);
            return candidate;
        });
    }

    @Override
    public void upsertAll(Collection<ScanJob> jobs) {
        if (jobs == null || jobs.isEmpty()) return;
        transaction(() -> {
            for (ScanJob job : jobs) {
                if (job != null) rows.upsert(job);
            }
            return null;
        });
    }

    @Override
    public synchronized Optional<ScanJob> load(String jobId) {
        return read(() -> rows.findById(jobId));
    }

    @Override
    public synchronized Optional<ScanJob> loadByRequesterAndIdempotencyKey(String requesterId, String key) {
        if (requesterId == null || requesterId.isBlank() || key == null || key.isBlank()) return Optional.empty();
        return read(() -> rows.findByRequesterAndIdempotencyKey(requesterId, key));
    }

    @Override
    public synchronized List<ScanJob> list() {
        return read(rows::findAll);
    }

    @Override
    public synchronized void validateStoredStatuses() {
        try {
            rows.validateStoredStatuses();
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot validate persisted SQLite scan job statuses", e);
        }
    }

    @Override
    public synchronized List<ScanJob> listUnfinished() {
        return read(rows::findUnfinished);
    }

    @Override
    public synchronized List<ScanJob> listUnresolvedCleanupJobs(String sourceJobId) {
        return query(WHERE_UNFINISHED + " AND parameters_json ->> ? = ?" + ORDER, ScanJob.CLEANUP_OF_JOB_ID, sourceJobId);
    }

    @Override
    public synchronized long countByStatus(ScanJobStatus status) {
        try {
            return rows.countByStatus(status);
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot count SQLite scan jobs", e);
        }
    }

    private List<ScanJob> query(String whereAndOrder, String... arguments) {
        return read(() -> {
            try (var sql = database.prepareStatement(SELECT + whereAndOrder)) {
                for (int i = 0; i < arguments.length; i++) sql.setString(i + 1, arguments[i]);
                return rows.query(sql);
            }
        });
    }

    private <T> T read(Work<T> work) {
        try {
            return work.run();
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot read SQLite scan jobs", e);
        }
    }

    private int nextQueuePosition() throws SQLException {
        try (var sql = database.createStatement();
             var result = sql.executeQuery("SELECT COALESCE(MAX(queue_position), 0) + 1 FROM scan_jobs WHERE status = 'QUEUED'")) {
            if (!result.next()) throw new SQLException("Missing SQLite queue position");
            return result.getInt(1);
        }
    }

    @Override
    public List<ScanJob> claimRunningJobs(String workerId, Instant now, Instant until) {
        return transaction(() -> {
            var claimed = new ArrayList<ScanJob>();
            for (ScanJob job : query("WHERE status = 'RUNNING' AND zap_scan_id IS NOT NULL" + ORDER)) {
                if (!job.getZapScanId().isBlank() && (job.isClaimedBy(workerId) || job.getClaimOwnerId() == null
                        || job.claimExpiredAt(now))) {
                    job.claim(workerId, now, until);
                    rows.upsert(job);
                    claimed.add(job);
                }
            }
            return claimed;
        });
    }

    @Override
    public List<ScanJob> claimQueuedJobs(String workerId, Instant now, Instant until, int activeLimit, int spiderLimit) {
        return transaction(() -> {
            var live = query(WHERE_UNFINISHED
                    + " ORDER BY CASE WHEN queue_position <= 0 THEN 2147483647 ELSE queue_position END, created_at, job_id");
            int active = activeLimit;
            int spiders = spiderLimit;
            boolean ajaxBusy = false;
            Set<String> awaitingCleanup = new HashSet<>();
            for (ScanJob job : live) {
                if (job.isCleanupJob()) awaitingCleanup.add(job.getCleanupOfJobId());
                boolean occupied = job.getStatus().isRunningOrHeld() || job.hasLiveClaim(now);
                if (occupied) {
                    if (job.getType().isActiveFamily()) active--;
                    else spiders--;
                }
                if (job.getType() == ScanJobType.AJAX_SPIDER && (occupied || job.isCancellationRequested())) ajaxBusy = true;
            }
            var claimed = new ArrayList<ScanJob>();
            for (ScanJob job : live) {
                if (active <= 0 && spiders <= 0) break;
                if (job.getStatus() != ScanJobStatus.QUEUED || job.isCancellationRequested() || job.isCleanupJob()
                        || awaitingCleanup.contains(job.getId()) || job.hasLiveClaim(now)
                        || (job.getNextAttemptAt() != null && now.isBefore(job.getNextAttemptAt()))) continue;
                boolean activeFamily = job.getType().isActiveFamily();
                boolean ajax = job.getType() == ScanJobType.AJAX_SPIDER;
                if ((activeFamily ? active : spiders) <= 0 || (ajax && ajaxBusy)) continue;
                job.claim(workerId, now, until);
                rows.upsert(job);
                claimed.add(job);
                if (activeFamily) active--;
                else spiders--;
                if (ajax) ajaxBusy = true;
            }
            return claimed;
        });
    }

    @Override
    public int renewClaims(String workerId, Collection<String> jobIds, Instant now, Instant until) {
        if (jobIds == null || jobIds.isEmpty()) return 0;
        return transaction(() -> {
            int count = 0;
            for (String id : jobIds) {
                var job = load(id).orElse(null);
                if (job != null && job.isClaimedBy(workerId) && job.hasLiveClaim(now) && !job.getStatus().isTerminal()) {
                    job.claim(workerId, now, until);
                    rows.upsert(job);
                    count++;
                }
            }
            return count;
        });
    }

    @Override
    public Optional<ScanJob> updateClaimedJob(String id, ScanJobClaimToken token, Instant now, UnaryOperator<ScanJob> updater) {
        return updateIf(id, job -> token != null && token.matches(job) && job.hasLiveClaim(now), updater);
    }

    @Override
    public Optional<ScanJob> updateLaunchAttempt(String id, String attemptId, long version, UnaryOperator<ScanJob> updater) {
        return updateIf(id, job -> {
            ScanJob.LaunchAttempt attempt = job.getLaunchAttempt();
            return attempt != null && attempt.id().equals(attemptId) && attempt.resolutionVersion() == version;
        }, updater);
    }

    private Optional<ScanJob> updateIf(String id, Predicate<ScanJob> condition, UnaryOperator<ScanJob> updater) {
        return transaction(() -> {
            var current = load(id).filter(condition);
            if (current.isEmpty()) return Optional.empty();
            var job = Objects.requireNonNull(updater.apply(current.get()));
            if (!id.equals(job.getId())) throw new IllegalArgumentException("A job update cannot change its ID");
            if (job.getStatus() != ScanJobStatus.QUEUED) job.assignQueuePosition(0);
            else if (job.getQueuePosition() <= 0) job.assignQueuePosition(nextQueuePosition());
            rows.upsert(job);
            return Optional.of(job);
        });
    }

    @Override
    public List<ScanJob> updateUnfinished(UnaryOperator<List<ScanJob>> updater) {
        return transaction(() -> {
            rows.updateUnfinished(listUnfinished(), updater);
            return listUnfinished();
        });
    }

    @Override
    public List<ScanJob> updateAndGet(UnaryOperator<List<ScanJob>> updater) {
        return transaction(() -> {
            List<ScanJob> snapshot = list();
            Set<String> removed = new HashSet<>();
            for (ScanJob job : snapshot) removed.add(job.getId());
            var updated = Objects.requireNonNull(updater.apply(snapshot));
            for (ScanJob job : updated) {
                if (job != null) removed.remove(job.getId());
            }
            try (PreparedStatement delete = database.prepareStatement("DELETE FROM scan_jobs WHERE job_id = ?")) {
                for (String id : removed) {
                    delete.setString(1, id);
                    delete.addBatch();
                }
                delete.executeBatch();
            }
            for (ScanJob job : updated) {
                if (job != null) rows.upsert(job);
            }
            return list();
        });
    }

    @FunctionalInterface
    private interface Work<T> {
        T run() throws SQLException;
    }

    private synchronized <T> T transaction(Work<T> work) {
        try {
            if (!database.getAutoCommit()) throw new IllegalStateException("Nested SQLite queue mutation");
            database.setAutoCommit(false);
            try {
                T result = work.run();
                database.commit();
                database.setAutoCommit(true);
                return result;
            } catch (SQLException | RuntimeException | Error failure) {
                try {
                    database.rollback();
                    database.setAutoCommit(true);
                } catch (SQLException rollbackFailure) {
                    failure.addSuppressed(rollbackFailure);
                    // A connection with an uncertain transaction must never acknowledge another mutation.
                    try {
                        database.close();
                    } catch (SQLException closeFailure) {
                        failure.addSuppressed(closeFailure);
                    }
                }
                throw failure;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("SQLite scan-job transaction failed", e);
        }
    }

    private static void closeAfterFailure(AutoCloseable value, Exception failure) {
        if (value == null) return;
        try {
            value.close();
        } catch (Exception e) {
            failure.addSuppressed(e);
        }
    }

    @Override
    public void close() {
        // Keep ownership until any outstanding lifecycle callback has returned.
        ajaxLock.lock();
        try {
            synchronized (this) {
                if (closed) return;
                closed = true;
                try {
                    database.close();
                } finally {
                    if (files != null) files.close();
                }
            }
        } catch (Exception e) {
            throw new IllegalStateException("Cannot close SQLite scan-job store", e);
        } finally {
            ajaxLock.unlock();
        }
    }
}
