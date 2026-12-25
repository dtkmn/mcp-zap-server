package mcp.server.zap.integration;

import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import java.io.IOException;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import mcp.server.zap.core.gateway.EngineReportAccess;
import mcp.server.zap.core.gateway.EngineRuntimeAccess;
import mcp.server.zap.core.model.ScanJob;
import mcp.server.zap.core.model.ScanJobType;
import mcp.server.zap.core.service.ScanJobQueueService;
import mcp.server.zap.core.service.jobstore.ScanJobStore;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.SpringBootTest;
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
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.verifyNoInteractions;

@Tag("docker")
@Testcontainers
class OriginalOperationReadDockerTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String STATUS = "zap_attack_status";
    private static final String PREVIEW = "zap_report_read";
    private static final String PAGE = "zap_report_read_chunk";

    @Container
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine")
            .withReuse(false)
            .withCommand("postgres", "-c", "shared_buffers=32MB", "-c", "max_connections=30")
            .withCreateContainerCmdModifier(c -> c.getHostConfig()
                    .withMemory(256L * 1024 * 1024).withNanoCPUs(1_000_000_000L));

    @TempDir
    static Path temp;

    @SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
            "server.address=127.0.0.1",
            "mcp.server.security.mode=api-key",
            "mcp.server.security.enabled=true",
            "mcp.server.security.authorization.mode=enforce",
            "mcp.server.guided.operation-signing-secret=shared-signing-key-for-operation-read-test",
            "mcp.server.auth.apiKeys[0].clientId=owner",
            "mcp.server.auth.apiKeys[0].workspaceId=shared",
            "mcp.server.auth.apiKeys[0].key=owner-test-key",
            "mcp.server.auth.apiKeys[0].scopes=mcp:tools:list,zap:scan:attack:run,zap:scan:crawl:run,zap:scan:read,zap:report:read",
            "mcp.server.auth.apiKeys[1].clientId=peer",
            "mcp.server.auth.apiKeys[1].workspaceId=shared",
            "mcp.server.auth.apiKeys[1].key=peer-test-key",
            "mcp.server.auth.apiKeys[1].scopes=mcp:tools:list,zap:scan:read,zap:report:read",
            "spring.datasource.hikari.maximum-pool-size=3"
    })
    @ActiveProfiles({"test", "postgres"})
    @MockitoBean(types = {ClientApi.class, EngineRuntimeAccess.class, EngineReportAccess.class})
    abstract static class Replica {
        @DynamicPropertySource
        static void storage(DynamicPropertyRegistry p) throws IOException {
            Path root = temp.toRealPath();
            Path state = root.resolve(UUID.randomUUID().toString());
            p.add("mcp.data.directory", state::toString);
            p.add("zap.report.directory", () -> root.resolve("reports").toString());
            p.add("zap.scan.jobs.store.postgres.url", POSTGRES::getJdbcUrl);
            p.add("zap.scan.jobs.store.postgres.username", POSTGRES::getUsername);
            p.add("zap.scan.jobs.store.postgres.password", POSTGRES::getPassword);
        }
    }

    @MockitoSpyBean(types = ScanJobQueueService.class)
    @TestPropertySource(properties = "zap.scan.queue.coordinator.node-id=issuer")
    static class Issuer extends Replica {}
    @TestPropertySource(properties = "zap.scan.queue.coordinator.node-id=reader")
    static class Reader extends Replica {}

    @Test
    void reusesOriginalIdForStatusAndSavedBytesAcrossIndependentMcpServers() throws Exception {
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
            ScanJobStore store = first.getApplicationContext().getBean(ScanJobStore.class);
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

            SavedRun alpha = saveCompletedFixture(store, firstJob, "alpha-🍎");
            SavedRun beta = saveCompletedFixture(store, secondJob, "beta-🌍");
            for (McpSyncClient replica : List.of(b, a)) {
                assertThat(text(call(replica, STATUS, betaId))).contains("Status: SUCCEEDED", secondJob.getId());
                assertThat(text(call(replica, STATUS, alphaId))).contains("Status: SUCCEEDED", firstJob.getId());
                assertThat(text(call(replica, PREVIEW, betaId))).contains(beta.content()).doesNotContain(alpha.content());
                assertThat(text(call(replica, PREVIEW, alphaId))).contains(alpha.content()).doesNotContain(beta.content());
            }

            JsonNode head = payload(call(b, PAGE, Map.of("operationId", alphaId, "maxChars", 18)));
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

            ScanJob crawl = queuedFixture(store, ScanJobType.SPIDER_SCAN);
            doReturn("Job ID: " + crawl.getId()).when(admission)
                    .queueSpiderScan(nullable(String.class), nullable(String.class));
            String crawlId = operationIdFrom(text(call(a, "zap_crawl_start",
                    Map.of("targetUrl", "http://127.0.0.1", "strategy", "http"))));
            crawl.beginLaunch(new ScanJob.LaunchAttempt(UUID.randomUUID().toString(), "fixture", Instant.now(), 0));
            crawl.markRunning("7");
            crawl.markSucceeded(100);
            store.upsertAll(List.of(crawl));
            assertThat(text(call(b, "zap_crawl_status", crawlId)))
                    .contains("Job ID: " + crawl.getId(), "Type: SPIDER_SCAN", "Status: SUCCEEDED",
                            "Dispatch context: unknown")
                    .doesNotContain(firstJob.getId(), secondJob.getId());
            assertThat(call(peer, "zap_crawl_status", crawlId).isError()).isTrue();

            ScanJobStore readerStore = second.getApplicationContext().getBean(ScanJobStore.class);
            var spiderOrigin = new ScanJob.AcceptanceOrigin(UUID.randomUUID(), UUID.randomUUID());
            var ajaxOrigin = new ScanJob.AcceptanceOrigin(UUID.randomUUID(), UUID.randomUUID());
            ScanJob identifiedSpider = queuedFixture(store, ScanJobType.SPIDER_SCAN);
            doReturn("Job ID: " + identifiedSpider.getId()).when(admission)
                    .queueSpiderScan(nullable(String.class), nullable(String.class));
            String identifiedSpiderId = operationIdFrom(text(call(a, "zap_crawl_start",
                    Map.of("targetUrl", "http://127.0.0.1", "strategy", "http"))));
            saveAcknowledgedCrawl(store, identifiedSpider, spiderOrigin, "7");
            assertThat(text(call(b, "zap_crawl_status", identifiedSpiderId)))
                    .contains("Job ID: " + identifiedSpider.getId(), "ZAP Scan ID: 7",
                            "Accepted by ZAP instance: " + spiderOrigin.instanceId(),
                            "Accepted in ZAP session: " + spiderOrigin.sessionId())
                    .doesNotContain(crawl.getId(), ajaxOrigin.instanceId().toString());
            assertThat(readerStore.loadStrict(identifiedSpider.getId()).orElseThrow()
                    .getLaunchAttempt().acceptanceOrigin()).isEqualTo(spiderOrigin);

            ScanJob ajax = queuedFixture(store, ScanJobType.AJAX_SPIDER);
            doReturn("Job ID: " + ajax.getId()).when(admission)
                    .queueAjaxSpiderScan(nullable(String.class), nullable(String.class));
            String ajaxId = operationIdFrom(text(call(a, "zap_crawl_start",
                    Map.of("targetUrl", "http://127.0.0.1", "strategy", "browser"))));
            saveAcknowledgedCrawl(store, ajax, ajaxOrigin, "ajax-spider:7");
            assertThat(text(call(b, "zap_crawl_status", ajaxId)))
                    .contains("Job ID: " + ajax.getId(), "MCP-local AJAX tracking ID: ajax-spider:7",
                            "Accepted by ZAP instance: " + ajaxOrigin.instanceId(),
                            "Accepted in ZAP session: " + ajaxOrigin.sessionId())
                    .doesNotContain("ZAP Scan ID:", identifiedSpider.getId(), spiderOrigin.instanceId().toString());
            assertThat(readerStore.loadStrict(ajax.getId()).orElseThrow()
                    .getLaunchAttempt().acceptanceOrigin()).isEqualTo(ajaxOrigin);
            assertThat(call(peer, "zap_crawl_status", identifiedSpiderId).isError()).isTrue();
            assertThat(call(peer, "zap_crawl_status", ajaxId).isError()).isTrue();

            for (TestContext replica : List.of(first, second)) {
                verifyNoInteractions(replica.getApplicationContext().getBean(ClientApi.class),
                        replica.getApplicationContext().getBean(EngineRuntimeAccess.class),
                        replica.getApplicationContext().getBean(EngineReportAccess.class));
            }
        } finally {
            second.markApplicationContextDirty(HierarchyMode.CURRENT_LEVEL);
            first.markApplicationContextDirty(HierarchyMode.CURRENT_LEVEL);
        }
    }

    private static CallToolResult call(McpSyncClient client, String tool, String id) {
        return call(client, tool, Map.of("operationId", id));
    }

    private static CallToolResult call(McpSyncClient client, String tool, Map<String, Object> arguments) {
        return client.callTool(CallToolRequest.builder(tool).arguments(arguments).build());
    }

    private static String text(CallToolResult result) {
        return payload(result).asString();
    }

    private static JsonNode payload(CallToolResult result) {
        assertThat(result.isError()).as("MCP tool result %s", result.content()).isNotEqualTo(true);
        return JSON.readTree(((TextContent) result.content().getFirst()).text());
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
                Map.of("targetUrl", "http://127.0.0.1"), now, 1, "owner", null);
        // The persistent queue must never dispatch this synthetic job.
        job.markQueuedForRetry(now.plus(Duration.ofDays(1)), "deferred fixture");
        store.upsertAll(List.of(job));
        return job;
    }

    private static SavedRun saveCompletedFixture(ScanJobStore store, ScanJob job, String name) throws Exception {
        String content = "{\"source\":\"" + name + "\",\"findings\":[]}";
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(content.getBytes(StandardCharsets.UTF_8)));
        Instant now = Instant.now();
        var attempt = new ScanJob.LaunchAttempt(UUID.randomUUID().toString(), "controller-" + name, now, 0)
                .withReport(new ScanJob.ReportBinding(UUID.randomUUID(), "shared", hash, now, UUID.randomUUID()));
        job.beginLaunch(attempt);
        job.markRunning("7");
        job.markSucceeded(100);
        Path workspace = Files.createDirectories(temp.resolve("reports/workspaces/shared"));
        Path file = Files.writeString(workspace.resolve("zap-run-" + attempt.id() + "-" + hash + ".json"), content);
        store.upsertAll(List.of(job));
        return new SavedRun(content, hash, file);
    }

    private static int port(TestContext replica) {
        return replica.getApplicationContext().getEnvironment().getRequiredProperty("local.server.port", Integer.class);
    }

    private static McpSyncClient client(TestContext replica, String key) {
        var transport = HttpClientStreamableHttpTransport.builder("http://127.0.0.1:" + port(replica))
                .endpoint("/mcp").requestBuilder(HttpRequest.newBuilder().header("X-API-Key", key)).build();
        McpSyncClient client = McpClient.sync(transport).requestTimeout(Duration.ofSeconds(10)).build();
        client.initialize();
        return client;
    }
}
