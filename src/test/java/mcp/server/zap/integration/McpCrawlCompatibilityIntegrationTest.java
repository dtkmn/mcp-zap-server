package mcp.server.zap.integration;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import mcp.server.zap.core.configuration.ApiKeyProperties;
import mcp.server.zap.core.model.ScanEngineObservation;
import mcp.server.zap.core.model.ScanJob;
import mcp.server.zap.core.model.ScanJobType;
import mcp.server.zap.core.service.AjaxSpiderService;
import mcp.server.zap.core.service.ClientSpiderService;
import mcp.server.zap.core.service.ScanJobQueueService;
import mcp.server.zap.core.service.SpiderScanService;
import mcp.server.zap.core.service.ZapInitializationService;
import mcp.server.zap.core.service.queue.ScanJobResponseFormatter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import tools.jackson.databind.JsonNode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/** Real MCP HTTP/authentication with queue and crawler doubles; no browser or engine is launched. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1",
        "spring.ai.mcp.server.protocol=STREAMABLE",
        "mcp.server.security.enabled=true",
        "mcp.server.security.mode=api-key",
        "mcp.server.security.authorization.mode=enforce",
        "mcp.server.protection.enabled=false",
        "mcp.server.guided.operation-signing-secret=legacy-guided-fixture-secret",
        // Authenticate the identity already bound into the fixed compatibility fixtures.
        "mcp.server.auth.apiKeys[0].clientId=anonymous",
        "mcp.server.auth.apiKeys[0].workspaceId=default-workspace",
        "mcp.server.auth.apiKeys[0].key=crawl-fixture-owner-key",
        "mcp.server.auth.apiKeys[0].scopes=mcp:tools:list,zap:scan:crawl:run,zap:scan:read,zap:scan:stop",
        "mcp.server.auth.apiKeys[1].clientId=peer",
        "mcp.server.auth.apiKeys[1].workspaceId=default-workspace",
        "mcp.server.auth.apiKeys[1].key=crawl-fixture-peer-key",
        "mcp.server.auth.apiKeys[1].scopes=mcp:tools:list,zap:scan:read,zap:scan:stop",
        "mcp.server.auth.apiKeys[2].clientId=list-only",
        "mcp.server.auth.apiKeys[2].key=crawl-fixture-list-key",
        "mcp.server.auth.apiKeys[2].scopes=mcp:tools:list"
})
@ActiveProfiles("test")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class McpCrawlCompatibilityIntegrationTest extends AbstractMcpProtectionIntegrationTest {
    private static final String KEY = "crawl-fixture-owner-key";
    private static final List<String> LIFECYCLE_TOOLS = List.of("zap_operation_status", "zap_operation_stop");
    private static final String TARGET = "https://crawl-fixture.invalid";
    private static final String WARNING = "Deprecation warning: strategy=browser (AJAX Spider) is deprecated for new crawls.";
    // Fixed samples copied from the service compatibility tests, not encoded by the code under test.
    private static final String QUEUED_ID = "zop_djJ8WTNKaGQyd3xjWFZsZFdVfFluSnZkM05sY2d8Y1hWbGRXVmtMV0p5YjNkelpYSXRhbTlpTFRFfFlXNXZibmx0YjNWenxaR1ZtWVhWc2RDMTNiM0pyYzNCaFkyVXxhR2x6ZEc5eWFXTmhiQzF4ZFdWMVpXUXRibTl1WTJVfHIzQW5SLWJZNVFkOWhLLTR5cUZFMlJJZExpSXByZmtKQ2hRc2UwcWJORUU";
    private static final String DIRECT_ID = "zop_djJ8WTNKaGQyd3xaR2x5WldOMHxZbkp2ZDNObGNnfGJHVm5ZV041TFdKeWIzZHpaWEl8WVc1dmJubHRiM1Z6fFpHVm1ZWFZzZEMxM2IzSnJjM0JoWTJVfGJHVm5ZV041TFdacGVIUjFjbVV0Ym05dVkyVXw5TTlfMFBZcVdpWEtNRU5QanpQaVdKSXdObnRsR3RDVHFIQklTVk5pajg0";

    @MockitoBean private ScanJobQueueService queue;
    @MockitoBean private AjaxSpiderService ajax;
    @MockitoBean private ClientSpiderService clientSpider;
    @MockitoBean private SpiderScanService httpSpider;
    @MockitoBean private ZapInitializationService initialization;
    @Autowired private ApiKeyProperties apiKeys;

    @BeforeEach
    void clearSetupCalls() {
        clearInvocations(queue, ajax, clientSpider, httpSpider);
    }

    @Test
    void discoveryAdvertisesDeprecationWithoutChangingAvailableStrategies() throws Exception {
        JsonNode tools = envelope(listTools(KEY, initializeSession(KEY))).path("result").path("tools");
        JsonNode start = null;
        for (JsonNode tool : tools) {
            if ("zap_crawl_start".equals(tool.path("name").asString())) start = tool;
        }
        assertThat(start).isNotNull();
        assertThat(start.path("description").asString()).contains(
                "strategy=browser selects the AJAX Spider API and is deprecated for new crawls",
                "strategy=auto selects HTTP Spider without automatic fallback");
        assertThat(start.path("inputSchema").path("properties").path("strategy").path("description").asString())
                .contains("client for Client Spider", "remains AJAX without automatic remap");
        verifyNoInteractions(queue, ajax, clientSpider, httpSpider);
    }

    @Test
    void ajaxStartAndReplayWarnWithoutReplacingTheQueueReturnedJob() throws Exception {
        when(queue.queueAjaxSpiderScan(TARGET, "browser-key"))
                .thenReturn("Job ID: browser-wire\nStatus: QUEUED")
                .thenReturn("Job ID: browser-wire\nStatus: QUEUED\nAdmission: existing job returned for idempotent retry");
        when(queue.getScanJobStatus("browser-wire")).thenReturn("Job ID: browser-wire\nStatus: RUNNING");
        String session = initializeSession(KEY);
        Map<String, Object> arguments = Map.of("targetUrl", TARGET, "strategy", "browser", "idempotencyKey", "browser-key");
        String started = success(callTool(KEY, session, "zap_crawl_start", arguments));
        String replayed = success(callTool(KEY, session, "zap_crawl_start", arguments));
        assertThat(replayed).contains("Admission: existing job returned for idempotent retry");
        // The mocked queue supplies replay identity; real queue deduplication has separate integration coverage.
        for (String reply : new String[]{started, replayed}) {
            assertThat(reply).startsWith("Crawl accepted.").contains("Strategy: browser")
                    .containsOnlyOnce(WARNING).contains("do not replace accepted or held work");
            String id = operationId(reply);
            String status = success(callTool(KEY, session, "zap_operation_status", Map.of("operationId", id)));
            assertThat(status).contains("Operation ID: " + id, "Job ID: browser-wire").doesNotContain(WARNING);
        }
        verify(queue, times(2)).queueAjaxSpiderScan(TARGET, "browser-key");
        verify(queue, times(2)).getScanJobStatus("browser-wire");
        verifyNoMoreInteractions(queue);
        verifyNoInteractions(ajax, clientSpider, httpSpider);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"client", "http", "auto"})
    void clientAndHttpDefaultsDoNotReceiveAjaxWarning(String strategy) throws Exception {
        boolean client = "client".equals(strategy);
        String job = client ? "client-wire" : "http-wire";
        if (client) {
            when(queue.queueClientSpiderScan(TARGET, null, null)).thenReturn("Job ID: " + job + "\nStatus: QUEUED");
        } else {
            when(queue.queueSpiderScan(TARGET, null)).thenReturn("Job ID: " + job + "\nStatus: QUEUED");
        }
        when(queue.getScanJobStatus(job)).thenReturn("Job ID: " + job + "\nStatus: RUNNING");
        when(queue.cancelScanJob(job)).thenReturn("Job ID: " + job + "\nStatus: CANCELLED");
        Map<String, Object> arguments = new HashMap<>();
        arguments.put("targetUrl", TARGET);
        if (strategy != null) arguments.put("strategy", strategy);
        String session = initializeSession(KEY);
        String started = success(callTool(KEY, session, "zap_crawl_start", arguments));
        assertThat(started).contains("Strategy: " + (client ? "client" : "http")).doesNotContain(WARNING);
        String id = operationId(started);
        for (String tool : LIFECYCLE_TOOLS) {
            assertThat(success(callTool(KEY, session, tool, Map.of("operationId", id))))
                    .contains("Operation ID: " + id, "Job ID: " + job).doesNotContain(WARNING);
        }
        if (client) verify(queue).queueClientSpiderScan(TARGET, null, null);
        else verify(queue).queueSpiderScan(TARGET, null);
        verify(queue).getScanJobStatus(job);
        verify(queue).cancelScanJob(job);
        verifyNoMoreInteractions(queue);
        verifyNoInteractions(ajax, clientSpider, httpSpider);
    }

    @Test
    void fixedQueuedIdKeepsStatusAndStopWhileRetiredDirectIdIsRejectedAcrossSessions() throws Exception {
        when(queue.getScanJobStatus("queued-browser-job-1")).thenReturn("Job ID: queued-browser-job-1\nStatus: RUNNING");
        when(queue.cancelScanJob("queued-browser-job-1")).thenReturn("Job ID: queued-browser-job-1\nStatus: CANCELLED");
        // Fresh MCP sessions authenticate the same owner; no new crawl creates these fixed IDs.
        for (String tool : LIFECYCLE_TOOLS) {
            String response = success(callTool(KEY, initializeSession(KEY), tool, Map.of("operationId", QUEUED_ID)));
            assertThat(response).contains("Operation ID: " + QUEUED_ID, "Strategy: browser", "Execution Mode: queue")
                    .doesNotContain(WARNING);
            assertThat(response).contains(tool.endsWith("_stop") ? "Status: CANCELLED" : "Status: RUNNING");
            JsonNode result = envelope(callTool(KEY, initializeSession(KEY), tool, Map.of("operationId", DIRECT_ID))).path("result");
            assertThat(result.path("isError").asBoolean()).isTrue();
            assertThat(content(result)).contains("Direct operation IDs were retired in v0.20.0");
        }
        verify(queue).getScanJobStatus("queued-browser-job-1");
        verify(queue).cancelScanJob("queued-browser-job-1");
        verifyNoMoreInteractions(queue);
        verifyNoInteractions(ajax, clientSpider, httpSpider);
    }

    @ParameterizedTest
    @ValueSource(strings = {"zap:scan:read", "zap:scan:stop"})
    void statusAndStopPermissionsAreIndependent(String scope) throws Exception {
        var owner = apiKeys.getApiKeys().getFirst();
        List<String> original = owner.getScopes();
        try {
            owner.setScopes(List.of("mcp:tools:list", scope));
            String session = initializeSession(KEY);
            boolean reader = scope.equals("zap:scan:read");
            String job = "queued-browser-job-1";
            String allowed = reader ? "zap_operation_status" : "zap_operation_stop";
            String denied = reader ? "zap_operation_stop" : "zap_operation_status";
            Map<String, Object> args = Map.of("operationId", QUEUED_ID);
            var rejection = callTool(KEY, session, denied, args);
            assertThat(rejection.getStatus().value()).isEqualTo(403);
            assertThat(rejection.getResponseBody()).contains("insufficient_scope",
                    reader ? "zap:scan:stop" : "zap:scan:read");
            verifyNoInteractions(queue);

            if (reader) when(queue.getScanJobStatus(job)).thenReturn("Status: RUNNING");
            else when(queue.cancelScanJob(job)).thenReturn("Status: CANCELLED");
            assertThat(success(callTool(KEY, session, allowed, args)))
                    .contains(QUEUED_ID, reader ? "Status: RUNNING" : "Status: CANCELLED").doesNotContain(denied);
            if (reader) verify(queue).getScanJobStatus(job);
            else verify(queue).cancelScanJob(job);
            verifyNoMoreInteractions(queue);
            verifyNoInteractions(ajax, clientSpider, httpSpider);
        } finally {
            owner.setScopes(original);
        }
    }

    @Test
    void heldAjaxObservationRemainsRunningWithoutGrantingControllerAuthority() throws Exception {
        Instant now = Instant.parse("2026-12-21T00:00:00Z");
        UUID instance = UUID.randomUUID();
        UUID sessionId = UUID.randomUUID();
        UUID run = UUID.randomUUID();
        ScanJob job = new ScanJob("queued-browser-job-1", ScanJobType.AJAX_SPIDER, Map.of(), now.minusSeconds(30), 2);
        job.beginLaunch(new ScanJob.LaunchAttempt("attempt-wire", "owner-a", now.minusSeconds(29), 0)
                .withAcceptanceOrigin(new ScanJob.AcceptanceOrigin(instance, sessionId, run)));
        job.markRunning("ajax-spider:local");
        job.claim("owner-a", now.minusSeconds(25), now.minusSeconds(10));
        job.markLaunchUnknown("Launch owner is no longer live");
        ScanEngineObservation observation = new ScanEngineObservation(instance, sessionId, run, "ajaxSpider", null,
                ScanEngineObservation.EngineState.RUNNING, null, null, 7L,
                now.minusSeconds(2), now.minusSeconds(1), "mcp_zap_observer");
        when(queue.getScanJobStatus("queued-browser-job-1"))
                .thenReturn(new ScanJobResponseFormatter().formatJobDetail(job, 0, now, observation));

        String status = success(callTool(KEY, initializeSession(KEY), "zap_operation_status", Map.of("operationId", QUEUED_ID)));
        assertThat(status).contains("Operation ID: " + QUEUED_ID,
                        "\nStatus: RUNNING\nQueue Control State: START_OUTCOME_UNKNOWN\nController Restrictions:",
                        "this replica cannot adopt, cancel, or confirm completion of this scan",
                        "Progress: unavailable (ZAP does not report a percentage)",
                        "Do not submit a replacement or retry this operation while control remains held")
                .doesNotContain(WARNING, "Stop if needed:", "zap_report_generate", "zap_attack_start");
        verify(queue).getScanJobStatus("queued-browser-job-1");
        verifyNoMoreInteractions(queue);
        verifyNoInteractions(ajax, clientSpider, httpSpider);
    }

    @Test
    void anotherRequesterInTheSameWorkspaceCannotUseEitherHistoricalId() throws Exception {
        String peer = "crawl-fixture-peer-key";
        for (String id : new String[]{QUEUED_ID, DIRECT_ID}) {
            assertInvisible(peer, id);
        }
        verifyNoInteractions(queue, ajax, clientSpider, httpSpider);
    }

    @Test
    void sameRequesterInAnotherWorkspaceCannotUseEitherHistoricalId() throws Exception {
        var owner = apiKeys.getApiKeys().getFirst();
        String original = owner.getWorkspaceId();
        try {
            owner.setWorkspaceId("another-workspace");
            for (String id : new String[]{QUEUED_ID, DIRECT_ID}) assertInvisible(KEY, id);
        } finally {
            owner.setWorkspaceId(original);
        }
        verifyNoInteractions(queue, ajax, clientSpider, httpSpider);
    }

    @ParameterizedTest
    @ValueSource(strings = {"zap_crawl_start", "zap_operation_status", "zap_operation_stop"})
    void missingScopeDeniesBeforeDispatch(String tool) throws Exception {
        String key = "crawl-fixture-list-key";
        Map<String, Object> arguments = tool.equals("zap_crawl_start")
                ? Map.of("targetUrl", TARGET, "strategy", "browser") : Map.of("operationId", QUEUED_ID);
        EntityExchangeResult<String> response = callTool(key, initializeSession(key), tool, arguments);
        assertThat(response.getStatus().value()).isEqualTo(403);
        assertThat(OBJECT_MAPPER.readTree(response.getResponseBody()).path("error").asString()).isEqualTo("insufficient_scope");
        verifyNoInteractions(queue, ajax, clientSpider, httpSpider);
    }

    private void assertInvisible(String key, String id) throws Exception {
        for (String tool : LIFECYCLE_TOOLS) {
            JsonNode result = envelope(callTool(key, initializeSession(key), tool, Map.of("operationId", id))).path("result");
            assertThat(result.path("isError").asBoolean()).isTrue();
            assertThat(content(result)).contains("operationId is not visible to the current requester");
        }
    }

    private JsonNode envelope(EntityExchangeResult<String> response) throws Exception {
        assertThat(response.getStatus().value()).isEqualTo(200);
        String body = response.getResponseBody();
        assertThat(body).isNotBlank();
        if (body.startsWith("event:") || body.startsWith("data:")) {
            body = body.lines().filter(line -> line.startsWith("data:"))
                    .map(line -> line.substring(5).stripLeading()).collect(Collectors.joining("\n"));
        }
        JsonNode envelope = OBJECT_MAPPER.readTree(body);
        assertThat(envelope.has("error")).isFalse();
        assertThat(envelope.path("result").isObject()).isTrue();
        return envelope;
    }

    private String success(EntityExchangeResult<String> response) throws Exception {
        JsonNode result = envelope(response).path("result");
        assertThat(result.path("isError").asBoolean()).isFalse();
        return content(result);
    }

    private String content(JsonNode result) throws Exception {
        String text = result.path("content").path(0).path("text").asString();
        assertThat(text).isNotBlank();
        return text.startsWith("\"") ? OBJECT_MAPPER.readTree(text).asString() : text;
    }

    private String operationId(String response) {
        return response.lines().filter(line -> line.startsWith("Operation ID: ")).findFirst().orElseThrow()
                .substring("Operation ID: ".length());
    }
}
