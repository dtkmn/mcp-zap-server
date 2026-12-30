package mcp.server.zap.core.service.jobstore;

import mcp.server.zap.core.configuration.ApiKeyProperties;
import mcp.server.zap.core.configuration.ScanHistoryLedgerProperties;
import mcp.server.zap.core.gateway.GatewayRecordFactory;
import mcp.server.zap.core.gateway.TargetDescriptor;
import mcp.server.zap.core.history.ScanHistoryEntry;
import mcp.server.zap.core.history.ScanHistoryLedgerService;
import mcp.server.zap.core.history.ScanHistoryQuery;
import mcp.server.zap.core.history.ScanHistoryStore;
import mcp.server.zap.core.model.ScanJob;
import mcp.server.zap.core.model.ScanJobStatus;
import mcp.server.zap.core.model.ScanJobType;
import mcp.server.zap.core.service.protection.ClientWorkspaceResolver;
import mcp.server.zap.core.service.protection.RequestIdentityHolder;
import mcp.server.zap.extension.api.evidence.EvidenceMetadataEnricher;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.core.NestedExceptionUtils;
import tools.jackson.databind.ObjectMapper;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ScanJobMappingCompatibility {
    private ScanJobMappingCompatibility() {}

    private static ScanHistoryLedgerService ledger(ScanJobStore store, int limit) {
        var properties = new ScanHistoryLedgerProperties();
        properties.setMaxListEntries(limit);
        properties.setMaxExportEntries(limit);
        var beans = new StaticListableBeanFactory();
        return new ScanHistoryLedgerService(store.historyStore(), store, properties,
                new ClientWorkspaceResolver(new ApiKeyProperties()), new GatewayRecordFactory(),
                beans.getBeanProvider(ObjectMapper.class), beans.getBeanProvider(EvidenceMetadataEnricher.class));
    }

    static void checkBoundedHistoryPages(ScanJobStore store, Statement sql) throws SQLException {
        String completed = "2026-01-02T03:04:05.123456000Z";
        // All jobs finish together. The first row beyond each page must be usable as a key
        // without mapping its job type, which this version of the server cannot read.
        sql.execute("""
                WITH RECURSIVE ids(n) AS (VALUES (10000) UNION ALL SELECT n + 1 FROM ids WHERE n < 19999)
                INSERT INTO scan_jobs (job_id, job_type, status, last_known_progress, parameters_json,
                    attempt_count, max_attempts, requester_id, queue_position, busy_wait_count,
                    cancel_attempt_count, created_at, completed_at, updated_at)
                SELECT 'scan-' || n, CASE WHEN n IN (19949, 19899) THEN 'UNKNOWN_TO_THIS_VERSION' ELSE 'SPIDER_SCAN' END,
                    'SUCCEEDED', 100, CASE WHEN n = 10000 THEN '{"targetUrl":"https://example.test/scan_7/status"}'
                        ELSE '{"targetUrl":"https://example.test/scanA7/status"}' END,
                    1, 1, 'page-client', 0, 0, 0, '2026-01-01T00:00:00.000000000Z', '%s', '%s'
                FROM ids
                """.formatted(completed, completed));
        assertEquals(10_000L, store.countByStatus(ScanJobStatus.SUCCEEDED));
        var ledger = ledger(store, 50);
        RequestIdentityHolder.set("page-client", "page-client");
        try {
            // The one-nanosecond window must work even on PostgreSQL, which stores microseconds.
            String after = Instant.parse(completed).plusNanos(1).toString();
            String first = ledger.listHistory(null, null, null, 50, completed, after, null);
            assertJobPage(first, 19999);
            String prefix = "Next cursor: ";
            String cursor = first.lines().filter(line -> line.startsWith(prefix))
                    .findFirst().orElseThrow().substring(prefix.length());

            sql.executeUpdate("UPDATE scan_jobs SET job_type = 'SPIDER_SCAN' WHERE job_id = 'scan-19949'");
            assertJobPage(ledger.listHistory(null, null, null, 50, completed, after, cursor), 19949);
            assertTrue(ledger.listHistory(null, null, null, 50, after, null, null).contains("Entries Returned: 0\n"));
            assertTrue(ledger.listHistory(null, null, null, 50, null, completed, null).contains("Entries Returned: 0\n"));
            // Reach the oldest target without loading the unsupported job in between.
            String oldest = ledger.listHistory("scan_job", "succeeded", "scan_7", 1);
            assertTrue(oldest.contains("1. job:scan-10000 "));
            assertFalse(oldest.contains("Next cursor:"));

            // The database should discard the 9,999 unrelated URLs before returning candidate keys.
            for (String target : List.of("/scan_7", "https://example.test/scan_7", "/scan_7/status")) {
                var query = new ScanHistoryQuery("scan_job", "succeeded", target, "page-client");
                var ids = store.historyStore().candidates(query, Set.of("page-client"), null, 2)
                        .limit(2).map(candidate -> candidate.key().id()).toList();
                assertEquals(List.of("job:scan-10000"), ids, target);
            }
        } finally {
            RequestIdentityHolder.clear();
        }
    }

    private static void assertJobPage(String page, int firstId) {
        assertTrue(page.contains("Entries Returned: 50\n"));
        for (int i = 0; i < 50; i++) {
            String expected = (i + 1) + ". job:scan-" + (firstId - i) + " [scan_job]";
            assertTrue(page.contains("\n" + expected + "\n"), expected);
        }
    }

    static void checkRetainedScanEvidence(ScanJobStore store) {
        var ledger = ledger(store, 1);
        String queued = "https://example.test/queued";
        String direct = "https://example.test/direct";
        String newer = "https://example.test/newer";
        String report = "https://example.test/report-only";
        var jobs = new ArrayList<ScanJob>();
        Instant start = Instant.now().minusSeconds(300);
        // The newer IDs sort ahead of job-7, pushing it past the first database page.
        for (int i = 0; i <= 130; i++) {
            String id = i == 0 ? "7" : Integer.toString(1000 + i);
            var job = new ScanJob("job-" + id, ScanJobType.SPIDER_SCAN, Map.of("targetUrl", i == 0 ? queued : newer),
                    start.plusSeconds(i), 1, "client-a", null);
            job.markRunning(id);
            job.markSucceeded(100);
            jobs.add(job);
        }
        store.upsertAll(jobs);
        var history = store.historyStore();
        var target = new TargetDescriptor(TargetDescriptor.Kind.WEB, direct, "example.test");
        history.append(new ScanHistoryEntry("run-7", start, "scan_run", "spider_scan", "started", "zap",
                target, "direct", "7", null, null, null, null, "client-a", "client-a", Map.of()));

        RequestIdentityHolder.set("client-a", "client-a");
        try {
            ledger.recordReportArtifact("/reports/latest.html", "html", report, Map.of());
            assertTrue(ledger.hasVisibleScanEvidenceForTarget(queued + "/child"));
            assertTrue(ledger.hasVisibleScanEvidenceForTarget(direct + "/child"));
            assertFalse(ledger.hasVisibleScanEvidenceForTarget(report));
            assertEquals(List.of(direct, newer, queued), ledger.visibleScanTargetBaseUrls());
            // A row-level rule can reject a whole page without hiding the next eligible record.
            assertEquals(List.of(queued), history.jobTargets("client-a", Set.of("client-a"), "example.test",
                    job -> "7".equals(job.getZapScanId())).toList());
            assertEquals(List.of(direct), history.ledgerTargets("client-a", "example.test",
                    entry -> "7".equals(entry.backendReference())).toList());
            assertTrue(ledger.listHistory(null, null, null, 10).contains("Entries Returned: 1\n"));
            var exported = new ObjectMapper().readTree(ledger.exportHistory(null, null, null, 10));
            assertEquals(List.of("report_artifact"), exported.path("entries").findValuesAsString("evidenceType"));

            RequestIdentityHolder.set("client-b", "client-b");
            assertFalse(ledger.hasVisibleScanEvidenceForTarget(queued));
            assertFalse(ledger.hasVisibleScanEvidenceForTarget(direct));
            assertTrue(ledger.visibleScanTargetBaseUrls().isEmpty());
        } finally {
            RequestIdentityHolder.clear();
        }
    }

    static void checkHistoryRetention(ScanHistoryStore history, ChronoUnit precision) {
        Instant cutoff = Instant.parse("2026-01-02T03:04:05.123456Z");
        var before = listEntry("report:6", cutoff.minus(1, precision), "report", "ready", "audit", "/6.html");
        var at = listEntry("report:7", cutoff, "report", "ready", "audit", "/7.html");
        var after = listEntry("report:8", cutoff.plus(1, precision), "report", "ready", "audit", "/8.html");
        for (var entry : List.of(before, at, after)) history.append(entry);

        history.deleteBefore(null);
        assertEquals(List.of(after, at, before), history.list(null, 3));
        history.deleteBefore(cutoff);
        assertEquals(List.of(after, at), history.list(null, 3));
    }

    static void checkHistoryList(ScanHistoryStore history) {
        Instant at = Instant.parse("2026-01-02T03:04:05Z");
        String literal = "/reports/100%/scan_7.html";
        var older = listEntry("z", at.minusSeconds(1), "report", "ready", "audit", literal);
        var first = listEntry("a", at, "report", "ready", "audit", literal);
        var second = listEntry("b", at, "report", "ready", "audit", literal);
        Instant newer = at.plusSeconds(1);
        var decoy = listEntry("wildcard", newer, "report", "ready", "audit", "/reports/100x/scanA7.html");
        for (var entry : List.of(older, first, second, decoy,
                listEntry("wrong-type", newer, "scan", "ready", "audit", literal),
                listEntry("wrong-status", newer, "report", "pending", "audit", literal),
                listEntry("wrong-workspace", newer, "report", "ready", "AUDIT", literal))) {
            history.append(entry);
        }

        var withoutTarget = new ScanHistoryQuery(" REPORT ", " READY ", null, " audit ");
        assertEquals(List.of(decoy, second), history.list(withoutTarget, 2));
        var scan = new ScanHistoryQuery(" REPORT ", " READY ", "scan_7", " audit ");
        assertEquals(List.of(second, first, older), history.list(scan, 10));
        assertEquals(List.of(second), history.list(scan, 1));
        assertTrue(history.list(scan, 0).isEmpty());
        assertTrue(history.list(scan, -1).isEmpty());
        var percent = new ScanHistoryQuery("report", "ready", "100%", "audit");
        assertEquals(List.of(second), history.list(percent, 1));
        var acrossFields = new ScanHistoryQuery("report", "ready", "école batch /reports", "audit");
        assertEquals(List.of(decoy), history.list(acrossFields, 1));
    }

    private static ScanHistoryEntry listEntry(String id, Instant at, String type, String status, String workspace,
                                              String location) {
        var target = new TargetDescriptor(TargetDescriptor.Kind.WEB, "https://example.test/ÉCOLE", "Batch");
        return new ScanHistoryEntry(id, at, type, "report", status, "zap", target,
                "artifact", null, id, "html", location, "text/html", null, workspace, Map.of());
    }

    static void checkHistoryWrites(ScanHistoryStore history, Instant at, TargetDescriptor emptyTargetOnRead,
                                   Consumer<SQLException> verifyRejectedWrite) {
        var target = new TargetDescriptor(TargetDescriptor.Kind.API, "https://example.test/api", "Original API");
        var original = new ScanHistoryEntry("report:7", at, "report_artifact", "report", "generated", "zap", target,
                "artifact", "scan:7", "artifact:7", "html", "/reports/scan_7.html", "text/html", "client-7",
                "workspace-7", Map.of("version", "1"));
        assertEquals(original, history.append(original));
        assertEquals(original, history.load(original.id()).orElseThrow());

        var updatedAt = at.plusSeconds(1);
        var updated = revisedReport("report:7", updatedAt, "amended", null);
        assertEquals(updated, history.append(updated));
        var stored = revisedReport("report:7", updatedAt, "amended", emptyTargetOnRead);
        assertEquals(stored, history.load(updated.id()).orElseThrow());
        assertEquals(updated, history.append(updated)); // Repeating the same upsert is also a successful write.
        assertEquals(List.of(stored), history.list(null, 2));

        for (String id : List.of("report:7", "report:8")) {
            // A null status violates the database constraint. The test trigger suppresses "ignored" writes.
            var rejected = assertThrows(IllegalStateException.class,
                    () -> history.append(revisedReport(id, updatedAt, null, target)));
            verifyRejectedWrite.accept(assertInstanceOf(SQLException.class, NestedExceptionUtils.getMostSpecificCause(rejected)));
            var ignored = assertThrows(IllegalStateException.class,
                    () -> history.append(revisedReport(id, updatedAt, "ignored", target)));
            assertEquals("The history entry was not written", NestedExceptionUtils.getMostSpecificCause(ignored).getMessage());
        }
        assertEquals(stored, history.load("report:7").orElseThrow());
        assertTrue(history.load("report:8").isEmpty());
    }

    private static ScanHistoryEntry revisedReport(String id, Instant at, String status, TargetDescriptor target) {
        return new ScanHistoryEntry(id, at, "report_revision", "export", status, "archive", target,
                "exported", null, "artifact:updated", "json", "/reports/scan_7.json", "application/json",
                null, "archive-workspace", Map.of("version", "2", "note", "résumé"));
    }

    static void checkHistoryLookup(ScanHistoryStore history, Statement sql, String table, Instant at,
                                   TargetDescriptor.Kind legacyKind) throws Exception {
        var target = new TargetDescriptor(TargetDescriptor.Kind.API, "https://example.test/api", "Example API");
        var report = new ScanHistoryEntry("report:7", at, "report_artifact", "report", "generated", "zap", target,
                "artifact", "scan:7", "artifact:7", "report", "/reports/scan_7.html", "text/html",
                "client-7", "workspace-7", Map.of("scanId", "7", "note", "résumé"));
        history.append(report);
        var loaded = history.load(report.id()).orElseThrow();
        var workspace = new ScanHistoryQuery(null, null, null, report.workspaceId());
        assertEquals(report, loaded);
        assertEquals(List.of(loaded), history.list(workspace, 2));
        assertTrue(history.load("report:missing").isEmpty());
        assertTrue(history.load(null).isEmpty());

        // Older rows can omit the target kind and contain blank metadata.
        sql.executeUpdate("UPDATE " + table + " SET target_kind = NULL, metadata_json = ' ' WHERE ledger_id = 'report:7'");
        var legacy = history.load(report.id()).orElseThrow();
        assertEquals(new TargetDescriptor(legacyKind, target.baseUrl(), target.displayName()), legacy.target());
        assertEquals(Map.of(), legacy.metadata());
        assertEquals(List.of(legacy), history.list(workspace, 2));

        sql.executeUpdate("UPDATE " + table + " SET target_url = NULL, target_display_name = NULL WHERE ledger_id = 'report:7'");
        var noTarget = history.load(report.id()).orElseThrow();
        assertEquals(legacyKind == null ? null : new TargetDescriptor(legacyKind, null, null), noTarget.target());
        assertEquals(List.of(noTarget), history.list(workspace, 2));
    }

    static void seedOlderWriterAndFutureColumn(Connection connection, String table) throws Exception {
        try (Statement sql = connection.createStatement()) {
            sql.executeUpdate("ALTER TABLE " + table + " ADD COLUMN operator_note TEXT");
            sql.executeUpdate("""
                    INSERT INTO %s (job_id, job_type, parameters_json, status, attempt_count, max_attempts,
                                    requester_id, zap_scan_id, last_known_progress, created_at, updated_at,
                                    queue_position, busy_wait_count, cancel_attempt_count, operator_note)
                    VALUES ('held-7', 'ACTIVE_SCAN', '{}', 'RUNNING', 1, 3, 'operator', '7', 41,
                            '2026-01-02T12:00:00.500000000Z', '2026-01-02T12:00:00.500000000Z',
                            0, 0, 0, 'keep this note')
                    """.formatted(table));
        }
    }

    static void saveAroundLegacyTimestamp(ScanJobStore store, Connection connection, String table) throws Exception {
        Instant at = Instant.parse("2026-01-02T12:00:00.500000000Z");
        store.upsertAll(List.of(
                new ScanJob("late", ScanJobType.ACTIVE_SCAN, Map.of(), at.plusNanos(1_000), 1),
                new ScanJob("early", ScanJobType.ACTIVE_SCAN, Map.of(), at.minusNanos(1_000), 1),
                new ScanJob("also-at-noon", ScanJobType.ACTIVE_SCAN, Map.of(), at, 1)));
        // Read before updating the old row: a new writer using a different text format can silently break FIFO.
        List<String> ordered = List.of("early", "also-at-noon", "held-7", "late");
        try (Statement sql = connection.createStatement();
             var result = sql.executeQuery("SELECT job_id FROM " + table + " ORDER BY created_at, job_id")) {
            var physicalOrder = new ArrayList<String>();
            while (result.next()) physicalOrder.add(result.getString(1));
            assertEquals(ordered, physicalOrder);
        }
        assertEquals(ordered, store.list().stream().map(ScanJob::getId).toList());
        assertEquals(ordered, store.listUnfinished().stream().map(ScanJob::getId).toList());
        store.updateUnfinished(jobs -> {
            jobs.stream().filter(job -> job.getId().equals("held-7")).findFirst().orElseThrow().markTrackingLost();
            return jobs;
        });
    }

    static void checkReopenedHoldAndFutureColumn(ScanJobStore store, Connection connection, String table) throws Exception {
        ScanJob held = store.loadStrict("held-7").orElseThrow();
        assertEquals("7", held.getZapScanId());
        assertEquals(41, held.getLastKnownProgress());
        assertEquals(ScanJobStatus.TRACKING_LOST, held.getStatus());
        try (Statement sql = connection.createStatement();
             var result = sql.executeQuery("SELECT operator_note FROM " + table + " WHERE job_id = 'held-7'")) {
            assertTrue(result.next());
            assertEquals("keep this note", result.getString(1));
        }
    }

    // Seed through SQL so a matching error in the ORM reader and writer cannot hide a format change.
    static void checkLegacyRow(ScanJobStore store, Connection connection, String table, String timestamp) throws Exception {
        try (Statement sql = connection.createStatement()) {
            sql.executeUpdate("""
                    INSERT INTO %s (job_id, job_type, status, zap_scan_id, last_known_progress, parameters_json,
                                    attempt_count, max_attempts, requester_id, queue_position, busy_wait_count,
                                    cancel_attempt_count, created_at, updated_at, launch_attempt_json)
                    VALUES ('legacy-7', 'ACTIVE_SCAN', 'TRACKING_LOST', '7', 41, '{"scope":"demo"}',
                            1, 3, ' operator ', 0, 0, 0, '%s', '%s',
                            '{"id":"intent","controllerId":"old","engineIncarnation":"old-engine","dispatchedAt":"2026-01-02T03:04:05Z","resolutionVersion":2}')
                    """.formatted(table, timestamp, timestamp));

            ScanJob job = store.loadStrict("legacy-7").orElseThrow();
            assertEquals(ScanJobStatus.TRACKING_LOST, job.getStatus());
            assertEquals("7", job.getZapScanId());
            assertEquals(41, job.getLastKnownProgress());
            assertEquals(Instant.parse(timestamp), job.getCreatedAt());
            assertEquals("operator", job.getRequesterId());
            assertEquals(Map.of("scope", "demo"), job.getParameters());
            assertThrows(UnsupportedOperationException.class, () -> job.getParameters().clear());
            assertEquals(new ScanJob.LaunchAttempt("intent", "old", Instant.parse("2026-01-02T03:04:05Z"), 2),
                    job.getLaunchAttempt());

            String before = updatedAt(sql, table);
            store.updateUnfinished(jobs -> jobs);
            assertEquals(before, updatedAt(sql, table));

            ScanJob another = new ScanJob("missing", job.getType(), Map.of(), job.getCreatedAt(), 1);
            assertThatThrownBy(() -> store.updateUnfinished(jobs -> {
                ScanJob existing = jobs.getFirst();
                existing.recordTransientError("must roll back");
                return List.of(existing, another);
            })).hasStackTraceContaining("existing unfinished job");
            assertNull(store.loadStrict(job.getId()).orElseThrow().getLastError());
            assertEquals(before, updatedAt(sql, table));

            job.recordTransientError("saved");
            store.upsertAll(List.of(job));
            ScanJob saved = store.loadStrict(job.getId()).orElseThrow();
            assertEquals("saved", saved.getLastError());
            assertEquals(job.getCreatedAt(), saved.getCreatedAt());
            assertEquals(job.getLaunchAttempt(), saved.getLaunchAttempt());

            sql.executeUpdate("UPDATE " + table + " SET zap_scan_id = NULL WHERE job_id = 'legacy-7'");
            assertThatThrownBy(() -> store.loadStrict(job.getId()))
                    .hasStackTraceContaining("Tracking loss requires a saved scan ID");
        }
    }

    private static String updatedAt(Statement sql, String table) throws Exception {
        try (var result = sql.executeQuery("SELECT updated_at FROM " + table + " WHERE job_id = 'legacy-7'")) {
            assertTrue(result.next());
            return result.getString(1);
        }
    }
}
