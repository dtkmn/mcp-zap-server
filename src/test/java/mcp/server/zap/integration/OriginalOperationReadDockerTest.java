package mcp.server.zap.integration;

import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.McpHttpClientTransportAuthorizationException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import mcp.server.zap.core.bootstrap.PostgresLocalBootstrapper;
import mcp.server.zap.core.gateway.EngineReportAccess;
import mcp.server.zap.core.gateway.EngineRuntimeAccess;
import mcp.server.zap.core.gateway.TargetDescriptor;
import mcp.server.zap.core.history.ScanHistoryEntry;
import mcp.server.zap.core.model.ScanJob;
import mcp.server.zap.core.model.ScanJobStatus;
import mcp.server.zap.core.model.ScanJobType;
import mcp.server.zap.core.service.ScanJobQueueService;
import mcp.server.zap.core.service.jobstore.ScanJobStore;
import mcp.server.zap.core.service.queue.ScanJobClaimToken;
import mcp.server.zap.core.service.queue.ScanJobLaunchSafety;
import mcp.server.zap.core.service.queue.ScanJobStartTarget;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.annotation.DirtiesContext.HierarchyMode;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestContext;
import org.springframework.test.context.TestContextManager;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.zaproxy.clientapi.core.ClientApi;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import static mcp.server.zap.integration.McpReplicaTestSupport.JSON;
import static mcp.server.zap.integration.McpReplicaTestSupport.call;
import static mcp.server.zap.integration.McpReplicaTestSupport.client;
import static mcp.server.zap.integration.McpReplicaTestSupport.payload;
import static mcp.server.zap.integration.McpReplicaTestSupport.port;
import static mcp.server.zap.integration.McpReplicaTestSupport.stubObserver;
import static mcp.server.zap.integration.McpReplicaTestSupport.text;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;

@Tag("docker")
@Testcontainers
class OriginalOperationReadDockerTest {
    private static final String STATUS = "zap_operation_status";
    private static final String STOP = "zap_operation_stop";
    private static final String GENERATE = "zap_report_generate";
    private static final String PREVIEW = "zap_report_read";
    private static final String PAGE = "zap_report_read_chunk";
    private static final String ACTIVE_SCOPE =
            "Only active findings recorded for this Operation ID. Passive findings and other operations are excluded.";

    @Container
    static final PostgreSQLContainer POSTGRES = McpReplicaTestSupport.postgres();

    @TempDir
    static Path temp;

    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
            "server.address=127.0.0.1",
            "zap.server.instances=",
            // Allow a real admission without ever dispatching a new crawl to the engine fixture.
            "zap.scan.limits.max-concurrent-spider-scans=0",
            "spring.flyway.enabled=false",
            "mcp.server.security.mode=api-key",
            "mcp.server.security.enabled=true",
            "mcp.server.security.authorization.mode=enforce",
            // The same client reads several reports in one burst. Do not depend on a refill between scenarios.
            "mcp.server.protection.rate-limit.capacity=120",
            "mcp.server.guided.operation-signing-secret=shared-signing-key-for-operation-read-test",
            "mcp.server.auth.apiKeys[0].clientId=owner",
            "mcp.server.auth.apiKeys[0].workspaceId=shared",
            "mcp.server.auth.apiKeys[0].key=owner-test-key",
            "mcp.server.auth.apiKeys[0].scopes=mcp:tools:list,zap:scan:attack:run,zap:scan:crawl:run,zap:scan:read,zap:report:read,zap:report:generate",
            "mcp.server.auth.apiKeys[1].clientId=peer",
            "mcp.server.auth.apiKeys[1].workspaceId=shared",
            "mcp.server.auth.apiKeys[1].key=peer-test-key",
            "mcp.server.auth.apiKeys[1].scopes=mcp:tools:list,zap:scan:read,zap:report:read",
            "mcp.server.auth.apiKeys[2].clientId=owner",
            "mcp.server.auth.apiKeys[2].workspaceId=shared",
            "mcp.server.auth.apiKeys[2].key=owner-stop-key",
            "mcp.server.auth.apiKeys[2].scopes=mcp:tools:list,zap:scan:stop",
            "mcp.server.auth.apiKeys[3].clientId=owner",
            "mcp.server.auth.apiKeys[3].workspaceId=shared",
            "mcp.server.auth.apiKeys[3].key=owner-status-key",
            "mcp.server.auth.apiKeys[3].scopes=mcp:tools:list,zap:scan:read",
            "spring.datasource.hikari.maximum-pool-size=3"
    })
    @ActiveProfiles({"test", "postgres"})
    @MockitoBean(types = {ClientApi.class, EngineRuntimeAccess.class, EngineReportAccess.class})
    abstract static class Replica {
        @DynamicPropertySource
        static void storage(DynamicPropertyRegistry p) throws IOException {
            Path root = temp.toRealPath();
            p.add("zap.report.directory", () -> root.resolve("reports").toString());
            McpReplicaTestSupport.runtimeDatabase(p, POSTGRES);
        }
    }

    @MockitoSpyBean(types = ScanJobQueueService.class)
    @TestPropertySource(properties = "zap.scan.queue.coordinator.node-id=issuer")
    static class Issuer extends Replica {}
    @TestPropertySource(properties = "zap.scan.queue.coordinator.node-id=reader")
    static class Reader extends Replica {}

    private record PriorRun(String operationId, String jobId, SavedRun report, ScanHistoryEntry history) {}

    // Fixed v0.19.0 v2 test vectors signed with Replica's fixture key for owner/shared.
    // Their independent random nonces predate deterministic replays. Never reissue them using today's encoder.
    private static final String V11_QUEUED_JOB_ID = "cdccfbb2-f49d-4d22-a3b9-e71b74f27071";
    private static final String V11_QUEUED_OPERATION_ID =
            "zop_djJ8WVhSMFlXTnJ8Y1hWbGRXVXxZV04wYVhabHxZMlJqWTJaaVlqSXRaalE1WkMwMFpESXlMV0V6"
                    + "WWprdFpUY3hZamMwWmpJM01EY3h8YjNkdVpYSXxjMmhoY21Wa3xZVGd4TUdKalpqTXROalptTWkwME5U"
                    + "WXlMVGsyWm1ZdE1EY3daVEV6Wm1ZMllqVTJ8WlBDR1JsLWFNcnM0RnZHSEoxai1yOTc4bzU3ZVdoVkRh"
                    + "WHdydEVGX0xzVQ";
    private static final String V11_JOB_ID = "7a692095-a144-4c1f-aa35-fb9d124c8c24";
    private static final String V11_OPERATION_ID =
            "zop_djJ8WVhSMFlXTnJ8Y1hWbGRXVXxZV04wYVhabHxOMkUyT1RJd09UVXRZVEUwTkMwMFl6Rm1MV0Zo"
                    + "TXpVdFptSTVaREV5TkdNNFl6STB8YjNkdVpYSXxjMmhoY21Wa3xaV0l6T0RSall6SXRZVFkzWWkwMFl6"
                    + "TmxMV0ZoTVdRdE1UQXdZelptWm1JellUSmp8N3MtREZmWTE0b2ppWVJUZjBRWjA3N1NmNW1teV9CZnQy"
                    + "UXVhRVhWbUtQcw";

    private static JdbcTemplate runtimeSql() {
        return new JdbcTemplate(new DriverManagerDataSource(POSTGRES.getJdbcUrl(), "mcp_runtime", "fixture-runtime"));
    }

    private static PriorRun issueBeforeUpgrade() throws Exception {
        McpReplicaTestSupport.installV11(POSTGRES);
        // The current ORM requires newer columns. Only use the V11 schema and runtime role here.
        var db = runtimeSql();
        // Hold until both replicas are up so the test can observe the same ID before and after refusal.
        assertThat(db.update("""
                INSERT INTO scan_jobs (job_id, job_type, parameters_json, status, attempt_count, max_attempts,
                    created_at, next_attempt_at, last_known_progress, queue_position, updated_at, requester_id)
                VALUES (?, 'ACTIVE_SCAN', ?, 'QUEUED', 0, 3, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP + INTERVAL '1 day',
                    0, 1, CURRENT_TIMESTAMP, 'owner')
                """, V11_QUEUED_JOB_ID, JSON.writeValueAsString(Map.of("targetUrl", "http://127.0.0.1")))).isOne();
        var job = new ScanJob(V11_JOB_ID, ScanJobType.ACTIVE_SCAN, Map.of("targetUrl", "http://127.0.0.1"),
                Instant.now(), 1, "owner", null);
        // The report binding is synthetic. V11 could store the receipt JSON but did not create this binding.
        SavedRun report = completeFixture(job, "before-upgrade", null);
        var history = new ScanHistoryEntry(
                UUID.randomUUID().toString(), Instant.now().truncatedTo(ChronoUnit.MICROS),
                "scan_run", "attack", "succeeded", "zap",
                new TargetDescriptor(TargetDescriptor.Kind.WEB, "http://127.0.0.1", "fixture"), "queue", job.getId(),
                null, null, null, null, "owner", "shared", Map.of("source", "before-upgrade"));
        // An older file receipt has no PostgreSQL storage discriminator.
        ObjectNode old = JSON.valueToTree(job.getLaunchAttempt());
        ((ObjectNode) old.get("report")).remove("storage");
        String receipt = JSON.writeValueAsString(old);
        assertThat(receipt).doesNotContain("\"storage\"");
        assertThat(db.update("""
                INSERT INTO scan_jobs (job_id, job_type, parameters_json, status, attempt_count, max_attempts,
                    zap_scan_id, created_at, started_at, completed_at, last_known_progress, queue_position,
                    updated_at, requester_id, launch_attempt_json)
                VALUES (?, 'ACTIVE_SCAN', ?, 'SUCCEEDED', 1, 1, '7', ?, ?, ?, 100, 0, CURRENT_TIMESTAMP, 'owner', ?)
                """, job.getId(), JSON.writeValueAsString(job.getParameters()), Timestamp.from(job.getCreatedAt()),
                Timestamp.from(job.getStartedAt()), Timestamp.from(job.getCompletedAt()), receipt)).isOne();
        assertThat(db.update("""
                INSERT INTO scan_history_entries (ledger_id, recorded_at, evidence_type, operation_kind, status,
                    engine_id, target_kind, target_url, target_display_name, execution_mode, backend_reference,
                    client_id, workspace_id, metadata_json)
                VALUES (?, ?, 'scan_run', 'attack', 'succeeded', 'zap', 'WEB', 'http://127.0.0.1', 'fixture',
                    'queue', ?, 'owner', 'shared', ?)
                """, history.id(), Timestamp.from(history.recordedAt()), job.getId(),
                JSON.writeValueAsString(history.metadata()))).isOne();
        var saved = db.queryForMap("""
                SELECT j.job_id, j.status, j.launch_attempt_json, h.metadata_json
                FROM scan_jobs j JOIN scan_history_entries h ON h.backend_reference = j.job_id
                WHERE h.ledger_id = ? AND j.requester_id = h.client_id AND h.workspace_id = 'shared'
                """, history.id());
        assertThat(saved).containsEntry("job_id", job.getId()).containsEntry("status", "SUCCEEDED")
                .containsEntry("launch_attempt_json", receipt)
                .containsEntry("metadata_json", JSON.writeValueAsString(history.metadata()));
        assertThat(Files.readString(report.file())).isEqualTo(report.content());
        return new PriorRun(V11_OPERATION_ID, job.getId(), report, history);
    }

    private static PostgresLocalBootstrapper.Config writerConfig(String role, UUID instance) throws IOException {
        return new PostgresLocalBootstrapper.Config(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword(),
                "mcp_migrator", "fixture-migrator", "mcp_runtime", "fixture-runtime",
                role, "fixture-" + role, null, null,
                Files.writeString(temp.resolve(role + "-instance-id"), instance.toString()));
    }

    @Test
    void reusesOriginalIdForStatusAndSavedBytesAcrossIndependentMcpServers() throws Exception {
        PriorRun prior = issueBeforeUpgrade();
        UUID instance = UUID.randomUUID();
        var config = writerConfig("mcp_zap_observer", instance);
        // V11 has no reader registry. History and revocation grants still identify the runtime
        // even when the operator has made the queue read-only.
        try (var admin = POSTGRES.createConnection(""); var sql = admin.createStatement()) {
            sql.execute("REVOKE INSERT, UPDATE, DELETE ON public.scan_jobs FROM mcp_runtime");
        }
        var changed = new PostgresLocalBootstrapper.Config(
                config.jdbcUrl(), config.adminUser(), config.adminPassword(), config.migratorUser(), config.migratorPassword(),
                "replacement_runtime", config.runtimePassword(), config.observerUser(), config.observerPassword(),
                null, null, config.zapInstanceIdFile());
        assertThatThrownBy(() -> PostgresLocalBootstrapper.bootstrap(changed))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("original PostgreSQL runtime");
        assertThat(runtimeSql().queryForObject("""
                SELECT to_regrole('replacement_runtime') IS NULL
                   AND to_regclass('public.scan_engine_observation_readers') IS NULL
                """, Boolean.class)).isTrue();
        PostgresLocalBootstrapper.bootstrap(config);
        PostgresLocalBootstrapper.bootstrap(config);
        TestContext first = new TestContextManager(Issuer.class).getTestContext();
        TestContext second = new TestContextManager(Reader.class).getTestContext();
        try (McpSyncClient a = client(first, "owner-test-key");
             McpSyncClient b = client(second, "owner-test-key");
             McpSyncClient peer = client(second, "peer-test-key")) {
            assertThat(port(first)).isNotEqualTo(port(second));
            // Each server applies its network defaults to the runtime mock during startup.
            for (TestContext replica : List.of(first, second)) {
                clearInvocations(replica.getApplicationContext().getBean(EngineRuntimeAccess.class));
            }
            assertThat(text(call(b, STATUS, prior.operationId())))
                    .contains("Operation ID: " + prior.operationId(), "Status: SUCCEEDED", prior.jobId())
                    .doesNotContain("Automatic report saving:", "Report status:", "zap_scan_history_list");
            assertThat(text(call(a, PREVIEW, prior.operationId()))).contains(prior.report().content());
            assertThat(call(peer, STATUS, prior.operationId()).isError()).isTrue();
            assertThat(call(peer, PREVIEW, prior.operationId()).isError()).isTrue();
            ScanJobStore store = first.getApplicationContext().getBean(ScanJobStore.class);
            verifyLegacyQueueRefusal(first, second, store, a, b, peer);
            assertThat(store.historyStore().load(prior.history().id())).contains(prior.history());
            assertThat(store).isNotSameAs(second.getApplicationContext().getBean(ScanJobStore.class));
            ScanJob firstJob = queuedFixture(store, ScanJobType.ACTIVE_SCAN);
            ScanJob secondJob = queuedFixture(store, ScanJobType.ACTIVE_SCAN);
            ScanJobQueueService admission = first.getApplicationContext().getBean(ScanJobQueueService.class);
            String alphaId = issue(a, admission, firstJob);
            String betaId = issue(a, admission, secondJob);
            assertThat(alphaId).isNotEqualTo(betaId);
            assertThat(text(call(a, STATUS, alphaId))).contains("Status: QUEUED", firstJob.getId());
            assertThat(text(call(b, STATUS, alphaId))).contains("Status: QUEUED", firstJob.getId());
            assertThat(call(b, PREVIEW, alphaId).isError()).isTrue();

            var alphaOrigin = new ScanJob.AcceptanceOrigin(instance, UUID.randomUUID(), UUID.randomUUID());
            var betaOrigin = new ScanJob.AcceptanceOrigin(instance, UUID.randomUUID(), UUID.randomUUID());
            SavedRun alpha = saveCompletedFixture(store, firstJob, "alpha-🍎", alphaOrigin);
            SavedRun beta = saveCompletedFixture(store, secondJob, "beta-🌍", betaOrigin);
            for (McpSyncClient replica : List.of(b, a)) {
                assertThat(text(call(replica, STATUS, betaId))).contains("Status: SUCCEEDED", secondJob.getId());
                assertThat(text(call(replica, STATUS, alphaId))).contains("Status: SUCCEEDED", firstJob.getId());
                assertThat(text(call(replica, PREVIEW, betaId))).contains(beta.content()).doesNotContain(alpha.content());
                assertThat(text(call(replica, PREVIEW, alphaId))).contains(ACTIVE_SCOPE, alpha.content()).doesNotContain(beta.content());
            }

            JsonNode head = payload(call(b, PAGE, Map.of("operationId", alphaId, "maxChars", 18)));
            assertThat(head.get("scope").asString()).isEqualTo(ACTIVE_SCOPE);
            assertThat(head.get("artifactSha256").asString()).isEqualTo(alpha.digest());
            assertThat(head.get("endOfFile").asBoolean()).isFalse();
            JsonNode tail = payload(call(a, PAGE, Map.of("operationId", alphaId,
                    "offset", head.get("nextOffset").asLong(), "expectedSha256", alpha.digest())));
            assertThat(tail.get("endOfFile").asBoolean()).isTrue();
            assertThat(head.get("content").asString() + tail.get("content").asString()).isEqualTo(alpha.content());

            assertThat(call(peer, STATUS, alphaId).isError()).isTrue();
            assertThat(call(peer, PAGE, alphaId).isError()).isTrue();
            Files.writeString(alpha.file(), beta.content());
            assertThat(call(b, PAGE, alphaId).isError()).isTrue();
            Files.delete(alpha.file());
            assertThat(call(a, PREVIEW, alphaId).isError()).isTrue();
            assertThat(text(call(b, STATUS, alphaId))).contains("Status: SUCCEEDED", firstJob.getId());
            assertThat(text(call(a, PREVIEW, betaId))).contains(beta.content());

            // Both jobs already say SUCCEEDED at 100% for native ID 7. Only alpha's session matches.
            Files.writeString(alpha.file(), alpha.content());
            var beforeStop = store.loadStrict(firstJob.getId()).orElseThrow();
            saveStoppedObservation(config, alphaOrigin);
            saveStoppedObservation(config, new ScanJob.AcceptanceOrigin(instance, alphaOrigin.sessionId(),
                    betaOrigin.observationRunId()));
            for (McpSyncClient replica : List.of(b, a)) {
                assertThat(text(call(replica, STATUS, alphaId)))
                        .contains("Operation ID: " + alphaId, "Job ID: " + firstJob.getId(),
                                "\nStatus: STOPPED\nOutcome: UNCONFIRMED\n", "\nProgress: 35%\n",
                                "successful completion is unconfirmed")
                        .doesNotContain("Status: SUCCEEDED", "Outcome: CONFIRMED_COMPLETE", "\nProgress: 100%",
                                "Queue Control State:", "Capacity remains held", "Settle passive analysis:");
                assertThat(text(call(replica, STATUS, betaId)))
                        .contains("Job ID: " + secondJob.getId(),
                                "\nStatus: SUCCEEDED\nOutcome: CONFIRMED_COMPLETE\n", "\nProgress: 100%\n")
                        .doesNotContain("STOPPED", "Progress: 35%");
            }

            var corrected = store.loadStrict(firstJob.getId()).orElseThrow();
            assertThat(corrected.getStatus().name()).isEqualTo("STOPPED");
            assertThat(corrected.getLastKnownProgress()).isEqualTo(35);
            assertThat(corrected.getCompletedAt()).isEqualTo(beforeStop.getCompletedAt());
            assertThat(corrected.getLaunchAttempt()).isEqualTo(beforeStop.getLaunchAttempt());
            assertThat(call(peer, STATUS, alphaId).isError()).isTrue();
            assertThat(call(a, PREVIEW, alphaId).isError()).isTrue();
            assertThat(text(call(b, PREVIEW, betaId))).contains(beta.content());

            ScanJob crawl = queuedFixture(store, ScanJobType.SPIDER_SCAN);
            String crawlId = issueCrawl(a, admission, crawl);
            crawl.beginLaunch(new ScanJob.LaunchAttempt(UUID.randomUUID().toString(), "fixture", Instant.now(), 0));
            crawl.markRunning("7");
            crawl.markSucceeded(100);
            store.upsertAll(List.of(crawl));
            assertThat(text(call(b, STATUS, crawlId)))
                    .contains("Job ID: " + crawl.getId(), "Type: SPIDER_SCAN", "Status: SUCCEEDED",
                            "Dispatch context: unknown", "zap_scan_history_list", "report_artifact", "reportPath")
                    .doesNotContain(firstJob.getId(), secondJob.getId(), "zap_report_generate", "zap_attack_start");
            assertThat(call(peer, STATUS, crawlId).isError()).isTrue();

            ScanJobStore readerStore = second.getApplicationContext().getBean(ScanJobStore.class);
            var spiderOrigin = new ScanJob.AcceptanceOrigin(UUID.randomUUID(), UUID.randomUUID());
            var ajaxOrigin = new ScanJob.AcceptanceOrigin(UUID.randomUUID(), UUID.randomUUID());
            ScanJob identifiedSpider = queuedFixture(store, ScanJobType.SPIDER_SCAN);
            String identifiedSpiderId = issueCrawl(a, admission, identifiedSpider);
            saveAcknowledgedCrawl(store, identifiedSpider, spiderOrigin, "7");
            assertThat(text(call(b, STATUS, identifiedSpiderId)))
                    .contains("Job ID: " + identifiedSpider.getId(), "ZAP Scan ID: 7",
                            "Accepted by ZAP instance: " + spiderOrigin.instanceId(),
                            "Accepted in ZAP session: " + spiderOrigin.sessionId(), "zap_passive_scan_wait")
                    .doesNotContain(crawl.getId(), ajaxOrigin.instanceId().toString(), "zap_scan_history_list");
            assertThat(readerStore.loadStrict(identifiedSpider.getId()).orElseThrow()
                    .getLaunchAttempt().acceptanceOrigin()).isEqualTo(spiderOrigin);

            ScanJob ajax = queuedFixture(store, ScanJobType.AJAX_SPIDER);
            doReturn("Job ID: " + ajax.getId()).when(admission)
                    .queueAjaxSpiderScan(nullable(String.class), nullable(String.class));
            String ajaxId = operationIdFrom(text(call(a, "zap_crawl_start",
                    Map.of("targetUrl", "http://127.0.0.1", "strategy", "browser"))));
            saveAcknowledgedCrawl(store, ajax, ajaxOrigin, "ajax-spider:7");
            assertThat(text(call(b, STATUS, ajaxId)))
                    .contains("Job ID: " + ajax.getId(), "MCP-local AJAX tracking ID: ajax-spider:7",
                            "Accepted by ZAP instance: " + ajaxOrigin.instanceId(),
                            "Accepted in ZAP session: " + ajaxOrigin.sessionId())
                    .doesNotContain("ZAP Scan ID:", identifiedSpider.getId(), spiderOrigin.instanceId().toString());
            assertThat(readerStore.loadStrict(ajax.getId()).orElseThrow()
                    .getLaunchAttempt().acceptanceOrigin()).isEqualTo(ajaxOrigin);
            assertThat(call(peer, STATUS, identifiedSpiderId).isError()).isTrue();
            assertThat(call(peer, STATUS, ajaxId).isError()).isTrue();

            try (McpSyncClient stopOnly = client(second, "owner-stop-key")) {
                verifyDeferredCancellation(a, stopOnly, store, admission);
            }

            verifyAutomaticReports(a, b, peer, store, admission, config, instance, second);
            verifyNoEngineReads(first, second);
            verifySameNumberAcrossInstances(first, second, a, b, peer, config, instance);
        } finally {
            second.markApplicationContextDirty(HierarchyMode.CURRENT_LEVEL);
            first.markApplicationContextDirty(HierarchyMode.CURRENT_LEVEL);
        }
        verifyUnsavedReports(config, instance);
    }

    private static void verifyAutomaticReports(McpSyncClient a, McpSyncClient b, McpSyncClient peer,
            ScanJobStore store, ScanJobQueueService admission, PostgresLocalBootstrapper.Config config,
            UUID instance, TestContext second) throws Exception {
        // This is an upgrade. Explicitly opt in after verifying the original file-backed handles.
        var runtime = runtimeSql();
        assertThat(runtime.queryForObject("SELECT mcp_zap_report_saving()", Boolean.class)).isFalse();
        runtime.queryForObject("SELECT mcp_zap_configure_reports(true, NULL, NULL)", Boolean.class);
        var writer = new JdbcTemplate(new DriverManagerDataSource(
                config.jdbcUrl(), config.observerUser(), config.observerPassword()));
        var admin = new JdbcTemplate(new DriverManagerDataSource(
                config.jdbcUrl(), config.adminUser(), config.adminPassword()));
        var receipt = databaseFixture(a, store, admission, config, instance);
        String id = receipt.operationId();
        String json = """
                {"scanId":7,"schemaVersion":2,"scope":"%s","findings":[{"ruleId":6,"ruleName":"Path Traversal",\
                "count":1,"instances":[{"alertId":8,"historyId":4,"sourceHistoryId":-1,"name":"Path Traversal",\
                "uri":"https://fixture.invalid","risk":2}]}]}""".formatted(ACTIVE_SCOPE);
        assertThat(text(call(b, STATUS, id))).contains("Status: SUCCEEDED", "Report status: PENDING_VERIFICATION");
        assertThat(call(b, GENERATE, id).isError()).isTrue();
        assertThat(saveCandidate(writer, receipt.origin(), json)).isEqualTo("SAVED");
        assertThat(call(peer, PAGE, id).isError()).isTrue();
        assertThat(store.loadStrict(receipt.job().getId()).orElseThrow().getLaunchAttempt().report().sha256()).isNull();
        JsonNode page = payload(call(b, PAGE, Map.of("operationId", id, "maxChars", 15)));
        assertThat(page.get("scope").asString()).isEqualTo(ACTIVE_SCOPE);
        assertThat(page.get("artifactSha256").asString()).isEqualTo(digest(json));
        assertThat(page.get("endOfFile").asBoolean()).isFalse();
        var next = Map.<String, Object>of("operationId", id, "offset", page.get("nextOffset").asLong(),
                "expectedSha256", digest(json));
        JsonNode continuation = payload(call(a, PAGE, next));
        assertThat(continuation.get("scope").asString()).isEqualTo(ACTIVE_SCOPE);
        assertThat(page.get("content").asString() + continuation.get("content").asString()).isEqualTo(json);
        assertThat(call(a, PAGE, Map.of("operationId", id, "expectedSha256", "0".repeat(64))).isError()).isTrue();
        assertThat(text(call(b, GENERATE, id))).contains("Storage: PostgreSQL", ACTIVE_SCOPE).doesNotContain("Path:", json);
        assertThat(text(call(a, STATUS, id))).contains("Report status: AVAILABLE", "zap_report_read", ACTIVE_SCOPE)
                .doesNotContain("zap_report_generate", "fixture.invalid", "Path Traversal");
        assertThat(text(call(b, PREVIEW, Map.of("operationId", id, "maxChars", 1))))
                .contains(ACTIVE_SCOPE, "Truncated: yes").doesNotContain("Path Traversal");
        verifyWriterOutage(second, b, writer, admin, receipt, json);

        // Old saved bytes keep their exact digest. The scope travels outside the page's content.
        var legacy = databaseFixture(a, store, admission, config, instance);
        String old = """
                {"scanId":7,"findings":[{"ruleId":6,"count":1,"instances":[{"alertId":8,"historyId":4,\
                "sourceHistoryId":-1,"name":"Rule 6","uri":"https://fixture.invalid","risk":2}]}]}""";
        assertThat(saveCandidate(writer, legacy.origin(), old)).isEqualTo("SAVED");
        JsonNode oldPage = payload(call(b, PAGE, legacy.operationId()));
        assertThat(oldPage.get("scope").asString()).isEqualTo(ACTIVE_SCOPE);
        assertThat(oldPage.get("content").asString()).isEqualTo(old);
        assertThat(oldPage.get("artifactSha256").asString()).isEqualTo(digest(old));

        var empty = databaseFixture(a, store, admission, config, instance);
        String zero = "{\"scanId\":7,\"schemaVersion\":2,\"scope\":\"" + ACTIVE_SCOPE + "\",\"findings\":[]}";
        assertThat(saveCandidate(writer, empty.origin(), zero)).isEqualTo("SAVED");
        assertThat(text(call(b, PREVIEW, empty.operationId()))).contains(zero);
        assertThat(text(call(a, STATUS, empty.operationId()))).contains("Report status: AVAILABLE", ACTIVE_SCOPE);

        // A pinned digest alone cannot authorize a read if the accepting run is missing.
        var incomplete = store.loadStrict(empty.job().getId()).orElseThrow();
        var attempt = incomplete.getLaunchAttempt();
        incomplete.restoreLaunchAttempt(new ScanJob.LaunchAttempt(attempt.id(), attempt.controllerId(),
                attempt.dispatchedAt(), attempt.resolutionVersion(), null, attempt.report()));
        store.upsertAll(List.of(incomplete));
        assertThat(text(call(b, STATUS, empty.operationId())))
                .contains("Status: SUCCEEDED", "Report status: FAILED (unverified report)").doesNotContain(ACTIVE_SCOPE);
        assertThat(call(a, PAGE, empty.operationId()).isError()).isTrue();

        for (String forged : List.of(json.replace("Path Traversal", "HTTP Only Site"),
                zero.replace(ACTIVE_SCOPE, "All session findings"))) {
            var rejected = databaseFixture(a, store, admission, config, instance);
            assertThat(saveCandidate(writer, rejected.origin(), forged)).isEqualTo("SAVED");
            assertThat(call(b, PAGE, rejected.operationId()).isError()).isTrue();
            assertThat(text(call(a, STATUS, rejected.operationId())))
                    .contains("Status: SUCCEEDED", "Report status: FAILED (unverified report)")
                    .doesNotContain(ACTIVE_SCOPE, "HTTP Only Site", "All session findings");
        }

        var unread = databaseFixture(a, store, admission, config, instance);
        assertThat(saveCandidate(writer, unread.origin(), json)).isEqualTo("SAVED");
        var corrupted = databaseFixture(a, store, admission, config, instance);
        assertThat(saveCandidate(writer, corrupted.origin(), json)).isEqualTo("SAVED");
        assertThat(text(call(b, STATUS, corrupted.operationId()))).contains("Report status: AVAILABLE");
        // Change one occurrence without changing the length or invalidating the format.
        // PostgreSQL computes a new SHA, but the job already pinned the original digest.
        assertThat(admin.update("""
                UPDATE mcp_zap_report_entries SET payload = ?
                WHERE observation_run_id = ?
                """, json.replace("\"alertId\":8", "\"alertId\":9")
                .getBytes(StandardCharsets.UTF_8), corrupted.origin().observationRunId().toString())).isOne();
        assertThat(call(a, PAGE, corrupted.operationId()).isError()).isTrue();
        assertThat(text(call(b, STATUS, corrupted.operationId())))
                .contains("Status: SUCCEEDED", "Report status: FAILED (unverified report)");
        var invalid = databaseFixture(a, store, admission, config, instance);
        assertThat(saveCandidate(writer, invalid.origin(), json.replace("fixture.invalid", "fixture.invalid/private")))
                .isEqualTo("SAVED");
        assertThat(call(b, PREVIEW, invalid.operationId()).isError()).isTrue();
        assertThat(text(call(b, STATUS, invalid.operationId())))
                .contains("Report status: FAILED (unverified report)").doesNotContain("/private");
        runtime.queryForObject("SELECT mcp_zap_configure_reports(true, NULL, 1)", Boolean.class);
        var overBudget = databaseFixture(a, store, admission, config, instance);
        assertThat(saveCandidate(writer, overBudget.origin(), json)).isEqualTo("BUDGET_EXCEEDED");
        assertThat(text(call(b, STATUS, overBudget.operationId())))
                .contains("Status: SUCCEEDED", "Report status: FAILED (BUDGET_EXCEEDED)");
        assertThat(call(b, PAGE, overBudget.operationId()).isError()).isTrue();
        runtime.queryForObject("SELECT mcp_zap_configure_reports(false, NULL, 1073741824)", Boolean.class);
        assertThat(text(call(b, PREVIEW, id))).contains(json);

        // Expire one pinned and one unread report without relying on the asynchronous cleanup task.
        assertThat(admin.update("""
                UPDATE mcp_zap_report_entries
                   SET saved_at = now() - interval '8 days', expires_at = now() - interval '1 day'
                 WHERE state = 'SAVED' AND observation_run_id IN (?, ?)
                """, receipt.origin().observationRunId().toString(), unread.origin().observationRunId().toString()))
                .isEqualTo(2);
        assertThat(call(b, PAGE, next).isError()).isTrue();
        assertThat(call(b, PREVIEW, unread.operationId()).isError()).isTrue();
        assertThat(store.loadStrict(unread.job().getId()).orElseThrow()
                .getLaunchAttempt().report().sha256()).isNull();
        runtime.queryForObject("SELECT mcp_zap_purge_reports()", Integer.class);
        for (String expired : List.of(id, unread.operationId())) {
            assertThat(text(call(b, STATUS, expired))).contains("Status: SUCCEEDED", "Report status: EXPIRED");
            assertThat(call(a, GENERATE, expired).isError()).isTrue();
        }
    }

    private static void verifyWriterOutage(TestContext second, McpSyncClient reader, JdbcTemplate writer,
            JdbcTemplate admin, ObservedRun saved, String json) {
        // Only the issuer stubs queue admission. The reader uses the real admission and replay paths.
        var engine = second.getApplicationContext().getBean(EngineReportAccess.class);
        verifyNoInteractions(engine);
        var origin = new EngineReportAccess.ReportContext(saved.origin().instanceId(), saved.origin().sessionId());
        doReturn(origin).when(engine).reportContext();
        stubObserver(engine, writer);
        var original = Map.<String, Object>of("targetUrl", "http://127.0.0.1", "strategy", "http",
                "idempotencyKey", "writer-enabled");
        String queued = operationIdFrom(text(call(reader, "zap_crawl_start", original)));
        assertThat(text(call(reader, STATUS, queued))).contains("Status: QUEUED");
        Integer count = admin.queryForObject("SELECT count(*) FROM scan_jobs", Integer.class);

        // The engine still returns the same identity and both MCP replicas can read the shared database.
        var fresh = Map.<String, Object>of("targetUrl", "http://127.0.0.1", "strategy", "http",
                "idempotencyKey", "writer-disabled");
        admin.execute("REVOKE UPDATE ON scan_engine_observations FROM mcp_zap_observer");
        try {
            assertWriterRefusal(reader, fresh);
            admin.execute("GRANT UPDATE ON scan_engine_observations TO mcp_zap_observer");
            admin.execute("ALTER ROLE mcp_zap_observer NOLOGIN");
            assertWriterRefusal(reader, fresh);
            // Even a positive reply is insufficient when publication did not reach MCP's database.
            doReturn(true).when(engine).probeObservationWriter(eq(origin), any(UUID.class));
            assertWriterRefusal(reader, fresh);
            verify(engine, times(4)).reportContext();
            verify(engine, times(4)).probeObservationWriter(eq(origin), any(UUID.class));
            verifyNoMoreInteractions(engine);
            clearInvocations(engine);

            assertThat(operationIdFrom(text(call(reader, "zap_crawl_start", original)))).isEqualTo(queued);
            assertThat(text(call(reader, STATUS, saved.operationId())))
                    .contains(saved.operationId(), "Status: SUCCEEDED", "Report status: AVAILABLE");
            assertThat(payload(call(reader, PAGE, saved.operationId())).get("content").asString()).isEqualTo(json);
            verifyNoEngineReads(second);
            assertThat(admin.queryForObject("SELECT count(*) FROM scan_jobs", Integer.class)).isEqualTo(count);
        } finally {
            admin.execute("ALTER ROLE mcp_zap_observer LOGIN");
            admin.execute("GRANT UPDATE ON scan_engine_observations TO mcp_zap_observer");
        }
        stubObserver(engine, writer);
        String recovered = operationIdFrom(text(call(reader, "zap_crawl_start", fresh)));
        assertThat(recovered).isNotEqualTo(queued);
        assertThat(text(call(reader, STATUS, recovered))).contains("Status: QUEUED");
        clearInvocations(engine);
        try (var stopOnly = client(second, "owner-stop-key")) {
            assertThat(text(call(stopOnly, STOP, queued))).contains("Status: CANCELLED");
            assertThat(text(call(stopOnly, STOP, recovered))).contains("Status: CANCELLED");
        }
    }

    private static void assertWriterRefusal(McpSyncClient reader, Map<String, Object> request) {
        var refused = call(reader, "zap_crawl_start", request);
        assertThat(refused.isError()).isTrue();
        assertThat(refused.content().toString()).contains("Companion observation writer unavailable")
                .doesNotContain("Operation ID:", "fixture-mcp_zap_observer", "mcp_zap_observer",
                        "mcp_zap_publish_observation_probe", "jdbc:postgresql:");
    }

    private static void verifyUnsavedReports(PostgresLocalBootstrapper.Config config, UUID instance) throws SQLException {
        // Use a fresh issuer so these checks never depend on the earlier requests' rate-limit refill timing.
        TestContext issuer = new TestContextManager(Issuer.class).getTestContext();
        Map<String, String> unsaved;
        try (McpSyncClient a = client(issuer, "owner-test-key")) {
            var context = issuer.getApplicationContext();
            clearInvocations(context.getBean(EngineRuntimeAccess.class));
            var engine = context.getBean(EngineReportAccess.class);
            stubObserver(engine, new JdbcTemplate(new DriverManagerDataSource(
                    config.jdbcUrl(), config.observerUser(), config.observerPassword())));
            unsaved = issueUnsavedReports(a, context.getBean(ScanJobStore.class),
                    context.getBean(ScanJobQueueService.class), config, instance, context.getBean(ScanJobLaunchSafety.class));
            verify(engine, times(3)).probeObservationWriter(any(), any());
            verifyNoMoreInteractions(engine);
            clearInvocations(engine);
            verifyNoEngineReads(issuer);
        } finally {
            issuer.markApplicationContextDirty(HierarchyMode.CURRENT_LEVEL);
        }
        verifyUnsavedAfterRestart(unsaved);
    }

    private static Map<String, String> issueUnsavedReports(McpSyncClient a, ScanJobStore store,
            ScanJobQueueService admission, PostgresLocalBootstrapper.Config config, UUID instance,
            ScanJobLaunchSafety safety) throws SQLException {
        var runtime = runtimeSql();
        var admin = new JdbcTemplate(new DriverManagerDataSource(
                config.jdbcUrl(), config.adminUser(), config.adminPassword()));
        runtime.queryForObject("SELECT mcp_zap_configure_reports(false, NULL, NULL)", Boolean.class);
        String disabled = completeWithoutSave(a, store, admission, config, instance, safety, false);
        runtime.queryForObject("SELECT mcp_zap_configure_reports(true, NULL, NULL)", Boolean.class);
        String failed;
        admin.execute("REVOKE EXECUTE ON FUNCTION mcp_zap_report_saving() FROM mcp_runtime");
        try {
            failed = completeWithoutSave(a, store, admission, config, instance, safety, false);
        } finally {
            admin.execute("GRANT EXECUTE ON FUNCTION mcp_zap_report_saving() TO mcp_runtime");
        }
        String missing = completeWithoutSave(a, store, admission, config, instance, safety, true);
        var expected = Map.of(disabled, "DISABLED", failed, "FAILED (POLICY_LOOKUP_FAILED)",
                missing, "FAILED (no durable save)");
        assertReportStatuses(a, expected);
        return expected;
    }

    private static void verifyUnsavedAfterRestart(Map<String, String> expected) {
        // Neither an in-process cache nor the current policy can explain an earlier decision.
        runtimeSql().queryForObject("SELECT mcp_zap_configure_reports(false, NULL, NULL)", Boolean.class);
        TestContext reader = new TestContextManager(Reader.class).getTestContext();
        try (McpSyncClient statusOnly = client(reader, "owner-status-key");
             McpSyncClient owner = client(reader, "owner-test-key");
             McpSyncClient peer = client(reader, "peer-test-key")) {
            clearInvocations(reader.getApplicationContext().getBean(EngineRuntimeAccess.class));
            assertReportStatuses(statusOnly, expected);
            for (String id : expected.keySet()) {
                var denied = call(peer, STATUS, id);
                assertThat(denied.isError()).isTrue();
                assertThat(denied.content().toString()).doesNotContain("Report status:", "DISABLED",
                        "POLICY_LOOKUP_FAILED", "no durable save", ACTIVE_SCOPE);
                for (String tool : List.of(PREVIEW, PAGE)) {
                    var unavailable = call(owner, tool, id);
                    assertThat(unavailable.isError()).isTrue();
                    assertThat(unavailable.content().toString()).doesNotContain("available for this operation yet",
                            "mcp_zap_report_saving", "permission denied", ACTIVE_SCOPE);
                }
                assertThatThrownBy(() -> call(statusOnly, PAGE, id))
                        .isInstanceOf(McpHttpClientTransportAuthorizationException.class);
            }
            verifyNoEngineReads(reader);
        } finally {
            reader.markApplicationContextDirty(HierarchyMode.CURRENT_LEVEL);
        }
    }

    private static void assertReportStatuses(McpSyncClient reader, Map<String, String> expected) {
        assertAll(expected.entrySet().stream().map(entry -> () -> {
            String response = text(call(reader, STATUS, entry.getKey()));
            assertThat(response.lines().filter(line -> line.startsWith("Operation ID: ")))
                    .containsExactly("Operation ID: " + entry.getKey());
            assertThat(response).contains("\nStatus: SUCCEEDED\n")
                    .doesNotContain("mcp_zap_report_saving", "permission denied", ACTIVE_SCOPE,
                            "Report scope:", "zap_report_read", "zap_report_generate");
            assertThat(response.lines().filter(line -> line.startsWith("Report status: ")))
                    .containsExactly("Report status: " + entry.getValue());
        }));
    }

    private static String completeWithoutSave(McpSyncClient a, ScanJobStore store, ScanJobQueueService admission,
            PostgresLocalBootstrapper.Config config, UUID instance, ScanJobLaunchSafety safety,
            boolean expectSave) throws SQLException {
        var origin = new ScanJob.AcceptanceOrigin(instance, UUID.randomUUID(), UUID.randomUUID());
        var now = Instant.now();
        var job = reportJob(origin, now);
        job.markQueuedForRetry(now.plus(Duration.ofDays(1)), "deferred fixture");
        job.claim("fixture", now, now.plusSeconds(60));
        store.upsertAll(List.of(job));
        String id = issue(a, admission, job);
        // Use the real policy lookup and durable acknowledgement, without starting an engine.
        var attempt = safety.newAttempt(new ScanJobStartTarget(job.getId(), job.getType(), job.getParameters(),
                ScanJobClaimToken.from(job), job.getRequesterId(), job.getRoutingIntent()));
        try {
            attempt.beforeDispatch();
            assertThat(attempt.preserveReport()).isEqualTo(expectSave);
            attempt.accepted("7", origin);
        } finally {
            attempt.finished();
        }
        var accepted = store.loadStrict(job.getId()).orElseThrow();
        if (!expectSave) {
            saveObservation(config, origin, "RUNNING", 50, 1);
            assertThat(text(call(a, STATUS, id))).contains("\nStatus: RUNNING\n")
                    .doesNotContain("Report status:", "Automatic report saving:");
        }
        // Age the only expected save past the five-minute window without waiting on a timer.
        saveObservation(config, origin, "FINISHED", 100, 2, expectSave ? 360 : 0);
        assertThat(accepted.applyObservedEnd(store.loadEngineObservation(accepted).orElseThrow(), Instant.now())).isTrue();
        store.upsertAll(List.of(accepted));
        return id;
    }

    private static ScanJob reportJob(ScanJob.AcceptanceOrigin origin, Instant now) {
        return new ScanJob(UUID.randomUUID().toString(), ScanJobType.ACTIVE_SCAN,
                Map.of("targetUrl", "http://127.0.0.1"), now, 1, "owner", null)
                .restoreRoutingIntent(new ScanJob.RoutingIntent(origin.instanceId(), origin.sessionId(), null, "shared"));
    }

    private static ObservedRun databaseFixture(McpSyncClient a, ScanJobStore store, ScanJobQueueService admission,
            PostgresLocalBootstrapper.Config writer, UUID instance) throws SQLException {
        var origin = new ScanJob.AcceptanceOrigin(instance, UUID.randomUUID(), UUID.randomUUID());
        var now = Instant.now();
        var job = reportJob(origin, now);
        var binding = new ScanJob.ReportBinding(origin.sessionId(), "shared", null, null, instance,
                ScanJob.ReportStorage.POSTGRESQL);
        job.beginLaunch(new ScanJob.LaunchAttempt(UUID.randomUUID().toString(), "fixture", now, 0)
                .withAcceptanceOrigin(origin).withReport(binding));
        job.markRunning("7");
        job.markSucceeded(100);
        store.upsertAll(List.of(job));
        saveObservation(writer, origin, "FINISHED", 100, 1);
        return new ObservedRun(job, issue(a, admission, job), origin, writer, 100, 8);
    }

    private static String saveCandidate(JdbcTemplate writer, ScanJob.AcceptanceOrigin origin, String content) {
        return writer.queryForObject("SELECT mcp_zap_preserve_report(?, ?, ?, '7', ?::bytea, NULL)",
                String.class, origin.instanceId().toString(), origin.sessionId().toString(),
                origin.observationRunId().toString(), content.getBytes(StandardCharsets.UTF_8));
    }

    private static void verifyDeferredCancellation(McpSyncClient issuer, McpSyncClient stopOnly,
                                                   ScanJobStore store, ScanJobQueueService admission) {
        // Neither deferred job has been dispatched. The second replica must cancel only the signed job.
        ScanJob crawl = queuedFixture(store, ScanJobType.SPIDER_SCAN);
        ScanJob active = queuedFixture(store, ScanJobType.ACTIVE_SCAN);
        String crawlId = issueCrawl(issuer, admission, crawl);
        String activeId = issue(issuer, admission, active);
        assertThat(text(call(issuer, STATUS, crawlId))).contains("Status: QUEUED", crawl.getId());
        assertThat(text(call(stopOnly, STOP, crawlId)))
                .contains(crawlId, crawl.getId(), "Status: CANCELLED")
                .doesNotContain("Confirm termination", "zap_operation_status", "Idempotency Key:", crawl.getIdempotencyKey());
        assertThat(text(call(issuer, STATUS, crawlId))).contains("Status: CANCELLED", crawl.getId());
        assertThat(text(call(issuer, STATUS, activeId))).contains("Status: QUEUED", active.getId());
        assertThat(text(call(stopOnly, STOP, activeId)))
                .contains(activeId, active.getId(), "Status: CANCELLED")
                .doesNotContain("Confirm termination", "zap_operation_status", "Idempotency Key:", active.getIdempotencyKey());
        assertThat(text(call(issuer, STATUS, activeId))).contains("Status: CANCELLED", active.getId());
        assertThat(text(call(stopOnly, STOP, activeId)))
                .contains("already terminal", "Status: CANCELLED", activeId);
        assertThat(text(call(stopOnly, STOP, crawlId)))
                .contains("already terminal", "Status: CANCELLED", crawlId);
    }

    private static void verifyLegacyQueueRefusal(TestContext first, TestContext second, ScanJobStore store,
                                                 McpSyncClient a, McpSyncClient b, McpSyncClient peer) {
        assertThat(text(call(a, STATUS, V11_QUEUED_OPERATION_ID))).contains("Status: QUEUED", V11_QUEUED_JOB_ID);
        assertThat(runtimeSql().update("""
                UPDATE scan_jobs SET next_attempt_at = NULL WHERE job_id = ? AND status = 'QUEUED'
                """, V11_QUEUED_JOB_ID)).isOne();
        second.getApplicationContext().getBean(ScanJobQueueService.class).processQueue();
        await().atMost(Duration.ofSeconds(5)).until(() ->
                store.loadStrict(V11_QUEUED_JOB_ID).orElseThrow().getStatus() == ScanJobStatus.FAILED);
        assertThat(text(call(b, STATUS, V11_QUEUED_OPERATION_ID))).contains("Operation ID: " + V11_QUEUED_OPERATION_ID,
                "Status: FAILED", V11_QUEUED_JOB_ID, "no verified destination");
        assertThat(call(peer, STATUS, V11_QUEUED_OPERATION_ID).isError()).isTrue();
        var refused = store.loadStrict(V11_QUEUED_JOB_ID).orElseThrow();
        assertThat(refused.getRoutingIntent()).isNull();
        assertThat(refused.getLaunchAttempt()).isNull();
        assertThat(refused.getZapScanId()).isNull();
        assertThat(refused.getAttempts()).isZero();
        assertThat(refused.getClaimOwnerId()).isNull();
        assertThat(store.listUnfinished()).isEmpty();
        verifyNoEngineReads(first, second);
    }

    private static void verifyNoEngineReads(TestContext... replicas) {
        for (TestContext replica : replicas) {
            verifyNoInteractions(replica.getApplicationContext().getBean(ClientApi.class),
                    replica.getApplicationContext().getBean(EngineRuntimeAccess.class),
                    replica.getApplicationContext().getBean(EngineReportAccess.class));
        }
    }

    private record ObservedRun(ScanJob job, String operationId, ScanJob.AcceptanceOrigin origin,
                               PostgresLocalBootstrapper.Config writer, int progress, int alertId) {}

    private static void verifySameNumberAcrossInstances(TestContext first, TestContext second, McpSyncClient a,
                                                         McpSyncClient b, McpSyncClient peer,
                                                         PostgresLocalBootstrapper.Config writer, UUID instance)
            throws Exception {
        UUID otherInstance = UUID.randomUUID();
        var otherWriter = writerConfig("mcp_zap_observer_b", otherInstance);
        PostgresLocalBootstrapper.bootstrap(otherWriter);
        var store = first.getApplicationContext().getBean(ScanJobStore.class);
        var admission = first.getApplicationContext().getBean(ScanJobQueueService.class);
        var reports = second.getApplicationContext().getBean(EngineReportAccess.class);
        // Force every engine-local identifier to collide. Only the instance distinguishes the observations.
        UUID session = UUID.randomUUID();
        UUID observation = UUID.randomUUID();
        var left = runningFixture(a, admission, store, writer,
                new ScanJob.AcceptanceOrigin(instance, session, observation), 31, 101);
        var right = runningFixture(a, admission, store, otherWriter,
                new ScanJob.AcceptanceOrigin(otherInstance, session, observation), 74, 202);
        assertThat(left.operationId()).isNotEqualTo(right.operationId());
        for (var run : List.of(left, right)) {
            saveObservation(run.writer(), run.origin(), "RUNNING", run.progress(), 1);
        }
        verifyProgress(b, right, left);
        verifyProgress(b, left, right);
        verifyHeldProgress(a, b, peer, store, left, right);
        verifyNoEngineReads(first, second);
        for (var run : List.of(left, right)) {
            saveObservation(run.writer(), run.origin(), "FINISHED", 100, 4);
            if (run.job().getStatus() == ScanJobStatus.TRACKING_LOST) {
                assertThat(text(call(b, STATUS, run.operationId()))).contains("Status: SUCCEEDED")
                        .doesNotContain("TRACKING_LOST", "Controller Restrictions:");
            } else {
                run.job().markSucceeded(100);
                store.upsertAll(List.of(run.job()));
            }
            // Simulate only the companion's staged file and checksum. MCP must select the matching origin.
            doAnswer(call -> {
                UUID request = call.getArgument(3);
                String json = """
                        {"scanId":7,"findings":[{"ruleId":10106,"count":1,"instances":[{"alertId":%d,\
                        "historyId":4,"sourceHistoryId":-1,"name":"target supplied private title",\
                        "uri":"https://fixture.invalid/private?token=test","risk":1}]}]}""".formatted(run.alertId());
                Files.writeString(temp.resolve("reports/.report-staging").resolve(request.toString())
                        .resolve("report.json"), json);
                return digest(json);
            }).when(reports).exportRetainedReport(eq(run.origin().instanceId()), eq(session), eq("7"), any(UUID.class));
        }
        for (var run : List.of(right, left)) {
            assertThat(text(call(b, GENERATE, run.operationId()))).contains("Scope: Job " + run.job().getId());
            verify(reports).exportRetainedReport(eq(run.origin().instanceId()), eq(session), eq("7"), any(UUID.class));
        }
        verify(reports, times(2)).exportRetainedReport(any(), any(), any(), any());
        clearInvocations(reports);
        verifySavedReport(a, b, peer, left, right);
        verifySavedReport(a, b, peer, right, left);

        // A valid file and hash must not override a report binding that contradicts the accepted instance.
        var saved = store.loadStrict(left.job().getId()).orElseThrow();
        var receipt = saved.getLaunchAttempt();
        var binding = receipt.report();
        saved.restoreLaunchAttempt(receipt.withReport(new ScanJob.ReportBinding(session, binding.workspaceId(),
                binding.sha256(), binding.publishedAt(), otherInstance)));
        store.upsertAll(List.of(saved));
        assertThat(call(b, PREVIEW, left.operationId()).isError()).isTrue();
        assertThat(call(a, PAGE, left.operationId()).isError()).isTrue();
        assertThat(call(b, GENERATE, left.operationId()).isError()).isTrue();
        assertThat(text(call(a, STATUS, left.operationId()))).contains(left.job().getId(), instance.toString());
        assertThat(text(call(b, PREVIEW, right.operationId()))).contains(right.job().getId(), otherInstance.toString());
        verifyNoEngineReads(first, second);
    }

    private static void verifyHeldProgress(McpSyncClient issuer, McpSyncClient reader, McpSyncClient peer,
                                           ScanJobStore store, ObservedRun held, ObservedRun other) throws SQLException {
        held.job().updateProgress(held.progress());
        held.job().markTrackingLost();
        store.upsertAll(List.of(held.job()));
        saveObservation(held.writer(), held.origin(), "RUNNING", 82, 2);
        for (var client : List.of(reader, issuer)) {
            assertThat(text(call(client, STATUS, held.operationId())))
                    .contains("Operation ID: " + held.operationId(), "\nStatus: RUNNING\n", "\nProgress: 82%\n",
                            "\nQueue Control State: TRACKING_LOST\n", STATUS, "Capacity remains held")
                    .doesNotContain(other.origin().instanceId().toString(), "\nProgress: " + other.progress() + "%",
                            "START_OUTCOME_UNKNOWN", STOP, "zap_report_generate", "zap_findings_summary");
        }
        assertThat(call(peer, STATUS, held.operationId()).isError()).isTrue();
        assertThat(call(reader, GENERATE, held.operationId()).isError()).isTrue();

        // Simulate a stale source time in the saved fixture while the database timestamp is recent.
        saveObservation(held.writer(), held.origin(), "RUNNING", 82, 3, 60);
        assertThat(text(call(reader, STATUS, held.operationId())))
                .contains("Operation ID: " + held.operationId(), "\nStatus: TRACKING_LOST\n",
                        "Last known progress: 82%", "Engine Observation Freshness: stale")
                .doesNotContain("\nStatus: RUNNING", "\nProgress:", other.origin().instanceId().toString());
        verifyProgress(reader, other, held);
        var saved = store.loadStrict(held.job().getId()).orElseThrow();
        assertThat(saved.getStatus()).isEqualTo(ScanJobStatus.TRACKING_LOST);
        assertThat(saved.getLaunchAttempt()).isEqualTo(held.job().getLaunchAttempt());
        assertThat(saved.getLastKnownProgress()).isEqualTo(held.progress());
    }

    private static void verifyProgress(McpSyncClient reader, ObservedRun run, ObservedRun other) {
        assertThat(text(call(reader, STATUS, run.operationId())))
                .contains("Operation ID: " + run.operationId(), "Job ID: " + run.job().getId(), "ZAP Scan ID: 7",
                        "Accepted by ZAP instance: " + run.origin().instanceId(),
                        "Accepted in ZAP session: " + run.origin().sessionId(), "\nStatus: RUNNING\n",
                        "\nProgress: " + run.progress() + "%\n")
                .doesNotContain(other.job().getId(), other.origin().instanceId().toString(),
                        "Progress: " + other.progress() + "%", "Automatic report saving:", "Report status:");
    }

    private static void verifySavedReport(McpSyncClient a, McpSyncClient b, McpSyncClient peer,
                                          ObservedRun run, ObservedRun other) throws Exception {
        assertThat(text(call(a, STATUS, run.operationId())))
                .contains("Status: SUCCEEDED", run.job().getId(), "Automatic report saving: DISABLED", GENERATE)
                .doesNotContain("Report status: DISABLED");
        assertThat(call(peer, STATUS, run.operationId()).isError()).isTrue();
        assertThat(call(peer, PAGE, run.operationId()).isError()).isTrue();
        JsonNode head = payload(call(b, PAGE, Map.of("operationId", run.operationId(), "maxChars", 18)));
        String sha = head.get("artifactSha256").asString();
        long offset = head.get("nextOffset").asLong();
        assertThat(head.get("endOfFile").asBoolean()).isFalse();
        assertThat(call(a, PAGE, Map.of("operationId", other.operationId(),
                "offset", offset, "expectedSha256", sha)).isError()).isTrue();
        JsonNode tail = payload(call(a, PAGE, Map.of("operationId", run.operationId(),
                "offset", offset, "expectedSha256", sha)));
        assertThat(tail.get("endOfFile").asBoolean()).isTrue();
        String content = head.get("content").asString() + tail.get("content").asString();
        assertThat(digest(content)).isEqualTo(sha);
        assertThat(text(call(b, PREVIEW, run.operationId()))).contains(content)
                .doesNotContain(other.job().getId(), other.origin().instanceId().toString());
        JsonNode report = JSON.readTree(content);
        assertThat(report.get("scope").asString()).isEqualTo(ACTIVE_SCOPE);
        assertThat(head.get("scope").asString()).isEqualTo(ACTIVE_SCOPE);
        assertThat(tail.get("scope").asString()).isEqualTo(ACTIVE_SCOPE);
        JsonNode group = report.get("findings").get(0);
        assertThat(group.get("ruleName").asString()).isEqualTo("HTTP Only Site");
        JsonNode occurrence = group.get("instances").get(0);
        assertThat(occurrence.get("alertId").asInt()).isEqualTo(run.alertId());
        assertThat(occurrence.get("name").asString()).isEqualTo("HTTP Only Site");
        assertThat(occurrence.get("uri").asString()).isEqualTo("https://fixture.invalid");
        assertThat(content).doesNotContain("target supplied private title", "/private", "token=test");
        JsonNode metadata = report.get("metadata");
        assertThat(metadata.get("jobId").asString()).isEqualTo(run.job().getId());
        assertThat(metadata.get("launchAttemptId").asString()).isEqualTo(run.job().getLaunchAttempt().id());
        assertThat(metadata.get("zapInstance").get("id").asString()).isEqualTo(run.origin().instanceId().toString());
        assertThat(metadata.get("zapReportSessionId").asString()).isEqualTo(run.origin().sessionId().toString());
    }

    private static ObservedRun runningFixture(McpSyncClient a, ScanJobQueueService admission, ScanJobStore store,
                                              PostgresLocalBootstrapper.Config writer, ScanJob.AcceptanceOrigin origin,
                                              int progress, int alertId) {
        ScanJob job = queuedFixture(store, ScanJobType.ACTIVE_SCAN);
        String operationId = issue(a, admission, job);
        Instant now = Instant.now();
        job.beginLaunch(new ScanJob.LaunchAttempt(UUID.randomUUID().toString(), "fixture", now, 0)
                .withAcceptanceOrigin(origin, ScanJob.ReportSkipReason.DISABLED)
                .withReport(new ScanJob.ReportBinding(origin.sessionId(), "shared", origin.instanceId())));
        job.markRunning("7");
        job.claim("fixture", now, now.plus(Duration.ofDays(1)));
        store.upsertAll(List.of(job));
        return new ObservedRun(job, operationId, origin, writer, progress, alertId);
    }

    private static String issueCrawl(McpSyncClient client, ScanJobQueueService admission, ScanJob job) {
        doReturn("Job ID: " + job.getId()).when(admission)
                .queueSpiderScan(nullable(String.class), nullable(String.class));
        return operationIdFrom(text(call(client, "zap_crawl_start",
                Map.of("targetUrl", "http://127.0.0.1", "strategy", "http"))));
    }

    private static String issue(McpSyncClient client, ScanJobQueueService admission, ScanJob job) {
        // Exercise normal MCP issuance, substituting the fixture job ID at the admission boundary.
        doReturn("Job ID: " + job.getId()).when(admission).queueActiveScan(nullable(String.class),
                nullable(String.class), nullable(String.class), nullable(String.class));
        return operationIdFrom(text(call(client, "zap_attack_start", Map.of("targetUrl", "http://127.0.0.1"))));
    }

    private static String operationIdFrom(String receipt) {
        return receipt.lines().filter(s -> s.startsWith("Operation ID: zop_"))
                .map(s -> s.substring("Operation ID: ".length())).findFirst()
                .orElseThrow(() -> new AssertionError("Missing original Operation ID in MCP receipt"));
    }

    private record SavedRun(String content, String digest, Path file) {}

    private static void saveAcknowledgedCrawl(ScanJobStore store, ScanJob job,
                                              ScanJob.AcceptanceOrigin origin, String trackingId) {
        job.beginLaunch(new ScanJob.LaunchAttempt(UUID.randomUUID().toString(), "fixture", Instant.now(), 0)
                .withAcceptanceOrigin(origin));
        job.markRunning(trackingId);
        job.markSucceeded(100);
        store.upsertAll(List.of(job));
    }

    private static ScanJob queuedFixture(ScanJobStore store, ScanJobType type) {
        Instant now = Instant.now();
        ScanJob job = new ScanJob(UUID.randomUUID().toString(), type,
                Map.of("targetUrl", "http://127.0.0.1"), now, 1, "owner", "private-" + UUID.randomUUID());
        // The persistent queue must never dispatch this synthetic job.
        job.markQueuedForRetry(now.plus(Duration.ofDays(1)), "deferred fixture");
        store.upsertAll(List.of(job));
        return job;
    }

    private static void saveStoppedObservation(PostgresLocalBootstrapper.Config config,
                                               ScanJob.AcceptanceOrigin origin) throws SQLException {
        saveObservation(config, origin, "STOPPED_OUTCOME_UNKNOWN", 35, 1);
    }

    private static void saveObservation(PostgresLocalBootstrapper.Config config, ScanJob.AcceptanceOrigin origin,
                                        String state, int progress, long sequence) throws SQLException {
        saveObservation(config, origin, state, progress, sequence, 0);
    }

    private static void saveObservation(PostgresLocalBootstrapper.Config config, ScanJob.AcceptanceOrigin origin,
                                        String state, int progress, long sequence, int sourceAgeSeconds) throws SQLException {
        try (var observer = DriverManager.getConnection(config.jdbcUrl(), config.observerUser(), config.observerPassword());
             var insert = observer.prepareStatement("""
                     INSERT INTO scan_engine_observations
                         (instance_id, session_id, observation_run_id, component, native_scan_id,
                          engine_state, progress_percent, observed_seq, source_observed_at)
                     VALUES (?, ?, ?, 'ascan', '7', ?, ?, ?, CURRENT_TIMESTAMP - ? * interval '1 second')
                     ON CONFLICT (instance_id, session_id, observation_run_id) DO UPDATE
                     SET engine_state = EXCLUDED.engine_state, progress_percent = EXCLUDED.progress_percent,
                         observed_seq = EXCLUDED.observed_seq, source_observed_at = EXCLUDED.source_observed_at
                     WHERE scan_engine_observations.observed_seq < EXCLUDED.observed_seq
                       AND scan_engine_observations.engine_state = 'RUNNING'
                     """)) {
            insert.setString(1, origin.instanceId().toString());
            insert.setString(2, origin.sessionId().toString());
            insert.setString(3, origin.observationRunId().toString());
            insert.setString(4, state);
            insert.setInt(5, progress);
            insert.setLong(6, sequence);
            insert.setInt(7, sourceAgeSeconds);
            assertThat(insert.executeUpdate()).isOne();
        }
    }

    private static String digest(String content) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(content.getBytes(StandardCharsets.UTF_8)));
    }

    private static SavedRun saveCompletedFixture(ScanJobStore store, ScanJob job, String name,
                                                  ScanJob.AcceptanceOrigin origin) throws Exception {
        var report = completeFixture(job, name, origin);
        store.upsertAll(List.of(job));
        return report;
    }

    private static SavedRun completeFixture(ScanJob job, String name, ScanJob.AcceptanceOrigin origin) throws Exception {
        String content = "{\"source\":\"" + name + "\",\"findings\":[]}";
        String hash = digest(content);
        Instant now = Instant.now();
        var attempt = new ScanJob.LaunchAttempt(UUID.randomUUID().toString(), "controller-" + name, now, 0)
                .withReport(new ScanJob.ReportBinding(origin == null ? UUID.randomUUID() : origin.sessionId(),
                        "shared", hash, now, origin == null ? UUID.randomUUID() : origin.instanceId()))
                .withAcceptanceOrigin(origin);
        job.beginLaunch(attempt);
        job.markRunning("7");
        job.markSucceeded(100);
        Path workspace = Files.createDirectories(temp.resolve("reports/workspaces/shared"));
        Path file = Files.writeString(workspace.resolve("zap-run-" + attempt.id() + "-" + hash + ".json"), content);
        return new SavedRun(content, hash, file);
    }
}
