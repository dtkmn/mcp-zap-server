package mcp.server.zap.core.service.jobstore;

import io.arconia.data.jdbc.sqlite.dialect.JdbcSqliteDialect;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import mcp.server.zap.core.gateway.TargetDescriptor;
import mcp.server.zap.core.history.JdbcScanHistoryStore;
import mcp.server.zap.core.history.ScanHistoryEntry;
import mcp.server.zap.core.history.ScanHistoryStore;
import mcp.server.zap.core.model.ScanJob;
import mcp.server.zap.core.model.ScanJobStatus;
import org.springframework.data.domain.Sort;
import org.springframework.data.jdbc.core.JdbcAggregateTemplate;
import org.springframework.data.jdbc.core.convert.DataAccessStrategy;
import org.springframework.data.jdbc.core.convert.EntityRowMapper;
import org.springframework.data.jdbc.core.convert.JdbcConverter;
import org.springframework.data.jdbc.core.convert.SqlGeneratorSource;
import org.springframework.data.jdbc.core.dialect.JdbcDialect;
import org.springframework.data.jdbc.core.dialect.JdbcPostgresDialect;
import org.springframework.data.jdbc.repository.config.DefaultQueryMappingConfiguration;
import org.springframework.data.jdbc.repository.config.JdbcConfiguration;
import org.springframework.data.relational.RelationalManagedTypes;
import org.springframework.data.relational.core.mapping.NamingStrategy;
import org.springframework.data.relational.core.mapping.RelationalPersistentEntity;
import org.springframework.data.relational.core.mapping.RelationalPersistentProperty;
import org.springframework.data.relational.core.query.Criteria;
import org.springframework.data.relational.core.query.Query;
import org.springframework.data.relational.core.sql.SelectBuilder;
import org.springframework.data.relational.core.sql.Table;
import org.springframework.jdbc.core.JdbcOperations;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import tools.jackson.databind.ObjectMapper;

/**
 * Maps one {@link ScanJob} to one database row for both {@link SqliteScanJobStore} and
 * {@link PostgresScanJobStore}. Both stores use the same Spring Data JDBC mapping to read
 * and write jobs, including when a store supplies its own query to lock or select rows.
 * The history ledger uses the same mapping context and connection. The calling store controls the transaction and its locks.
 */
final class SpringScanJobRows {
    private static final List<ScanJobStatus> UNFINISHED = Arrays.stream(ScanJobStatus.values())
            .filter(status -> !status.isTerminal()).toList();
    static final String WHERE_UNFINISHED = UNFINISHED.stream().map(status -> "'" + status.name() + "'")
            .collect(Collectors.joining(", ", " WHERE status IN (", ")"));
    private static final Set<String> KNOWN = Arrays.stream(ScanJobStatus.values()).map(Enum::name).collect(Collectors.toSet());
    private static final Sort ORDER = Sort.by("createdAt", "id");
    static final Comparator<ScanJob> JOB_ORDER =
            Comparator.comparing(ScanJob::getCreatedAt).thenComparing(ScanJob::getId);

    private final boolean sqlite;
    private final String table;
    private final JdbcOperations jdbc;
    private final RelationalPersistentEntity<ScanJob> entity;
    private final EntityRowMapper<ScanJob> mapper;
    private final JdbcAggregateTemplate template;
    private final RowMapper<ScanHistoryEntry> historyMapper;
    private final DataAccessStrategy historyWrites;
    private final JdbcConverter converter;
    private final List<RelationalPersistentProperty> state = new ArrayList<>();
    private final List<RelationalPersistentProperty> columns = new ArrayList<>();
    private final String sqliteUpsert;

    SpringScanJobRows(String tableName, String historyTable, DataSource source, JdbcDialect dialect,
                      ObjectMapper objectMapper) {
        table = tableName.toLowerCase(Locale.ROOT);
        String ledgerTable = JdbcScanHistoryStore.normalizeTableName(historyTable);
        sqlite = dialect instanceof JdbcSqliteDialect;
        var operations = new NamedParameterJdbcTemplate(source);
        jdbc = operations.getJdbcOperations();
        var conversions = JdbcConfiguration.createCustomConversions(dialect, ScanJobColumnTypes.converters(sqlite, objectMapper));
        var types = RelationalManagedTypes.from(ScanJob.class, ScanHistoryEntry.class);
        var context = JdbcConfiguration.createMappingContext(types, conversions,
                new NamingStrategy() {
                    @Override
                    public String getTableName(Class<?> type) {
                        return type == ScanHistoryEntry.class ? ledgerTable : table;
                    }

                    @Override
                    public String getColumnName(RelationalPersistentProperty property) {
                        if (property.getOwner().getType() == TargetDescriptor.class && property.getName().equals("baseUrl")) {
                            return "url"; // The embedded target lives in target_url.
                        }
                        return NamingStrategy.super.getColumnName(property);
                    }
                });
        context.initialize();
        converter = JdbcConfiguration.createConverter(context, operations, (identifier, path) -> {
            throw new IllegalStateException("ScanJob is a single-row aggregate");
        }, conversions, dialect);
        historyMapper = JdbcScanHistoryStore.rowMapper(converter, sqlite);
        var rowMappers = new DefaultQueryMappingConfiguration().registerRowMapper(ScanHistoryEntry.class, historyMapper);
        var strategy = JdbcConfiguration.createDataAccessStrategy(operations, converter, rowMappers, dialect);
        template = new JdbcAggregateTemplate(converter, strategy);
        // SQLite supports PostgreSQL's ON CONFLICT syntax. Use that renderer only for history upserts,
        // retaining SQLite's converter, bound parameter types and data source.
        historyWrites = sqlite
                ? JdbcConfiguration.createDataAccessStrategy(operations, converter, null, JdbcPostgresDialect.INSTANCE)
                : strategy;
        @SuppressWarnings("unchecked")
        var mapped = (RelationalPersistentEntity<ScanJob>) context.getRequiredPersistentEntity(ScanJob.class);
        entity = mapped;
        mapper = new EntityRowMapper<>(entity, converter);
        for (var property : entity) {
            columns.add(property);
            if (!property.getName().equals("updatedAt")) state.add(property);
        }
        sqliteUpsert = sqlite ? sqliteUpsertSql() : null;
    }

    ScanHistoryStore historyStore(JdbcScanHistoryStore.Connections connections) {
        return new JdbcScanHistoryStore(connections, historyWrites, sqlite, template, historyMapper,
                (row, index) -> validated(mapper.mapRow(row, index)));
    }

    SelectBuilder.SelectWhere selectMappedColumns(Class<?> aggregateType) {
        var mapped = converter.getMappingContext().getRequiredPersistentEntity(aggregateType);
        var generators = new SqlGeneratorSource(converter, template.getDataAccessStrategy().getDialect());
        return generators.getSqlGenerator(aggregateType).createSelectBuilder(Table.create(mapped.getTableName()), path -> false);
    }

    private String sqliteUpsertSql() {
        var names = columns.stream().map(property -> property.getColumnName().getReference()).toList();
        String id = entity.getRequiredIdProperty().getColumnName().getReference();
        var writable = names.stream().filter(name -> !name.equals(id)).toList();
        var compared = writable.stream().filter(name -> !name.equals("updated_at")).toList();
        String placeholders = String.join(", ", Collections.nCopies(names.size(), "?"));
        String assignments = writable.stream().map(name -> name + " = excluded." + name)
                .collect(Collectors.joining(", "));
        String incoming = compared.stream().map(name -> "excluded." + name).collect(Collectors.joining(", "));
        return "INSERT INTO " + table + " (" + String.join(", ", names) + ") VALUES (" + placeholders + ")"
                + " ON CONFLICT (" + id + ") DO UPDATE SET " + assignments
                + " WHERE (" + String.join(", ", compared) + ") IS DISTINCT FROM (" + incoming + ")";
    }

    /** Preserve the JDBC driver's failure for the store's retry and error handling. */
    private static <T> T executeSql(Supplier<T> work) throws SQLException {
        try {
            return work.get();
        } catch (RuntimeException failure) {
            for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
                if (cause instanceof SQLException sql) throw sql;
            }
            throw failure;
        }
    }

    private static ScanJob validated(ScanJob job) {
        job.validateAfterLoad();
        return job;
    }

    Optional<ScanJob> findById(String id) throws SQLException {
        if (id == null) return Optional.empty();
        ScanJob job = executeSql(() -> template.findById(id, ScanJob.class));
        return Optional.ofNullable(job).map(SpringScanJobRows::validated);
    }

    Optional<ScanJob> findByRequesterAndIdempotencyKey(String requester, String key) throws SQLException {
        var query = Query.query(Criteria.where("requesterId").is(requester).and("idempotencyKey").is(key));
        return executeSql(() -> template.findOne(query, ScanJob.class)).map(SpringScanJobRows::validated);
    }

    List<ScanJob> findUnfinished() throws SQLException {
        return findJobs(Query.query(Criteria.where("status").in(UNFINISHED)));
    }

    List<ScanJob> findAll() throws SQLException {
        return findJobs(Query.empty());
    }

    private List<ScanJob> findJobs(Query query) throws SQLException {
        Query ordered = sqlite ? query.sort(ORDER) : query;
        var result = new ArrayList<>(executeSql(() -> template.findAll(ordered, ScanJob.class)));
        result.forEach(ScanJob::validateAfterLoad);
        // Preserve PostgreSQL's Java tie-breaker across database collations.
        if (!sqlite) result.sort(JOB_ORDER);
        return result;
    }

    List<ScanJob> query(PreparedStatement statement) throws SQLException {
        var jobs = new ArrayList<ScanJob>();
        try (ResultSet result = statement.executeQuery()) {
            while (result.next()) jobs.add(validated(mapper.mapRow(result, jobs.size())));
        }
        return jobs;
    }

    void insert(ScanJob job) throws SQLException {
        job.touchStoredTimestamp();
        executeSql(() -> template.insert(job));
    }

    void upsert(ScanJob job) throws SQLException {
        job.touchStoredTimestamp();
        if (!sqlite) {
            executeSql(() -> template.upsert(job));
            return;
        }
        // The published SQLite dialect does not implement upsert. Preserve atomic insert/update and unchanged timestamps.
        executeSql(() -> jdbc.update(sqliteUpsert, statement -> {
            var accessor = entity.getPropertyAccessor(job);
            for (int index = 0; index < columns.size(); index++) {
                var property = columns.get(index);
                var value = converter.writeJdbcValue(accessor.getProperty(property),
                        converter.getColumnType(property), converter.getTargetSqlType(property));
                statement.setObject(index + 1, value.getValue());
            }
        }));
    }

    private List<Object> snapshot(ScanJob job) {
        var accessor = entity.getPropertyAccessor(job);
        return state.stream().map(accessor::getProperty).toList();
    }

    /**
     * The updater can change jobs in place, so capture their stored values before calling it.
     * Write back only jobs whose state changed, leaving finished history outside this update.
     */
    void updateUnfinished(List<ScanJob> jobs, UnaryOperator<List<ScanJob>> updater) throws SQLException {
        var before = new HashMap<String, List<Object>>();
        for (ScanJob job : jobs) before.put(job.getId(), snapshot(job));
        for (ScanJob job : Objects.requireNonNull(updater.apply(jobs))) {
            var prior = before.remove(job.getId());
            if (prior == null) throw new IllegalArgumentException("Expected a single update to an existing unfinished job");
            if (!prior.equals(snapshot(job))) upsert(job);
        }
    }

    void validateStoredStatuses() throws SQLException {
        var statuses = executeSql(() -> jdbc.queryForList("SELECT DISTINCT status FROM " + table, String.class));
        if (!KNOWN.containsAll(statuses)) {
            throw new IllegalStateException("Unsupported persisted scan job status; queue recovery refused");
        }
    }

    long countByStatus(ScanJobStatus status) throws SQLException {
        return executeSql(() -> template.count(Query.query(Criteria.where("status").is(status)), ScanJob.class));
    }
}
