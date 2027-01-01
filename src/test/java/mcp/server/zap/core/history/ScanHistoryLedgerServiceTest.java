package mcp.server.zap.core.history;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import mcp.server.zap.core.configuration.ApiKeyProperties;
import mcp.server.zap.core.configuration.ScanHistoryLedgerProperties;
import mcp.server.zap.core.gateway.GatewayRecordFactory;
import mcp.server.zap.core.gateway.TargetDescriptor;
import mcp.server.zap.core.model.ScanEngineObservation.EngineState;
import mcp.server.zap.core.model.ScanJob;
import mcp.server.zap.core.model.ScanJobStatus;
import mcp.server.zap.core.model.ScanJobType;
import mcp.server.zap.core.service.ScanHistoryMcpToolsService;
import mcp.server.zap.core.service.jobstore.PostgresScanJobStore;
import mcp.server.zap.core.service.jobstore.TestPostgresJobStore;
import mcp.server.zap.core.service.protection.ClientWorkspaceResolver;
import mcp.server.zap.core.service.protection.RequestIdentityHolder;
import mcp.server.zap.extension.api.evidence.EvidenceMetadataEnricher;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ScanHistoryLedgerServiceTest {
    private ScanHistoryStore historyStore;
    private PostgresScanJobStore scanJobStore;
    private final ScanHistoryLedgerProperties ledgerProperties = properties();
    private ScanHistoryLedgerService service;
    private ObjectMapper objectMapper;

    @BeforeEach
    void setUp() {
        RequestIdentityHolder.set("client-a", "client-a");
        scanJobStore = TestPostgresJobStore.freshStore();
        historyStore = scanJobStore.historyStore();
        objectMapper = new ObjectMapper().rebuild().findAndAddModules().build();
        service = new ScanHistoryLedgerService(
                historyStore,
                scanJobStore,
                ledgerProperties,
                new ClientWorkspaceResolver(new ApiKeyProperties()),
                new GatewayRecordFactory(),
                objectMapper
        );
    }

    @AfterEach
    void tearDown() {
        RequestIdentityHolder.clear();
    }

    @Test
    void queueJobsAppearAsQueryableHistoryEntries() {
        ScanJob job = new ScanJob(
                "job-1",
                ScanJobType.ACTIVE_SCAN,
                Map.of("targetUrl", "https://app.example.com", "recurse", "true", "policy", "Baseline"),
                Instant.parse("2026-05-04T00:00:00Z"),
                3,
                "client-a",
                "idem-a"
        );
        job.incrementAttempts();
        job.markRunning("zap-active-1");
        job.updateProgress(45);
        scanJobStore.upsertAll(java.util.List.of(job));

        String list = service.listHistory("scan_job", "running", "app.example.com", 5);
        String detail = service.getHistoryEntry("job:job-1");

        assertThat(list)
                .contains("Scan history ledger")
                .contains("Scan jobs: no automatic expiry")
                .contains("Report metadata and legacy scan records: pruned when older than 180 days")
                .contains("job:job-1 [scan_job]")
                .contains("Status: running")
                .contains("Target: https://app.example.com");
        assertThat(detail)
                .contains("Entry ID: job:job-1")
                .contains("Backend Reference: zap-active-1")
                .contains("lastKnownProgress: 45");
    }

    @Test
    void cursorOrdersEqualTimesAcrossJobsAndReportsEvenWhenNewerHistoryArrives() {
        var tool = new ScanHistoryMcpToolsService(service);
        // Keep the tie within retention and exactly representable by PostgreSQL and the ISO filter.
        Instant at = Instant.now().minusSeconds(60).truncatedTo(ChronoUnit.SECONDS).plus(1, ChronoUnit.MICROS);
        scanJobStore.upsertAll(List.of(
                new ScanJob("7", ScanJobType.SPIDER_SCAN, Map.of(), at, 1, "client-a", null),
                new ScanJob("8", ScanJobType.SPIDER_SCAN, Map.of(), at, 1, "client-a", null)));
        for (String id : List.of("report:7", "hist_7")) {
            historyStore.append(new ScanHistoryEntry(id, at, "report_artifact", "report", "generated", "zap",
                    null, "artifact", null, null, null, "/reports/7.html", null, "client-a", "client-a", Map.of()));
        }
        var boundary = at.atOffset(ZoneOffset.ofHours(10));
        String from = boundary.toString();
        var callback = Arrays.stream(MethodToolCallbackProvider.builder().toolObjects(tool).build().getToolCallbacks())
                .filter(item -> "zap_scan_history_list".equals(item.getToolDefinition().name())).findFirst().orElseThrow();
        var initial = Map.of("limit", 1, "from", from);
        String first = objectMapper.readTree(callback.call(objectMapper.writeValueAsString(initial))).asString();
        assertThat(first).contains("1. report:7 [report_artifact]");
        service.recordReportArtifact("/new.html", "html", null, Map.of());
        String firstCursor = nextCursor(first);
        var next = Map.of("limit", 2, "from", from, "cursor", firstCursor);
        String second = objectMapper.readTree(callback.call(objectMapper.writeValueAsString(next))).asString();
        assertThat(second).contains("1. job:8 ", "2. job:7 ").doesNotContain("/new.html", "report:7");
        String last = tool.listHistory(null, null, null, 1, from, null, nextCursor(second));
        assertThat(last).contains("1. hist_7 ").doesNotContain("Next cursor:");
        assertThat(tool.listHistory(null, null, null, 2, null, from, null)).contains("Entries Returned: 0");
        String afterTie = boundary.plusNanos(1).toString();
        assertThat(tool.listHistory(null, null, null, 2, afterTie, null, null))
                .contains("Entries Returned: 1", "Artifact: /new.html");

        assertThatThrownBy(() -> service.listHistory(null, "queued", null, 1, from, null, firstCursor))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("cursor");
        RequestIdentityHolder.set("client-b", "client-b");
        assertThatThrownBy(() -> service.listHistory(null, null, null, 1, from, null, firstCursor))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("cursor");
    }

    @ParameterizedTest
    @CsvSource({
            "https://example.test, scan_7",
            "https://example.test, /scan_7",
            "https://example.test:00443, https://example.test:443/scan_7",
            "https://example.test:, https://example.test/scan_7"
    })
    void pagesRefillAfterDeniedRowsAndMatchOnlyTheDisplayedJobTarget(String origin, String filter) {
        Instant at = Instant.now();
        for (String id : List.of("9", "8", "7", "6", "5")) {
            String path = switch (id) {
                case "8" -> "/other?q=scan_7";
                case "7" -> "/scan%5F7";
                default -> "/scan_7";
            };
            scanJobStore.upsertAll(List.of(new ScanJob(id, ScanJobType.SPIDER_SCAN,
                    Map.of("targetUrl", origin + path), at, 1, "client-a", null)));
        }
        service.setScanJobAccessBoundary(job -> !"9".equals(job.getId()));
        service.setScanHistoryAccessBoundary(entry -> !"job:5".equals(entry.id()));
        String first = service.listHistory("scan_job", "QUEUED", filter, 1);
        assertThat(first).contains("1. job:7 ").doesNotContain("job:9", "job:8");
        String last = service.listHistory("scan_job", "QUEUED", filter, 1, null, null, nextCursor(first));
        assertThat(last).contains("1. job:6 ").doesNotContain("Next cursor:", "job:5");
    }

    @Test
    void rejectsBadCursorsAndInvalidOrEmptyTimeWindows() {
        String at = "2026-05-01T00:00:00Z";
        assertThatThrownBy(() -> service.listHistory(null, null, null, 5, null, null, "bad.cursor"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("cursor");
        assertThatThrownBy(() -> service.listHistory(null, null, null, 5, "2026-05-01", null, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("from");
        assertThatThrownBy(() -> service.listHistory(null, null, null, 5, at, at, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("earlier");
    }

    private String nextCursor(String page) {
        return page.lines().filter(line -> line.startsWith("Next cursor: "))
                .findFirst().orElseThrow().substring("Next cursor: ".length());
    }

    @Test
    void historyProjectsStoppedCoverageWithoutAnOperationStatusRead() {
        var active = storedSuccess("active", ScanJobType.ACTIVE_SCAN);
        var http = storedSuccess("http", ScanJobType.SPIDER_SCAN);
        scanJobStore.upsertAll(List.of(active, http));
        TestPostgresJobStore.saveObservation(active, EngineState.STOPPED_OUTCOME_UNKNOWN, 35);
        TestPostgresJobStore.saveObservation(http, EngineState.STOPPED_OUTCOME_UNKNOWN, null);
        service.recordReportArtifact("/reports/run.html", "html", "https://example.test/run", Map.of());

        assertThat(service.getHistoryEntry("job:active"))
                .contains("Status: stopped", "lastKnownProgress: 35", "scanOutcome: unknown")
                .doesNotContain("crawlOutcome", "lastKnownProgress: 100");
        assertThat(service.getHistoryEntry("job:http"))
                .contains("Status: stopped", "progress: unknown", "crawlOutcome: unknown")
                .doesNotContain("lastKnownProgress");
        assertThat(service.exportCustomerHandoff("review", null, 10))
                .contains("Readiness: CAVEAT", "Stopped, progress 35%, scan outcome unknown",
                        "Stopped, progress unknown, crawl outcome unknown", "Verify coverage before sign-off")
                .doesNotContain("Succeeded", "100%", "Browser crawl");
        var release = objectMapper.readTree(service.exportReleaseEvidence("review", null, 10));
        assertThat(release.at("/summary/byStatus/stopped").asInt()).isEqualTo(2);
        assertThat(release.at("/warnings").toString()).contains("Verify coverage before sign-off");
        assertThat(release.at("/entries").findValuesAsString("lastKnownProgress")).containsExactly("35");
    }

    @Test
    void historyAndTargetAccessRespectAStopBeforeTheNextPollButKeepPendingCancellation() {
        var active = runningJob("active", ScanJobType.ACTIVE_SCAN);
        active.recordTransientError("Awaiting verified terminal status from the ZAP companion.");
        scanJobStore.upsertAll(List.of(active));
        TestPostgresJobStore.saveObservation(active, EngineState.STOPPED_OUTCOME_UNKNOWN, 35);
        assertThat(service.listHistory("scan_job", "running", null, 1)).contains("Entries Returned: 0");
        assertThat(service.listHistory("scan_job", "stopped", null, 1)).contains("job:active ");
        assertThat(service.getHistoryEntry("job:active")).contains("Status: stopped", "lastKnownProgress: 35")
                .doesNotContain("Awaiting verified terminal status");

        service.setScanHistoryAccessBoundary(entry -> !"stopped".equals(entry.status()));
        assertThat(service.visibleScanTargetBaseUrls()).isEmpty();
        assertThat(service.hasVisibleScanEvidenceForTarget("https://example.test/run")).isFalse();

        var pending = runningJob("pending", ScanJobType.SPIDER_SCAN);
        pending.requestCancellation(Instant.now(), Instant.now().plusSeconds(30));
        scanJobStore.upsertAll(List.of(pending));
        TestPostgresJobStore.saveObservation(pending, EngineState.STOPPED_OUTCOME_UNKNOWN, 75);
        assertThat(service.listHistory("scan_job", "running", null, 1))
                .contains("job:pending ").doesNotContain("job:active", "Next cursor:");
        assertThat(service.visibleScanTargetBaseUrls()).containsExactly("https://example.test/run");
    }

    @Test
    void statusPagesSkipConflictingSuccessesAcrossBatchesAndDoNotAdvertiseEmptyPages() {
        ledgerProperties.setMaxListEntries(40);
        var older = storedSuccess("a-http", ScanJobType.SPIDER_SCAN);
        var jobs = new ArrayList<ScanJob>();
        jobs.add(older);
        for (int i = 0; i < 40; i++) jobs.add(storedSuccess("b-" + i, ScanJobType.ACTIVE_SCAN));
        var newer = storedSuccess("c-active", ScanJobType.ACTIVE_SCAN);
        jobs.add(newer);
        scanJobStore.upsertAll(jobs);
        TestPostgresJobStore.saveObservation(newer, EngineState.STOPPED_OUTCOME_UNKNOWN, 35);
        TestPostgresJobStore.saveObservation(older, EngineState.STOPPED_OUTCOME_UNKNOWN, 61);
        TestPostgresJobStore.saveObservation(jobs.get(1), EngineState.FINISHED, 100);

        String first = service.listHistory("scan_job", "STOPPED", null, 1);
        assertThat(first).contains("1. job:c-active ", "Scan Outcome: unknown", "Progress: 35%")
                .doesNotContain("job:b-", "100%");
        String last = service.listHistory("scan_job", "STOPPED", null, 1, null, null, nextCursor(first));
        assertThat(last).contains("1. job:a-http ", "Crawl Outcome: unknown").doesNotContain("Next cursor:");
        assertThat(service.listHistory("scan_job", "succeeded", null, 40))
                .contains("Entries Returned: 40", "job:b-0 ")
                .doesNotContain("job:c-active", "job:a-http", "Next cursor:");
    }

    @ParameterizedTest
    @CsvSource({
            "TRACKING_LOST,ACTIVE_SCAN,35,35%",
            "TRACKING_LOST,SPIDER_SCAN,0,0%",
            "START_OUTCOME_UNKNOWN,CLIENT_SPIDER,,unknown",
            "START_OUTCOME_UNKNOWN,AJAX_SPIDER,,unavailable"
    })
    void historyFirstShowsVerifiedStopWithoutReleasingTheQueueHold(
            ScanJobStatus hold, ScanJobType type, Integer progress, String expected) {
        var job = heldJob("held", type, hold);
        scanJobStore.upsertAll(List.of(job));
        TestPostgresJobStore.saveObservation(job, EngineState.STOPPED_OUTCOME_UNKNOWN, progress);

        assertThat(readStoppedHistory("zap_scan_history_list").asString())
                .contains("job:held ", "Status: stopped", "Queue Control State: " + hold, "Progress: " + expected)
                .doesNotContain("Tracking lost.", "Next cursor:");
        assertThat(service.listHistory("scan_job", hold.name(), null, 1)).contains("Entries Returned: 0");
        assertThat(service.getHistoryEntry("job:held"))
                .contains("Status: stopped", "queueControlState: " + hold, "reconciliationVersion: 0")
                .doesNotContain("lastError:", "Tracking lost.");
        var exported = readStoppedHistory("zap_scan_history_export");
        assertThat(exported.at("/entries/0/status").asString()).isEqualTo("stopped");
        var metadata = exported.at("/entries/0/metadata");
        assertThat(metadata.path("queueControlState").asString()).isEqualTo(hold.name());
        if (progress == null) {
            assertThat(metadata.has("lastKnownProgress")).isFalse();
            assertThat(metadata.path("progress").asString()).isEqualTo(expected);
        } else {
            assertThat(metadata.path("lastKnownProgress").asString()).isEqualTo(progress.toString());
        }
        assertThat(service.exportCustomerHandoff("review", null, 1))
                .contains("Stopped, progress " + expected, "outcome unknown (ZAP reports stopped)",
                        "Terminal queued scans: 0", "[ ] No unfinished queued scans", "queue slot still held")
                .doesNotContain("wait for completion", "Tracking lost.");
        var release = objectMapper.readTree(service.exportReleaseEvidence("review", null, 1));
        assertThat(release.at("/summary/byStatus/stopped").asInt()).isOne();
        assertThat(release.at("/summary/nonTerminalScanJobs").asInt()).isOne();
        assertThat(release.at("/warnings").toString()).contains("queue slot").doesNotContain("wait for completion");
        var stored = scanJobStore.load("held").orElseThrow();
        assertThat(stored.getStatus()).isEqualTo(hold);
        assertThat(stored.getCompletedAt()).isNull();
        assertThat(stored.getLaunchAttempt().resolutionVersion()).isZero();

        service.setScanHistoryAccessBoundary(entry -> !"stopped".equals(entry.status()));
        assertThat(service.listHistory("scan_job", null, null, 1)).contains("Entries Returned: 0");
        assertThat(service.visibleScanTargetBaseUrls()).isEmpty();
        assertThatThrownBy(() -> service.getHistoryEntry("job:held")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void historyProjectsInterruptionBeforeSettlementAndPreservesAnEarlierFinal() {
        var held = heldJob("held", ScanJobType.SPIDER_SCAN, ScanJobStatus.TRACKING_LOST);
        var running = runningJob("running", ScanJobType.ACTIVE_SCAN);
        running.updateProgress(62);
        running.requestCancellation(Instant.now(), Instant.now().plusSeconds(30));
        var complete = storedSuccess("complete", ScanJobType.SPIDER_SCAN);
        scanJobStore.upsertAll(List.of(held, running, complete));
        TestPostgresJobStore.saveObservation(held, EngineState.INTERRUPTED, 35);
        TestPostgresJobStore.saveObservation(running, EngineState.INTERRUPTED, null);
        TestPostgresJobStore.saveObservation(complete, EngineState.INTERRUPTED, 67);

        assertThat(service.listHistory("scan_job", "InTeRrUpTeD", null, 5))
                .contains("Entries Returned: 2", "job:held ", "job:running ", "Status: interrupted",
                        "Progress: 35%", "Progress: 62%", "Crawl Outcome: UNCONFIRMED", "Scan Outcome: UNCONFIRMED")
                .doesNotContain("job:complete ");
        assertThat(service.listHistory("scan_job", "running", null, 5)).contains("Entries Returned: 0");
        assertThat(service.listHistory("scan_job", "tracking_lost", null, 5)).contains("Entries Returned: 0");
        assertThat(service.getHistoryEntry("job:complete")).contains("Status: succeeded");
        assertThat(service.getHistoryEntry("job:held")).contains("queueControlState: TRACKING_LOST",
                "crawlOutcome: UNCONFIRMED", "lastKnownProgress: 35");
        assertThat(scanJobStore.listUnfinished()).hasSize(2);
        var release = objectMapper.readTree(service.exportReleaseEvidence("review", null, 5));
        assertThat(release.at("/summary/byStatus/interrupted").asInt()).isEqualTo(2);
        assertThat(release.at("/summary/nonTerminalScanJobs").asInt()).isEqualTo(2);
        assertThat(release.at("/warnings").toString()).contains("interrupted run still holds its queue slot");
    }

    private JsonNode readStoppedHistory(String toolName) {
        var tool = new ScanHistoryMcpToolsService(service);
        var callback = Arrays.stream(MethodToolCallbackProvider.builder().toolObjects(tool).build().getToolCallbacks())
                .filter(item -> toolName.equals(item.getToolDefinition().name())).findFirst().orElseThrow();
        var schema = objectMapper.readTree(callback.getToolDefinition().inputSchema());
        assertThat(schema.at("/properties/status/description").asString()).contains("stopped");
        var filters = Map.of("evidenceType", "scan_job", "status", "STOPPED", "limit", 1);
        return objectMapper.readTree(callback.call(objectMapper.writeValueAsString(filters)));
    }

    @ParameterizedTest
    @EnumSource(value = ScanJobStatus.class, names = {"START_OUTCOME_UNKNOWN", "TRACKING_LOST"})
    void heldStatusPaginationSkipsProjectedStopsAndNeverOffersAnEmptyPage(ScanJobStatus hold) {
        var older = heldJob("a-held", ScanJobType.ACTIVE_SCAN, hold);
        var middle = heldJob("b-held", ScanJobType.ACTIVE_SCAN, hold);
        var newer = heldJob("c-held", ScanJobType.ACTIVE_SCAN, hold);
        scanJobStore.upsertAll(List.of(older, middle, newer));
        TestPostgresJobStore.saveObservation(older, EngineState.STOPPED_OUTCOME_UNKNOWN, 21);
        TestPostgresJobStore.saveObservation(newer, EngineState.STOPPED_OUTCOME_UNKNOWN, 54);

        assertThat(service.listHistory("scan_job", hold.name(), null, 1))
                .contains("job:b-held ").doesNotContain("job:a-held ", "job:c-held ", "Next cursor:");
        String first = service.listHistory("scan_job", "stopped", null, 1);
        assertThat(first).contains("job:c-held ", "Progress: 54%").doesNotContain("job:b-held ", "job:a-held ");
        assertThat(service.listHistory("scan_job", "stopped", null, 1, null, null, nextCursor(first)))
                .contains("job:a-held ", "Progress: 21%").doesNotContain("Next cursor:", "job:c-held ", "job:b-held ");
    }

    @Test
    void stopRequiresTheExactReceiptAndANonFutureObservationAfterAStopReservation() {
        var hold = ScanJobStatus.TRACKING_LOST;
        var other = heldJob("other", ScanJobType.ACTIVE_SCAN, hold);
        var wrongComponent = heldJob("wrong-component", ScanJobType.CLIENT_SPIDER, hold);
        var otherSession = heldJob("other-session", ScanJobType.ACTIVE_SCAN, hold);
        var fenced = heldJob("fenced", ScanJobType.ACTIVE_SCAN, hold);
        var future = heldJob("future", ScanJobType.ACTIVE_SCAN, hold);
        var origin = other.getLaunchAttempt().acceptanceOrigin();
        wrongComponent.restoreLaunchAttempt(other.getLaunchAttempt());
        otherSession.restoreLaunchAttempt(new ScanJob.LaunchAttempt("other-session", "fixture", Instant.now(), 0)
                .withAcceptanceOrigin(new ScanJob.AcceptanceOrigin(origin.instanceId(), UUID.randomUUID(),
                        origin.observationRunId())));
        var attempt = fenced.getLaunchAttempt();
        fenced.restoreLaunchAttempt(new ScanJob.LaunchAttempt(attempt.id(), attempt.controllerId(), attempt.dispatchedAt(),
                1, null, null, attempt.acceptanceOrigin(), new ScanJob.CrawlStop(1, true)));
        scanJobStore.upsertAll(List.of(other, wrongComponent, otherSession, fenced, future));
        for (var job : List.of(other, fenced, future)) {
            TestPostgresJobStore.saveObservation(job, EngineState.STOPPED_OUTCOME_UNKNOWN, 35);
        }
        new JdbcTemplate(TestPostgresJobStore.dataSource()).update("""
                UPDATE scan_engine_observations SET source_observed_at = CURRENT_TIMESTAMP + INTERVAL '1 day'
                WHERE observation_run_id = ?
                """, future.getLaunchAttempt().acceptanceOrigin().observationRunId().toString());

        assertThat(service.listHistory("scan_job", "stopped", null, 5))
                .contains("Entries Returned: 1", "job:other ");
        assertThat(service.listHistory("scan_job", "tracking_lost", null, 5))
                .contains("job:wrong-component ", "job:other-session ", "job:fenced ", "job:future ")
                .doesNotContain("job:other ");
    }

    @Test
    void invisibleObservationCannotBeMistakenForAnAbsentObservation() {
        var job = storedSuccess("saved", ScanJobType.ACTIVE_SCAN);
        scanJobStore.upsertAll(List.of(job));
        TestPostgresJobStore.saveObservation(job, EngineState.STOPPED_OUTCOME_UNKNOWN, 35);
        var dataSource = TestPostgresJobStore.dataSource();
        new TransactionTemplate(new DataSourceTransactionManager(dataSource)).executeWithoutResult(transaction -> {
            transaction.setRollbackOnly();
            var jdbc = new JdbcTemplate(dataSource);
            jdbc.execute("CREATE ROLE history_reader_fixture NOLOGIN");
            jdbc.execute("GRANT SELECT ON scan_jobs, scan_engine_observations TO history_reader_fixture");
            jdbc.execute("SET LOCAL SESSION AUTHORIZATION history_reader_fixture");
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM scan_engine_observations", Integer.class)).isZero();
            assertThatThrownBy(() -> service.getHistoryEntry("job:saved"))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("observation access");
        });
        assertThat(service.getHistoryEntry("job:saved")).contains("Status: stopped", "lastKnownProgress: 35");
    }

    @Test
    void historyNeverCombinesAnOldQueueHoldWithANewerCompanionStop() {
        var job = heldJob("held", ScanJobType.ACTIVE_SCAN, ScanJobStatus.TRACKING_LOST);
        scanJobStore.upsertAll(List.of(job));
        service.setScanJobAccessBoundary(candidate -> {
            // Simulate a concurrent reconciliation between the two reads.
            job.confirmTrackingLostStopped(new ScanJob.StopConfirmation("operator", "Verified termination"));
            scanJobStore.upsertAll(List.of(job));
            TestPostgresJobStore.saveObservation(job, EngineState.STOPPED_OUTCOME_UNKNOWN, 35);
            return true;
        });
        assertThatThrownBy(() -> service.getHistoryEntry("job:held"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("changed");
        service.setScanJobAccessBoundary(null);
        assertThat(service.getHistoryEntry("job:held")).contains("Status: cancelled").doesNotContain("queueControlState");
    }

    @Test
    void observationReadFailureCannotSilentlyPresentStaleHistoryAndTheNextReadRecovers() {
        var job = heldJob("held", ScanJobType.ACTIVE_SCAN, ScanJobStatus.TRACKING_LOST);
        scanJobStore.upsertAll(List.of(job));
        TestPostgresJobStore.saveObservation(job, EngineState.STOPPED_OUTCOME_UNKNOWN, 35);
        var dataSource = TestPostgresJobStore.dataSource();
        new TransactionTemplate(new DataSourceTransactionManager(dataSource)).executeWithoutResult(transaction -> {
            transaction.setRollbackOnly();
            // Shadow the observation table on this connection only. Ordinary job reads still work.
            new JdbcTemplate(dataSource).execute("CREATE TEMP TABLE scan_engine_observations (x int) ON COMMIT DROP");
            RequestIdentityHolder.set("other", "other");
            assertThatThrownBy(() -> service.getHistoryEntry("job:held")).isInstanceOf(IllegalArgumentException.class);
            RequestIdentityHolder.set("client-a", "client-a");
            assertThatThrownBy(() -> service.getHistoryEntry("job:held")).isInstanceOf(DataAccessException.class);
        });
        assertThat(service.getHistoryEntry("job:held")).contains("Status: stopped", "lastKnownProgress: 35");
        assertThat(scanJobStore.load("held").orElseThrow().getStatus()).isEqualTo(ScanJobStatus.TRACKING_LOST);
    }

    @Test
    void lostTrackingWithoutACompanionDistinguishesMeasuredZeroFromMissingProgress() {
        var unknown = new ScanJob("unknown", ScanJobType.ACTIVE_SCAN, Map.of(), Instant.now(), 1, "client-a", null);
        var zero = new ScanJob("zero", ScanJobType.ACTIVE_SCAN, Map.of(), Instant.now(), 1, "client-a", null);
        unknown.markRunning("7");
        zero.markRunning("8");
        zero.updateProgress(0);
        unknown.markTrackingLost();
        zero.markTrackingLost();
        scanJobStore.upsertAll(List.of(unknown, zero));

        assertThat(service.getHistoryEntry("job:unknown")).contains("progress: unknown")
                .doesNotContain("Last known progress:", "lastKnownProgress:");
        assertThat(service.getHistoryEntry("job:zero")).contains("Last known progress: 0%.", "lastKnownProgress: 0");
    }

    private ScanJob heldJob(String id, ScanJobType type, ScanJobStatus hold) {
        var job = runningJob(id, type);
        if (hold == ScanJobStatus.TRACKING_LOST) job.markTrackingLost();
        else job.markLaunchUnknown("Awaiting a verified receipt.");
        return job;
    }

    private ScanJob storedSuccess(String id, ScanJobType type) {
        var job = runningJob(id, type);
        job.markSucceeded(100);
        return job;
    }

    private ScanJob runningJob(String id, ScanJobType type) {
        var job = new ScanJob(id, type, Map.of("targetUrl", "https://example.test/run"),
                Instant.now(), 1, "client-a", null);
        job.beginLaunch(new ScanJob.LaunchAttempt(UUID.randomUUID().toString(), "fixture", Instant.now(), 0)
                .withAcceptanceOrigin(new ScanJob.AcceptanceOrigin(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID())));
        job.markRunning("7");
        return job;
    }

    @Test
    void ajaxHistoryDoesNotPresentQueueLifecycleAsCrawlProgress() {
        for (ScanJobStatus status : List.of(ScanJobStatus.STOPPED, ScanJobStatus.SUCCEEDED, ScanJobStatus.CANCELLED)) {
            ScanJob job = new ScanJob(
                    "ajax-" + status,
                    ScanJobType.AJAX_SPIDER,
                    Map.of("targetUrl", "https://spa.example.com/" + status),
                    Instant.now(),
                    3,
                    "client-a",
                    null
            );
            job.markRunning("ajax-spider:1");
            if (status == ScanJobStatus.STOPPED) {
                job.markStopped(100);
            } else if (status == ScanJobStatus.SUCCEEDED) {
                job.markSucceeded(100);
            } else {
                job.updateProgress(100);
                job.markCancelled();
            }
            scanJobStore.upsertAll(List.of(job));
            service.recordReportArtifact("/zap/wrk/ajax.html", "traditional-html-plus",
                    job.getParameters().get("targetUrl"), Map.of());

            String detail = service.getHistoryEntry("job:" + job.getId());
            String handoff = service.exportCustomerHandoff("ajax-check", "/" + status, 10);

            assertThat(detail).contains("progress: unavailable").doesNotContain("lastKnownProgress");
            assertThat(handoff).contains("progress unavailable").doesNotContain("100%");
            if (status == ScanJobStatus.STOPPED || status == ScanJobStatus.SUCCEEDED) {
                assertThat(detail).contains("Status: stopped", "crawlOutcome: unknown (ZAP reports stopped)");
                assertThat(service.listHistory("scan_job", "stopped", null, 10))
                        .contains("Crawl Outcome: unknown (ZAP reports stopped)");
                assertThat(service.listHistory("scan_job", "succeeded", null, 10))
                        .doesNotContain("job:ajax-" + status);
                assertThat(handoff).contains("crawl outcome unknown (ZAP reports stopped)")
                        .contains("Browser crawl completion is unconfirmed")
                        .contains("Readiness: CAVEAT");
            } else {
                assertThat(detail).contains("Status: cancelled");
                assertThat(handoff).contains("Cancelled");
            }
        }
    }

    @Test
    void clientHistoryPreservesNativeProgressWithoutClaimingSuccessfulCoverage() {
        ScanJob job = new ScanJob("client-job", ScanJobType.CLIENT_SPIDER,
                Map.of("targetUrl", "https://spa.example.com/client"), Instant.now(), 3, "client-a", null);
        job.markRunning("7");
        job.markStopped(100);
        scanJobStore.upsertAll(List.of(job));
        service.recordReportArtifact("/zap/wrk/client.html", "traditional-html-plus",
                job.getParameters().get("targetUrl"), Map.of());

        assertThat(service.getHistoryEntry("job:client-job"))
                .contains("Status: stopped", "Backend Reference: 7", "lastKnownProgress: 100",
                        "crawlOutcome: unknown (ZAP reports stopped)")
                .doesNotContain("authenticated: true", "Status: succeeded");
        assertThat(service.exportCustomerHandoff("client-check", "/client", 10))
                .contains("crawl outcome unknown (ZAP reports stopped)", "Browser crawl completion is unconfirmed", "Readiness: CAVEAT");
    }

    @Test
    void lostTrackingExplainsLastKnownProgressInHistoryAndEvidence() {
        ScanJob job = new ScanJob("held-job", ScanJobType.CLIENT_SPIDER,
                Map.of("targetUrl", "https://spa.example.com/client"), Instant.now(), 3, "client-a", null);
        job.markRunning("0");
        job.updateProgress(7);
        job.markTrackingLost();
        scanJobStore.upsertAll(List.of(job));

        String expected = "Tracking lost. Final scan result unknown. Last known progress: 7%.";
        assertThat(service.listHistory("scan_job", "tracking_lost", null, 10)).contains(expected);
        assertThat(service.getHistoryEntry("job:held-job")).contains(expected);
        assertThat(service.exportCustomerHandoff("example", null, 10)).contains(expected)
                .doesNotContain("wait for completion", "crawl outcome unknown (ZAP reports stopped)");
        assertThat(service.exportReleaseEvidence("example", null, 10)).contains("Tracking lost. Final scan result unknown.")
                .doesNotContain("wait for completion");
        JsonNode exported = objectMapper.readTree(service.exportHistory("scan_job", "tracking_lost", null, 10));
        assertThat(exported.at("/entries/0/status").asString()).isEqualTo("tracking_lost");
        assertThat(exported.at("/entries/0/metadata/lastKnownProgress").asString()).isEqualTo("7");
    }

    @Test
    void confirmedStopRetainsOperatorEvidenceAndUnknownProgressInHistory() {
        ScanJob job = new ScanJob("job-7", ScanJobType.ACTIVE_SCAN, Map.of(), Instant.now(), 1, "client-a", null);
        job.beginLaunch(new ScanJob.LaunchAttempt("attempt-7", "controller", Instant.now(), 0));
        job.markRunning("7");
        job.markTrackingLost();
        scanJobStore.upsertAll(List.of(job));
        RequestIdentityHolder.set("operator", "other-workspace");
        assertThatThrownBy(() -> service.getHistoryEntry("job:job-7"))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("No scan history entry found for ID: job:job-7");
        RequestIdentityHolder.set("operator", "client-a");
        assertThat(service.getHistoryEntry("job:job-7"))
                .contains("launchAttemptId: attempt-7", "reconciliationVersion: 0");
        job.confirmTrackingLostStopped(new ScanJob.StopConfirmation("operator", "Verified the original execution ended"));
        scanJobStore.upsertAll(List.of(job));

        Instant completedAt = scanJobStore.loadStrict(job.getId()).orElseThrow().getCompletedAt();
        assertThat(completedAt).isNotNull().isEqualTo(job.getCompletedAt());
        assertThat(service.getHistoryEntry("job:job-7"))
                .contains("Status: cancelled", "Recorded At: " + completedAt + "\n", "confirmedStoppedBy: operator",
                        "confirmationReason: Verified the original execution ended", "scanOutcome: unknown")
                .doesNotContain("lastKnownProgress", "launchAttemptId", "reconciliationVersion");
        assertThat(service.listHistory("scan_job", null, null, 1, job.getCompletedAt().toString(), null, null))
                .contains("1. job:job-7 [scan_job]");
    }

    @Test
    void clientHistoryMarksCrawlsWithAConfiguredUserAsAuthenticated() {
        ScanJob job = new ScanJob("client-auth-job", ScanJobType.CLIENT_SPIDER,
                Map.of("targetUrl", "https://spa.example.com/client", "contextName", "Application", "userName", "alice"),
                Instant.now(), 3, "client-a", null);
        job.markRunning("8");
        scanJobStore.upsertAll(List.of(job));

        assertThat(service.getHistoryEntry("job:client-auth-job"))
                .contains("Backend Reference: 8", "authenticated: true");
    }

    @Test
    void hiddenJobCannotSupplyTargetEvidenceButAnotherVisibleJobCan() {
        String target = "https://example.test/app";
        var parameters = Map.of("targetUrl", target);
        scanJobStore.upsertAll(List.of(new ScanJob("7", ScanJobType.SPIDER_SCAN,
                parameters, Instant.now(), 1, "client-a", null)));
        service.setScanHistoryAccessBoundary(entry -> !"job:7".equals(entry.id()));

        assertThat(service.listHistory(null, null, null, 10)).contains("Entries Returned: 0");
        assertThatThrownBy(() -> service.getHistoryEntry("job:7"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("No scan history entry");
        assertThat(service.visibleScanTargetBaseUrls()).isEmpty();
        assertThat(service.visibleScanTargetHosts()).isEmpty();
        assertThat(service.hasVisibleScanEvidenceForTarget(target)).isFalse();

        service.setScanJobAccessBoundary(job -> true);
        assertThat(service.hasVisibleScanEvidenceForTarget(target)).isFalse();

        scanJobStore.upsertAll(List.of(new ScanJob("8", ScanJobType.SPIDER_SCAN,
                parameters, Instant.now(), 1, "client-a", null)));
        assertThat(service.visibleScanTargetBaseUrls()).containsExactly(target);
        assertThat(service.hasVisibleScanEvidenceForTarget(target)).isTrue();
    }

    @Test
    void remappingTheSameRequesterCannotMoveJobHistoryOrSupplyTargetEvidence() {
        String privateTarget = "https://private.example.test/app";
        String legacyTarget = "https://legacy.example.test/app";
        Instant now = Instant.now();
        var pinned = new ScanJob("pinned", ScanJobType.SPIDER_SCAN, Map.of("targetUrl", privateTarget),
                now.minusSeconds(1), 1, "client-a", null).restoreRoutingIntent(
                new ScanJob.RoutingIntent(UUID.randomUUID(), UUID.randomUUID(), null, "client-a"));
        var legacy = new ScanJob("legacy", ScanJobType.SPIDER_SCAN, Map.of("targetUrl", legacyTarget),
                now, 1, "client-a", null);
        scanJobStore.upsertAll(List.of(pinned, legacy));
        assertThat(service.getHistoryEntry("job:pinned")).contains("Workspace: client-a");
        assertThat(service.hasVisibleScanEvidenceForTarget(privateTarget)).isTrue();

        var moved = new ApiKeyProperties.ApiKeyClient();
        moved.setClientId("client-a");
        moved.setWorkspaceId("team-b");
        var keys = new ApiKeyProperties();
        keys.setApiKeys(List.of(moved));
        var peerStore = TestPostgresJobStore.sameDatabaseStore();
        var peer = new ScanHistoryLedgerService(peerStore.historyStore(), peerStore, properties(),
                new ClientWorkspaceResolver(keys), new GatewayRecordFactory(), objectMapper);
        RequestIdentityHolder.set("client-a", "team-b");
        // A hidden lookahead row must not advertise a next page. Legacy jobs keep their existing mapping.
        assertThat(peer.listHistory("scan_job", null, null, 1))
                .contains("job:legacy").doesNotContain("Next cursor:", "job:pinned");
        assertThat(peer.visibleScanTargetBaseUrls()).containsExactly(legacyTarget);
        assertThat(peer.hasVisibleScanEvidenceForTarget(privateTarget)).isFalse();
        assertThatThrownBy(() -> peer.getHistoryEntry("job:pinned")).hasMessageContaining("No scan history entry");

        peer.setScanJobAccessBoundary(job -> {
            assertThat(job.getId()).isNotEqualTo("pinned");
            return true;
        });
        peer.setScanHistoryAccessBoundary(entry -> true);
        assertThatThrownBy(() -> peer.getHistoryEntry("job:pinned")).hasMessageContaining("No scan history entry");
        assertThat(peer.visibleScanTargetBaseUrls()).containsExactly(legacyTarget);
    }

    @Test
    void sharedWorkspaceTargetsRespectBothAccessRulesAndRetainEscapedPaths() {
        var writer = new ApiKeyProperties.ApiKeyClient();
        writer.setClientId("writer");
        writer.setWorkspaceId(" shared ");
        var keys = new ApiKeyProperties();
        keys.setApiKeys(List.of(writer));
        var ledger = new ScanHistoryLedgerService(historyStore, scanJobStore, properties(),
                new ClientWorkspaceResolver(keys), new GatewayRecordFactory(), objectMapper);
        RequestIdentityHolder.set("reader", "shared");
        String app = "https://example.test/app%207";
        String api = "https://api.test/v1";
        scanJobStore.upsertAll(List.of(new ScanJob("job-7", ScanJobType.SPIDER_SCAN,
                Map.of("targetUrl", app + "?view=summary"), Instant.now(), 1, "writer", null)));
        historyStore.append(historicalDirectEntry("run-7", "active_scan", "7",
                new TargetDescriptor(TargetDescriptor.Kind.WEB, api, "api.test"), "writer", "shared", Map.of()));

        assertThat(ledger.visibleScanTargetBaseUrls()).containsExactly(api, app);
        assertThat(ledger.hasVisibleScanEvidenceForTarget(app + "/child")).isTrue();
        assertThat(ledger.hasVisibleScanEvidenceForTarget(app + "0")).isFalse();
        assertThat(ledger.hasVisibleScanEvidenceForTarget(app + "/../other")).isFalse();
        assertThat(ledger.hasVisibleScanEvidenceForTarget("https://api.test:444/v1")).isFalse();

        ledger.setScanJobAccessBoundary(job -> !"job-7".equals(job.getId()));
        ledger.setScanHistoryAccessBoundary(entry -> !"run-7".equals(entry.id()));
        assertThat(ledger.hasVisibleScanEvidenceForTarget(app)).isFalse();
        assertThat(ledger.hasVisibleScanEvidenceForTarget(api)).isFalse();
        assertThat(ledger.visibleScanTargetHosts()).isEmpty();

        ledger.setScanJobAccessBoundary(job -> true);
        ledger.setScanHistoryAccessBoundary(entry -> true);
        assertThat(ledger.visibleScanTargetHosts()).containsExactly("api.test", "example.test");
        RequestIdentityHolder.set("reader", "other-workspace");
        assertThat(ledger.visibleScanTargetHosts()).isEmpty();
    }

    @Test
    void historicalDirectScansAndReportArtifactsRemainReadableAndExportable() throws Exception {
        historyStore.append(historicalDirectEntry(
                "hist_active_77", "active_scan", "active-77",
                new TargetDescriptor(TargetDescriptor.Kind.WEB, "https://api.example.com", "api.example.com"),
                "client-a", "client-a",
                Map.of("policy", "Baseline")
        ));
        service.recordReportArtifact(
                "/zap/wrk/zap-report-77.json",
                "traditional-json-plus",
                "https://api.example.com",
                Map.of("template", "traditional-json-plus")
        );

        String list = service.listHistory(null, null, "api.example.com", 10);
        String export = service.exportHistory(null, null, "api.example.com", 10);
        JsonNode root = objectMapper.readTree(export);

        assertThat(list)
                .contains("[scan_run]")
                .contains("[report_artifact]")
                .contains("active-77")
                .contains("/zap/wrk/zap-report-77.json");
        assertThat(root.path("version").asInt()).isEqualTo(1);
        assertThat(root.path("retentionDays").asInt()).isEqualTo(180);
        assertThat(root.path("entryCount").asInt()).isEqualTo(2);
        assertThat(root.path("entries").findValuesAsString("evidenceType"))
                .contains("scan_run", "report_artifact");
        assertThat(service.getHistoryEntry("hist_active_77"))
                .contains("Evidence Type: scan_run", "Status: started", "Execution Mode: direct", "Backend Reference: active-77");

        ledgerProperties.setRetentionDays(0);
        assertThat(service.listHistory(null, null, "api.example.com", 10))
                .contains("Report metadata and legacy scan records: pruning disabled");
    }

    @Test
    void repairingAReportPreservesItsPublicationTimeAndCannotReviveExpiredHistory() {
        Instant published = Instant.now().minus(2, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        String attempt = UUID.randomUUID().toString();
        var job = new ScanJob("job-7", ScanJobType.ACTIVE_SCAN, Map.of(), published, 1, "client-a", null);
        job.beginLaunch(new ScanJob.LaunchAttempt(attempt, "controller", published, 0));
        job.markRunning("7");
        job.markSucceeded(100);
        String id = "hist_" + attempt;
        String path = "/zap/wrk/report-7.json";
        String hash = "a".repeat(64);

        service.ensureRetainedReport(job, path, hash, published);
        assertThat(historyStore.load(id).orElseThrow().recordedAt()).isEqualTo(published);
        ledgerProperties.setRetentionDays(1);
        service.listHistory("report_artifact", null, null, 10);
        assertThat(historyStore.load(id)).isEmpty();
        service.ensureRetainedReport(job, path, hash, published);
        assertThat(historyStore.load(id)).isEmpty();
    }

    @Test
    void evidenceMetadataEnricherAppliesToReportAndQueuedEvidence() throws Exception {
        EvidenceMetadataEnricher failingEnricher = request -> {
            throw new IllegalStateException("metadata extension failed");
        };
        EvidenceMetadataEnricher enricher = request -> Map.of(
                "extensionProvider", "test-evidence-extension",
                "extensionEvidenceType", request.evidenceType(),
                "extensionStatus", request.status(),
                "extensionTarget", request.targetUrl() == null ? "none" : request.targetUrl(),
                "existing", "extension-must-not-rewrite-core-metadata",
                "template", "extension-must-not-rewrite-core-metadata"
        );
        ScanHistoryLedgerService enrichedService = new ScanHistoryLedgerService(
                historyStore,
                scanJobStore,
                properties(),
                new ClientWorkspaceResolver(new ApiKeyProperties()),
                new GatewayRecordFactory(),
                objectMapper,
                List.of(failingEnricher, enricher)
        );

        enrichedService.recordReportArtifact(
                "/zap/wrk/zap-report-extension.json",
                "traditional-json-plus",
                "https://api.example.com",
                Map.of("existing", "kept", "template", "core-template")
        );
        ScanJob job = new ScanJob(
                "job-extension",
                ScanJobType.ACTIVE_SCAN,
                Map.of("targetUrl", "https://api.example.com/queued"),
                Instant.parse("2026-05-06T00:00:00Z"),
                3,
                "client-a",
                "idem-extension"
        );
        job.markRunning("zap-extension");
        scanJobStore.upsertAll(java.util.List.of(job));

        JsonNode root = objectMapper.readTree(enrichedService.exportHistory(null, null, "api.example.com", 10));

        assertThat(metadataFor(root, "report_artifact"))
                .containsEntry("existing", "kept")
                .containsEntry("extensionProvider", "test-evidence-extension")
                .containsEntry("extensionTarget", "https://api.example.com")
                .containsEntry("extensionEvidenceType", "report_artifact")
                .containsEntry("extensionStatus", "generated")
                .containsEntry("template", "core-template");
        assertThat(metadataFor(root, "scan_job"))
                .containsEntry("extensionEvidenceType", "scan_job")
                .containsEntry("extensionStatus", "running")
                .containsEntry("extensionTarget", "https://api.example.com/queued");
    }

    @Test
    void defaultWorkspaceBoundaryFiltersStoredAndJobDerivedHistory() {
        historyStore.append(historicalDirectEntry("hist_spider_a", "spider", "spider-client-a",
                new TargetDescriptor(TargetDescriptor.Kind.WEB, "https://a.example.com", "a.example.com"),
                "client-a", "client-a", Map.of()));
        historyStore.append(historicalDirectEntry("hist_spider_b", "spider", "spider-client-b",
                new TargetDescriptor(TargetDescriptor.Kind.WEB, "https://b.example.com", "b.example.com"),
                "client-b", "client-b", Map.of()));
        ScanJob clientBJob = new ScanJob(
                "job-client-b",
                ScanJobType.ACTIVE_SCAN,
                Map.of("targetUrl", "https://b.example.com/queued"),
                Instant.parse("2026-05-06T00:00:00Z"),
                3,
                "client-b",
                "idem-b"
        );
        scanJobStore.upsertAll(java.util.List.of(clientBJob));

        RequestIdentityHolder.set("client-a", "client-a");
        String list = service.listHistory(null, null, null, 10);

        assertThat(list)
                .contains("spider-client-a")
                .doesNotContain("spider-client-b", "job:job-client-b", "b.example.com");
    }

    private ScanHistoryLedgerProperties properties() {
        ScanHistoryLedgerProperties properties = new ScanHistoryLedgerProperties();
        properties.setMaxListEntries(10);
        properties.setMaxExportEntries(10);
        return properties;
    }

    private ScanHistoryEntry historicalDirectEntry(String id, String operationKind, String backendReference,
                                                   TargetDescriptor target, String clientId, String workspaceId,
                                                   Map<String, String> metadata) {
        return new ScanHistoryEntry(id, Instant.now(), "scan_run", operationKind, "started", "zap", target,
                "direct", backendReference, null, null, null, null, clientId, workspaceId, metadata);
    }

    private Map<String, String> metadataFor(JsonNode root, String evidenceType) {
        for (JsonNode entry : root.path("entries")) {
            if (evidenceType.equals(entry.path("evidenceType").asString())) {
                ObjectMapper mapper = new ObjectMapper();
                return mapper.convertValue(
                        entry.path("metadata"),
                        mapper.getTypeFactory().constructMapType(Map.class, String.class, String.class)
                );
            }
        }
        throw new AssertionError("No entry found for evidence type " + evidenceType);
    }

    @Test
    void releaseEvidenceBundleSummarizesEntriesAndWarnings() throws Exception {
        ScanJob runningJob = new ScanJob(
                "job-release-running",
                ScanJobType.ACTIVE_SCAN,
                Map.of("targetUrl", "https://api.example.com/queued"),
                Instant.parse("2026-05-06T00:00:00Z"),
                3,
                "client-a",
                "release-idem"
        );
        runningJob.incrementAttempts();
        runningJob.markRunning("zap-active-release");
        scanJobStore.upsertAll(java.util.List.of(runningJob));
        historyStore.append(historicalDirectEntry(
                "hist_active_release", "active_scan", "active-release",
                new TargetDescriptor(TargetDescriptor.Kind.WEB, "https://api.example.com", "api.example.com"),
                "client-a", "client-a",
                Map.of("policy", "Baseline")
        ));
        service.recordReportArtifact(
                "/zap/wrk/release-report.json",
                "traditional-json-plus",
                "https://api.example.com",
                Map.of("template", "traditional-json-plus")
        );

        String bundle = service.exportReleaseEvidence("pilot-alpha", "api.example.com", 10);
        JsonNode root = objectMapper.readTree(bundle);

        assertThat(root.path("purpose").asString()).isEqualTo("release_evidence");
        assertThat(root.path("releaseName").asString()).isEqualTo("pilot-alpha");
        assertThat(root.path("summary").path("entryCount").asInt()).isEqualTo(3);
        assertThat(root.path("summary").path("byEvidenceType").path("scan_job").asInt()).isEqualTo(1);
        assertThat(root.path("summary").path("byEvidenceType").path("scan_run").asInt()).isEqualTo(1);
        assertThat(root.path("summary").path("byEvidenceType").path("report_artifact").asInt()).isEqualTo(1);
        assertThat(root.path("summary").path("hasScanEvidence").asBoolean()).isTrue();
        assertThat(root.path("summary").path("hasReportArtifact").asBoolean()).isTrue();
        assertThat(root.path("summary").path("nonTerminalScanJobs").asInt()).isEqualTo(1);
        assertThat(root.path("entries").findValuesAsString("id"))
                .contains("job:job-release-running");
        assertThat(root.path("warnings").toString())
                .contains("not terminal")
                .doesNotContain("No report artifact");
    }

    @Test
    void releaseEvidenceBundleWarnsWhenEvidenceIsIncomplete() throws Exception {
        historyStore.append(historicalDirectEntry(
                "hist_spider_only", "spider", "spider-only",
                new TargetDescriptor(TargetDescriptor.Kind.WEB, "https://scan-only.example.com", "scan-only.example.com"),
                "client-a", "client-a",
                Map.of()
        ));

        JsonNode scanOnly = objectMapper.readTree(
                service.exportReleaseEvidence(null, "scan-only.example.com", 5)
        );
        JsonNode empty = objectMapper.readTree(
                service.exportReleaseEvidence("empty-release", "missing.example.com", 5)
        );

        assertThat(scanOnly.path("releaseName").asString()).isEqualTo("unnamed-release");
        assertThat(scanOnly.path("summary").path("hasScanEvidence").asBoolean()).isTrue();
        assertThat(scanOnly.path("summary").path("hasReportArtifact").asBoolean()).isFalse();
        assertThat(scanOnly.path("warnings").toString())
                .contains("No report artifact")
                .doesNotContain("No scan evidence");
        assertThat(empty.path("summary").path("entryCount").asInt()).isZero();
        assertThat(empty.path("warnings").toString())
                .contains("No scan history entries matched");
    }

    @Test
    void customerHandoffOmitsInternalLedgerFieldsAndRawMetadata() {
        ScanJob job = new ScanJob(
                "job-customer-safe",
                ScanJobType.SPIDER_SCAN,
                Map.of("targetUrl", "https://shop.example.com"),
                Instant.parse("2026-05-06T00:00:00Z"),
                2,
                "client-a",
                "customer-idem-key"
        );
        job.incrementAttempts();
        job.markRunning("zap-spider-9");
        job.markSucceeded(100);
        scanJobStore.upsertAll(java.util.List.of(job));
        service.recordReportArtifact(
                "/zap/wrk/internal-report.html",
                "traditional-html-plus",
                "https://shop.example.com",
                Map.of("template", "traditional-html-plus", "internalTicket", "SEC-123")
        );

        String handoff = service.exportCustomerHandoff("pilot-public", "shop.example.com", 10);

        assertThat(handoff)
                .contains("Customer Evidence Handoff")
                .contains("Handoff: pilot-public")
                .contains("Evidence Window: filtered selection")
                .contains("Readiness: PASS")
                .contains("https://shop.example.com")
                .contains("Queued Scan: Spider Scan")
                .contains("Succeeded, progress 100%")
                .contains("HTML report generated")
                .contains(
                        "Acceptance Checklist",
                        "- [x] Evidence window has entries",
                        "- [x] Scan evidence is included",
                        "- [x] Report evidence is included",
                        "- [x] At least one target has scan and report evidence",
                        "- [x] Terminal queued scan evidence is included",
                        "- [x] No target relies only on direct scan launch evidence",
                        "- [x] No unfinished queued scans",
                        "- [x] Evidence window stayed within export limit",
                        "Customer-Safe Redaction Contract",
                        "- Raw ledger IDs: excluded",
                        "- Internal artifact paths: excluded",
                        "- Raw metadata and idempotency keys: excluded",
                        "- Internal filter selector: excluded",
                        "Customer Package Contents",
                        "Attach reviewed report files separately")
                .doesNotContain(
                        "job-customer-safe",
                        "job:",
                        "zap-spider-9",
                        "client-a",
                        "workspace",
                        "backendReference",
                        "artifactLocation",
                        "customer-idem-key",
                        "idempotencyKey",
                        "/zap/wrk",
                        "SEC-123"
                );
    }

    @Test
    void customerHandoffChecklistFlagsMissingReportAndLimitRisk() {
        historyStore.append(historicalDirectEntry(
                "hist_spider_checklist", "spider", "spider-checklist-1",
                new TargetDescriptor(TargetDescriptor.Kind.WEB, "https://checklist.example.com", "checklist.example.com"),
                "client-a", "client-a",
                Map.of()
        ));

        String handoff = service.exportCustomerHandoff("pilot-checklist", "checklist.example.com", 1);

        assertThat(handoff)
                .contains(
                        "Readiness: FAIL",
                        "Acceptance Checklist",
                        "- [x] Evidence window has entries",
                        "- [x] Scan evidence is included",
                        "- [ ] Report evidence is included",
                        "- [ ] At least one target has scan and report evidence",
                        "- [ ] Terminal queued scan evidence is included",
                        "- [ ] No target relies only on direct scan launch evidence",
                        "- [x] No unfinished queued scans",
                        "- [ ] Evidence window stayed within export limit",
                        "No report evidence was included",
                        "The handoff reached the export limit")
                .doesNotContain("spider-checklist-1");
    }

    @Test
    void customerHandoffFailsWhenScanAndReportTargetsDoNotMatch() {
        ScanJob job = new ScanJob(
                "job-target-a",
                ScanJobType.SPIDER_SCAN,
                Map.of("targetUrl", "https://scan-only.example.com"),
                Instant.parse("2026-05-06T00:00:00Z"),
                2,
                "client-a",
                "target-mismatch-idem"
        );
        job.incrementAttempts();
        job.markRunning("zap-spider-target-a");
        job.markSucceeded(100);
        scanJobStore.upsertAll(java.util.List.of(job));
        service.recordReportArtifact(
                "/zap/wrk/report-target-b.html",
                "traditional-html-plus",
                "https://report-only.example.com",
                Map.of("template", "traditional-html-plus")
        );

        String handoff = service.exportCustomerHandoff("pilot-mismatch", "example.com", 10);

        assertThat(handoff)
                .contains(
                        "Readiness: FAIL",
                        "- [x] Scan evidence is included",
                        "- [x] Report evidence is included",
                        "- [ ] At least one target has scan and report evidence",
                        "No target has both scan evidence and report evidence")
                .doesNotContain("job-target-a", "zap-spider-target-a", "target-mismatch-idem", "/zap/wrk");
    }

    @Test
    void customerHandoffCorrelatesDefaultPortsAndTrailingSlashes() {
        ScanJob job = new ScanJob(
                "job-normalized-target",
                ScanJobType.SPIDER_SCAN,
                Map.of("targetUrl", "https://normalize.example.com/"),
                Instant.parse("2026-05-06T00:00:00Z"),
                2,
                "client-a",
                "normalized-idem"
        );
        job.incrementAttempts();
        job.markRunning("zap-spider-normalized");
        job.markSucceeded(100);
        scanJobStore.upsertAll(java.util.List.of(job));
        service.recordReportArtifact(
                "/zap/wrk/normalized.html",
                "traditional-html-plus",
                "https://normalize.example.com:443",
                Map.of("template", "traditional-html-plus")
        );

        String handoff = service.exportCustomerHandoff("pilot-normalized", "normalize.example.com", 10);

        assertThat(handoff)
                .contains(
                        "Readiness: PASS",
                        "- [x] At least one target has scan and report evidence",
                        "- [x] Terminal queued scan evidence is included");
    }

    @Test
    void customerHandoffCaveatsMixedDirectAndQueuedTargetProof() {
        historyStore.append(historicalDirectEntry(
                "hist_spider_direct_target", "spider", "spider-direct-target",
                new TargetDescriptor(TargetDescriptor.Kind.WEB, "https://direct-only.example.com", "direct-only.example.com"),
                "client-a", "client-a",
                Map.of()
        ));
        service.recordReportArtifact(
                "/zap/wrk/direct-only.html",
                "traditional-html-plus",
                "https://direct-only.example.com",
                Map.of("template", "traditional-html-plus")
        );
        ScanJob queuedJob = new ScanJob(
                "job-queued-target",
                ScanJobType.SPIDER_SCAN,
                Map.of("targetUrl", "https://queued-complete.example.com"),
                Instant.parse("2026-05-06T00:00:00Z"),
                2,
                "client-a",
                "queued-complete-idem"
        );
        queuedJob.incrementAttempts();
        queuedJob.markRunning("zap-spider-queued-complete");
        queuedJob.markSucceeded(100);
        scanJobStore.upsertAll(java.util.List.of(queuedJob));
        service.recordReportArtifact(
                "/zap/wrk/queued-complete.html",
                "traditional-html-plus",
                "https://queued-complete.example.com",
                Map.of("template", "traditional-html-plus")
        );

        String handoff = service.exportCustomerHandoff("pilot-mixed-proof", "example.com", 10);

        assertThat(handoff)
                .contains(
                        "Readiness: CAVEAT",
                        "- [x] At least one target has scan and report evidence",
                        "- [x] Terminal queued scan evidence is included",
                        "- [ ] No target relies only on direct scan launch evidence",
                        "Some targets only have direct scan launch evidence",
                        "https://direct-only.example.com")
                .doesNotContain(
                        "spider-direct-target",
                        "job-queued-target",
                        "zap-spider-queued-complete",
                        "queued-complete-idem",
                        "/zap/wrk");
    }

    @Test
    void customerHandoffDoesNotEchoInternalArtifactPathFilters() {
        service.recordReportArtifact(
                "/zap/wrk/private/internal-report.html",
                "traditional-html-plus",
                "https://path-filter.example.com",
                Map.of("template", "traditional-html-plus")
        );
        historyStore.append(historicalDirectEntry(
                "hist_spider_private_filter", "spider", "spider-private-filter",
                new TargetDescriptor(TargetDescriptor.Kind.WEB, "https://path-filter.example.com", "path-filter.example.com"),
                "client-a", "client-a",
                Map.of()
        ));

        String handoff = service.exportCustomerHandoff(
                "pilot-path-filter",
                "/zap/wrk/private/internal-report.html",
                10
        );

        assertThat(handoff)
                .contains("Evidence Window: filtered selection")
                .contains("https://path-filter.example.com")
                .contains("HTML report generated")
                .doesNotContain(
                        "/zap/wrk",
                        "private/internal-report.html",
                        "spider-private-filter",
                        "Target Filter"
                );
    }

    @Test
    void customerHandoffFlagsDirectScanStartsAsLaunchEvidenceOnly() {
        historyStore.append(historicalDirectEntry(
                "hist_active_direct", "active_scan", "active-direct-1",
                new TargetDescriptor(TargetDescriptor.Kind.WEB, "https://direct.example.com", "direct.example.com"),
                "client-a", "client-a",
                Map.of("policy", "Baseline")
        ));
        service.recordReportArtifact(
                "/zap/wrk/direct-report.html",
                "traditional-html-plus",
                "https://direct.example.com",
                Map.of("template", "traditional-html-plus")
        );

        String handoff = service.exportCustomerHandoff("pilot-direct", "direct.example.com", 10);

        assertThat(handoff)
                .contains("Readiness: CAVEAT")
                .contains("Some targets only have direct scan launch evidence")
                .contains("- [ ] Terminal queued scan evidence is included")
                .contains("- [ ] No target relies only on direct scan launch evidence")
                .contains("Direct Scan Start: Active Scan")
                .doesNotContain("active-direct-1", "/zap/wrk/direct-report.html");
    }

    @Test
    void unknownEntryReturnsBoundedError() {
        assertThatThrownBy(() -> service.getHistoryEntry("hist_missing"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("No scan history entry found for ID: hist_missing");
    }
}
