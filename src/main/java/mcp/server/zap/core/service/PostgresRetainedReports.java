package mcp.server.zap.core.service;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import lombok.extern.slf4j.Slf4j;
import mcp.server.zap.core.model.ScanEngineObservation;
import mcp.server.zap.core.model.ScanJob;
import mcp.server.zap.core.model.ScanJob.AcceptanceOrigin;
import mcp.server.zap.core.model.ScanJob.ReportBinding;
import mcp.server.zap.core.model.ScanJob.ReportSkipReason;
import mcp.server.zap.core.model.ScanJobStatus;
import mcp.server.zap.core.service.jobstore.ScanJobStore;
import mcp.server.zap.core.service.protection.ClientWorkspaceResolver;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Verify the companion's candidate against the authorized job before making it readable. */
@Component
@Profile("!test | postgres")
@DependsOnDatabaseInitialization
@Slf4j
public class PostgresRetainedReports {
    private static final String PENDING = "PENDING_VERIFICATION";
    private static final String UNAVAILABLE = "TEMPORARILY_UNAVAILABLE";
    private static final String INVALID = "FAILED (unverified report)";
    private static final String AVAILABLE = "AVAILABLE";
    private static final String NO_SAVE = "FAILED (no durable save)";
    // The same exact receipt, terminal observation and writer are required on every page.
    private static final String LOOKUP = """
            SELECT o.engine_state, r.state, r.sha256, r.saved_at,
                   least(o.source_observed_at, o.db_recorded_at) + interval '5 minutes'
                       >= statement_timestamp() AS within_save_window,
                   o.recorded_by_role = r.recorded_by_role AND o.native_scan_id = r.native_scan_id AS same_source,
                   octet_length(r.payload) AS total
                   %s
              FROM scan_engine_observations o
              LEFT JOIN mcp_zap_reports r USING (instance_id, session_id, observation_run_id)
             WHERE o.instance_id = :instance AND o.session_id = :session AND o.observation_run_id = :run
               AND o.component = 'ascan' AND o.native_scan_id = :nativeId
               AND o.source_observed_at <= statement_timestamp() AND o.db_recorded_at <= statement_timestamp()
            """;
    private static final String CANDIDATE = LOOKUP.formatted(
            ", r.payload, encode(sha256(r.payload), 'hex') = r.sha256 AS intact");
    private static final String METADATA = LOOKUP.formatted("");
    // The validated projection contains only ASCII. A code point is exactly one byte.
    // The generated column changes on any update, so a pinned digest can be checked
    // without detoasting and hashing all 50 MiB for every subsequent status or page.
    private static final String PAGE = LOOKUP.formatted(
            ", convert_from(substr(r.payload, :first, :size), 'UTF8') AS part");

    private final JdbcClient queries;
    private final ScanJobStore jobs;
    private final ClientWorkspaceResolver clients;
    // A first verification can materialize one full bytea in the JDBC driver.
    private final Semaphore verification = new Semaphore(1);
    private final ScheduledExecutorService maintenance = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon(true).name("postgres-report-maintenance").factory());

    public PostgresRetainedReports(DataSource source, ScanJobStore jobs, ClientWorkspaceResolver clients,
            @Value("${zap.report.auto-save:auto}") String mode,
            @Value("${zap.report.retention-days:}") Integer days,
            @Value("${zap.report.storage-budget-mib:}") Long budgetMiB) {
        this.jobs = jobs;
        this.clients = clients;
        JdbcTemplate jdbc = new JdbcTemplate(source);
        jdbc.setQueryTimeout(10);
        queries = JdbcClient.create(jdbc);
        Boolean enabled = switch (mode.trim().toLowerCase(Locale.ROOT)) {
            case "auto" -> null;
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException("ZAP_REPORT_AUTO_SAVE must be auto, true or false");
        };
        if (days != null && (days < 1 || days > 36_500)) {
            throw new IllegalArgumentException("ZAP_REPORT_RETENTION_DAYS must be between 1 and 36500");
        }
        if (budgetMiB != null && (budgetMiB < 1 || budgetMiB > (Long.MAX_VALUE >> 20))) {
            throw new IllegalArgumentException("ZAP_REPORT_STORAGE_BUDGET_MIB must be a positive size in MiB");
        }
        boolean initialSetting;
        try {
            initialSetting = queries.sql("SELECT mcp_zap_configure_reports(?, ?, ?)")
                    .param(1, enabled, Types.BOOLEAN).param(2, days, Types.INTEGER)
                    .param(3, budgetMiB == null ? null : budgetMiB << 20, Types.BIGINT)
                    .query(Boolean.class).single();
        } catch (DataAccessException failure) {
            throw new IllegalStateException("Cannot configure PostgreSQL reports. Check V19 and MCP runtime grants.", failure);
        }
        log.info("Automatic PostgreSQL report saving is {}", initialSetting ? "enabled" : "disabled");
    }

    /** Only an affirmative policy lookup allows the companion to save this run. */
    public Optional<ReportSkipReason> savingRestriction() {
        try {
            boolean enabled = queries.sql("SELECT mcp_zap_report_saving()").query(Boolean.class).single();
            return enabled ? Optional.empty() : Optional.of(ReportSkipReason.DISABLED);
        } catch (DataAccessException unavailable) {
            log.warn("Cannot confirm report policy at dispatch. Automatic saving disabled for this run.");
            return Optional.of(ReportSkipReason.POLICY_LOOKUP_FAILED);
        }
    }

    @PostConstruct
    void startMaintenance() {
        // Never run PostgreSQL maintenance on the queue's scheduled claim-renewal thread.
        maintenance.scheduleWithFixedDelay(this::purgeExpired, 0, 60, TimeUnit.SECONDS);
    }

    @PreDestroy
    void stopMaintenance() {
        maintenance.shutdownNow();
    }

    void purgeExpired() {
        try {
            queries.sql("SELECT mcp_zap_purge_reports()").query(Integer.class).single();
            if (queries.sql("SELECT mcp_zap_take_report_warning()").query(Boolean.class).single()) {
                log.warn("Retained PostgreSQL reports reached 80% of the installation storage budget.");
            }
        } catch (DataAccessException unavailable) {
            log.warn("PostgreSQL report cleanup will retry. Expired reports remain inaccessible.");
        }
    }

    String status(ScanJob job) {
        return inspect(job, null).status();
    }

    static String skippedStatus(ScanJob job) {
        var attempt = job.getLaunchAttempt();
        if (attempt == null || attempt.reportSkipReason() == null || !job.getType().isActiveFamily()
                || !job.hasVerifiedNativeRun() || !eligible(job)) return null;
        return switch (attempt.reportSkipReason()) {
            case DISABLED -> "DISABLED";
            case POLICY_LOOKUP_FAILED -> "FAILED (POLICY_LOOKUP_FAILED)";
        };
    }

    void requireAvailable(ScanJob job) {
        inspect(job, null).requireAvailable();
    }

    ReportService.ReportChunk read(ScanJob job, ReportService.ReadOptions options) {
        if (options.offset() > ReportService.MAX_REPORT_ARTIFACT_BYTES) {
            throw new IllegalArgumentException("offset is beyond the end of the report");
        }
        Result result = inspect(job, options);
        result.requireAvailable();
        return options.chunk(null, result.total(), result.binding().sha256(), result.content());
    }

    private record Result(String status, ReportBinding binding, long total, String content) {
        Result(String status) { this(status, null, 0, null); }

        void requireAvailable() {
            if (!AVAILABLE.equals(status)) throw new IllegalStateException("Report status: " + status);
        }
    }

    private Result inspect(ScanJob job, ReportService.ReadOptions page) {
        var origin = job.acceptanceOrigin();
        if (origin == null || origin.observationRunId() == null || !job.hasDatabaseReport()
                || !job.getType().isActiveFamily() || !job.hasVerifiedNativeRun()
                || !matchesOwner(job, origin)) return new Result(INVALID);
        if (!job.getStatus().isTerminal()) return new Result(PENDING);
        if (!eligible(job)) return new Result("NOT_APPLICABLE");
        try {
            var binding = job.getLaunchAttempt().report();
            if (binding.sha256() == null) {
                if (!verification.tryAcquire()) return new Result(UNAVAILABLE);
                try {
                    Result candidate = fetch(job, origin, null, null);
                    if (!AVAILABLE.equals(candidate.status())) return candidate;
                    binding = candidate.binding();
                    pin(job, binding);
                } finally {
                    verification.release();
                }
            }
            return fetch(job, origin, binding, page);
        } catch (RuntimeException failure) {
            // Report failures must not override the scan result or expose database diagnostics.
            log.warn("Retained report verification unavailable ({})", failure.getClass().getSimpleName());
            return new Result(UNAVAILABLE);
        }
    }

    private boolean matchesOwner(ScanJob job, AcceptanceOrigin origin) {
        var binding = job.getLaunchAttempt().report();
        var intent = job.getRoutingIntent();
        return intent != null && binding.instanceId().equals(origin.instanceId())
                && binding.sessionId().equals(origin.sessionId())
                && binding.workspaceId().equals(intent.workspaceId())
                && binding.workspaceId().equals(clients.resolveCurrentWorkspaceId())
                && binding.workspaceId().equals(clients.resolveWorkspaceId(job.getRequesterId()))
                && Objects.equals(job.getRequesterId(), clients.resolveCurrentClientId());
    }

    private static boolean eligible(ScanJob job) {
        return job.getStatus() == ScanJobStatus.SUCCEEDED && job.getCompletedAt() != null
                && job.getCancelRequestedAt() == null && !job.trackingWasLost();
    }

    private Result fetch(ScanJob job, AcceptanceOrigin origin, ReportBinding pinned, ReportService.ReadOptions page) {
        String sql = pinned == null ? CANDIDATE : page == null ? METADATA : PAGE;
        var query = queries.sql(sql)
                .param("instance", origin.instanceId().toString())
                .param("session", origin.sessionId().toString())
                .param("run", origin.observationRunId().toString())
                .param("nativeId", job.getZapScanId());
        if (page != null) {
            query.param("first", Math.toIntExact(page.offset() + 1)).param("size", page.limit());
        }
        return query.query((rs, _) -> resolve(rs, job, pinned, page != null)).optional()
                .orElseGet(() -> new Result(UNAVAILABLE));
    }

    private static Result resolve(ResultSet row, ScanJob job, ReportBinding pinned, boolean readPage)
            throws SQLException {
        if (!"FINISHED".equals(row.getString("engine_state"))) return new Result(INVALID);
        String state = row.getString("state");
        if (state == null) {
            if (pinned != null) return new Result(UNAVAILABLE);
            return new Result(row.getBoolean("within_save_window") ? PENDING : NO_SAVE);
        }
        if (!row.getBoolean("same_source")) return new Result(INVALID);
        if (!"SAVED".equals(state)) {
            return new Result(switch (state) {
                case "EXPIRED" -> "EXPIRED";
                case "BUDGET_EXCEEDED" -> "FAILED (BUDGET_EXCEEDED)";
                case "TOO_LARGE" -> "FAILED (TOO_LARGE)";
                case "FAILED" -> "FAILED (companion could not save the report)";
                default -> INVALID;
            });
        }
        long total = row.getLong("total");
        if (total < 1 || total > ReportService.MAX_REPORT_ARTIFACT_BYTES) return new Result(INVALID);
        String digest = row.getString("sha256");
        Instant saved = row.getTimestamp("saved_at").toInstant();
        if (pinned == null) {
            if (!row.getBoolean("intact")
                    || !RetainedReportJson.matches(row.getBinaryStream("payload"), job.getZapScanId())) {
                return new Result(INVALID);
            }
            var existing = job.getLaunchAttempt().report();
            var binding = new ReportBinding(existing.sessionId(), existing.workspaceId(), digest, saved,
                    existing.instanceId(), existing.storage());
            return new Result(AVAILABLE, binding, 0, null);
        }
        if (!digest.equals(pinned.sha256()) || !saved.equals(pinned.publishedAt())) return new Result(INVALID);
        return new Result(AVAILABLE, pinned, total,
                readPage ? row.getString("part") : null);
    }

    private void pin(ScanJob job, ReportBinding binding) {
        var attempt = job.getLaunchAttempt();
        var verified = attempt.withReport(binding);
        // Never keep queue locks during the payload transfer, JSON parsing or hashing.
        jobs.updateLaunchAttempt(job.getId(), attempt.id(), attempt.resolutionVersion(), current -> {
            if (!eligible(current) || !(attempt.equals(current.getLaunchAttempt())
                    || verified.equals(current.getLaunchAttempt()))
                    || !job.getZapScanId().equals(current.getZapScanId())
                    || !job.getRequesterId().equals(current.getRequesterId())
                    || !job.getRoutingIntent().equals(current.getRoutingIntent())
                    || jobs.loadEngineObservationStrict(current).filter(sample -> sample.matches(current)
                            && sample.engineState() == ScanEngineObservation.EngineState.FINISHED).isEmpty()) {
                throw new IllegalStateException("The report receipt changed");
            }
            return current.restoreLaunchAttempt(verified);
        }).orElseThrow(() -> new IllegalStateException("The report receipt is unavailable"));
    }
}
