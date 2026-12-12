package mcp.server.zap.core.history;

import mcp.server.zap.core.gateway.TargetDescriptor;
import org.springframework.data.core.TypeInformation;
import org.springframework.data.jdbc.core.JdbcAggregateTemplate;
import org.springframework.data.jdbc.core.convert.DataAccessStrategy;
import org.springframework.data.jdbc.core.convert.Identifier;
import org.springframework.data.jdbc.core.convert.JdbcConverter;
import org.springframework.data.jdbc.core.convert.QueryMapper;
import org.springframework.data.relational.core.dialect.RenderContextFactory;
import org.springframework.data.relational.core.mapping.RelationalPersistentEntity;
import org.springframework.data.relational.core.query.Criteria;
import org.springframework.data.relational.core.sql.BindMarker;
import org.springframework.data.relational.core.sql.Condition;
import org.springframework.data.relational.core.sql.Conditions;
import org.springframework.data.relational.core.sql.Delete;
import org.springframework.data.relational.core.sql.Expressions;
import org.springframework.data.relational.core.sql.Functions;
import org.springframework.data.relational.core.sql.OrderByField;
import org.springframework.data.relational.core.sql.SQL;
import org.springframework.data.relational.core.sql.Select;
import org.springframework.data.relational.core.sql.SimpleFunction;
import org.springframework.data.relational.core.sql.Table;
import org.springframework.data.relational.core.sql.render.SqlRenderer;
import org.springframework.data.relational.domain.RowDocument;
import org.springframework.jdbc.core.ColumnMapRowMapper;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.sqlite.Function;

import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/** Shares history queries and row mapping across PostgreSQL and SQLite. */
public final class JdbcScanHistoryStore implements ScanHistoryStore {
    private static final Pattern SQL_IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    @FunctionalInterface
    public interface Connections {
        <T> T execute(ConnectionCallback<T> operation) throws SQLException;
    }

    private final Connections connections;
    private final DataAccessStrategy historyWrites;
    private final RelationalPersistentEntity<?> historyEntity;
    private final QueryMapper queryMapper;
    private final Table table;
    private final SqlRenderer sqlRenderer;
    private final boolean sqlite;
    private final JdbcAggregateTemplate template;
    private final RowMapper<ScanHistoryEntry> rowMapper;

    public JdbcScanHistoryStore(Connections connections, DataAccessStrategy historyWrites, boolean sqlite,
                                JdbcAggregateTemplate template, RowMapper<ScanHistoryEntry> rowMapper) {
        this.connections = connections;
        this.historyWrites = historyWrites;
        var converter = template.getConverter();
        this.historyEntity = converter.getMappingContext().getRequiredPersistentEntity(ScanHistoryEntry.class);
        this.queryMapper = new QueryMapper(converter);
        this.table = Table.create(historyEntity.getTableName());
        var dialect = template.getDataAccessStrategy().getDialect();
        this.sqlRenderer = SqlRenderer.create(new RenderContextFactory(dialect).createRenderContext());
        this.sqlite = sqlite;
        this.template = template;
        this.rowMapper = rowMapper;
        if (sqlite) registerSqliteTargetSearch();
    }

    private void registerSqliteTargetSearch() {
        execute("initialize target search", connection -> {
            // SQLite lower() folds only ASCII. Match the ledger's Unicode substring filter before SQL LIMIT.
            Function.create(connection, "history_lower", new Function() {
                @Override
                protected void xFunc() throws SQLException {
                    result(value_text(0).toLowerCase(Locale.ROOT));
                }
            }, 1, Function.FLAG_DETERMINISTIC);
            return null;
        });
    }

    @Override
    public ScanHistoryEntry append(ScanHistoryEntry entry) {
        int written = mapped("append", () -> historyWrites.upsert(entry, ScanHistoryEntry.class));
        if (written != 1) throw failure("append", new SQLException("The history entry was not written"));
        return entry;
    }

    @Override
    public Optional<ScanHistoryEntry> load(String entryId) {
        if (entryId == null) return Optional.empty();
        return Optional.ofNullable(mapped("load", () -> template.findById(entryId, ScanHistoryEntry.class)));
    }

    // SQLite's mapped reads and writes share the queue's connection and must hold its lock.
    private <T> T mapped(String operation, Supplier<T> work) {
        try {
            return sqlite ? connections.execute(ignored -> work.get()) : work.get();
        } catch (SQLException | RuntimeException e) {
            throw failure(operation, e);
        }
    }

    @Override
    public List<ScanHistoryEntry> list(ScanHistoryQuery query, int limit) {
        if (limit <= 0) return List.of();
        var parameters = new MapSqlParameterSource();
        var select = Select.builder().select(Expressions.asterisk()).from(table).limit(limit)
                .where(buildQuery(query, parameters))
                .orderBy(OrderByField.from(table.column("recorded_at")).desc(),
                        OrderByField.from(table.column("ledger_id")).desc())
                .build();
        return mapped("list", () -> template.getDataAccessStrategy().getJdbcOperations()
                .query(sqlRenderer.render(select), parameters, rowMapper));
    }

    @Override
    public void deleteBefore(Instant cutoff) {
        if (cutoff == null) {
            return;
        }
        var parameters = new MapSqlParameterSource();
        var expired = Criteria.where("recordedAt").lessThan(cutoff);
        var condition = queryMapper.getMappedObject(parameters, expired, table, historyEntity);
        var delete = Delete.builder().from(table).where(condition).build();
        mapped("retention prune", () -> template.getDataAccessStrategy().getJdbcOperations()
                .update(sqlRenderer.render(delete), parameters));
    }

    private Condition buildQuery(ScanHistoryQuery query, MapSqlParameterSource parameters) {
        Condition filters = Conditions.unrestricted();
        if (query == null) return filters;
        if (hasText(query.evidenceType())) {
            filters = filters.and(matchesIgnoringCase("evidence_type", query.evidenceType(), parameters));
        }
        if (hasText(query.status())) {
            filters = filters.and(matchesIgnoringCase("status", query.status(), parameters));
        }
        if (hasText(query.workspaceId())) {
            var workspace = bind(parameters, "workspace", query.workspaceId().trim());
            filters = filters.and(table.column("workspace_id").isEqualTo(workspace));
        }
        if (hasText(query.targetContains())) {
            var needle = bind(parameters, "target", query.targetContains().trim().toLowerCase(Locale.ROOT));
            // Keep the separators even for absent fields so searches may span adjacent target fields.
            var space = SQL.literalOf(" ");
            var target = SimpleFunction.create("concat", List.of(table.column("target_url"), space,
                    table.column("target_display_name"), space, table.column("artifact_location")));
            var folded = sqlite ? SimpleFunction.create("history_lower", List.of(target)) : Functions.lower(target);
            var position = SimpleFunction.create(sqlite ? "instr" : "strpos", List.of(folded, needle));
            filters = filters.and(Conditions.isGreater(position, SQL.literalOf(0)));
        }
        return filters;
    }

    private Condition matchesIgnoringCase(String column, String value, MapSqlParameterSource parameters) {
        var expected = bind(parameters, column, value.trim());
        return Conditions.isEqual(Functions.lower(table.column(column)), Functions.lower(expected));
    }

    private static BindMarker bind(MapSqlParameterSource parameters, String name, String value) {
        parameters.addValue(name, value);
        return SQL.bindMarker(":" + name);
    }

    /** Apply legacy column defaults before Spring maps the same record for lookups and filtered lists. */
    public static RowMapper<ScanHistoryEntry> rowMapper(JdbcConverter converter, boolean sqlite) {
        var columns = new ColumnMapRowMapper();
        var type = TypeInformation.of(ScanHistoryEntry.class);
        return (result, index) -> {
            var row = new RowDocument(columns.mapRow(result, index));
            if (!hasText((String) row.get("target_kind"))) {
                row.put("target_kind", sqlite ? null : TargetDescriptor.Kind.WEB.name());
            }
            if (!hasText((String) row.get("metadata_json"))) row.put("metadata_json", "{}");
            return converter.readAndResolve(type, row, Identifier.empty());
        };
    }

    public static String normalizeTableName(String configuredTableName) {
        String value = configuredTableName == null ? "" : configuredTableName.trim();
        if (!SQL_IDENTIFIER.matcher(value).matches()) {
            throw new IllegalArgumentException(
                    "Invalid scan history table-name '" + configuredTableName
                            + "'. Allowed pattern: [A-Za-z_][A-Za-z0-9_]*"
            );
        }
        return value.toLowerCase(Locale.ROOT);
    }

    private <T> T execute(String operation, ConnectionCallback<T> work) {
        try {
            return connections.execute(work);
        } catch (SQLException | RuntimeException e) {
            throw failure(operation, e);
        }
    }

    private IllegalStateException failure(String operation, Exception cause) {
        return new IllegalStateException((sqlite ? "SQLite" : "Postgres") + " scan history " + operation + " failed", cause);
    }

    private static boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }
}
