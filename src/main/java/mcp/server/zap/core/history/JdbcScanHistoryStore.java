package mcp.server.zap.core.history;

import mcp.server.zap.core.gateway.TargetDescriptor;
import mcp.server.zap.core.history.ScanHistoryQuery.Key;
import mcp.server.zap.core.model.ScanJob;
import mcp.server.zap.core.service.queue.ScanJobParameterNames;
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
import org.springframework.data.relational.core.sql.Column;
import org.springframework.data.relational.core.sql.Condition;
import org.springframework.data.relational.core.sql.Conditions;
import org.springframework.data.relational.core.sql.Delete;
import org.springframework.data.relational.core.sql.Expression;
import org.springframework.data.relational.core.sql.Expressions;
import org.springframework.data.relational.core.sql.Functions;
import org.springframework.data.relational.core.sql.OrderByField;
import org.springframework.data.relational.core.sql.SQL;
import org.springframework.data.relational.core.sql.Select;
import org.springframework.data.relational.core.sql.SimpleFunction;
import org.springframework.data.relational.core.sql.Table;
import org.springframework.data.relational.core.sql.TupleExpression;
import org.springframework.data.relational.core.sql.render.SqlRenderer;
import org.springframework.data.relational.domain.RowDocument;
import org.springframework.jdbc.core.ColumnMapRowMapper;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;

import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** PostgreSQL-backed history queries and row mapping shared with {@code scan_jobs}. */
public final class JdbcScanHistoryStore implements ScanHistoryStore {
    private static final int TARGET_PAGE_SIZE = 128;
    private static final String STATUS = "status";
    private static final Pattern TARGET_FRAGMENT = Pattern.compile("[a-z0-9._~-][a-z0-9._~/-]*");
    private static final Pattern SQL_IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    private final DataAccessStrategy historyWrites;
    private final RelationalPersistentEntity<?> historyEntity;
    private final QueryMapper queryMapper;
    private final Table table;
    private final Table jobs;
    private final Column ledgerId;
    private final Column jobId;
    private final Column recordedAt;
    private final RowMapper<ScanJob> jobMapper;
    private final SqlRenderer sqlRenderer;
    private final JdbcAggregateTemplate template;
    private final RowMapper<ScanHistoryEntry> rowMapper;

    public JdbcScanHistoryStore(DataAccessStrategy historyWrites,
                                JdbcAggregateTemplate template, RowMapper<ScanHistoryEntry> rowMapper,
                                RowMapper<ScanJob> jobMapper) {
        this.historyWrites = historyWrites;
        var converter = template.getConverter();
        this.historyEntity = converter.getMappingContext().getRequiredPersistentEntity(ScanHistoryEntry.class);
        var jobEntity = converter.getMappingContext().getRequiredPersistentEntity(ScanJob.class);
        this.queryMapper = new QueryMapper(converter);
        this.table = Table.create(historyEntity.getTableName());
        this.jobs = Table.create(jobEntity.getTableName());
        this.ledgerId = table.column(historyEntity.getRequiredIdProperty().getColumnName());
        this.jobId = jobs.column(jobEntity.getRequiredIdProperty().getColumnName());
        this.recordedAt = table.column(historyEntity.getRequiredPersistentProperty("recordedAt").getColumnName());
        this.jobMapper = jobMapper;
        var dialect = template.getDataAccessStrategy().getDialect();
        this.sqlRenderer = SqlRenderer.create(new RenderContextFactory(dialect).createRenderContext());
        this.template = template;
        this.rowMapper = rowMapper;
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

    private <T> T mapped(String operation, Supplier<T> work) {
        try {
            return work.get();
        } catch (RuntimeException e) {
            throw failure(operation, e);
        }
    }

    @Override
    public List<ScanHistoryEntry> list(ScanHistoryQuery query, int limit) {
        if (limit <= 0) return List.of();
        var parameters = new MapSqlParameterSource();
        var where = query == null ? Conditions.unrestricted()
                : range(buildQuery(query, parameters), recordedAt, query, parameters);
        var select = Select.builder().select(Expressions.asterisk()).from(table).limit(limit)
                .where(where)
                .orderBy(OrderByField.from(recordedAt).desc(), OrderByField.from(ledgerId).desc())
                .build();
        return mapped("list", () -> template.getDataAccessStrategy().getJdbcOperations()
                .query(sqlRenderer.render(select), parameters, rowMapper));
    }

    @Override
    public Stream<Candidate> candidates(ScanHistoryQuery query, Set<String> requesters, Key after, int batchSize) {
        Objects.requireNonNull(query, "query");
        // Merge just the head of each ordered source. When a search skips many jobs, the ledger
        // keeps its place and an exhausted source is never queried again.
        record Head(Candidate row, Iterator<Candidate> rest) {}
        var sources = new PriorityQueue<Head>(Comparator.comparing(head -> head.row().key(), Key.NEWEST_FIRST));
        Consumer<Iterator<Candidate>> advance = rows -> {
            if (rows.hasNext()) sources.add(new Head(rows.next(), rows));
        };
        var parameters = new MapSqlParameterSource();
        var ledgerScope = buildQuery(query, parameters);
        advance.accept(pages(after, batchSize, Candidate::key, cursor -> readKeys(ledgerId, recordedAt,
                ledgerScope, query, cursor, batchSize, parameters)).flatMap(List::stream).iterator());
        if (query.evidenceType() == null || "scan_job".equalsIgnoreCase(query.evidenceType())) {
            Expression recorded = Functions.coalesce(
                    jobs.column("completed_at"), jobs.column("started_at"), jobs.column("created_at"));
            int jobBatch = query.targetContains() == null ? batchSize : Math.max(TARGET_PAGE_SIZE, batchSize);
            // A separate seek per requester keeps the index ordered even in shared workspaces.
            for (String requester : requesters) {
                var params = new MapSqlParameterSource();
                var owner = jobs.column("requester_id").isEqualTo(bind(params, "requester", requester));
                Condition scope = jobFilters(owner.and(jobWorkspace(query.workspaceId(), params)), query, params);
                advance.accept(pages(after, jobBatch, Candidate::key, cursor -> readKeys(jobId, recorded,
                        scope, query, cursor, jobBatch, params)).flatMap(List::stream).iterator());
            }
        }
        return Stream.iterate(sources.poll(), Objects::nonNull, head -> {
            advance.accept(head.rest());
            return sources.poll();
        }).map(Head::row);
    }

    /** Apply the admission workspace even for URL-only projections and pagination lookahead keys. */
    private Condition jobWorkspace(String workspace, MapSqlParameterSource params) {
        var intent = jobs.column("routing_intent_json");
        var recorded = SimpleFunction.create("json_extract_path_text", List.of(
                Expressions.cast(intent, "json"), SQL.literalOf("workspaceId")));
        // Only legacy SQL NULL rows rely solely on the requester's current mapping.
        return Conditions.nest(Conditions.isNull(intent).or(Conditions.isEqual(recorded, bind(params, "workspace", workspace))));
    }

    private Condition jobFilters(Condition scope, ScanHistoryQuery query, MapSqlParameterSource params) {
        if (query.status() != null) {
            String normalizedStatus = query.status().toUpperCase(Locale.ROOT);
            Condition browserTypes = jobs.column("job_type").in(
                    SQL.literalOf("AJAX_SPIDER"), SQL.literalOf("CLIENT_SPIDER"));
            if ("STOPPED".equals(normalizedStatus) || "INTERRUPTED".equals(normalizedStatus)) {
                Condition terminal = jobs.column(STATUS).isEqualTo(bind(params, STATUS, normalizedStatus));
                // The ledger resolves the exact observation after checking access to each candidate.
                var runId = SimpleFunction.create("json_extract_path_text", List.of(
                        Expressions.cast(jobs.column("launch_attempt_json"), "json"),
                        SQL.literalOf("acceptanceOrigin"), SQL.literalOf("observationRunId")));
                Condition succeeded = jobs.column(STATUS).isEqualTo(SQL.literalOf("SUCCEEDED"));
                Condition held = jobs.column(STATUS).in(
                        SQL.literalOf("START_OUTCOME_UNKNOWN"), SQL.literalOf("TRACKING_LOST"));
                Condition running = jobs.column(STATUS).isEqualTo(SQL.literalOf("RUNNING"));
                if ("STOPPED".equals(normalizedStatus)) {
                    terminal = terminal.or(Conditions.nest(succeeded.and(browserTypes)));
                    held = held.or(succeeded);
                    running = running.and(Conditions.isNull(jobs.column("cancel_requested_at")));
                }
                Condition possibleEnd = Conditions.nest(held.or(Conditions.nest(running)))
                        .and(Conditions.isNull(runId).not());
                scope = scope.and(Conditions.nest(terminal.or(Conditions.nest(possibleEnd))));
            } else if ("SUCCEEDED".equals(normalizedStatus)) {
                scope = scope.and(jobs.column(STATUS).isEqualTo(bind(params, STATUS, "SUCCEEDED")))
                        .and(browserTypes.not());
            } else {
                scope = scope.and(jobs.column(STATUS).isEqualTo(bind(params, STATUS, normalizedStatus)));
            }
        }
        if (query.targetContains() == null) return scope;
        String needle = query.targetContains().toLowerCase(Locale.ROOT);
        // Keep adjacent path segments together. For /scan_7/status, matching only "status"
        // would send every job with that suffix back to Java.
        var fragments = TARGET_FRAGMENT.matcher(needle);
        String fragment = null;
        while (fragments.find()) fragment = fragments.group();
        if (fragment == null || "all targets".contains(needle)) return scope;
        var url = Functions.coalesce(jobTarget(), SQL.literalOf(""));
        // A displayed URL omits empty ports (host:/path). Keep escaped URLs for decoding
        // and let the ledger verify the full filter against the displayed target.
        Expression searchable = fragment.contains("/")
                ? SimpleFunction.create("replace", List.of(url, SQL.literalOf(":/"), SQL.literalOf("/"))) : url;
        var literal = contains(fold(searchable), bind(params, "target", fragment));
        return scope.and(Conditions.nest(literal.or(contains(url, SQL.literalOf("%")))));
    }

    private static <K, R> Stream<List<R>> pages(K after, int size, Function<R, K> key, Function<K, List<R>> read) {
        return Stream.iterate(read.apply(after), page -> !page.isEmpty(),
                page -> page.size() < size ? List.of() : read.apply(key.apply(page.getLast())));
    }

    private List<Candidate> readKeys(Column id, Expression recorded, Condition scope, ScanHistoryQuery query,
                                     Key after, int limit, MapSqlParameterSource parameters) {
        boolean job = id.equals(jobId);
        // Put the cursor before the upper date bound so the index seeks directly to the next key.
        var where = scope;
        if (after != null) {
            where = where.and(beforeCursor(id, recorded, after, parameters));
        }
        where = range(where, recorded, query, parameters);
        boolean searchTarget = job && query.targetContains() != null;
        var columns = searchTarget ? List.of(id, recorded, jobTarget()) : List.of(id, recorded);
        var select = Select.builder().select(columns).from(id.getRequiredTable()).limit(limit).where(where)
                .orderBy(OrderByField.from(recorded).desc(), OrderByField.from(id).desc()).build();
        return mapped("history keys", () -> template.getDataAccessStrategy().getJdbcOperations()
                .query(sqlRenderer.render(select), parameters, (row, index) -> {
                    Instant time = row.getTimestamp(2).toInstant();
                    String key = job ? "job:" + row.getString(1) : row.getString(1);
                    return new Candidate(new Key(time, key), searchTarget ? row.getString(3) : null);
                }));
    }

    private Condition beforeCursor(Column id, Expression recorded, Key after, MapSqlParameterSource params) {
        var time = bindTime(params, "after", after.recordedAt());
        boolean job = id.equals(jobId);
        if (job && !after.isJob()) {
            // For equal timestamps, the displayed "job:" prefix orders all jobs relative to a ledger ID.
            return "job:".compareTo(after.id()) < 0
                    ? Conditions.isLessOrEqualTo(recorded, time) : Conditions.isLess(recorded, time);
        }
        var lastId = bind(params, "lastId", job ? after.jobId() : after.id());
        return Conditions.isLess(TupleExpression.create(recorded, id), TupleExpression.create(time, lastId));
    }

    private Condition range(Condition scope, Expression recorded, ScanHistoryQuery query, MapSqlParameterSource params) {
        if (query.from() != null) {
            scope = scope.and(Conditions.isGreaterOrEqualTo(recorded, bindTime(params, "since", query.from())));
        }
        if (query.to() != null) {
            scope = scope.and(Conditions.isLess(recorded, bindTime(params, "until", query.to())));
        }
        return scope;
    }

    private BindMarker bindTime(MapSqlParameterSource params, String name, Instant time) {
        // PostgreSQL stores microseconds. Round both half-open bounds up instead of JDBC's nearest.
        int remainder = time.getNano() % 1000;
        return bind(params, name, Timestamp.from(remainder == 0 ? time : time.plusNanos(1000L - remainder)));
    }

    @Override
    public List<ScanJob> jobsById(List<String> ids) {
        return readById(jobId, ids, jobMapper);
    }

    @Override
    public List<ScanHistoryEntry> entriesById(List<String> ids) {
        return readById(ledgerId, ids, rowMapper);
    }

    private <T> List<T> readById(Column id, List<String> ids, RowMapper<T> mapper) {
        if (ids.isEmpty()) return List.of();
        var select = Select.builder().select(Expressions.asterisk()).from(id.getRequiredTable())
                .where(Conditions.in(id, SQL.bindMarker(":ids"))).build();
        return mapped("history page", () -> template.getDataAccessStrategy().getJdbcOperations()
                .query(sqlRenderer.render(select), new MapSqlParameterSource("ids", ids), mapper));
    }

    @Override
    public Stream<String> jobTargetsByPage(String workspace, Set<String> requesters, String host,
                                           Function<List<ScanJob>, Predicate<ScanJob>> pageAccess) {
        if (requesters.isEmpty()) return Stream.empty();
        var parameters = new MapSqlParameterSource("requesters", requesters);
        var scope = Conditions.in(jobs.column("requester_id"), SQL.bindMarker(":requesters"))
                .and(jobWorkspace(workspace, parameters));
        return scanTargets(jobId, jobTarget(), scope, host, parameters, pageAccess, (row, index) -> {
            var job = jobMapper.mapRow(row, index);
            return new TargetRow<>(job.getId(), job.getParameters().get(ScanJobParameterNames.TARGET_URL), job);
        });
    }

    private Expression jobTarget() {
        var json = jobs.column("parameters_json");
        return SimpleFunction.create("json_extract_path_text", List.of(Expressions.cast(json, "json"),
                SQL.literalOf(ScanJobParameterNames.TARGET_URL)));
    }

    @Override
    public Stream<String> ledgerTargets(String workspace, String host, Predicate<ScanHistoryEntry> access) {
        var parameters = new MapSqlParameterSource();
        var scope = table.column("workspace_id").isEqualTo(bind(parameters, "workspace", workspace))
                .and(Conditions.in(Functions.lower(table.column("evidence_type")),
                        SQL.literalOf("scan_run"), SQL.literalOf("scan_job")));
        return this.<ScanHistoryEntry>scanTargets(ledgerId, table.column("target_url"), scope, host, parameters,
                access == null ? null : page -> access,
                (row, index) -> {
                    var entry = rowMapper.mapRow(row, index);
                    return new TargetRow<>(entry.id(), entry.target().baseUrl(), entry);
                });
    }

    private record TargetRow<T>(String id, String url, T source) {}

    private <T> Stream<String> scanTargets(Column key, Expression target, Condition scope,
                                           String host, MapSqlParameterSource parameters, Function<List<T>, Predicate<T>> pageAccess,
                                           RowMapper<TargetRow<T>> fullRow) {
        var criteria = scope.and(targetFilter(target, host, parameters));
        // The full record already contains the ID and URL. Only custom access rules need it.
        var columns = pageAccess == null ? List.of(key, target) : List.of(Expressions.asterisk());
        RowMapper<TargetRow<T>> candidate = pageAccess == null
                ? (row, index) -> new TargetRow<>(row.getString(1), row.getString(2), null)
                : fullRow;
        // The ID cursor advances over denied rows too. Each page owns its connection only during the read.
        Function<String, List<TargetRow<T>>> read = after -> {
            var where = after == null ? criteria : criteria.and(key.isGreater(bind(parameters, "after", after)));
            var select = Select.builder().select(columns).from(key.getRequiredTable()).limit(TARGET_PAGE_SIZE)
                    .where(where).orderBy(key).build();
            return mapped("scan evidence", () -> template.getDataAccessStrategy().getJdbcOperations()
                    .query(sqlRenderer.render(select), parameters, candidate));
        };
        return pages(null, TARGET_PAGE_SIZE, TargetRow::id, read)
                .flatMap(page -> {
                    if (pageAccess == null) return page.stream();
                    var access = pageAccess.apply(page.stream().map(TargetRow::source).toList());
                    return page.stream().filter(row -> access.test(row.source()));
                })
                .map(TargetRow::url);
    }

    private Condition targetFilter(Expression target, String host, MapSqlParameterSource parameters) {
        if (host == null) return Conditions.isNull(target).not();
        // Narrow the candidates only. UrlScope enforces the full origin and path in the caller.
        return contains(Functions.lower(target), bind(parameters, "host", "://" + host));
    }

    private Condition contains(Expression value, Expression needle) {
        var position = SimpleFunction.create("strpos", List.of(value, needle));
        return Conditions.isGreater(position, SQL.literalOf(0));
    }

    private Expression fold(Expression value) {
        return Functions.lower(value);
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
        if (hasText(query.evidenceType())) {
            filters = filters.and(matchesIgnoringCase("evidence_type", query.evidenceType(), parameters));
        }
        if (hasText(query.status())) {
            filters = filters.and(matchesIgnoringCase(STATUS, query.status(), parameters));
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
            filters = filters.and(contains(fold(target), needle));
        }
        return filters;
    }

    private Condition matchesIgnoringCase(String column, String value, MapSqlParameterSource parameters) {
        var expected = bind(parameters, column, value.trim());
        return Conditions.isEqual(Functions.lower(table.column(column)), Functions.lower(expected));
    }

    private static BindMarker bind(MapSqlParameterSource parameters, String name, Object value) {
        parameters.addValue(name, value);
        return SQL.bindMarker(":" + name);
    }

    /** Apply legacy column defaults before Spring maps the same record for lookups and filtered lists. */
    public static RowMapper<ScanHistoryEntry> rowMapper(JdbcConverter converter) {
        var columns = new ColumnMapRowMapper();
        var type = TypeInformation.of(ScanHistoryEntry.class);
        return (result, index) -> {
            var row = new RowDocument(columns.mapRow(result, index));
            if (!hasText((String) row.get("target_kind"))) {
                row.put("target_kind", TargetDescriptor.Kind.WEB.name());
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

    private IllegalStateException failure(String operation, Exception cause) {
        return new IllegalStateException("Postgres scan history " + operation + " failed", cause);
    }

    private static boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }
}
