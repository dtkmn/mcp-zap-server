package mcp.server.zap.core.service.jobstore;

import org.springframework.dao.DataAccessException;
import org.springframework.data.jdbc.core.dialect.JdbcPostgresDialect;
import org.springframework.data.relational.core.sql.SelectBuilder;
import org.springframework.data.relational.core.sql.SqlIdentifier;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import mcp.server.zap.core.configuration.ScanHistoryLedgerProperties;
import mcp.server.zap.core.configuration.ScanJobStoreProperties;
import mcp.server.zap.core.history.ScanHistoryStore;
import mcp.server.zap.core.model.ScanEngineObservation;
import mcp.server.zap.core.model.ScanJob;
import mcp.server.zap.core.model.ScanJobStatus;
import mcp.server.zap.core.model.ScanJobType;
import mcp.server.zap.core.service.queue.ScanJobClaimToken;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

import static mcp.server.zap.core.service.jobstore.SpringScanJobRows.JOB_ORDER;
import static mcp.server.zap.core.service.jobstore.SpringScanJobRows.WHERE_UNFINISHED;

@Slf4j
public class PostgresScanJobStore implements ScanJobStore {
    private static final int MAX_TRANSACTION_RETRIES = 3;
    private static final int AJAX_LIFECYCLE_LOCK_KEY = 0x4158414A;
    private static final String SELECT_OBSERVATION = """
            SELECT instance_id, session_id, observation_run_id, component, native_scan_id,
                   engine_state, progress_percent, activity_count, observed_seq,
                   source_observed_at, db_recorded_at, recorded_by_role
            FROM scan_engine_observations
            """;
    private static final String OBSERVATION_BY_RUN = SELECT_OBSERVATION
            + " WHERE instance_id = :instanceId AND session_id = :sessionId AND observation_run_id = :runId";
    // RLS can hide a row without an SQL error. Check visibility and the database clock in
    // the sample's snapshot. The statement starts after any wait for the job lock.
    private static final String OBSERVATION_WITH_ACCESS = """
            SELECT sample.*, permission.can_read, statement_timestamp() AS read_at
            FROM (SELECT NOT row_security_active('scan_engine_observations')
                         OR mcp_zap_observation_can_read(:instanceId) AS can_read) permission
            LEFT JOIN (%s) sample ON TRUE
            """.formatted(OBSERVATION_BY_RUN);
    private static final String UNIQUE_VIOLATION_SQLSTATE = "23505";
    private static final String SERIALIZATION_FAILURE_SQLSTATE = "40001";
    private static final String DEADLOCK_SQLSTATE = "40P01";

    private static final List<String> ACTIVE_TYPES = Arrays.stream(ScanJobType.values())
            .filter(ScanJobType::isActiveFamily).map(Enum::name).toList();
    private static final List<String> SPIDER_TYPES = Arrays.stream(ScanJobType.values())
            .filter(ScanJobType::isSpiderFamily).map(Enum::name).toList();
    private static final List<String> RUNNING_OR_HELD = Arrays.stream(ScanJobStatus.values())
            .filter(ScanJobStatus::isRunningOrHeld).map(Enum::name).toList();

    private static final Pattern SQL_IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    private final ScanJobStoreProperties.Postgres properties;
    private final JdbcTemplate jdbc;
    private final JdbcClient queries;
    private final TransactionTemplate transactions;
    private final TransactionTemplate reconciliationTransactions;
    private final SpringScanJobRows rows;
    private final ScanHistoryStore history;
    private final JobSql sql;

    public PostgresScanJobStore(DataSource dataSource, ScanJobStoreProperties.Postgres properties, ObjectMapper objectMapper) {
        this(dataSource, properties, objectMapper, ScanHistoryLedgerProperties.DEFAULT_TABLE);
    }

    public PostgresScanJobStore(DataSource dataSource, ScanJobStoreProperties.Postgres properties,
                                ObjectMapper objectMapper, String historyTable) {
        this.properties = properties;
        this.sql = new JobSql(properties.getTableName());
        this.jdbc = new JdbcTemplate(dataSource);
        this.queries = JdbcClient.create(jdbc);
        var manager = new DataSourceTransactionManager(dataSource);
        manager.setRollbackOnCommitFailure(true);
        this.transactions = new TransactionTemplate(manager);
        transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        // Repeatable snapshots can predate a wait for the job lock and hide a committed heartbeat.
        this.reconciliationTransactions = new TransactionTemplate(manager, transactions);
        reconciliationTransactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.rows = new SpringScanJobRows(sql.tableName, historyTable, dataSource, objectMapper);
        this.history = rows.historyStore();
    }

    @Override
    public ScanHistoryStore historyStore() {
        return history;
    }

    /** The readiness check selects the same columns that Spring reads for this aggregate. */
    public SelectBuilder.SelectWhere selectMappedColumns(Class<?> aggregateType) {
        return rows.selectMappedColumns(aggregateType);
    }

    @Override
    public <T> Optional<T> tryWithAjaxLifecycleLock(Function<List<ScanJob>, T> action) {
        Objects.requireNonNull(action, "AJAX lifecycle action must not be null");
        try (Connection connection = openAjaxLockSession()) {
            if (!tryAcquireAjaxLifecycleLock(connection)) {
                return Optional.empty();
            }
            try {
                List<ScanJob> snapshot;
                try {
                    snapshot = loadJobs(connection, sql.unfinished);
                } catch (Exception e) {
                    throw new IllegalStateException("Postgres AJAX lifecycle snapshot failed", e);
                }
                return Optional.of(Objects.requireNonNull(action.apply(snapshot),
                        "AJAX lifecycle action must not return null"));
            } finally {
                releaseAjaxLifecycleLock(connection);
            }
        } catch (SQLException e) {
            // Never fall back to an unlocked action, even when ordinary store reads are fail-soft.
            throw new IllegalStateException("Postgres AJAX lifecycle lock failed", e);
        }
    }

    // The callback may borrow from the pool. Physical close also releases the lock if unlock fails.
    private Connection openAjaxLockSession() throws SQLException {
        return hasText(properties.getUsername())
                ? DriverManager.getConnection(properties.getUrl(), properties.getUsername(), properties.getPassword())
                : DriverManager.getConnection(properties.getUrl());
    }

    private boolean tryAcquireAjaxLifecycleLock(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT pg_try_advisory_lock(hashtext(?), ?)")) {
            statement.setString(1, sql.tableName);
            statement.setInt(2, AJAX_LIFECYCLE_LOCK_KEY);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) {
                    throw new SQLException("Postgres AJAX lifecycle lock returned no result");
                }
                return result.getBoolean(1);
            }
        }
    }

    private void releaseAjaxLifecycleLock(Connection connection) {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT pg_advisory_unlock(hashtext(?), ?)")) {
            statement.setString(1, sql.tableName);
            statement.setInt(2, AJAX_LIFECYCLE_LOCK_KEY);
            statement.execute();
        } catch (SQLException e) {
            // Closing this dedicated session below also releases its advisory lock.
            log.warn("Postgres AJAX lifecycle unlock failed; closing its session: {}", e.getMessage());
        }
    }

    @Override
    public ScanJob admitQueuedJob(ScanJob candidate) {
        try {
            return retryTransaction("queued admission", connection -> {
                lockTableForQueueMutation(connection);

                ScanJob existing = loadByIdempotencyKeyForUpdate(connection,
                        candidate.getRequesterId(), candidate.getIdempotencyKey()).orElse(null);
                if (existing != null) {
                    return existing;
                }

                candidate.assignQueuePosition(nextQueuePosition());
                rows.upsert(candidate);
                return candidate;
            });
        } catch (RuntimeException failure) {
            throw new IllegalStateException("Postgres queued scan admission failed", failure);
        }
    }

    @Override
    public void upsertAll(Collection<ScanJob> jobs) {
        if (jobs == null || jobs.isEmpty()) return;
        try {
            inTransaction(connection -> {
                for (ScanJob job : jobs) {
                    if (job != null) rows.upsert(job);
                }
                return null;
            });
        } catch (RuntimeException failure) {
            handleFailure("scan job upsert", failure);
        }
    }

    @Override
    public Optional<ScanJob> load(String jobId) {
        try {
            return rows.findById(jobId);
        } catch (Exception e) {
            handleFailure("scan job load", e);
            return Optional.empty();
        }
    }

    @Override
    public Optional<ScanJob> loadStrict(String jobId) {
        try {
            return rows.findById(jobId);
        } catch (Exception e) {
            throw new IllegalStateException("Cannot read Postgres scan job", e);
        }
    }

    @Override
    public void validateStoredStatuses() {
        try {
            rows.validateStoredStatuses();
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot validate persisted Postgres scan job statuses", e);
        }
    }

    @Override
    public Optional<ScanJob> loadByRequesterAndIdempotencyKey(String requesterId, String idempotencyKey) {
        if (!hasText(requesterId) || !hasText(idempotencyKey)) {
            return Optional.empty();
        }
        try {
            return rows.findByRequesterAndIdempotencyKey(requesterId, idempotencyKey);
        } catch (Exception e) {
            handleFailure("scan job idempotency lookup", e);
            return Optional.empty();
        }
    }

    @Override
    public List<ScanJob> claimRunningJobs(String workerId, Instant now, Instant claimUntil) {
        try {
            return retryTransaction("running-job claim", connection -> {
                lockTableForRowMutation(connection);
                List<ScanJob> claimedJobs = loadClaimableRunningJobs(connection, workerId, now);
                ArrayList<ScanJob> committedClaimedJobs = new ArrayList<>();
                for (ScanJob job : claimedJobs) {
                    job.claim(workerId, now, claimUntil);
                    rows.upsert(job);
                    rows.findById(job.getId()).ifPresent(committedClaimedJobs::add);
                }

                committedClaimedJobs.sort(JOB_ORDER);
                return committedClaimedJobs;
            });
        } catch (RuntimeException failure) {
            handleFailure("running-job claim", failure);
            return List.of();
        }
    }

    @Override
    public List<ScanJob> claimQueuedJobs(
            String workerId,
            Instant now,
            Instant claimUntil,
            int maxConcurrentActiveScans,
            int maxConcurrentSpiderScans
    ) {
        try {
            return retryTransaction("queued-job claim", connection -> {
                lockTableForQueueMutation(connection);

                List<ScanJob> candidates = loadClaimableQueuedJobs(connection, now);
                if (candidates.isEmpty()) return List.of();

                int activeSlotsRemaining = remainingSlots(candidates, ACTIVE_TYPES, maxConcurrentActiveScans, now);
                int spiderSlotsRemaining = remainingSlots(candidates, SPIDER_TYPES, maxConcurrentSpiderScans, now);
                boolean ajaxBusy = spiderSlotsRemaining > 0
                        && candidates.stream().anyMatch(job -> job.getType() == ScanJobType.AJAX_SPIDER)
                        && hasAjaxCapacityInUse(now);

                ArrayList<ScanJob> claimedJobs = new ArrayList<>();
                for (ScanJob job : candidates) {
                    if (activeSlotsRemaining == 0 && spiderSlotsRemaining == 0) break;
                    boolean activeFamily = job.getType().isActiveFamily();
                    if (activeFamily && activeSlotsRemaining <= 0) {
                        continue;
                    }
                    if (!activeFamily && spiderSlotsRemaining <= 0) {
                        continue;
                    }
                    if (job.getType() == ScanJobType.AJAX_SPIDER && ajaxBusy) {
                        continue;
                    }

                    job.claim(workerId, now, claimUntil);
                    rows.upsert(job);
                    rows.findById(job.getId()).ifPresent(claimedJobs::add);

                    if (activeFamily) {
                        activeSlotsRemaining -= 1;
                    } else {
                        spiderSlotsRemaining -= 1;
                    }
                    if (job.getType() == ScanJobType.AJAX_SPIDER) {
                        ajaxBusy = true;
                    }
                }

                return claimedJobs;
            });
        } catch (RuntimeException failure) {
            handleFailure("queued-job claim", failure);
            return List.of();
        }
    }

    @Override
    public int renewClaims(String workerId, Collection<String> jobIds, Instant now, Instant claimUntil) {
        if (jobIds == null || jobIds.isEmpty()) {
            return 0;
        }
        try {
            return retryTransaction("claim renewal", connection -> {
                lockTableForRowMutation(connection);
                int renewedCount = 0;
                for (String jobId : jobIds) {
                    if (!hasText(jobId)) {
                        continue;
                    }
                    ScanJob job = loadByIdForUpdate(connection, jobId).orElse(null);
                    if (job == null
                            || !job.isClaimedBy(workerId)
                            || !job.hasLiveClaim(now)
                            || job.getStatus().isTerminal()) {
                        continue;
                    }
                    job.claim(workerId, now, claimUntil);
                    rows.upsert(job);
                    renewedCount += 1;
                }

                return renewedCount;
            });
        } catch (RuntimeException failure) {
            handleFailure("claim renewal", failure);
            return 0;
        }
    }

    @Override
    public Optional<ScanJob> updateClaimedJob(
            String jobId,
            ScanJobClaimToken claimToken,
            Instant now,
            UnaryOperator<ScanJob> updater
    ) {
        try {
            return retryTransaction("claimed scan-job update", connection -> {
                lockTableForRowMutation(connection);
                ScanJob current = loadByIdForUpdate(connection, jobId).orElse(null);
                if (current == null
                        || claimToken == null
                        || !claimToken.matches(current)
                        || !current.hasLiveClaim(now)) {
                    return Optional.empty();
                }

                ScanJob updated = Objects.requireNonNull(updater.apply(current),
                        "Claimed scan job updater must not return null");
                normalizeQueuePositionTransition(updated);
                rows.upsert(updated);
                return Optional.of(updated);
            });
        } catch (RuntimeException failure) {
            handleFailure("claimed scan-job update", failure);
            return Optional.empty();
        }
    }

    @Override
    public List<ScanJob> list() {
        try {
            return rows.findAll();
        } catch (Exception e) {
            handleFailure("scan job list", e);
            return List.of();
        }
    }

    @Override
    public List<ScanJob> listUnfinished() {
        try {
            return rows.findUnfinished();
        } catch (Exception e) {
            throw new IllegalStateException("Cannot read unfinished Postgres scan jobs", e);
        }
    }

    @Override
    public long countByStatus(ScanJobStatus status) {
        try {
            return rows.countByStatus(status);
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot count Postgres scan jobs", e);
        }
    }

    @Override
    public List<ScanJob> updateUnfinished(UnaryOperator<List<ScanJob>> updater) {
        return withQueueMutation(connection -> {
            rows.updateUnfinished(loadJobs(connection, sql.unfinishedForUpdate), updater);
            return rows.findUnfinished();
        });
    }

    @Override
    public List<ScanJob> updateAndGet(UnaryOperator<List<ScanJob>> updater) {
        return withQueueMutation(connection -> {
            List<ScanJob> updated = Objects.requireNonNull(updater.apply(loadJobs(connection, sql.allForUpdate)),
                    "Scan job updater must not return null");
            List<ScanJob> committed = normalizeForCommit(updated);
            for (ScanJob job : committed) rows.upsert(job);
            return committed;
        });
    }

    private List<ScanJob> withQueueMutation(ConnectionCallback<List<ScanJob>> mutation) {
        try {
            return retryTransaction("scan job transactional update", connection -> {
                // Lock queue membership before reading rows so concurrent admission cannot be overwritten.
                lockTableForQueueMutation(connection);
                return mutation.doInConnection(connection);
            });
        } catch (RuntimeException failure) {
            throw new IllegalStateException("Postgres scan job transactional update failed; no mutation was acknowledged", failure);
        }
    }

    private <T> T inTransaction(ConnectionCallback<T> mutation) {
        return transactions.execute(status -> jdbc.execute(mutation));
    }

    private <T> T retryTransaction(String operation, ConnectionCallback<T> mutation) {
        for (int attempt = 1; ; attempt++) {
            var outcome = new RollbackConfirmation();
            try {
                return inTransaction(connection -> {
                    TransactionSynchronizationManager.registerSynchronization(outcome);
                    return mutation.doInConnection(connection);
                });
            } catch (RuntimeException failure) {
                String state = extractSqlState(failure);
                if (!outcome.rolledBack || attempt >= MAX_TRANSACTION_RETRIES || !isRetryableState(state)) {
                    throw failure;
                }
                log.info("Retrying Postgres {} after SQL state {} (attempt {}/{})",
                        operation, state, attempt, MAX_TRANSACTION_RETRIES);
            }
        }
    }

    // A failed commit followed by a failed rollback can carry a retryable SQL state with an unknown outcome.
    private static final class RollbackConfirmation implements TransactionSynchronization {
        private boolean rolledBack;

        @Override
        public void afterCompletion(int status) {
            rolledBack = status == STATUS_ROLLED_BACK;
        }
    }

    static List<ScanJob> normalizeForCommit(List<ScanJob> jobs) {
        ArrayList<ScanJob> committedJobs = new ArrayList<>();
        if (jobs != null) {
            for (ScanJob job : jobs) {
                if (job != null) {
                    committedJobs.add(job);
                }
            }
        }
        committedJobs.sort(JOB_ORDER);
        return committedJobs;
    }

    private List<ScanJob> loadJobs(Connection connection, String query, String... arguments)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(query)) {
            for (int i = 0; i < arguments.length; i++) statement.setString(i + 1, arguments[i]);
            List<ScanJob> jobs = rows.query(statement);
            jobs.sort(JOB_ORDER);
            return jobs;
        }
    }

    private Optional<ScanJob> loadByIdempotencyKeyForUpdate(
            Connection connection, String requesterId, String idempotencyKey
    ) throws SQLException {
        if (!hasText(requesterId) || !hasText(idempotencyKey)) return Optional.empty();
        return loadJobs(connection, sql.byIdempotencyKeyForUpdate, requesterId, idempotencyKey).stream().findFirst();
    }

    private Optional<ScanJob> loadByIdForUpdate(Connection connection, String jobId) throws SQLException {
        return loadJobs(connection, sql.byIdForUpdate, jobId).stream().findFirst();
    }

    private int nextQueuePosition() {
        int highest = queries.sql(sql.highestQueuePosition)
                .param("queued", ScanJobStatus.QUEUED.name()).query(Integer.class).optional().orElse(0);
        return Math.max(highest, 0) + 1;
    }

    private void lockTableForRowMutation(Connection connection) throws SQLException {
        // Reserve the write lock before locking rows. Otherwise a queue/receipt transaction can
        // take SHARE ROW EXCLUSIVE between our SELECT and UPSERT and wait on a row we already own.
        // ROW EXCLUSIVE remains compatible with other row writers working on unrelated jobs.
        try (PreparedStatement statement = connection.prepareStatement(sql.rowMutationLock)) {
            statement.execute();
        }
    }

    private void lockTableForQueueMutation(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql.queueMutationLock)) {
            statement.execute();
        }
    }

    private List<ScanJob> loadClaimableRunningJobs(Connection connection, String workerId, Instant now) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql.claimableRunning)) {
            statement.setString(1, ScanJobStatus.RUNNING.name());
            statement.setString(2, workerId);
            statement.setTimestamp(3, Timestamp.from(now));
            List<ScanJob> jobs = rows.query(statement);
            jobs.sort(JOB_ORDER);
            return jobs;
        }
    }

    private List<ScanJob> loadClaimableQueuedJobs(Connection connection, Instant now) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql.claimableQueued)) {
            statement.setString(1, ScanJobStatus.QUEUED.name());
            statement.setTimestamp(2, Timestamp.from(now));
            statement.setTimestamp(3, Timestamp.from(now));
            List<ScanJob> jobs = rows.query(statement);
            jobs.sort(Comparator
                    .comparingInt((ScanJob job) -> job.getQueuePosition() > 0 ? job.getQueuePosition() : Integer.MAX_VALUE)
                    .thenComparing(ScanJob::getCreatedAt)
                    .thenComparing(ScanJob::getId));
            return jobs;
        }
    }

    private int remainingSlots(List<ScanJob> candidates, List<String> family, int limit, Instant now) {
        if (limit <= 0 || candidates.stream().noneMatch(job -> family.contains(job.getType().name()))) {
            return 0;
        }
        int occupied = queries.sql(sql.occupiedSlots)
                .param("family", family).param("occupied", RUNNING_OR_HELD)
                .param("queued", ScanJobStatus.QUEUED.name()).param("now", Timestamp.from(now), Types.TIMESTAMP)
                .query(Integer.class).optional().orElse(0);
        return Math.max(0, limit - occupied);
    }

    private boolean hasAjaxCapacityInUse(Instant now) {
        return queries.sql(sql.ajaxCapacity)
                .param("ajax", ScanJobType.AJAX_SPIDER.name())
                .param("queued", ScanJobStatus.QUEUED.name()).param("now", Timestamp.from(now), Types.TIMESTAMP)
                .query(Integer.class).optional().isPresent();
    }

    private void normalizeQueuePositionTransition(ScanJob job) {
        if (job.getStatus() != ScanJobStatus.QUEUED) {
            job.assignQueuePosition(0);
            return;
        }
        if (job.getQueuePosition() <= 0) {
            job.assignQueuePosition(nextQueuePosition());
        }
    }

    private static final class CallbackFailure extends RuntimeException {
        private final RuntimeException original;

        private CallbackFailure(RuntimeException original) {
            super(original);
            this.original = original;
        }
    }

    @Override
    public Optional<ScanJob> updateLaunchAttempt(String jobId, String attemptId, long resolutionVersion,
                                                 UnaryOperator<ScanJob> updater) {
        return mutateLaunchAttempt(transactions, jobId, attemptId, resolutionVersion,
                job -> Optional.of(updater.apply(job)));
    }

    @Override
    public Optional<ScanJob> reconcileLaunchAttempt(String jobId, String attemptId, long resolutionVersion,
                                                    ReceiptReconciliation reconciliation) {
        if (TransactionSynchronizationManager.hasResource(jdbc.getDataSource())) {
            throw new IllegalStateException("Reconcile the held receipt outside an existing queue transaction");
        }
        return mutateLaunchAttempt(reconciliationTransactions, jobId, attemptId, resolutionVersion,
                job -> reconciliation.apply(job) ? Optional.of(job) : Optional.empty());
    }

    private Optional<ScanJob> mutateLaunchAttempt(TransactionTemplate transaction, String jobId, String attemptId,
                                                  long resolutionVersion, Function<ScanJob, Optional<ScanJob>> updater) {
        // Start receipts can straddle an engine side effect. Never replay this callback.
        try {
            ConnectionCallback<Optional<ScanJob>> mutation = connection -> {
                lockTableForQueueMutation(connection);
                ScanJob current = loadByIdForUpdate(connection, jobId).orElse(null);
                ScanJob.LaunchAttempt launch = current == null ? null : current.getLaunchAttempt();
                if (launch == null || !launch.id().equals(attemptId)
                        || launch.resolutionVersion() != resolutionVersion) {
                    return Optional.empty();
                }
                Optional<ScanJob> updated;
                try {
                    updated = Objects.requireNonNull(updater.apply(current));
                } catch (RuntimeException callbackFailure) {
                    throw new CallbackFailure(callbackFailure);
                }
                if (updated.isPresent()) {
                    normalizeQueuePositionTransition(updated.get());
                    rows.upsert(updated.get());
                }
                return updated;
            };
            return transaction.execute(status -> jdbc.execute(mutation));
        } catch (CallbackFailure callbackFailure) {
            throw callbackFailure.original;
        } catch (RuntimeException failure) {
            throw new IllegalStateException("Postgres launch-receipt update failed; ownership remains unresolved", failure);
        }
    }

    @Override
    public Optional<ScanJob> updateObservedCrawlStop(ScanJob expected, Consumer<ScanJob> update) {
        // Only the reservation, final receipt validation and acknowledgement use this
        // lock. Never invoke ZAP in the transaction or replay the callback.
        return inTransaction(connection -> {
            lockTableForRowMutation(connection);
            ScanJob job = loadByIdForUpdate(connection, expected.getId()).orElse(null);
            if (job == null || !job.matchesPendingCrawlStop(expected)) return Optional.empty();
            update.accept(job);
            if (job.getStatus() != expected.getStatus()) {
                throw new IllegalStateException("A stop delivery cannot release capacity or transfer ownership");
            }
            rows.upsert(job);
            return Optional.of(job);
        });
    }

    @Override
    public Map<String, ScanEngineObservation> loadTerminalObservations(Collection<ScanJob> jobs) {
        Map<String, ScanJob> byId = new HashMap<>();
        List<Object[]> origins = new ArrayList<>();
        for (ScanJob job : jobs) {
            if (!job.hasObservationRun()) continue;
            if (job.getStatus() != ScanJobStatus.SUCCEEDED && job.getStatus() != ScanJobStatus.STOPPED
                    && !(job.getStatus() == ScanJobStatus.RUNNING && !job.isCancellationRequested())
                    && !job.isReconcilableHold()) continue;
            var origin = job.getLaunchAttempt().acceptanceOrigin();
            byId.put(job.getId(), job);
            origins.add(new Object[]{job.getId(), origin.instanceId().toString(), origin.sessionId().toString(),
                    origin.observationRunId().toString()});
        }
        if (origins.isEmpty()) return Map.of();
        // Check the authorized receipts, current control rows and RLS visibility in one snapshot.
        // A hidden observation must never silently turn a stopped run back into a success.
        return queries.sql(sql.terminalObservations).param("origins", origins).query(rs -> {
            Map<String, ScanEngineObservation> matches = new HashMap<>();
            while (rs.next()) {
                if (!rs.getBoolean("can_read")) {
                    throw new IllegalStateException("Cannot verify observation access for scan history");
                }
                var job = byId.get(rs.getString("job_id"));
                boolean observed = rs.getString("observation_run_id") != null;
                if (!job.getStatus().name().equals(rs.getString("status"))
                        || (observed && !readInstant(rs, "updated_at").equals(job.getUpdatedAt()))) {
                    throw new IllegalStateException("Scan job changed during history lookup. Retry the request.");
                }
                if (!observed) continue;
                var sample = mapEngineObservation(rs);
                if (sample.matches(job)) matches.put(job.getId(), sample);
            }
            return matches;
        });
    }

    @Override
    public Optional<ScanEngineObservation> loadEngineObservationStrict(ScanJob job) {
        if (job == null || !job.hasObservationRun()) return Optional.empty();
        return Optional.ofNullable(readVisibleObservation(job).sample())
                .filter(observation -> observation.matches(job));
    }

    @Override
    public ObservationRead readForReconciliation(ScanJob job) {
        try {
            var read = readVisibleObservation(job);
            if (read.sample() != null && !read.sample().matches(job)) {
                throw new IllegalStateException("Companion observation does not match the held job");
            }
            return read;
        } catch (DataAccessException | IllegalArgumentException failure) {
            throw new IllegalStateException("Cannot read the held job's companion observation", failure);
        }
    }

    private ObservationRead readVisibleObservation(ScanJob job) {
        ScanJob.AcceptanceOrigin origin = job.getLaunchAttempt().acceptanceOrigin();
        return queries.sql(OBSERVATION_WITH_ACCESS)
                .param("instanceId", origin.instanceId().toString())
                .param("sessionId", origin.sessionId().toString())
                .param("runId", origin.observationRunId().toString())
                .query((rs, rowNum) -> {
                    if (!rs.getBoolean("can_read")) {
                        throw new IllegalStateException("Cannot verify observation access for the scan job");
                    }
                    ScanEngineObservation sample = rs.getString("observation_run_id") == null
                            ? null : mapEngineObservation(rs);
                    return new ObservationRead(sample, readInstant(rs, "read_at"));
                }).single();
    }

    @Override
    public boolean consumeObservationProbe(UUID instanceId, UUID sessionId, UUID challenge) {
        // An old schema earlier in search_path must not borrow another installation's function.
        return Boolean.TRUE.equals(jdbc.query("""
                SELECT mcp_zap_consume_observation_probe(?, ?, ?, ?::regclass)
                FROM pg_catalog.pg_proc p
                JOIN pg_catalog.pg_class t ON t.relnamespace = p.pronamespace
                WHERE p.oid = 'mcp_zap_consume_observation_probe(text,text,text,regclass)'::regprocedure
                  AND t.oid = 'scan_engine_observations'::regclass
                """, statement -> {
            statement.setQueryTimeout(2);
            statement.setString(1, instanceId.toString());
            statement.setString(2, sessionId.toString());
            statement.setString(3, challenge.toString());
            statement.setString(4, sql.tableName);
        }, result -> result.next() && result.getBoolean(1) && !result.next()));
    }

    @Override
    public Optional<ScanEngineObservation> loadEngineObservation(ScanJob job) {
        try {
            return loadEngineObservationStrict(job);
        } catch (Exception e) {
            if (job.getStatus() == ScanJobStatus.SUCCEEDED) {
                // A failed read cannot certify a historical result or authorize a report export.
                throw new IllegalStateException("Unable to verify the recorded scan outcome", e);
            }
            log.warn("Failed to load engine observation for job {} (continuing with control-plane status only): {}",
                    job.getId(), e.getMessage());
            return Optional.empty();
        }
    }

    private static ScanEngineObservation mapEngineObservation(ResultSet rs) throws SQLException {
        UUID instanceId = parseCanonicalUuid(rs.getString("instance_id"));
        UUID sessionId = parseCanonicalUuid(rs.getString("session_id"));
        UUID runId = parseCanonicalUuid(rs.getString("observation_run_id"));
        String component = rs.getString("component");
        String nativeScanId = rs.getString("native_scan_id");
        ScanEngineObservation.EngineState state = ScanEngineObservation.EngineState.valueOf(rs.getString("engine_state"));
        int rawProgress = rs.getInt("progress_percent");
        Integer progress = rs.wasNull() ? null : rawProgress;
        int rawActivity = rs.getInt("activity_count");
        Integer activity = rs.wasNull() ? null : rawActivity;
        long observedSeq = rs.getLong("observed_seq");
        Instant sourceObservedAt = readInstant(rs, "source_observed_at");
        Instant dbRecordedAt = readInstant(rs, "db_recorded_at");
        String recordedByRole = rs.getString("recorded_by_role");
        return new ScanEngineObservation(
                instanceId, sessionId, runId, component, nativeScanId,
                state, progress, activity, observedSeq, sourceObservedAt, dbRecordedAt, recordedByRole
        );
    }

    private static UUID parseCanonicalUuid(String raw) {
        UUID parsed = UUID.fromString(raw);
        if (!parsed.toString().equals(raw)) {
            throw new IllegalArgumentException("Non-canonical UUID in engine observation");
        }
        return parsed;
    }

    private static Instant readInstant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime odt = rs.getObject(column, OffsetDateTime.class);
        if (odt != null) {
            return odt.toInstant();
        }
        Timestamp ts = rs.getTimestamp(column);
        if (ts == null) {
            throw new SQLException("Missing timestamp column " + column);
        }
        return ts.toInstant();
    }

    @Override
    public List<ScanJob> listStrict() {
        try {
            return rows.findAll();
        } catch (Exception e) {
            throw new IllegalStateException("Postgres safety snapshot failed", e);
        }
    }

    // JDBC placeholders bind values, not identifiers. Resolve the configured table exactly once,
    // using the same lower-case name as SpringScanJobRows and the advisory lock.
    private static final class JobSql {
        private final String tableName;
        private final String unfinished;
        private final String unfinishedForUpdate;
        private final String allForUpdate;
        private final String byIdForUpdate;
        private final String byIdempotencyKeyForUpdate;
        private final String highestQueuePosition;
        private final String rowMutationLock;
        private final String queueMutationLock;
        private final String claimableRunning;
        private final String claimableQueued;
        private final String occupiedSlots;
        private final String ajaxCapacity;
        private final String terminalObservations;

        private JobSql(String configuredTableName) {
            String value = configuredTableName == null ? "" : configuredTableName.trim();
            if (!SQL_IDENTIFIER.matcher(value).matches()) {
                throw new IllegalArgumentException(
                        "Invalid scan job table-name '" + configuredTableName + "'. Allowed pattern: [A-Za-z_][A-Za-z0-9_]*"
                );
            }
            tableName = value.toLowerCase(Locale.ROOT);
            String table = SqlIdentifier.quoted(tableName).toSql(JdbcPostgresDialect.INSTANCE.getIdentifierProcessing());
            String select = "SELECT * FROM " + table;
            String order = " ORDER BY created_at, job_id";
            unfinished = select + WHERE_UNFINISHED + order;
            unfinishedForUpdate = unfinished + " FOR UPDATE";
            allForUpdate = select + order + " FOR UPDATE";
            byIdForUpdate = select + " WHERE job_id = ?" + order + " FOR UPDATE";
            byIdempotencyKeyForUpdate = select + " WHERE requester_id = ? AND idempotency_key = ?" + order + " FOR UPDATE";
            highestQueuePosition = "SELECT queue_position FROM " + table
                    + " WHERE status = :queued ORDER BY queue_position DESC NULLS LAST LIMIT 1 FOR UPDATE";
            rowMutationLock = "LOCK TABLE " + table + " IN ROW EXCLUSIVE MODE";
            queueMutationLock = "LOCK TABLE " + table + " IN SHARE ROW EXCLUSIVE MODE";
            claimableRunning = select + " WHERE status = ? AND zap_scan_id IS NOT NULL "
                    + "AND (claim_owner_id = ? OR claim_owner_id IS NULL OR claim_expires_at <= ?) "
                    + "ORDER BY COALESCE(started_at, created_at), job_id FOR UPDATE SKIP LOCKED";
            claimableQueued = select + " WHERE status = ? AND cancel_requested_at IS NULL "
                    + "AND (next_attempt_at IS NULL OR next_attempt_at <= ?) "
                    + "AND (claim_owner_id IS NULL OR claim_expires_at <= ?) "
                    + "ORDER BY CASE WHEN queue_position IS NULL OR queue_position <= 0 THEN 2147483647 ELSE queue_position END, "
                    + "created_at, job_id FOR UPDATE SKIP LOCKED";
            occupiedSlots = "SELECT COUNT(*) FROM " + table + " WHERE job_type IN (:family)"
                    + " AND (status IN (:occupied) OR (status = :queued AND claim_owner_id IS NOT NULL"
                    + " AND claim_expires_at > :now))";
            // Keep the live statuses visible to PostgreSQL even when it reuses a generic query plan.
            ajaxCapacity = "SELECT 1 FROM " + table + WHERE_UNFINISHED
                    + " AND job_type = :ajax AND (status <> :queued OR cancel_requested_at IS NOT NULL"
                    + " OR (claim_owner_id IS NOT NULL AND claim_expires_at > :now)) LIMIT 1";
            terminalObservations = """
                    WITH requested(job_id, instance_id, session_id, observation_run_id) AS (VALUES :origins)
                    SELECT requested.job_id, control.status, control.updated_at, sample.*,
                           NOT row_security_active('scan_engine_observations')
                               OR mcp_zap_observation_can_read(requested.instance_id) AS can_read
                    FROM requested
                    LEFT JOIN %s control ON control.job_id = requested.job_id
                    LEFT JOIN scan_engine_observations sample
                      ON sample.instance_id = requested.instance_id AND sample.session_id = requested.session_id
                     AND sample.observation_run_id = requested.observation_run_id
                     AND sample.engine_state = 'STOPPED_OUTCOME_UNKNOWN'
                    """.formatted(table);
        }
    }

    private void handleFailure(String operation, Exception e) {
        if (properties.isFailFast()) {
            throw new IllegalStateException("Postgres " + operation + " failed", e);
        }
        log.warn("Postgres {} failed (continuing without durable scan-job sync): {}", operation, e.getMessage());
    }

    private static boolean isRetryableState(String sqlState) {
        return UNIQUE_VIOLATION_SQLSTATE.equals(sqlState)
                || SERIALIZATION_FAILURE_SQLSTATE.equals(sqlState)
                || DEADLOCK_SQLSTATE.equals(sqlState);
    }

    private String extractSqlState(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof SQLException sqlException) {
                return sqlException.getSQLState();
            }
            current = current.getCause();
        }
        return null;
    }

    private boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }
}
