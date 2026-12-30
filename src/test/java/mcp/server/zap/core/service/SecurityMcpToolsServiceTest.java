package mcp.server.zap.core.service;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import mcp.server.zap.core.configuration.PolicyEnforcementProperties;
import mcp.server.zap.core.configuration.ScanLimitProperties;
import mcp.server.zap.core.configuration.ToolAuthorizationProperties;
import mcp.server.zap.core.exception.ZapApiException;
import mcp.server.zap.core.gateway.EngineAdapter;
import mcp.server.zap.core.gateway.EngineCapability;
import mcp.server.zap.core.gateway.GatewayRecordFactory;
import mcp.server.zap.core.gateway.TargetDescriptor;
import mcp.server.zap.core.gateway.UnsupportedEngineCapabilityException;
import mcp.server.zap.core.gateway.ZapEngineAdapter;
import mcp.server.zap.core.model.ScanEngineObservation;
import mcp.server.zap.core.model.ScanJob;
import mcp.server.zap.core.model.ScanJobType;
import mcp.server.zap.core.service.queue.ScanJobResponseFormatter;
import mcp.server.zap.core.service.auth.bootstrap.AuthBootstrapKind;
import mcp.server.zap.core.service.auth.bootstrap.AuthSessionService;
import mcp.server.zap.core.service.auth.bootstrap.HttpOrigin;
import mcp.server.zap.core.service.auth.bootstrap.PreparedAuthSession;
import mcp.server.zap.core.service.authz.ToolActionAvailability;
import mcp.server.zap.core.service.authz.ToolAuthorizationService;
import mcp.server.zap.core.service.authz.ToolScopeRegistry;
import mcp.server.zap.core.service.jobstore.TestPostgresJobStore;
import mcp.server.zap.core.service.policy.BasicPolicyBundleToolExecutionPolicyHook;
import mcp.server.zap.core.service.policy.PolicyDryRunService;
import mcp.server.zap.core.service.protection.ClientWorkspaceResolver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class SecurityMcpToolsServiceTest {

    @ParameterizedTest
    @CsvSource({"url, https://api.example.com/spec.yaml", "file, /zap/wrk/spec.yaml"})
    void guidedOpenApiImportPreservesUnconfirmedOutcome(String kind, String source) {
        String diagnostic = "OpenAPI import outcome is unconfirmed. Review imported endpoints.";
        if ("url".equals(kind)) {
            when(openApiService.importOpenApiSpec(source, null)).thenReturn(diagnostic);
        } else {
            when(openApiService.importOpenApiSpecFile(source, null)).thenReturn(diagnostic);
        }

        assertThat(service.importTargetDefinition("openapi", kind, source, null, null))
                .startsWith("Target import result.").contains("Source Kind: " + kind).endsWith(diagnostic)
                .doesNotContain(source, "completed", "ready to scan");
    }

    @Test
    void contentImportDelegatesActualTextWithoutEchoingDefinitionData() {
        String content = "{\"openapi\":\"3.0.3\",\"description\":\"private-token\"}";
        when(openApiService.importOpenApiContent(content, "https://api.example.com/v1"))
                .thenReturn("OpenAPI content import completed with no reported import warnings.");

        assertThat(service.importTargetDefinition("openapi", "content", content, null, "https://api.example.com/v1"))
                .contains("Source Kind: content", "contents withheld", "no reported import warnings")
                .doesNotContain(content, "private-token");
        verify(openApiService).importOpenApiContent(content, "https://api.example.com/v1");
    }

    @ParameterizedTest
    @ValueSource(strings = {"graphql", "soap"})
    void contentModeRejectsOtherDefinitionFamilies(String type) {
        assertThatThrownBy(() -> service.importTargetDefinition(type, "content", "private-content", null, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessage("sourceKind=content is supported only for OpenAPI definitions");
        verifyNoInteractions(openApiService);
    }

    private SpiderScanService spiderScanService;
    private AjaxSpiderService ajaxSpiderService;
    private ClientSpiderService clientSpiderService;
    private ActiveScanService activeScanService;
    private ScanJobQueueService scanJobQueueService;
    private AuthSessionService authSessionService;
    private ReportService reportService;
    private FindingsService findingsService;
    private OpenApiService openApiService;
    private EngineAdapter engineAdapter;
    private GatewayRecordFactory gatewayRecordFactory;
    private ToolActionAvailability toolActionAvailability;
    private ToolAuthorizationProperties authorizationProperties;
    private ClientWorkspaceResolver operationOwner;
    private ScanWorkflowService scanWorkflowService;
    private SecurityMcpToolsService service;

    @BeforeEach
    void setUp() {
        spiderScanService = mock(SpiderScanService.class);
        ajaxSpiderService = mock(AjaxSpiderService.class);
        clientSpiderService = mock(ClientSpiderService.class);
        activeScanService = mock(ActiveScanService.class);
        scanJobQueueService = mock(ScanJobQueueService.class);
        authSessionService = mock(AuthSessionService.class);
        reportService = mock(ReportService.class);
        findingsService = mock(FindingsService.class);
        openApiService = mock(OpenApiService.class);
        engineAdapter = new ZapEngineAdapter();
        gatewayRecordFactory = new GatewayRecordFactory();
        authorizationProperties = new ToolAuthorizationProperties();
        toolActionAvailability = new ToolActionAvailability(
                new ToolAuthorizationService(new ToolScopeRegistry(), authorizationProperties),
                mock(BasicPolicyBundleToolExecutionPolicyHook.class), true, "api-key");
        useScopes("*");
        operationOwner = mock(ClientWorkspaceResolver.class);
        when(operationOwner.resolveCurrentClientId()).thenReturn("anonymous");
        when(operationOwner.resolveCurrentWorkspaceId()).thenReturn("default-workspace");
        scanWorkflowService = workflowUsing(scanJobQueueService);
        when(scanJobQueueService.queueSpiderScan(anyString(), any())).thenReturn("Job ID: default-http\nStatus: RUNNING");
        when(scanJobQueueService.queueAjaxSpiderScan(anyString(), any())).thenReturn("Job ID: default-browser\nStatus: RUNNING");
        when(scanJobQueueService.queueClientSpiderScan(anyString(), any(), any())).thenReturn("Job ID: default-client\nStatus: RUNNING");
        when(scanJobQueueService.getScanJobStatus(anyString())).thenReturn("Status: RUNNING");
        when(scanJobQueueService.cancelScanJob(anyString())).thenReturn("Status: CANCELLED");
        service = new SecurityMcpToolsService(
                scanWorkflowService,
                activeScanService,
                reportService,
                findingsService,
                openApiService,
                engineAdapter,
                gatewayRecordFactory,
                toolActionAvailability
        );
    }

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void startCrawlAlwaysQueuesAndReturnsAcceptanceBeforeNativeStart() {
        when(scanJobQueueService.queueSpiderScan("https://example.com", null))
                .thenReturn("Job ID: crawl-job\nStatus: QUEUED");
        when(scanJobQueueService.getScanJobStatus("crawl-job"))
                .thenReturn("Status: RUNNING\nProgress: 45%");
        String response = service.startCrawl("https://example.com", "auto", null, null);
        assertThat(response).contains("Crawl accepted.", "Execution Mode: queue", "Strategy: http",
                "Poll: call zap_operation_status", "Stop if needed: call zap_operation_stop")
                .doesNotContain("zap_spider_status", "zap_queue_spider_scan");
        assertThat(service.getOperationStatus(extractOperationId(response)))
                .contains("Progress: 45%", "Continue: call zap_operation_status");
        verify(scanJobQueueService).queueSpiderScan("https://example.com", null);
        verifyNoInteractions(spiderScanService, ajaxSpiderService, clientSpiderService, activeScanService);
    }

    @Test
    void autoCrawlKeepsQueuedHttpStrategyAfterPreparationFailure() {
        when(scanJobQueueService.queueSpiderScan("https://spa.example.com", null))
                .thenReturn("Job ID: http-failed\nStatus: FAILED\nLast Error: HTTP preparation failed");
        String response = service.startCrawl("https://spa.example.com", "auto", null, null);
        assertThat(response).contains("Execution Mode: queue", "Strategy: http", "without automatic fallback", "Status: FAILED")
                .doesNotContain("fell back");
        verify(scanJobQueueService).queueSpiderScan("https://spa.example.com", null);
        verify(scanJobQueueService, never()).queueAjaxSpiderScan(any(), any());
        verifyNoInteractions(spiderScanService, ajaxSpiderService, clientSpiderService, activeScanService);
    }

    @ParameterizedTest
    @CsvSource({"auto,timeout", "auto,eof", "auto,missingId", "http,timeout", "http,eof", "http,missingId"})
    void uncertainQueuedHttpStartRetainsItsOperationWithoutFallback(String strategy, String failure) {
        when(scanJobQueueService.queueSpiderScan("https://spa.example.com", null))
                .thenReturn("Job ID: held-http\nStatus: START_OUTCOME_UNKNOWN\nLast Error: " + failure);
        String response = service.startCrawl("https://spa.example.com", strategy, null, null);
        String operationId = extractOperationId(response);
        when(scanJobQueueService.getScanJobStatus("held-http"))
                .thenReturn("Status: START_OUTCOME_UNKNOWN\nLast Error: " + failure);
        assertThat(response).contains("Crawl accepted.", "capacity remains held", "Do not submit a replacement", failure);
        assertThat(service.getOperationStatus(operationId)).contains("START_OUTCOME_UNKNOWN", "Do not submit a replacement");
        verify(scanJobQueueService).queueSpiderScan("https://spa.example.com", null);
        verify(scanJobQueueService, never()).queueAjaxSpiderScan(any(), any());
        verifyNoInteractions(spiderScanService, ajaxSpiderService, clientSpiderService, activeScanService);
    }

    @Test
    void explicitHttpStrategyDoesNotFallBackEvenBeforeDispatch() {
        ZapApiException failure = ZapApiException.beforeDispatch("HTTP setup failed", new IllegalStateException());
        when(scanJobQueueService.queueSpiderScan("https://spa.example.com", null)).thenThrow(failure);
        assertThatThrownBy(() -> service.startCrawl("https://spa.example.com", "http", null, null)).isSameAs(failure);
        verify(scanJobQueueService, never()).queueAjaxSpiderScan(any(), any());
        verifyNoInteractions(spiderScanService, ajaxSpiderService, clientSpiderService, activeScanService);
    }

    @Test
    void retiredDirectCrawlHandlesAreRejectedWithoutDispatching() {
        for (String operationId : List.of(
                legacyHandle("crawl", "client", "7"),
                legacyHandle("crawl", "http", "spider-100"),
                legacyHandle("crawl", "browser", "legacy-browser"))) {
            assertThatThrownBy(() -> service.getOperationStatus(operationId))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Direct operation IDs were retired in v0.20.0");
            assertThatThrownBy(() -> service.stopOperation(operationId))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("Direct operation IDs were retired in v0.20.0");
        }
        verifyNoInteractions(spiderScanService, ajaxSpiderService, clientSpiderService, scanJobQueueService);
    }

    @Test
    void importOperationCannotStopOrReadAScanWithTheSameUnderlyingKey() {
        var ids = new OperationIds(operationOwner, "legacy-guided-fixture-secret");
        String id = ids.encode("import", "receipt", "openapi/file", "default-http", ids.currentOwner());
        String denied = "operationId cannot be used for this operation";
        assertThatThrownBy(() -> service.stopOperation(id)).hasMessage(denied);
        assertThatThrownBy(() -> service.generateReport(null, null, null, id)).hasMessage(denied);
        assertThatThrownBy(() -> service.readReport(null, null, id)).hasMessage(denied);
        assertThatThrownBy(() -> service.readReportChunk(null, null, null, null, id)).hasMessage(denied);
        when(operationOwner.resolveCurrentWorkspaceId()).thenReturn("other");
        String hidden = "operationId is not visible to the current requester";
        assertThatThrownBy(() -> service.getOperationStatus(id)).hasMessage(hidden);
        assertThatThrownBy(() -> service.stopOperation(id)).hasMessage(hidden);
        assertThatThrownBy(() -> service.generateReport(null, null, null, id)).hasMessage(hidden);
        verifyNoInteractions(scanJobQueueService, reportService);
    }

    @Test
    void invalidOperationIdsCannotReadOrCancelAnyJob() {
        String id = historicalQueuedHandle("crawl", "browser", "queued-browser-job-1");
        byte[] payload = Base64.getUrlDecoder().decode(id.substring("zop_".length()));
        payload[payload.length - 1] ^= 1;
        String tampered = "zop_" + Base64.getUrlEncoder().withoutPadding().encodeToString(payload);
        for (String invalid : List.of("7", "zop_!", tampered)) {
            assertThatThrownBy(() -> service.getOperationStatus(invalid)).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> service.stopOperation(invalid)).isInstanceOf(IllegalArgumentException.class);
        }
        verifyNoInteractions(scanJobQueueService);
    }

    @ParameterizedTest
    @CsvSource({"other,default-workspace", "anonymous,other"})
    void callerAndWorkspaceMismatchPreventReadStopAndReportLookup(String caller, String workspace) {
        String id = historicalQueuedHandle("crawl", "browser", "queued-browser-job-1");
        when(operationOwner.resolveCurrentClientId()).thenReturn(caller);
        when(operationOwner.resolveCurrentWorkspaceId()).thenReturn(workspace);
        String denied = "operationId is not visible to the current requester";
        assertThatThrownBy(() -> service.getOperationStatus(id)).hasMessage(denied);
        assertThatThrownBy(() -> service.stopOperation(id)).hasMessage(denied);
        assertThatThrownBy(() -> scanWorkflowService.completedReportJob(id)).hasMessage(denied);
        verifyNoInteractions(scanJobQueueService);
    }

    @Test
    void clientCrawlUsesQueueJobForStatusAndCancellation() {

        when(scanJobQueueService.queueClientSpiderScan("https://spa.example.com", null, "crawl-key"))
                .thenReturn("Scan job accepted\nJob ID: client-job\nType: CLIENT_SPIDER");
        when(scanJobQueueService.getScanJobStatus("client-job")).thenReturn("Status: RUNNING");
        when(scanJobQueueService.cancelScanJob("client-job")).thenReturn("Status: CANCELLED");

        String response = service.startCrawl("https://spa.example.com", "client", "crawl-key", null);
        String operationId = extractOperationId(response);

        assertThat(response).contains("Strategy: client", "Execution Mode: queue");
        assertThat(service.getOperationStatus(operationId)).startsWith("Crawl status.")
                .contains("Operation ID: " + operationId, "Status: RUNNING", "zap_operation_stop");
        verify(scanJobQueueService).getScanJobStatus("client-job");
        verify(scanJobQueueService, never()).cancelScanJob(any());
        assertThat(service.stopOperation(operationId)).startsWith("Crawl stop requested.")
                .contains("Operation ID: " + operationId, "Status: CANCELLED", "zap_operation_status");
        verify(scanJobQueueService).cancelScanJob("client-job");
        verifyNoInteractions(clientSpiderService, spiderScanService, ajaxSpiderService);
    }

    private ScanWorkflowService workflowUsing(ScanJobQueueService queue) {
        return new ScanWorkflowService(queue, authSessionService, engineAdapter, gatewayRecordFactory,
                toolActionAvailability, new OperationIds(operationOwner, "legacy-guided-fixture-secret"),
                mock(ApiImportReceipts.class));
    }

    @ParameterizedTest
    @CsvSource({"client,CLIENT_SPIDER,7,100%", "browser,AJAX_SPIDER,ajax-spider:local,unavailable"})
    void originalBrowserOperationIdReadsSavedJobWithoutCompanionReceiptFromAnotherWorkflow(
            String strategy, ScanJobType type, String nativeId, String progress) {
        // The issuer uses the mocked admission above. An independent reader only has the stored row.
        String id = extractOperationId(service.startCrawl("https://example.com", strategy, null, null));
        var job = new ScanJob("default-" + strategy, type, Map.of(), Instant.now(), 1);
        job.markRunning(nativeId);
        job.markSucceeded(100);
        var store = TestPostgresJobStore.freshStore();
        store.upsertAll(List.of(job));
        var queue = new ScanJobQueueService(activeScanService, spiderScanService, mock(UrlValidationService.class),
                new ScanLimitProperties(), 1, false, store);
        try {
            String response = workflowUsing(queue).getOperationStatus(id);
            assertThat(response).contains("Operation ID: " + id, "Status: STOPPED\nOutcome: UNCONFIRMED",
                            "Progress: " + progress, "successful completion is unconfirmed", "zap_scan_history_list", "reportPath")
                    .doesNotContain("Engine Observation", "TIMED_OUT", "CONFIRMED_COMPLETE", "Status: SUCCEEDED",
                            "zap_attack_start", "zap_passive_scan_wait", "zap_findings_summary", "zap_report_generate");
            verifyNoInteractions(clientSpiderService, spiderScanService, ajaxSpiderService, activeScanService);
        } finally {
            queue.shutdownExecutor();
        }
    }

    @Test
    void stoppedClientCrawlsDoNotClaimSuccessfulCoverage() {
        when(scanJobQueueService.queueClientSpiderScan("https://spa.example.com", null, null))
                .thenReturn("Job ID: client-job\nStatus: RUNNING");
        when(scanJobQueueService.getScanJobStatus("client-job"))
                .thenReturn("Status: SUCCEEDED (ZAP reports stopped; crawl outcome unknown)");
        String operationId = extractOperationId(service.startCrawl("https://spa.example.com", "client", null, null));
        assertThat(service.getOperationStatus(operationId))
                .contains("successful completion is unconfirmed", "zap_passive_scan_wait")
                .doesNotContain("Continue security testing: call zap_attack_start", "Continue: call zap_operation_status");
    }

    @Test
    void startAttackEnqueuesTheOperation() {

        when(scanJobQueueService.queueActiveScan("https://example.com", "true", "Baseline", (String) null))
                .thenReturn("""
                        Scan job accepted
                        Job ID: job-7
                        Type: ACTIVE_SCAN
                        """);
        when(scanJobQueueService.getScanJobStatus("job-7"))
                .thenReturn("Scan job details\nJob ID: job-7\nStatus: RUNNING");

        String startResponse = service.startAttack("https://example.com", "true", "Baseline", null, null);
        String operationId = extractOperationId(startResponse);
        String statusResponse = service.getOperationStatus(operationId);

        assertThat(startResponse).contains("Active scan accepted.")
            .contains("Execution Mode: queue")
            .contains("Next Actions:")
            .contains("Poll: call zap_operation_status", "Stop if needed: call zap_operation_stop")
            .contains("When attack is complete: call zap_passive_scan_wait")
            .contains("zap_findings_summary for the same target after the attack is complete and passive analysis has drained")
            .contains("zap_report_generate after the attack is complete and passive analysis has drained");
        assertThat(statusResponse).contains("Active scan status.")
            .contains("Job ID: job-7")
            .contains("Continue: call zap_operation_status")
            .doesNotContain("zap_findings_summary", "zap_report_generate");
    }

    @Test
    void aSuccessfulReplayDoesNotOfferToStopTheCompletedOperation() {
        var now = Instant.parse("2026-12-20T13:05:00Z");
        var job = new ScanJob("completed", ScanJobType.SPIDER_SCAN, Map.of(), now.minusSeconds(30), 1);
        job.restoreRoutingIntent(new ScanJob.RoutingIntent(UUID.randomUUID(), UUID.randomUUID(), null, "default-workspace"));
        job.markRunning("7");
        job.markSucceeded(100);
        when(scanJobQueueService.queueSpiderScan("https://example.com", "existing-key"))
                .thenReturn(new ScanJobResponseFormatter().formatSubmission(job, true, now));
        String replay = service.startCrawl("https://example.com", "http", "existing-key", null);
        assertThat(replay).contains("Status: SUCCEEDED", "Admission: existing job", "zap_passive_scan_wait")
                .doesNotContain("zap_operation_stop", "Poll: call zap_operation_status");
    }

    @Test
    void completedQueuedCrawlPointsToAttackAndPassiveWait() {
        when(scanJobQueueService.queueSpiderScan("https://example.com", null))
                .thenReturn("Job ID: spider-job-100\nStatus: RUNNING");
        when(scanJobQueueService.getScanJobStatus("spider-job-100"))
                .thenReturn("Scan job details\nJob ID: spider-job-100\nStatus: SUCCEEDED\nProgress: 100%");

        String operationId = extractOperationId(service.startCrawl("https://example.com", "http", null, null));
        String statusResponse = service.getOperationStatus(operationId);

        assertThat(statusResponse).contains("Crawl status.", "Execution Mode: queue", "Job ID: spider-job-100")
            .contains("Next Actions:")
            .contains("Continue security testing: call zap_attack_start")
            .contains("Crawl-only path: call zap_passive_scan_wait");
    }

    @Test
    void crawlStartSchemaAdvertisesBrowserDeprecationWithoutDisablingOrRemapping() throws Exception {
        ToolCallback callback = Arrays.stream(MethodToolCallbackProvider.builder()
                        .toolObjects(service)
                        .build()
                        .getToolCallbacks())
                .filter(tool -> "zap_crawl_start".equals(tool.getToolDefinition().name()))
                .findFirst()
                .orElseThrow();

        String toolDescription = callback.getToolDefinition().description();
        JsonNode schema = new ObjectMapper().readTree(callback.getToolDefinition().inputSchema());
        String strategyDescription = schema.path("properties").path("strategy").path("description").asString();
        String authDescription = schema.path("properties").path("authSessionId").path("description").asString();

        assertThat(toolDescription)
                .contains("strategy=browser selects the AJAX Spider API and is deprecated for new crawls",
                        "prefer explicit strategy=client for future intentional browser crawls",
                        "keeping existing operation IDs",
                        "strategy=auto selects HTTP Spider without automatic fallback")
                .doesNotContainIgnoringCase("will be removed")
                .doesNotContainIgnoringCase("removed in")
                .doesNotContain("v0.20");
        assertThat(strategyDescription)
                .contains("client for Client Spider on JavaScript-driven apps (preferred for new browser crawls)",
                        "browser for the AJAX Spider API (deprecated for new crawls; remains AJAX without automatic remap)")
                .doesNotContainIgnoringCase("will be removed")
                .doesNotContainIgnoringCase("removed in");
        assertThat(authDescription)
                .contains("deprecated browser strategy means AJAX Spider and rejects authSessionId");
    }

    @ParameterizedTest
    @ValueSource(strings = {"browser", "BROWSER", " browser ", "\tBrOwSeR\n"})
    void browserStrategyNormalizationEmitsDeprecationWarningOnStartOnly(String requestedStrategy) {
        when(scanJobQueueService.queueAjaxSpiderScan("https://spa.example.com", null))
                .thenReturn("Scan job accepted\nJob ID: browser-norm-1\nType: AJAX_SPIDER\nStatus: QUEUED");
        when(scanJobQueueService.getScanJobStatus("browser-norm-1"))
                .thenReturn("Scan job details\nJob ID: browser-norm-1\nType: AJAX_SPIDER\nStatus: RUNNING\nProgress: unavailable (ZAP does not report a percentage)");
        when(scanJobQueueService.cancelScanJob("browser-norm-1"))
                .thenReturn("Job ID: browser-norm-1\nStatus: CANCELLED");

        String started = service.startCrawl("https://spa.example.com", requestedStrategy, null, null);
        String operationId = extractOperationId(started);
        String statusResponse = service.getOperationStatus(operationId);
        String stopResponse = service.stopOperation(operationId);

        assertThat(started)
                .contains("Crawl accepted.",
                        "Execution Mode: queue",
                        "Strategy: browser",
                        "Note: Deprecation warning: strategy=browser (AJAX Spider) is deprecated for new crawls. "
                                + "Prefer explicit strategy=client (Client Spider) for future intentional crawls. "
                                + "Retain this operation ID and do not replace accepted or held work.")
                .doesNotContainIgnoringCase("will be removed")
                .doesNotContainIgnoringCase("removed in")
                .doesNotContain("v0.20");
        assertThat(statusResponse)
                .contains("Execution Mode: queue", "Strategy: browser", "Job ID: browser-norm-1")
                .doesNotContainIgnoringCase("deprecated");
        assertThat(stopResponse)
                .contains("Execution Mode: queue", "Strategy: browser", "Job ID: browser-norm-1", "Status: CANCELLED")
                .doesNotContainIgnoringCase("deprecated");
        verify(scanJobQueueService).queueAjaxSpiderScan("https://spa.example.com", null);
        verify(scanJobQueueService).getScanJobStatus("browser-norm-1");
        verify(scanJobQueueService).cancelScanJob("browser-norm-1");
        verify(scanJobQueueService, never()).queueSpiderScan(any(), any());
        verify(scanJobQueueService, never()).queueClientSpiderScan(any(), any(), any());
        verifyNoInteractions(spiderScanService, ajaxSpiderService, clientSpiderService);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   ", "auto", "AUTO", "http", "HTTP", "client", "CLIENT"})
    void nonBrowserCrawlStrategiesNeverEmitAjaxDeprecationWarning(String requestedStrategy) {
        String started = service.startCrawl("https://example.com", requestedStrategy, null, null);
        String operationId = extractOperationId(started);
        String statusResponse = service.getOperationStatus(operationId);
        String stopResponse = service.stopOperation(operationId);

        for (String response : List.of(started, statusResponse, stopResponse)) {
            assertThat(response).doesNotContainIgnoringCase("deprecated");
        }
        boolean expectClient = requestedStrategy != null && "client".equalsIgnoreCase(requestedStrategy.trim());
        assertThat(started).contains("Strategy: " + (expectClient ? "client" : "http"));
        if (requestedStrategy == null || requestedStrategy.trim().isEmpty()
                || "auto".equalsIgnoreCase(requestedStrategy.trim())) {
            assertThat(started).contains("Note: Auto strategy selects the queued HTTP spider without automatic fallback.");
        }
        verify(scanJobQueueService, never()).queueAjaxSpiderScan(any(), any());
    }

    @Test
    void browserIdempotentReplayEmitsDeprecationWarningIncludingHeldRepliesForSameBackendJob() {
        when(scanJobQueueService.queueAjaxSpiderScan("https://spa.example.com", "ajax-replay-key"))
                .thenReturn("Scan job accepted\nJob ID: browser-held-1\nType: AJAX_SPIDER\nStatus: QUEUED\nIdempotency Key: ajax-replay-key")
                .thenReturn("Scan job accepted\nJob ID: browser-held-1\nType: AJAX_SPIDER\nStatus: RUNNING\nMCP-local AJAX tracking ID: ajax-spider:1\nIdempotency Key: ajax-replay-key\nAdmission: existing job returned for idempotent retry")
                .thenReturn("Scan job accepted\nJob ID: browser-held-1\nType: AJAX_SPIDER\nStatus: START_OUTCOME_UNKNOWN\nIdempotency Key: ajax-replay-key\nAdmission: existing job returned for idempotent retry");
        when(scanJobQueueService.getScanJobStatus("browser-held-1"))
                .thenReturn("Scan job details\nJob ID: browser-held-1\nType: AJAX_SPIDER\nStatus: START_OUTCOME_UNKNOWN\nProgress: unknown (possible execution remains held)");

        String initial = service.startCrawl("https://spa.example.com", "browser", "ajax-replay-key", null);
        String runningReplay = service.startCrawl("https://spa.example.com", "browser", "ajax-replay-key", null);
        String heldReplay = service.startCrawl("https://spa.example.com", " BROWSER ", "ajax-replay-key", null);

        String expectedWarning = "Note: Deprecation warning: strategy=browser (AJAX Spider) is deprecated for new crawls. "
                + "Prefer explicit strategy=client (Client Spider) for future intentional crawls. "
                + "Retain this operation ID and do not replace accepted or held work.";
        for (String startReply : List.of(initial, runningReplay, heldReplay)) {
            assertThat(startReply).contains("Execution Mode: queue", "Strategy: browser", expectedWarning);
        }
        assertThat(runningReplay).contains("Crawl started.", "Admission: existing job returned for idempotent retry");
        assertThat(heldReplay)
                .startsWith("Crawl accepted.")
                .contains("Admission: existing job returned for idempotent retry",
                        "Status: START_OUTCOME_UNKNOWN",
                        "Native launch outcome is unknown and capacity remains held",
                        "Do not submit a replacement or retry this operation while ownership is unresolved")
                .doesNotContain("Stop if needed: call zap_operation_stop", "zap_attack_start", "Start a new");

        assertThat(extractOperationId(runningReplay)).isEqualTo(extractOperationId(initial));
        assertThat(extractOperationId(heldReplay)).isEqualTo(extractOperationId(initial));
        for (String opId : List.of(extractOperationId(initial), extractOperationId(runningReplay), extractOperationId(heldReplay))) {
            assertThat(service.getOperationStatus(opId))
                    .contains("Execution Mode: queue", "Strategy: browser", "Job ID: browser-held-1")
                    .doesNotContainIgnoringCase("deprecated");
        }
    }

    @Test
    void fixedHistoricalQueuedBrowserHandleRetainsStatusStopAndObservedRunningWithoutDeprecationWarning() {
        Instant now = Instant.parse("2026-12-21T00:00:00Z");
        UUID instId = UUID.randomUUID();
        UUID sessId = UUID.randomUUID();
        UUID runId = UUID.randomUUID();
        ScanJobResponseFormatter formatter = new ScanJobResponseFormatter();

        ScanJob heldJob = new ScanJob("queued-browser-job-1", ScanJobType.AJAX_SPIDER, Map.of(), now.minusSeconds(30), 2);
        heldJob.beginLaunch(new ScanJob.LaunchAttempt("attempt-hist-1", "mcp-a", now.minusSeconds(29), 0)
                .withAcceptanceOrigin(new ScanJob.AcceptanceOrigin(instId, sessId, runId)));
        heldJob.markRunning("ajax-spider:local");
        heldJob.claim("mcp-a", now.minusSeconds(25), now.minusSeconds(10));
        heldJob.markLaunchUnknown("Launch owner is no longer live; ownership of its native scan ID is unknown");

        ScanEngineObservation freshObs = new ScanEngineObservation(
                instId, sessId, runId, "ajaxSpider", null,
                ScanEngineObservation.EngineState.RUNNING, null, null, 7L,
                now.minusSeconds(2), now.minusSeconds(1), "mcp_zap_observer");

        when(scanJobQueueService.getScanJobStatus("queued-browser-job-1"))
                .thenReturn(formatter.formatJobDetail(heldJob, 0, now, freshObs))
                .thenReturn("Scan job details\nJob ID: queued-browser-job-1\nType: AJAX_SPIDER\nStatus: SUCCEEDED (ZAP reports stopped; crawl outcome unknown)");
        when(scanJobQueueService.cancelScanJob("queued-browser-job-1"))
                .thenReturn("Job ID: queued-browser-job-1\nStatus: CANCELLED");

        String historicalHandle = historicalQueuedHandle("crawl", "browser", "queued-browser-job-1");
        String observedRunningStatus = service.getOperationStatus(historicalHandle);
        String terminalStatus = service.getOperationStatus(historicalHandle);
        String stopResponse = service.stopOperation(historicalHandle);

        assertThat(observedRunningStatus)
                .startsWith("Crawl status.\nOperation ID: " + historicalHandle + "\nExecution Mode: queue\nStrategy: browser")
                .contains("\nStatus: RUNNING\nQueue Control State: START_OUTCOME_UNKNOWN\nController Restrictions:",
                        "\nProgress: unavailable (ZAP does not report a percentage)",
                        "Engine Observation Activity: unavailable (no run-bound AJAX activity metric)")
                .doesNotContainIgnoringCase("deprecated");
        assertThat(terminalStatus)
                .contains("Execution Mode: queue", "Strategy: browser", "successful completion is unconfirmed")
                .doesNotContain("Continue security testing: call zap_attack_start")
                .doesNotContainIgnoringCase("deprecated");
        assertThat(stopResponse)
                .contains("Execution Mode: queue", "Strategy: browser", "Job ID: queued-browser-job-1", "Status: CANCELLED")
                .doesNotContainIgnoringCase("deprecated");
        assertThatThrownBy(() -> scanWorkflowService.completedReportJob(historicalHandle))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("different scan operation");
        verify(scanJobQueueService).cancelScanJob("queued-browser-job-1");
        verifyNoInteractions(ajaxSpiderService, spiderScanService, clientSpiderService);
    }

    @Test
    void succeededBrowserQueueJobDoesNotImplySuccessfulCrawl() {

        when(scanJobQueueService.queueAjaxSpiderScan("https://spa.example.com", null))
                .thenReturn("Scan job accepted\nJob ID: browser-1\nType: AJAX_SPIDER");
        when(scanJobQueueService.getScanJobStatus("browser-1"))
                .thenReturn("Scan job details\nJob ID: browser-1\nStatus: SUCCEEDED (ZAP reports stopped; crawl outcome unknown)");

        String operationId = extractOperationId(service.startCrawl("https://spa.example.com", "browser", null, null));
        String statusResponse = service.getOperationStatus(operationId);
        assertThatThrownBy(() -> scanWorkflowService.completedReportJob(operationId))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("different scan operation");
        verify(scanJobQueueService, never()).completedReportJob(anyString());

        assertThat(statusResponse)
                .contains("successful completion is unconfirmed")
                .contains("check crawl coverage before continuing security testing")
                .doesNotContain("Continue security testing: call zap_attack_start", "Continue: call zap_operation_status");
    }

    @Test
    void stoppedReplayDoesNotSuggestACompletedCrawl() {
        when(scanJobQueueService.queueSpiderScan("https://example.com", "retry"))
                .thenReturn("Job ID: prior\nStatus: STOPPED\nOutcome: UNCONFIRMED\n"
                        + "Admission: existing job returned for idempotent retry");
        assertThat(service.startCrawl("https://example.com", "http", "retry", null))
                .contains("successful completion is unconfirmed")
                .doesNotContain("When crawl is complete", "Continue security testing");
    }

    @Test
    void fullProgressAloneNeverProducesCompletionGuidance() {
        when(scanJobQueueService.queueActiveScan("https://example.com", "true", null, null))
                .thenReturn("Job ID: ambiguous");
        when(scanJobQueueService.getScanJobStatus("ambiguous"))
                .thenReturn("Progress: 100%", "Status: UNKNOWN\nProgress: 100%", "status=stopped\nProgress: 100%");
        String id = extractOperationId(service.startAttack("https://example.com", "true", null, null, null));
        assertThat(service.getOperationStatus(id)).doesNotContain("Settle passive analysis");
        assertThat(service.getOperationStatus(id)).doesNotContain("Settle passive analysis");
        assertThat(service.getOperationStatus(id)).contains("successful completion is unconfirmed")
                .doesNotContain("Settle passive analysis");
    }

    @Test
    void completedAttackStatusPointsToPassiveWaitAndFindings() {
        when(scanJobQueueService.queueActiveScan("https://example.com", "true", null, null))
                .thenReturn("Job ID: attack-100\nStatus: RUNNING");
        var job = new ScanJob("attack-100", ScanJobType.ACTIVE_SCAN, Map.of(), Instant.now(), 1,
                "anonymous", "copied\n" + ScanJobResponseFormatter.ORIGINAL_REPORT_PATH_ONLY);
        job.restoreRoutingIntent(new ScanJob.RoutingIntent(UUID.randomUUID(), UUID.randomUUID(), null, "default-workspace"));
        job.markRunning("7");
        job.markSucceeded(100);
        when(scanJobQueueService.getScanJobStatus(job.getId()))
                .thenReturn(new ScanJobResponseFormatter().formatJobDetail(job, 0, Instant.now()));

        String operationId = extractOperationId(service.startAttack("https://example.com", "true", null, null, null));
        String statusResponse = service.getOperationStatus(operationId);

        assertThat(statusResponse).contains("Active scan status.")
            .contains("Next Actions:")
            .contains("Settle passive analysis: call zap_passive_scan_wait")
            .contains("Then review: call zap_findings_summary")
            .doesNotContain("zap_scan_history_list");
    }

    @ParameterizedTest
    @CsvSource({"attack,active,ACTIVE_SCAN", "crawl,http,SPIDER_SCAN"})
    void completedPreRoutingJobsUseSavedPathsWithoutGuessingTheReport(String kind, String strategy, ScanJobType type) {
        var ids = new OperationIds(operationOwner, "legacy-guided-fixture-secret");
        var job = new ScanJob("earlier", type, Map.of(), Instant.now(), 1);
        job.beginLaunch(new ScanJob.LaunchAttempt(UUID.randomUUID().toString(), "issuer", Instant.now(), 0));
        job.markRunning("7");
        job.markSucceeded(100);
        String id = ids.encode(kind, "queue", strategy, job.getId(), ids.currentOwner());
        when(scanJobQueueService.getScanJobStatus(job.getId()))
                .thenReturn(new ScanJobResponseFormatter().formatJobDetail(job, 0, Instant.now()));

        assertThat(service.getOperationStatus(id))
                .contains("Operation ID: " + id, "Status: SUCCEEDED", "Progress: 100%", "no linked report", "target alone",
                        "zap_scan_history_list", "evidenceType=\"report_artifact\"", "Artifact", "reportPath",
                        "zap_report_read_chunk")
                .containsPattern("\\bzap_report_read\\b")
                .doesNotContain("Report status:", "zap_report_generate", "zap_passive_scan_wait",
                        "zap_findings_summary", "zap_attack_start");
        useScopes("zap:scan:read");
        assertThat(service.getOperationStatus(id)).contains("zap_scan_history_list", "report_artifact")
                .doesNotContain("zap_report_read", "zap_report_generate");
        verifyNoInteractions(reportService, findingsService, clientSpiderService, spiderScanService, activeScanService);
    }

    @Test
    void failedQueueStatusWithFullProgressDoesNotReturnSuccessNextActions() {

        when(scanJobQueueService.queueActiveScan("https://example.com", "true", null, null))
                .thenReturn("""
                        Scan job accepted
                        Job ID: job-failed
                        Type: ACTIVE_SCAN
                        """);
        when(scanJobQueueService.getScanJobStatus("job-failed"))
                .thenReturn("""
                        Scan job details
                        Job ID: job-failed
                        Status: FAILED
                        Progress: 100%
                        Last Error: runtime failure after progress update
                        """);

        String operationId = extractOperationId(service.startAttack("https://example.com", "true", null, null, null));
        String statusResponse = service.getOperationStatus(operationId);

        assertThat(statusResponse)
            .contains("Active scan status.")
            .contains("Status: FAILED")
            .contains("Progress: 100%")
            .contains("Review the status/error above before trusting this scan as evidence.")
            .doesNotContain("Settle passive analysis: call zap_passive_scan_wait");
    }

    @Test
    void stopOperationReturnsTheCancelledCrawl() {

        when(scanJobQueueService.queueSpiderScan("https://example.com", (String) null))
                .thenReturn("""
                        Scan job accepted
                        Job ID: job-11
                        Type: SPIDER_SCAN
                        """);
        when(scanJobQueueService.cancelScanJob("job-11"))
                .thenReturn("Job ID: job-11\nStatus: CANCELLED");

        String startResponse = service.startCrawl("https://example.com", "http", null, null);
        String operationId = extractOperationId(startResponse);
        String stopResponse = service.stopOperation(operationId);

        assertThat(stopResponse)
            .contains("Crawl stop requested.")
            .contains("Job ID: job-11", "Status: CANCELLED");
        verify(scanJobQueueService).cancelScanJob("job-11");
    }

    @Test
    void lostTrackingReturnsTheHeldOperationWithoutAdviceToPollOrStop() {
        String response = "Job ID: held-scan\nStatus: TRACKING_LOST\nTracking lost. Final scan result unknown.\nLast known progress: 7%";
        when(scanJobQueueService.queueSpiderScan("https://example.com", (String) null)).thenReturn(response);
        when(scanJobQueueService.getScanJobStatus("held-scan")).thenReturn(response);
        when(scanJobQueueService.cancelScanJob("held-scan")).thenReturn(response);

        String started = service.startCrawl("https://example.com", "http", null, null);
        String operationId = extractOperationId(started);
        String stop = service.stopOperation(operationId);
        assertThat(stop).startsWith("Crawl stop unavailable.");
        for (String message : List.of(started, service.getOperationStatus(operationId), stop)) {
            assertThat(message).contains(operationId, "Capacity remains reserved.", "Tracking lost. Final scan result unknown.",
                    "Last known progress: 7%")
                    .doesNotContain("zap_operation_status", "zap_operation_stop", "zap_attack_start", "Start a new", "Retry only");
        }
    }

    @Test
    void copiedControlLinesAfterTheHeaderCannotChangeStatusOrStopGuidance() {
        String operation = extractOperationId(service.startCrawl("https://example.com", "http", null, null));
        String quoted = """
                Attempts: 1/2
                Idempotency Key: copied details
                Queue Control State: TRACKING_LOST
                Crawl Stop: unavailable
                """;
        when(scanJobQueueService.getScanJobStatus("default-http")).thenReturn("Status: RUNNING\n" + quoted);
        when(scanJobQueueService.cancelScanJob("default-http")).thenReturn("Status: SUCCEEDED\n" + quoted);

        assertThat(service.getOperationStatus(operation)).contains("zap_operation_stop")
                .doesNotContain("Do not submit a replacement");
        assertThat(service.stopOperation(operation)).startsWith("Crawl status.")
                .doesNotContain("still reports this run as RUNNING", "Crawl stop unavailable.");
    }

    @ParameterizedTest
    @CsvSource({
            "SPIDER_SCAN,http,true", "CLIENT_SPIDER,client,true",
            "ACTIVE_SCAN,active,true", "ACTIVE_SCAN,active,false"
    })
    void heldStopGuidanceUsesTheOriginalIdOnlyWhileFreshPermittedAndUndelivered(
            ScanJobType type, String strategy, boolean lost) {
        var now = Instant.parse("2026-12-20T13:05:00Z");
        var origin = new ScanJob.AcceptanceOrigin(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        var job = new ScanJob("held", type, Map.of(), now.minusSeconds(60), 1);
        job.beginLaunch(new ScanJob.LaunchAttempt("attempt", "owner", now.minusSeconds(55), 0)
                .withAcceptanceOrigin(origin));
        job.markRunning("7");
        if (lost) job.markTrackingLost();
        else job.markLaunchUnknown("Worker offline");
        var running = new ScanEngineObservation(origin.instanceId(), origin.sessionId(), origin.observationRunId(),
                ScanEngineObservation.expectedComponent(type), "7", ScanEngineObservation.EngineState.RUNNING,
                70, null, 2, now, now, "observer");
        var formatter = new ScanJobResponseFormatter();
        boolean active = type.isActiveFamily();
        String label = active ? "Scan Stop" : "Crawl Stop";
        String title = active ? "Active scan" : "Crawl";
        String status = "zap_operation_status";
        String stop = "zap_operation_stop";
        String replay = formatter.formatSubmission(job, true, now, running);
        when(scanJobQueueService.queueActiveScan("https://example.com", "true", null, null)).thenReturn(replay);
        when(scanJobQueueService.queueSpiderScan("https://example.com", (String) null)).thenReturn(replay);
        when(scanJobQueueService.queueClientSpiderScan("https://example.com", null, null)).thenReturn(replay);
        String start = active ? service.startAttack("https://example.com", "true", null, null, null)
                : service.startCrawl("https://example.com", strategy, null, null);
        String id = extractOperationId(start);
        assertThat(start).startsWith(title + " accepted.").contains(label + ": available",
                        "Queue Control State: " + job.getStatus(), "call " + stop + " with operation ID: " + id)
                .doesNotContain("cannot send or retry", "zap_report_generate", "zap_attack_start");
        String fresh = formatter.formatJobDetail(job, 0, now, running);
        String stale = formatter.formatJobDetail(job, 0, now.plusSeconds(16), running);
        String quoted = "\nIdempotency Key: copied\n" + label + ": available";
        when(scanJobQueueService.getScanJobStatus("held")).thenReturn(fresh + quoted);
        useScopes("zap:scan:read");
        assertThat(service.getOperationStatus(id))
                .contains("Operation ID: " + id, status, "Queue Control State: " + job.getStatus(),
                        label + ": unavailable to this client")
                .doesNotContain(stop).endsWith(quoted);
        useScopes("*");
        when(scanJobQueueService.getScanJobStatus("held")).thenReturn(stale);
        assertThat(service.getOperationStatus(id))
                .contains("Operation ID: " + id, label + ": unavailable")
                .doesNotContain(stop, "stop requested.", "zap_attack_start", "zap_report_generate",
                        "Retry only after fixing", "Start a new");
        when(scanJobQueueService.cancelScanJob("held")).thenReturn(stale);
        assertThat(service.stopOperation(id))
                .startsWith(title + " stop unavailable.").doesNotContain(stop, "stop requested.", label + ": available");

        job.requestCancellation(now, now.plusSeconds(30));
        job.restoreLaunchAttempt(new ScanJob.LaunchAttempt("attempt", "owner", now.minusSeconds(55), 1,
                null, null, origin, new ScanJob.CrawlStop(1, true)));
        when(scanJobQueueService.cancelScanJob("held")).thenReturn(formatter.formatJobDetail(job, 0, now, running));
        assertThat(service.stopOperation(id))
                .startsWith(title + " stop requested.").contains("Operation ID: " + id, "\nStatus: RUNNING\n",
                        label + ": pending", label + " Delivery: acknowledged", status, "Capacity remains held")
                .doesNotContain(stop, "Status: CANCELLED", "zap_report_generate", "Start a new");
        job.recordCancellationFailure("Timeout awaiting confirmation");
        when(scanJobQueueService.getScanJobStatus("held")).thenReturn(formatter.formatJobDetail(job, 0, now, running));
        assertThat(service.getOperationStatus(id))
                .contains(label + ": unconfirmed", label + " Delivery: acknowledged", status, "\nStatus: RUNNING\n")
                .doesNotContain(stop, "Status: CANCELLED", "Start a new", "zap_report_generate");
    }

    @Test
    void cancelledScan7UsesItsStatusEvenWhenTheOperatorsReasonMentionsCancellationPending() {
        String operation = extractOperationId(service.startCrawl("https://example.com", "http", null, null));
        when(scanJobQueueService.getScanJobStatus("default-http")).thenReturn("""
                Status: CANCELLED
                Last known progress: 42%
                Final scan result: unknown
                Confirmed stopped by: operator
                Confirmation reason: Verified cessation after cancellation pending
                """);

        assertThat(service.getOperationStatus(operation))
                .contains("Status: CANCELLED", "Review the status/error above before trusting this scan as evidence",
                        "Last known progress: 42%", "Final scan result: unknown")
                .doesNotContain("call zap_operation_status", "Capacity remains reserved");
    }

    @ParameterizedTest
    @CsvSource({
            "crawl,STARTING", "attack,STARTING",
            "crawl,START_OUTCOME_UNKNOWN", "attack,START_OUTCOME_UNKNOWN",
            "crawl,STARTING (cancellation pending)", "attack,STARTING (cancellation pending)",
            "crawl,START_OUTCOME_UNKNOWN (cancellation pending)", "attack,START_OUTCOME_UNKNOWN (cancellation pending)",
            "crawl,RUNNING (cancellation pending)", "attack,RUNNING (cancellation pending)",
            "crawl,RUNNING (cancellation unconfirmed; automatic stop retries ended)",
            "attack,RUNNING (cancellation unconfirmed; automatic stop retries ended)"
    })
    void queuedUnsettledStartStatusAndStopRetainTheSameOperationWithoutReplacementAdvice(String kind, String status) {

        String delegate = "Scan job details\nJob ID: held-job\nStatus: " + status + "\nProgress: 100%";
        when(scanJobQueueService.queueSpiderScan("https://example.com", (String) null)).thenReturn(delegate);
        when(scanJobQueueService.queueActiveScan("https://example.com", "true", null, null)).thenReturn(delegate);
        when(scanJobQueueService.getScanJobStatus("held-job")).thenReturn(delegate);
        when(scanJobQueueService.cancelScanJob("held-job")).thenReturn(delegate);

        boolean crawl = "crawl".equals(kind);
        String started = crawl ? service.startCrawl("https://example.com", "http", null, null)
                : service.startAttack("https://example.com", "true", null, null, null);
        String operationId = extractOperationId(started);
        String statusResponse = service.getOperationStatus(operationId);
        String stopResponse = service.stopOperation(operationId);

        assertThat(started).startsWith((crawl ? "Crawl" : "Active scan") + " accepted.");
        for (String response : List.of(started, statusResponse, stopResponse)) {
            assertThat(response).contains(operationId, "zap_operation_status")
                    .doesNotContain("Start a new", "until the scan is complete", "zap_attack_start",
                            "zap_passive_scan_wait", "zap_findings_summary", "zap_report_generate");
            if (status.startsWith("START_OUTCOME_UNKNOWN")) {
                assertThat(response).contains("Report the unknown outcome to the requester", "Do not submit a replacement or retry");
            } else if (status.contains("cancellation")) {
                assertThat(response).contains("Cancellation is not confirmed", "Do not submit a replacement");
            } else {
                assertThat(response).contains("Native dispatch is in progress", "do not submit a replacement");
            }
        }
    }

    @Test
    void retiredDirectAttackHandleIsRejectedForStatusStopAndRetainedReport() {
        String operationId = legacyHandle("attack", "active", "active-9");
        assertThatThrownBy(() -> service.getOperationStatus(operationId))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Direct operation IDs were retired in v0.20.0");
        assertThatThrownBy(() -> service.stopOperation(operationId))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Direct operation IDs were retired in v0.20.0");
        assertThatThrownBy(() -> scanWorkflowService.completedReportJob(operationId))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Direct operation IDs were retired in v0.20.0");
        verifyNoInteractions(activeScanService, scanJobQueueService);
    }

    @Test
    void runningCrawlWithHundredPercentEngineObservationDoesNotInferControlPlaneSuccess() {
        String delegate = """
                Scan job details
                Job ID: running-crawl
                Type: SPIDER_SCAN
                Status: RUNNING
                Attempts: 1/2
                Progress: 40%
                Engine Observation State: FINISHED
                Engine Observation Progress: 100%""";
        when(scanJobQueueService.queueSpiderScan("https://example.com", (String) null)).thenReturn(delegate);
        when(scanJobQueueService.getScanJobStatus("running-crawl")).thenReturn(delegate);

        String started = service.startCrawl("https://example.com", "http", null, null);
        String operationId = extractOperationId(started);
        String statusResponse = service.getOperationStatus(operationId);

        assertThat(statusResponse)
                .contains("Status: RUNNING", "Engine Observation Progress: 100%", "zap_operation_status")
                .doesNotContain("zap_findings_summary", "zap_report_generate", "zap_attack_start");
    }

    @ParameterizedTest
    @CsvSource({
            "http,SPIDER_SCAN,spider,7,33",
            "client,CLIENT_SPIDER,clientSpider,2,23",
            "browser,AJAX_SPIDER,ajaxSpider,ajax-spider:99,-1"
    })
    void heldCrawlStatusWithFreshObservationShowsPrimaryRunningAndSeparateControlRestrictionsForAllStrategies(
            String strategy, String jobTypeName, String component, String scanId, int pct) {
        Instant now = Instant.parse("2026-12-20T13:05:00Z");
        UUID instId = UUID.randomUUID();
        UUID sessId = UUID.randomUUID();
        UUID runId = UUID.randomUUID();
        ScanJobType jobType = ScanJobType.valueOf(jobTypeName);
        ScanJobResponseFormatter formatter = new ScanJobResponseFormatter();

        ScanJob heldJob = new ScanJob("held-" + strategy, jobType, Map.of(), now.minusSeconds(30), 2);
        heldJob.beginLaunch(new ScanJob.LaunchAttempt("attempt-1", "mcp-a", now.minusSeconds(29), 0)
                .withAcceptanceOrigin(new ScanJob.AcceptanceOrigin(instId, sessId, runId)));
        heldJob.markRunning(scanId);
        heldJob.claim("mcp-a", now.minusSeconds(25), now.minusSeconds(10));
        heldJob.markLaunchUnknown("Launch owner is no longer live; ownership of its native scan ID is unknown");

        ScanEngineObservation freshObs = new ScanEngineObservation(
                instId, sessId, runId, component,
                "ajaxSpider".equals(component) ? null : scanId,
                ScanEngineObservation.EngineState.RUNNING,
                pct >= 0 ? pct : null,
                null, 12L, now.minusSeconds(2), now.minusSeconds(1), "mcp_zap_observer");

        String startSubmission = "Scan job accepted\nJob ID: " + heldJob.getId()
                + "\nType: " + jobTypeName + "\nStatus: QUEUED\nAttempts: 0/2";
        String observedStatusDetail = formatter.formatJobDetail(heldJob, 0, now, freshObs);
        String stopDetailWithoutObservation = formatter.formatJobDetail(heldJob, 0, now, null);

        when(scanJobQueueService.queueSpiderScan("https://example.com", (String) null)).thenReturn(startSubmission);
        when(scanJobQueueService.queueClientSpiderScan("https://example.com", null, null))
                .thenReturn(startSubmission);
        when(scanJobQueueService.queueAjaxSpiderScan("https://example.com", (String) null)).thenReturn(startSubmission);
        when(scanJobQueueService.getScanJobStatus(heldJob.getId())).thenReturn(observedStatusDetail);
        when(scanJobQueueService.cancelScanJob(heldJob.getId())).thenReturn(stopDetailWithoutObservation);

        String started = service.startCrawl("https://example.com", strategy, null, null);
        if ("browser".equals(strategy)) {
            assertThat(started).contains("Note: Deprecation warning: strategy=browser (AJAX Spider) is deprecated for new crawls.");
        } else {
            assertThat(started).doesNotContainIgnoringCase("deprecated");
        }
        String operationId = extractOperationId(started);
        String statusResponse = service.getOperationStatus(operationId);

        assertThat(statusResponse)
                .startsWith("Crawl status.\nOperation ID: " + operationId + "\nExecution Mode: queue\nStrategy: " + strategy)
                .contains("Next Actions:\n- ZAP companion observations show this scan is currently RUNNING",
                        "\nStatus: RUNNING\nQueue Control State: START_OUTCOME_UNKNOWN\nController Restrictions:",
                        "Do not submit a replacement or retry this operation while control remains held",
                        "Check this same operation: call zap_operation_status with operation ID: " + operationId,
                        "Engine Observation State: RUNNING",
                        "Engine Observation Freshness: fresh",
                        "Claim State: EXPIRED")
                .doesNotContain("Native launch outcome is unknown", "Last Error: Launch owner",
                        "Report the unknown outcome to the requester",
                        "Stop if needed: call zap_operation_stop",
                        "zap_attack_start",
                        "zap_passive_scan_wait",
                        "zap_findings_summary",
                        "zap_report_generate",
                        "Start a new")
                .doesNotContainIgnoringCase("deprecated");
        if (pct >= 0) {
            assertThat(statusResponse).contains("\nProgress: " + pct + "%", "Engine Observation Progress: " + pct + "%",
                            "To stop this crawl, call zap_operation_stop with operation ID: " + operationId)
                    .doesNotContain("cannot adopt, cancel", "Crawl Stop: pending");
        } else {
            assertThat(statusResponse)
                    .contains("\nProgress: unavailable (ZAP does not report a percentage)",
                            "Engine Observation Activity: unavailable (no run-bound AJAX activity metric)",
                            "this replica cannot adopt, cancel, or confirm completion of this scan")
                    .doesNotContain("100%", "zap_operation_stop");
        }

        // Stop responses lack observations and preserve truthful START_OUTCOME_UNKNOWN hold guidance.
        String stopResponse = service.stopOperation(operationId);
        assertThat(stopResponse)
                .contains("Status: START_OUTCOME_UNKNOWN",
                        "Native launch outcome is unknown and capacity remains held",
                        "Do not submit a replacement or retry this operation while ownership is unresolved")
                .doesNotContain("Status: RUNNING", "Queue Control State:", "Start a new")
                .doesNotContainIgnoringCase("deprecated");
    }

    @ParameterizedTest
    @CsvSource({
            "http,SPIDER_SCAN,spider,7,FINISHED,100,false",
            "http,SPIDER_SCAN,spider,7,FINISHED,100,true",
            "http,SPIDER_SCAN,spider,7,STOPPED_OUTCOME_UNKNOWN,64,false",
            "client,CLIENT_SPIDER,clientSpider,2,STOPPED_OUTCOME_UNKNOWN,100,false",
            "client,CLIENT_SPIDER,clientSpider,2,STOPPED_OUTCOME_UNKNOWN,42,true",
            "browser,AJAX_SPIDER,ajaxSpider,ajax-spider:99,STOPPED_OUTCOME_UNKNOWN,-1,false",
            "active,ACTIVE_SCAN,ascan,11,FINISHED,100,false",
            "active,ACTIVE_SCAN,ascan,11,STOPPED_OUTCOME_UNKNOWN,55,false"
    })
    void heldScanWithTerminalObservationKeepsHeldControlRestrictionsAndNeverInfersSuccessOrFollowOnActions(
            String strategy, String jobTypeName, String component, String scanId, String engineStateName, int pct,
            boolean cancellationPending) {
        Instant now = Instant.parse("2026-12-20T13:05:00Z");
        UUID instId = UUID.randomUUID();
        UUID sessId = UUID.randomUUID();
        UUID runId = UUID.randomUUID();
        ScanJobType jobType = ScanJobType.valueOf(jobTypeName);
        ScanJobResponseFormatter formatter = new ScanJobResponseFormatter();

        ScanJob heldJob = new ScanJob("held-term-" + strategy, jobType, Map.of(), now.minusSeconds(30), 2);
        heldJob.beginLaunch(new ScanJob.LaunchAttempt("attempt-t1", "mcp-a", now.minusSeconds(29), 0)
                .withAcceptanceOrigin(new ScanJob.AcceptanceOrigin(instId, sessId, runId)));
        heldJob.markRunning(scanId);
        heldJob.markLaunchUnknown("Launch owner is no longer live; ownership of its native scan ID is unknown");

        if (cancellationPending) {
            heldJob.requestCancellation(now.minusSeconds(5), now.plusSeconds(30));
        }
        ScanEngineObservation terminalObs = new ScanEngineObservation(
                instId, sessId, runId, component,
                "ajaxSpider".equals(component) ? null : scanId,
                ScanEngineObservation.EngineState.valueOf(engineStateName),
                pct >= 0 ? pct : null,
                null, 20L, now.minusSeconds(2), now.minusSeconds(1), "mcp_zap_observer");

        String startSubmission = "Scan job accepted\nJob ID: " + heldJob.getId()
                + "\nType: " + jobTypeName + "\nStatus: QUEUED\nAttempts: 0/2";
        when(scanJobQueueService.queueSpiderScan("https://example.com", (String) null)).thenReturn(startSubmission);
        when(scanJobQueueService.queueClientSpiderScan("https://example.com", null, null)).thenReturn(startSubmission);
        when(scanJobQueueService.queueAjaxSpiderScan("https://example.com", (String) null)).thenReturn(startSubmission);
        when(scanJobQueueService.queueActiveScan("https://example.com", "true", null, null)).thenReturn(startSubmission);
        when(scanJobQueueService.getScanJobStatus(heldJob.getId()))
                .thenReturn(formatter.formatJobDetail(heldJob, 0, now, terminalObs));

        boolean isAttack = jobType.isActiveFamily();
        String operationId = extractOperationId(isAttack
                ? service.startAttack("https://example.com", "true", null, null, null)
                : service.startCrawl("https://example.com", strategy, null, null));
        String statusResponse = service.getOperationStatus(operationId);

        boolean finished = "FINISHED".equals(engineStateName);
        String expectedStatus = finished ? "FINISHED" : "STOPPED";
        String expectedOutcome = finished ? "CONFIRMED_COMPLETE" : "UNCONFIRMED";
        String expectedProgress = "ajaxSpider".equals(component)
                ? "\nProgress: unavailable (ZAP does not report a percentage)\n"
                : "\nProgress: " + pct + "%\n";
        String expectedStatusTool = "zap_operation_status";

        assertThat(statusResponse).contains(
                        "\nStatus: " + expectedStatus + "\nOutcome: " + expectedOutcome + "\nQueue Control State: START_OUTCOME_UNKNOWN",
                        expectedProgress, "\nController Restrictions:",
                        finished ? "ZAP companion observations show this scan FINISHED in ZAP"
                                : "ZAP companion observations show this scan STOPPED in ZAP",
                        "Capacity remains held", "Do not submit a replacement or retry this operation")
                .doesNotContain("Native launch outcome is unknown", "Report the unknown outcome",
                        "\nStatus: START_OUTCOME_UNKNOWN", "Continue: call " + expectedStatusTool, "Last Error: Launch owner");
        if (cancellationPending) {
            assertThat(statusResponse).contains("Queue Control State: START_OUTCOME_UNKNOWN (cancellation pending)",
                    "Cancellation Requested:", "Cancellation Retry Deadline:")
                    .doesNotContain("Outcome: CANCELLED", "Crawl Stop: pending", "Next Stop Attempt:",
                            "Awaiting confirmation from the original crawl", "permission to stop the original crawl");
        }
        assertThat(statusResponse)
                .contains("Operation ID: " + operationId, "Engine Observation Freshness: terminal",
                        "Check this same operation: call " + expectedStatusTool + " with operation ID: " + operationId)
                .doesNotContain("\nStatus: RUNNING",
                        "\nStatus: SUCCEEDED",
                        "Stop if needed: call zap_operation_stop",
                        "zap_attack_start",
                        "zap_passive_scan_wait",
                        "zap_findings_summary",
                        "zap_report_generate",
                        "Start a new");
    }

    @ParameterizedTest
    @ValueSource(strings = {"stale", "future_source", "future_db", "missing", "unavailable"})
    void heldCrawlWithStaleFutureOrUnavailableObservationDoesNotPromoteRunningOrSuggestStopOrReplacement(String scenario) {
        Instant now = Instant.parse("2026-12-20T13:05:00Z");
        UUID instId = UUID.randomUUID();
        UUID sessId = UUID.randomUUID();
        UUID runId = UUID.randomUUID();
        ScanJobResponseFormatter formatter = new ScanJobResponseFormatter();

        ScanJob heldJob = new ScanJob("held-" + scenario, ScanJobType.SPIDER_SCAN, Map.of(), now.minusSeconds(40), 2);
        heldJob.beginLaunch(new ScanJob.LaunchAttempt("attempt-" + scenario, "mcp-a", now.minusSeconds(39), 0)
                .withAcceptanceOrigin(new ScanJob.AcceptanceOrigin(instId, sessId, runId)));
        heldJob.markRunning("7");
        heldJob.markLaunchUnknown("Launch owner is no longer live; ownership of its native scan ID is unknown");

        ScanEngineObservation obs = switch (scenario) {
            case "stale" -> new ScanEngineObservation(instId, sessId, runId, "spider", "7",
                    ScanEngineObservation.EngineState.RUNNING, 55, null, 8L,
                    now.minusSeconds(20), now.minusSeconds(1), "mcp_zap_observer");
            case "future_source" -> new ScanEngineObservation(instId, sessId, runId, "spider", "7",
                    ScanEngineObservation.EngineState.RUNNING, 55, null, 8L,
                    now.plusSeconds(3), now.minusSeconds(1), "mcp_zap_observer");
            case "future_db" -> new ScanEngineObservation(instId, sessId, runId, "spider", "7",
                    ScanEngineObservation.EngineState.RUNNING, 55, null, 8L,
                    now.minusSeconds(1), now.plusSeconds(3), "mcp_zap_observer");
            case "missing" -> new ScanEngineObservation(instId, sessId, runId, "spider", "7",
                    ScanEngineObservation.EngineState.MISSING, 55, null, 8L,
                    now.minusSeconds(2), now.minusSeconds(1), "mcp_zap_observer");
            default -> null;
        };

        String startSubmission = "Scan job accepted\nJob ID: " + heldJob.getId()
                + "\nType: SPIDER_SCAN\nStatus: QUEUED\nAttempts: 0/2";
        when(scanJobQueueService.queueSpiderScan("https://example.com", (String) null)).thenReturn(startSubmission);
        when(scanJobQueueService.getScanJobStatus(heldJob.getId()))
                .thenReturn(formatter.formatJobDetail(heldJob, 0, now, obs));

        String operationId = extractOperationId(service.startCrawl("https://example.com", "http", null, null));
        String statusResponse = service.getOperationStatus(operationId);

        assertThat(statusResponse)
                .startsWith("Crawl status.\nOperation ID: " + operationId + "\nExecution Mode: queue\nStrategy: http")
                .contains("\nStatus: START_OUTCOME_UNKNOWN",
                        "\nProgress: unknown (possible execution remains held)",
                        "Do not submit a replacement or retry this operation while ownership is unresolved",
                        "Check this same operation: call zap_operation_status with operation ID: " + operationId)
                .doesNotContain("\nStatus: RUNNING",
                        "\nStatus: SUCCEEDED",
                        "\nProgress: 55%",
                        "Queue Control State:",
                        "Stop if needed: call zap_operation_stop",
                        "zap_attack_start",
                        "zap_passive_scan_wait",
                        "zap_findings_summary",
                        "zap_report_generate",
                        "Start a new");
    }

    @Test
    void reportGuidanceUsesTheVerifiedHeaderEvenIfTheIdempotencyKeyQuotesAnotherResult() {
        when(scanJobQueueService.queueActiveScan(anyString(), any(), any(), any()))
                .thenReturn("Job ID: saved\nType: ACTIVE_SCAN\nStatus: QUEUED");
        String id = extractOperationId(service.startAttack("https://example.com", null, null, null, null));
        String header = "Job ID: saved\nType: ACTIVE_SCAN\nStatus: SUCCEEDED\nReport status: ";
        String quoted = "\nAttempts: 1/1\nIdempotency Key: copied\nReport status: ";
        when(scanJobQueueService.getScanJobStatus("saved"))
                .thenReturn(header + "EXPIRED" + quoted + "AVAILABLE")
                .thenReturn(header + "AVAILABLE" + quoted + "EXPIRED")
                .thenReturn(header + "AVAILABLE" + quoted + "EXPIRED");
        assertThat(service.getOperationStatus(id)).doesNotContain("zap_report_read", "zap_report_generate");
        assertThat(service.getOperationStatus(id)).contains("zap_report_read_chunk").doesNotContain("zap_report_generate");
        useScopes("zap:scan:read");
        assertThat(service.getOperationStatus(id)).doesNotContain("zap_report_read", "zap_report_generate");
    }

    @Test
    void progressHundredPercentNeverOverridesExplicitRunningOrHeldControlIntoSuccess() {
        String running100 = """
                Scan job details
                Job ID: run-100
                Type: SPIDER_SCAN
                Status: RUNNING
                Attempts: 1/2
                Progress: 100%""";
        String heldRunning100 = """
                Scan job details
                Job ID: held-100
                Type: SPIDER_SCAN
                Status: RUNNING
                Queue Control State: START_OUTCOME_UNKNOWN
                Attempts: 1/2
                Progress: 100%""";
        when(scanJobQueueService.queueSpiderScan("https://example.com", (String) null))
                .thenReturn("Scan job accepted\nJob ID: run-100\nType: SPIDER_SCAN\nStatus: QUEUED")
                .thenReturn("Scan job accepted\nJob ID: held-100\nType: SPIDER_SCAN\nStatus: QUEUED");
        when(scanJobQueueService.getScanJobStatus("run-100")).thenReturn(running100);
        when(scanJobQueueService.getScanJobStatus("held-100")).thenReturn(heldRunning100);

        String runOp = extractOperationId(service.startCrawl("https://example.com", "http", null, null));
        String runStatus = service.getOperationStatus(runOp);
        assertThat(runStatus)
                .contains("Status: RUNNING", "zap_operation_status", "zap_operation_stop")
                .doesNotContain("zap_attack_start", "zap_findings_summary", "zap_report_generate");

        String heldOp = extractOperationId(service.startCrawl("https://example.com", "http", null, null));
        String heldStatus = service.getOperationStatus(heldOp);
        assertThat(heldStatus)
                .contains("Status: RUNNING", "Queue Control State: START_OUTCOME_UNKNOWN",
                        "Do not submit a replacement or retry this operation while control remains held")
                .doesNotContain("zap_operation_stop", "zap_attack_start", "zap_findings_summary", "zap_report_generate");

        when(scanJobQueueService.getScanJobStatus("held-100"))
                .thenReturn(heldRunning100.replace("START_OUTCOME_UNKNOWN", "TRACKING_LOST"));
        assertThat(service.getOperationStatus(heldOp))
                .contains("Status: RUNNING", "Progress: 100%", "Queue Control State: TRACKING_LOST",
                        "call zap_operation_status with operation ID: " + heldOp, "Do not submit a replacement")
                .doesNotContain("START_OUTCOME_UNKNOWN", "SUCCEEDED", "zap_operation_stop", "zap_attack_start",
                        "zap_findings_summary", "zap_report_generate");
    }

    @Test
    void rejectsLegacyForgeableOperationIds() {
        String forgedPayload = "v1|attack|queue|active|job-7";
        String forgedOperationId = "zop_" + Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString(forgedPayload.getBytes(StandardCharsets.UTF_8));

        assertThatThrownBy(() -> service.getOperationStatus(forgedOperationId))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unsupported format");
        assertThatThrownBy(() -> service.stopOperation(forgedOperationId))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("unsupported format");
        verifyNoInteractions(scanJobQueueService);
    }

    @Test
    void startCrawlExplainsQueuedAutoStrategySelection() {

        when(scanJobQueueService.queueSpiderScan("https://example.com", (String) null))
                .thenReturn("""
                        Scan job accepted
                        Job ID: job-21
                        Type: SPIDER_SCAN
                        """);

        String startResponse = service.startCrawl("https://example.com", "auto", null, null);

        assertThat(startResponse).contains("Execution Mode: queue")
            .contains("Strategy: http")
            .contains("Auto strategy selects the queued HTTP spider without automatic fallback");
    }

    @Test
    void startCrawlUsesAuthenticatedSpiderWhenPreparedFormSessionProvided() {
        PreparedAuthSession session = preparedFormSession("auth-1", "https://app.example.com", "1", "7");
        when(authSessionService.getQueuedSession("auth-1")).thenReturn(session);

        when(scanJobQueueService.queueSpiderScanAsUser("1", "7", "https://app.example.com", null, "true", "false", null, "auth-1"))
                .thenReturn("""
                        Scan job accepted
                        Job ID: auth-spider-1
                        Target URL: https://app.example.com
                        """);

        String response = service.startCrawl("https://app.example.com", "http", null, "auth-1");

        assertThat(response).contains("Crawl accepted.")
            .contains("Authenticated Session: auth-1")
            .contains("Context ID: 1")
            .contains("User ID: 7")
            .contains("This crawl requires the prepared form-login session");
    }

    @Test
    void startAttackUsesQueuedAuthenticatedPathWhenPreparedFormSessionProvided() {
        PreparedAuthSession session = preparedFormSession("auth-2", "https://app.example.com", "11", "17");
        when(authSessionService.getQueuedSession("auth-2")).thenReturn(session);

        when(scanJobQueueService.queueActiveScanAsUser("11", "17", "https://app.example.com", "true", "Baseline", null, "auth-2"))
                .thenReturn("""
                        Scan job accepted
                        Job ID: auth-job-9
                        Type: ACTIVE_SCAN_AS_USER
                        """);

        String response = service.startAttack("https://app.example.com", "true", "Baseline", null, "auth-2");

        assertThat(response).contains("Active scan accepted.")
            .contains("Authenticated Session: auth-2")
            .contains("Execution Mode: queue")
            .contains("Job ID: auth-job-9")
            .contains("This active scan requires the prepared form-login session");
    }

    @ParameterizedTest
    @CsvSource({"FORM,http", "BROWSER,client"})
    void preparedProfileCannotBeReusedForCrawlOnAnotherOrigin(AuthBootstrapKind kind, String strategy) {
        PreparedAuthSession session = preparedSession(kind, "auth-crawl", "https://app.example.com", "1", "7");
        when(authSessionService.getQueuedSession("auth-crawl")).thenReturn(session);

        assertThatThrownBy(() -> service.startCrawl("https://attacker.example", strategy, null, "auth-crawl"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not authorized for the requested targetUrl origin");

        verifyNoInteractions(spiderScanService, clientSpiderService, scanJobQueueService);
    }

    @Test
    void preparedProfileCannotBeReusedForAttackOnAnotherOrigin() {
        PreparedAuthSession session = preparedFormSession("auth-attack", "https://app.example.com", "1", "7");
        when(authSessionService.getQueuedSession("auth-attack")).thenReturn(session);

        assertThatThrownBy(() -> service.startAttack("https://attacker.example", "true", "Baseline", null, "auth-attack"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not authorized for the requested targetUrl origin");

        verifyNoInteractions(activeScanService, scanJobQueueService);
    }

    @Test
    void startCrawlRejectsBrowserStrategyWhenAuthSessionProvided() {
        PreparedAuthSession session = preparedFormSession("auth-3", "https://app.example.com", "1", "7");
        when(authSessionService.getQueuedSession("auth-3")).thenReturn(session);

        assertThatThrownBy(() -> service.startCrawl("https://app.example.com", "browser", null, "auth-3"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("strategy=browser");
    }

    @Test
    void clientCrawlRejectsPreparedHttpFormAuthenticationBeforeStartingAnyScan() {
        when(authSessionService.getQueuedSession("auth-client"))
                .thenReturn(preparedFormSession("auth-client", "https://app.example.com", "1", "7"));

        assertThatThrownBy(() -> service.startCrawl("https://app.example.com", "client", null, "auth-client"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("strategy=client requires a prepared browser authentication session");
        verifyNoInteractions(clientSpiderService, spiderScanService, ajaxSpiderService, scanJobQueueService);
    }

    @Test
    void preparedBrowserSessionQueuesAuthenticatedClientCrawlAndLifecycle() {
        when(authSessionService.getQueuedSession("auth-client"))
                .thenReturn(preparedSession(AuthBootstrapKind.BROWSER, "auth-client", "https://app.example.com", "1", "7"));
        when(scanJobQueueService.queueClientSpiderScan("https://app.example.com", null, "shop-auth", "zap-scan-user", null, "auth-client"))
                .thenReturn("Job ID: client-auth-job\nStatus: RUNNING");
        String response = service.startCrawl("https://app.example.com", "client", null, "auth-client");
        String operationId = extractOperationId(response);
        service.getOperationStatus(operationId);
        service.stopOperation(operationId);
        assertThat(response).contains("Strategy: client", "Execution Mode: queue", "Authenticated Session: auth-client",
                "prepared browser session", "browser session supports Client Spider only")
                .doesNotContain("call zap_attack_start", "env:SHOP_PASSWORD");
        verify(scanJobQueueService).queueClientSpiderScan("https://app.example.com", null, "shop-auth", "zap-scan-user", null, "auth-client");
        verify(scanJobQueueService).getScanJobStatus("client-auth-job");
        verify(scanJobQueueService).cancelScanJob("client-auth-job");
        verifyNoInteractions(clientSpiderService, spiderScanService, ajaxSpiderService);
    }

    @Test
    void preparedBrowserSessionRoutesQueuedClientCrawlWithNamesAndIdempotencyKey() {
        when(authSessionService.getQueuedSession("auth-client"))
                .thenReturn(preparedSession(AuthBootstrapKind.BROWSER, "auth-client", "https://app.example.com", "1", "7"));

        when(scanJobQueueService.queueClientSpiderScan("https://app.example.com", null, "shop-auth", "zap-scan-user", "crawl-key", "auth-client"))
                .thenReturn("Scan job accepted\nJob ID: client-auth-job\nType: CLIENT_SPIDER");
        when(scanJobQueueService.getScanJobStatus("client-auth-job"))
                .thenReturn("Status: RUNNING", "Status: CANCELLED");
        when(scanJobQueueService.cancelScanJob("client-auth-job")).thenReturn("Status: CANCELLED");

        String response = service.startCrawl("https://app.example.com", "client", "crawl-key", "auth-client");
        String operationId = extractOperationId(response);

        assertThat(response).contains("Strategy: client", "Execution Mode: queue", "Authenticated Session: auth-client");
        assertThat(service.getOperationStatus(operationId)).contains("Status: RUNNING");
        assertThat(service.stopOperation(operationId)).contains("Status: CANCELLED");
        assertThat(service.getOperationStatus(operationId))
                .contains("Status: CANCELLED", "Review the status/error above before trusting this scan as evidence")
                .doesNotContain("Continue security testing: call zap_attack_start", "Continue: call zap_operation_status");
        verify(scanJobQueueService).queueClientSpiderScan("https://app.example.com", null, "shop-auth", "zap-scan-user", "crawl-key", "auth-client");
        verify(scanJobQueueService).cancelScanJob("client-auth-job");
        verifyNoInteractions(clientSpiderService, spiderScanService, ajaxSpiderService);
    }

    @Test
    void authenticatedQueuedClientFailureRemainsVisibleWithoutAnonymousFallback() {
        when(authSessionService.getQueuedSession("auth-client"))
                .thenReturn(preparedSession(AuthBootstrapKind.BROWSER, "auth-client", "https://app.example.com", "1", "7"));

        when(scanJobQueueService.queueClientSpiderScan("https://app.example.com", null, "shop-auth", "zap-scan-user", null, "auth-client"))
                .thenReturn("Scan job accepted\nJob ID: client-auth-failed\nType: CLIENT_SPIDER");
        when(scanJobQueueService.getScanJobStatus("client-auth-failed"))
                .thenReturn("Status: FAILED\nLast Error: Browser authentication failed\nDead Letter: true");

        String operationId = extractOperationId(service.startCrawl("https://app.example.com", "client", null, "auth-client"));

        assertThat(service.getOperationStatus(operationId))
                .contains("Status: FAILED", "Browser authentication failed", "Retry only after fixing")
                .doesNotContain("Continue security testing: call zap_attack_start", "Continue: call zap_operation_status");
        verify(scanJobQueueService, never())
                .queueClientSpiderScan("https://app.example.com", null, null);
        verifyNoInteractions(clientSpiderService, spiderScanService, ajaxSpiderService);
    }

    @ParameterizedTest
    @ValueSource(strings = {"auto", "http", "browser"})
    void preparedBrowserSessionRejectsOtherCrawlStrategies(String strategy) {
        when(authSessionService.getQueuedSession("auth-client"))
                .thenReturn(preparedSession(AuthBootstrapKind.BROWSER, "auth-client", "https://app.example.com", "1", "7"));

        assertThatThrownBy(() -> service.startCrawl("https://app.example.com", strategy, null, "auth-client"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("require strategy=client");
        verifyNoInteractions(clientSpiderService, spiderScanService, ajaxSpiderService, scanJobQueueService);
    }

    @Test
    void preparedBrowserSessionRejectsActiveScanBeforeLaunch() {
        when(authSessionService.getQueuedSession("auth-client"))
                .thenReturn(preparedSession(AuthBootstrapKind.BROWSER, "auth-client", "https://app.example.com", "1", "7"));

        assertThatThrownBy(() -> service.startAttack("https://app.example.com", "true", null, null, "auth-client"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("require strategy=client");
        verifyNoInteractions(activeScanService, scanJobQueueService);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void preparedBrowserSessionRequiresBothContextAndUserNames(boolean missingContextName) {
        PreparedAuthSession session = preparedSession(AuthBootstrapKind.BROWSER, "auth-client", "https://app.example.com", "1", "7");
        when(authSessionService.getQueuedSession("auth-client"))
                .thenReturn(new PreparedAuthSession(session.sessionId(), session.profileId(), session.authKind(),
                        session.providerId(), session.target(), session.authorizedOrigin(), session.credentialReference(),
                        missingContextName ? null : session.contextName(), session.contextId(),
                        missingContextName ? session.zapUserName() : " ", session.userId(),
                        session.headerName(), session.loginUrl(), session.engineBound()));

        assertThatThrownBy(() -> service.startCrawl("https://app.example.com", "client", null, "auth-client"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("missing ZAP context/user names");
        verifyNoInteractions(clientSpiderService, spiderScanService, ajaxSpiderService, scanJobQueueService);
    }

    @Test
    void authenticatedClientFailureDoesNotFallBackToAnonymousCrawl() {
        when(authSessionService.getQueuedSession("auth-client"))
                .thenReturn(preparedSession(AuthBootstrapKind.BROWSER, "auth-client", "https://app.example.com", "1", "7"));
        ZapApiException failure = new ZapApiException("Browser authentication failed", new RuntimeException("login failed"));
        when(scanJobQueueService.queueClientSpiderScan("https://app.example.com", null, "shop-auth", "zap-scan-user", null, "auth-client"))
                .thenThrow(failure);
        assertThatThrownBy(() -> service.startCrawl("https://app.example.com", "client", null, "auth-client")).isSameAs(failure);
        verify(scanJobQueueService, never()).queueClientSpiderScan("https://app.example.com", null, null);
        verifyNoInteractions(clientSpiderService, spiderScanService, ajaxSpiderService);
    }

    @Test
    void startAttackRejectsNonFormAuthSession() {
        PreparedAuthSession session = new PreparedAuthSession(
                "auth-header",
                "orders-api-key",
                AuthBootstrapKind.API_KEY,
                "gateway-header-reference",
                new TargetDescriptor(TargetDescriptor.Kind.API, "https://api.example.com", "https://api.example.com"),
                HttpOrigin.fromConfiguredOrigin("https://api.example.com"),
                "env:ORDERS_API_KEY",
                null,
                null,
                null,
                null,
                "X-API-Key",
                null,
                false
        );
        when(authSessionService.getQueuedSession("auth-header")).thenReturn(session);

        assertThatThrownBy(() -> service.startAttack("https://api.example.com", "true", "Baseline", null, "auth-header"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("form-login sessions only");
    }

    @Test
    void operationReportsDoNotFallBackToASessionOrTarget() {
        when(scanJobQueueService.queueActiveScan("https://example.com", "true", "Baseline", null))
                .thenReturn("Job ID: report-job");
        String id = extractOperationId(service.startAttack("https://example.com", "true", "Baseline", null, null));
        ScanJob completed = mock(ScanJob.class);
        when(completed.getId()).thenReturn("report-job");
        when(scanJobQueueService.completedReportJob("report-job")).thenReturn(completed);
        when(reportService.retainedReport(completed)).thenReturn("/reports/retained.json");
        assertThatThrownBy(() -> service.generateReport(null, null, null, " ")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.generateReport(null, "html", null, id)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.generateReport("https://example.com", null, null, id))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(reportService);
        assertThat(service.generateReport(null, null, null, id))
                .contains("Scope: Job report-job", "Path: /reports/retained.json", "zap_report_read")
                .contains("Only active findings recorded for this Operation ID", "Passive findings and other operations are excluded")
                .doesNotContain("All targets", "target filter");
        verify(reportService).retainedReport(completed);
        verifyNoMoreInteractions(reportService);
    }

    @Test
    void generateReportIncludesScopeInResponse() {
        when(reportService.generateReport("traditional-html-plus", "light", "https://example.com/admin"))
                .thenReturn("/tmp/report.html");

        String response = service.generateReport("https://example.com/admin", "html", "light", null);

        assertThat(response).contains("Report generated.")
            .contains("Scope: https://example.com/admin")
            .contains("Path: /tmp/report.html")
            .contains("Next Actions:")
            .contains("Report readback: call zap_report_read with the Path above")
            .contains("Internal evidence: call zap_scan_history_release_evidence with target filter https://example.com/admin")
            .contains("Customer summary: call zap_scan_history_customer_handoff");

        int readbackIndex = response.indexOf("Report readback: call zap_report_read");
        int evidenceIndex = response.indexOf("Internal evidence: call zap_scan_history_release_evidence");
        int handoffIndex = response.indexOf("Customer summary: call zap_scan_history_customer_handoff");
        assertThat(readbackIndex).isLessThan(evidenceIndex);
        assertThat(evidenceIndex).isLessThan(handoffIndex);
    }

    @ParameterizedTest
    @CsvSource(value = {"NULL,NULL", "/tmp/report.json,zop_example"}, nullValues = "NULL")
    void reportReadsRequireExactlyOneIdentifier(String path, String operationId) {
        assertThatThrownBy(() -> service.readReport(path, 100, operationId)).hasMessageContaining("exactly one");
        assertThatThrownBy(() -> service.readReportChunk(path, 0L, 100, null, operationId)).hasMessageContaining("exactly one");
        verifyNoInteractions(reportService);
    }

    @Test
    void readReportAddsEvidenceNextActions() {
        when(reportService.readReport("/tmp/report.html", 1000))
                .thenReturn("""
                        Report artifact
                        Path: /tmp/report.html
                        Characters Returned: 42

                        <html>report</html>
                        """);

        String response = service.readReport("/tmp/report.html", 1000);

        assertThat(response).contains("Report readback.")
            .doesNotContain("Only active findings", "Passive findings and other operations are excluded")
            .contains("Path: /tmp/report.html")
            .contains("review the generated artifact").contains("Next Actions:")
            .contains("Internal evidence: call zap_scan_history_release_evidence")
            .contains("Customer summary: call zap_scan_history_customer_handoff")
            .contains("<html>report</html>");
    }

    @ParameterizedTest
    @ValueSource(strings = {"zap_findings_summary", "zap_findings_details"})
    void findingsDiscoveryRequiresTargetWithoutRequiringOptionalFilters(String toolName) throws Exception {
        ToolCallback callback = Arrays.stream(MethodToolCallbackProvider.builder()
                        .toolObjects(service)
                        .build()
                        .getToolCallbacks())
                .filter(tool -> toolName.equals(tool.getToolDefinition().name()))
                .findFirst()
                .orElseThrow();
        assertSharedSessionScope(callback.getToolDefinition().description());
        JsonNode schema = new ObjectMapper().readTree(callback.getToolDefinition().inputSchema());
        List<String> requiredProperties = new ArrayList<>();
        for (JsonNode property : schema.path("required")) {
            requiredProperties.add(property.asString());
        }

        assertThat(requiredProperties).containsExactly("baseUrl");
        if ("zap_findings_details".equals(toolName)) {
            assertThat(schema.path("properties").propertyNames())
                    .containsExactlyInAnyOrder("baseUrl", "pluginId", "alertName", "includeInstances", "limit");
        } else {
            assertThat(schema.path("properties").propertyNames()).containsExactly("baseUrl");
        }
    }

    @ParameterizedTest
    @CsvSource({"zap_findings_snapshot,baseUrl", "zap_findings_diff,baseUrl|baselineSnapshot|maxGroups"})
    void retainedFindingsSnapshotSchemasRemainCompatible(String toolName, String requiredFields) throws Exception {
        ToolCallback callback = Arrays.stream(MethodToolCallbackProvider.builder().toolObjects(service).build().getToolCallbacks())
                .filter(tool -> toolName.equals(tool.getToolDefinition().name())).findFirst().orElseThrow();
        assertSharedSessionScope(callback.getToolDefinition().description());
        JsonNode schema = new ObjectMapper().readTree(callback.getToolDefinition().inputSchema());
        List<String> required = new ArrayList<>();
        for (JsonNode field : schema.path("required")) required.add(field.asString());
        assertThat(required).containsExactlyInAnyOrder(requiredFields.split("\\|"));
        assertThat(schema.path("properties").propertyNames()).containsExactlyInAnyOrder(requiredFields.split("\\|"));
    }

    @Test
    void retainedSnapshotAndDiffUseTheSameScopedFindingsService() {
        when(findingsService.exportFindingsSnapshot("https://example.com")).thenReturn("snapshot-result");
        when(findingsService.diffFindings("https://example.com", "baseline-json", 17)).thenReturn("diff-result");
        assertThat(service.exportFindingsSnapshot("https://example.com")).isEqualTo("snapshot-result");
        assertThat(service.diffFindings("https://example.com", "baseline-json", 17)).isEqualTo("diff-result");
        verify(findingsService).exportFindingsSnapshot("https://example.com");
        verify(findingsService).diffFindings("https://example.com", "baseline-json", 17);
    }

    @ParameterizedTest
    @ValueSource(strings = {"zap_scan_policies_list", "zap_scan_policy_view"})
    void policyInspectionSchemasKeepTheListEmptyAndViewFiltersOptional(String toolName) throws Exception {
        ToolCallback callback = Arrays.stream(MethodToolCallbackProvider.builder().toolObjects(service).build().getToolCallbacks())
                .filter(tool -> toolName.equals(tool.getToolDefinition().name())).findFirst().orElseThrow();
        JsonNode schema = new ObjectMapper().readTree(callback.getToolDefinition().inputSchema());
        List<String> required = new ArrayList<>();
        for (JsonNode field : schema.path("required")) required.add(field.asString());

        if ("zap_scan_policies_list".equals(toolName)) {
            assertThat(required).isEmpty();
            assertThat(schema.path("properties").propertyNames()).isEmpty();
        } else {
            assertThat(required).containsExactly("scanPolicyName");
            assertThat(schema.path("properties").propertyNames())
                    .containsExactlyInAnyOrder("scanPolicyName", "ruleFilter", "limit");
            for (String field : List.of("scanPolicyName", "ruleFilter", "limit")) {
                assertThat(schema.path("properties").path(field).path("type").asString()).isEqualTo("string");
            }
        }
    }

    @Test
    void policyReadOnlyCallersInspectWithoutScanActionsOrMutationSuggestions() {
        useScopes("zap:scan:policy:read");
        when(activeScanService.listScanPolicies()).thenReturn("Available active-scan policies:\n- API");
        when(activeScanService.viewScanPolicy("API", "sql", "3")).thenReturn("Policy: API\nShowing: 1 of 1 matched rules");

        assertThat(service.listScanPolicies()).contains("- API", "zap_scan_policy_view")
                .doesNotContain("zap_attack_start", "zap_scan_policy_rule_set", "direct", "queued");
        assertThat(service.viewScanPolicy("API", "sql", "3"))
                .contains("Policy: API", "Showing: 1 of 1 matched rules", "zap_scan_policies_list", "zap_scan_policy_view")
                .doesNotContain("zap_attack_start", "zap_scan_policy_rule_set", "direct", "queued");
        verify(activeScanService).listScanPolicies();
        verify(activeScanService).viewScanPolicy("API", "sql", "3");
        verifyNoMoreInteractions(activeScanService);
        verifyNoInteractions(scanJobQueueService, spiderScanService, ajaxSpiderService, clientSpiderService);
    }

    @Test
    void permittedPolicyReadersCanUseTheChosenPolicyForAQueuedActiveScan() {
        useScopes("zap:scan:policy:read", "zap:scan:attack:run");
        when(activeScanService.listScanPolicies()).thenReturn("Available active-scan policies:\n- API");
        when(activeScanService.viewScanPolicy("API", null, null)).thenReturn("Policy: API");
        when(scanJobQueueService.queueActiveScan("https://example.com", "true", "API", "chosen-policy"))
                .thenReturn("Job ID: policy-job\nStatus: QUEUED");

        assertThat(service.listScanPolicies()).contains("zap_attack_start", "authorized");
        assertThat(service.viewScanPolicy("API", null, null)).contains("zap_attack_start", "authorized");
        assertThat(service.startAttack("https://example.com", "true", "API", "chosen-policy", null))
                .contains("Job ID: policy-job", "Operation ID:");
        verify(scanJobQueueService).queueActiveScan("https://example.com", "true", "API", "chosen-policy");
    }

    @Test
    void findingsSummaryAddsTriageContextForAgents() {
        when(findingsService.getFindingsSummary("https://example.com/admin"))
                .thenReturn("# Findings Summary");

        String response = service.getFindingsSummary("https://example.com/admin");

        assertSharedSessionScope(response);
        assertThat(response).contains("Findings summary.")
            .contains("Scope: https://example.com/admin")
            .contains("Use: first-pass triage")
            .contains("Next Actions:")
            .contains("Drill down: call zap_findings_details")
            .contains("Report: call zap_report_generate")
            .contains("after the requested crawl or attack has finished and passive analysis has drained")
            .contains("alert counts do not establish completion")
            .contains("# Findings Summary");
    }

    @Test
    void findingsDetailsAddsModeAndFilterContextForAgents() {
        when(findingsService.getAlertInstances("https://example.com/admin", "40018", "SQL Injection", 5))
                .thenReturn("Alert instances returned: 1 of 1");

        String response = service.getFindingsDetails(
                "https://example.com/admin",
                "40018",
                "SQL Injection",
                true,
                5
        );

        assertSharedSessionScope(response);
        assertThat(response).contains("Findings details.")
            .contains("Scope: https://example.com/admin")
            .contains("Mode: raw instances")
            .contains("Plugin ID Filter: 40018")
            .contains("Alert Name Filter: SQL Injection")
            .contains("Requested Limit: 5")
            .contains("inspect concrete URLs, params, evidence, and attack samples")
            .contains("Next Actions:")
            .contains("Report: call zap_report_generate")
            .contains("Handoff: after a report exists, call zap_scan_history_release_evidence")
            .contains("Alert instances returned: 1 of 1");
    }

    @Test
    void unsupportedScanStartsFailBeforeQueueAdmission() {
        EngineAdapter unsupportedEngineAdapter = unsupportedEngineAdapter();
        ScanWorkflowService localWorkflow = new ScanWorkflowService(
                scanJobQueueService,
                authSessionService,
                unsupportedEngineAdapter,
                new GatewayRecordFactory(),
                toolActionAvailability, TestOperationSupport.ids(), mock(ApiImportReceipts.class)
        );

        assertThatThrownBy(() -> localWorkflow.startCrawl("https://example.com", "http", null, null))
                .isInstanceOfSatisfying(UnsupportedEngineCapabilityException.class, exception -> {
                    assertThat(exception).hasMessage("Engine 'Metadata Only Engine' does not support crawling.");
                    assertThat(exception.capability()).isEqualTo(EngineCapability.CRAWL);
                });
        assertThatThrownBy(() -> localWorkflow.startAttack("https://example.com", "true", "Baseline", null, null))
                .isInstanceOfSatisfying(UnsupportedEngineCapabilityException.class, exception -> {
                    assertThat(exception).hasMessage("Engine 'Metadata Only Engine' does not support active scanning.");
                    assertThat(exception.capability()).isEqualTo(EngineCapability.ACTIVE_SCAN);
                });
        verifyNoInteractions(scanJobQueueService, spiderScanService, ajaxSpiderService, clientSpiderService, activeScanService);
    }

    @Test
    void findingsSummaryRejectsEngineWithoutFindingsCapability() {
        EngineAdapter unsupportedEngineAdapter = unsupportedEngineAdapter();
        SecurityMcpToolsService localService = serviceWithEngine(unsupportedEngineAdapter);

        assertThatThrownBy(() -> localService.getFindingsSummary("https://example.com"))
                .isInstanceOfSatisfying(UnsupportedEngineCapabilityException.class, exception -> {
                    assertThat(exception).hasMessage("Engine 'Metadata Only Engine' does not support findings read.");
                    assertThat(exception.capability()).isEqualTo(EngineCapability.FINDINGS_READ);
                });
        verifyNoInteractions(findingsService);
    }

    @Test
    void reportGenerationRejectsEngineWithoutReportCapability() {
        EngineAdapter unsupportedEngineAdapter = unsupportedEngineAdapter();
        SecurityMcpToolsService localService = serviceWithEngine(unsupportedEngineAdapter);

        assertThatThrownBy(() -> localService.generateReport("https://example.com", "html", "light", null))
                .isInstanceOfSatisfying(UnsupportedEngineCapabilityException.class, exception -> {
                    assertThat(exception).hasMessage("Engine 'Metadata Only Engine' does not support report generation.");
                    assertThat(exception.capability()).isEqualTo(EngineCapability.REPORT_GENERATE);
                });
        verifyNoInteractions(reportService);
    }

    private EngineAdapter unsupportedEngineAdapter() {
        EngineAdapter unsupportedEngineAdapter = mock(EngineAdapter.class);
        when(unsupportedEngineAdapter.displayName()).thenReturn("Metadata Only Engine");
        return unsupportedEngineAdapter;
    }

    private SecurityMcpToolsService serviceWithEngine(EngineAdapter localEngineAdapter) {
        return new SecurityMcpToolsService(
                scanWorkflowService,
                activeScanService,
                reportService,
                findingsService,
                openApiService,
                localEngineAdapter,
                new GatewayRecordFactory(),
                toolActionAvailability
        );
    }

    @Test
    void failureToPreviewFollowupsCannotHideTheCommittedOperationOrItsCancellation() {
        var policy = new PolicyEnforcementProperties();
        policy.setMode(PolicyEnforcementProperties.Mode.ENFORCE);
        policy.setBundle("{}");
        var preview = mock(PolicyDryRunService.class);
        when(preview.preview(any(), any(), any(), any())).thenThrow(new IllegalStateException("unavailable"));
        toolActionAvailability = new ToolActionAvailability(
                new ToolAuthorizationService(new ToolScopeRegistry(), authorizationProperties),
                new BasicPolicyBundleToolExecutionPolicyHook(policy, preview), true, "api-key");
        var workflow = workflowUsing(scanJobQueueService);

        String started = workflow.startCrawl("https://example.com", "http", null, null);
        String id = extractOperationId(started);
        assertThat(started).contains("Job ID: default-http").doesNotContain("zap_operation_status", "zap_operation_stop");
        assertThat(workflow.stopOperation(id)).contains("Operation ID: " + id, "Status: CANCELLED")
                .doesNotContain("zap_operation_status", "zap_operation_stop");
        verify(scanJobQueueService).cancelScanJob("default-http");
    }

    @Test
    void quickStartScopesKeepCrawlLifecycleAndReportPathWithoutSuggestingAttack() {
        useScopes("mcp:tools:list", "zap:scan:crawl:run", "zap:scan:read", "zap:scan:stop",
                "zap:alerts:read", "zap:report:read", "zap:report:generate");

        when(scanJobQueueService.getScanJobStatus("default-http"))
                .thenReturn("Status: SUCCEEDED\nOutcome: CONFIRMED_COMPLETE\nProgress: 100%");
        when(scanJobQueueService.cancelScanJob("default-http")).thenReturn("Status: CANCELLED");

        String started = service.startCrawl("https://example.com", "http", null, null);
        String operationId = extractOperationId(started);
        assertThat(started).contains("zap_operation_status", "zap_operation_stop", "zap_passive_scan_wait",
                "zap_findings_summary", "zap_report_generate").doesNotContain("zap_attack_start");
        assertThat(service.getOperationStatus(operationId)).contains("zap_passive_scan_wait",
                "zap_findings_summary", "zap_report_generate").doesNotContain("zap_attack_start");
        assertThat(service.stopOperation(operationId)).startsWith("Crawl stop requested.")
                .contains("zap_operation_status", "Start a new crawl")
                .doesNotContain("zap_attack_start");
        var now = Instant.parse("2026-12-20T13:05:00Z");
        var cancelled = new ScanJob("default-http", ScanJobType.SPIDER_SCAN, Map.of(), now, 1);
        cancelled.markCancelled();
        when(scanJobQueueService.cancelScanJob("default-http"))
                .thenReturn(new ScanJobResponseFormatter().formatAlreadyTerminal(cancelled, now, null));
        assertThat(service.stopOperation(operationId)).startsWith("Crawl status.")
                .contains("Operation ID: " + operationId, "Status: CANCELLED")
                .doesNotContain("stop requested", "zap_operation_stop", "Start a new crawl");
        useScopes("zap:scan:read", "zap:scan:attack:run");
        assertThat(service.getOperationStatus(operationId)).contains("zap_attack_start")
                .doesNotContain("zap_findings_summary", "zap_report_generate");
    }

    @ParameterizedTest
    @CsvSource({"quickstart,http", "wildcard,http", "quickstart,browser", "wildcard,browser"})
    void crawlStartEvidenceAdviceRequiresCrawlTerminationBeforePassiveDrain(String grant, String strategy) {
        if ("quickstart".equals(grant)) {
            useScopes("mcp:tools:list", "zap:scan:crawl:run", "zap:scan:read", "zap:scan:stop",
                    "zap:alerts:read", "zap:report:read", "zap:report:generate");
        }

        when(scanJobQueueService.getScanJobStatus("default-http")).thenReturn("Status: RUNNING\nProgress: 45%");

        String started = service.startCrawl("https://example.com", strategy, null, null);
        String completion = "http".equals(strategy) ? "the crawl is complete" : "the crawl has stopped";
        assertThat(started)
                .contains("zap_findings_summary for the same target after " + completion + " and passive analysis has drained")
                .contains("zap_report_generate after " + completion + " and passive analysis has drained")
                .doesNotContain("zap_report_generate after passive analysis has drained");
        if ("http".equals(strategy)) {
            assertThat(started).contains("when the crawl is complete, call zap_passive_scan_wait");
        } else {
            assertThat(started).contains("When crawl stops: call zap_passive_scan_wait, then review crawl coverage");
        }
        if ("quickstart".equals(grant)) {
            assertThat(started).doesNotContain("zap_attack_start");
        } else {
            assertThat(started).contains("zap_attack_start");
        }
        assertThat(service.getOperationStatus(extractOperationId(started)))
                .contains("Continue: call zap_operation_status")
                .doesNotContain("zap_findings_summary", "zap_report_generate");
    }

    @Test
    void crawlFollowupsOmitMissingStatusStopAndReportPermissions() {
        useScopes("zap:scan:crawl:run");

        when(scanJobQueueService.getScanJobStatus("default-http")).thenReturn("Status: RUNNING\nProgress: 45%");
        when(scanJobQueueService.cancelScanJob("default-http")).thenReturn("Status: CANCELLED");

        String started = service.startCrawl("https://example.com", "http", null, null);
        String operationId = extractOperationId(started);
        assertThat(started).contains("No further actions are available")
                .doesNotContain("zap_operation_status", "zap_operation_stop", "zap_attack_start", "zap_passive_scan_wait",
                        "zap_findings_summary", "zap_report_generate");
        assertThat(service.getOperationStatus(operationId)).contains("No further actions are available")
                .doesNotContain("zap_operation_status", "zap_operation_stop");
        useScopes("zap:scan:stop");
        assertThat(service.stopOperation(operationId)).doesNotContain("zap_operation_status", "Start a new crawl");
    }

    @Test
    void browserCrawlFollowupsDoNotRecommendUnpermittedAttack() {
        useScopes("zap:scan:crawl:run", "zap:scan:read");


        assertThat(service.startCrawl("https://example.com", "browser", null, null))
                .contains("zap_operation_status", "zap_passive_scan_wait")
                .doesNotContain("zap_attack_start", "zap_operation_stop", "zap_report_generate", "zap_findings_summary");
    }

    @Test
    void findingsFollowupsOmitUnpermittedDrilldownReportsAndHistory() {
        useScopes("zap:report:read");
        when(findingsService.getFindingsSummary("https://example.com")).thenReturn("No alerts are currently recorded for this target.");
        when(findingsService.getAlertDetails("https://example.com", "", "")).thenReturn("No alerts matched the current filter.");
        String summary = service.getFindingsSummary("https://example.com");
        assertSharedSessionScope(summary);
        assertThat(summary).contains("No alerts are currently recorded")
                .doesNotContain("zap_findings_details", "zap_report_generate");
        useScopes("zap:alerts:read");
        String details = service.getFindingsDetails("https://example.com", null, null, false, null);
        assertSharedSessionScope(details);
        assertThat(details).contains("No alerts matched")
                .doesNotContain("zap_report_generate", "zap_scan_history_release_evidence", "zap_scan_history_customer_handoff");
    }

    private static void assertSharedSessionScope(String text) {
        assertThat(text).contains("shared ZAP session", "multiple scans of this target", "cannot isolate a single scan");
    }

    @Test
    void reportFollowupsRespectIndependentReadbackAndHistoryPermissions() {
        when(reportService.generateReport("traditional-html-plus", "light", "https://example.com"))
                .thenReturn("/tmp/report.html");
        when(reportService.readReport("/tmp/report.html", 1000)).thenReturn("Report content");

        useScopes("zap:report:generate");
        assertThat(service.generateReport("https://example.com", "html", "light", null))
                .doesNotContain("zap_report_read", "zap_report_read_chunk", "zap_scan_history_release_evidence",
                        "zap_scan_history_customer_handoff");
        useScopes("zap:report:generate", "zap:report:read");
        assertThat(service.generateReport("https://example.com", "html", "light", null))
                .contains("zap_report_read", "zap_report_read_chunk")
                .doesNotContain("zap_scan_history_release_evidence", "zap_scan_history_customer_handoff");
        assertThat(service.readReport("/tmp/report.html", 1000))
                .contains("zap_report_read_chunk", "Report content")
                .doesNotContain("zap_scan_history_release_evidence", "zap_scan_history_customer_handoff");
        useScopes("zap:scan:read");
        assertThat(service.generateReport("https://example.com", "html", "light", null))
                .contains("zap_scan_history_release_evidence", "zap_scan_history_customer_handoff")
                .doesNotContain("zap_report_read", "zap_report_read_chunk");
    }

    /** Fixed historical queued-mode fixture signed with legacy-guided-fixture-secret without calling the encoder. */
    private String historicalQueuedHandle(String kind, String strategy, String backendId) {
        return switch (kind + "/" + strategy + "/" + backendId) {
            case "crawl/browser/queued-browser-job-1" -> "zop_djJ8WTNKaGQyd3xjWFZsZFdVfFluSnZkM05sY2d8Y1hWbGRXVmtMV0p5YjNkelpYSXRhbTlpTFRFfFlXNXZibmx0YjNWenxaR1ZtWVhWc2RDMTNiM0pyYzNCaFkyVXxhR2x6ZEc5eWFXTmhiQzF4ZFdWMVpXUXRibTl1WTJVfHIzQW5SLWJZNVFkOWhLLTR5cUZFMlJJZExpSXByZmtKQ2hRc2UwcWJORUU";
            default -> throw new IllegalArgumentException("Missing historical queued handle fixture");
        };
    }

    /** Fixed old-format fixtures; no production encoder or direct START is used to create them. */
    private String legacyHandle(String kind, String strategy, String backendId) {
        return switch (kind + "/" + strategy + "/" + backendId) {
            case "crawl/client/7" -> "zop_djJ8WTNKaGQyd3xaR2x5WldOMHxZMnhwWlc1MHxOd3xZVzV2Ym5sdGIzVnp8WkdWbVlYVnNkQzEzYjNKcmMzQmhZMlV8YkdWbllXTjVMV1pwZUhSMWNtVXRibTl1WTJVfHdoTXlpSFk0RzJsMVBfRHZFdkd3N1cxanhoMWNZbWhuNV9NSE8wRHpnbkE";
            case "crawl/http/spider-100" -> "zop_djJ8WTNKaGQyd3xaR2x5WldOMHxhSFIwY0F8YzNCcFpHVnlMVEV3TUF8WVc1dmJubHRiM1Z6fFpHVm1ZWFZzZEMxM2IzSnJjM0JoWTJVfGJHVm5ZV041TFdacGVIUjFjbVV0Ym05dVkyVXxJRkJrZWY1Mkh4U05FVmtLYlljLTA1a2I4RFhUNjU0dkRrZExuTWk0OWNB";
            case "crawl/browser/legacy-browser" -> "zop_djJ8WTNKaGQyd3xaR2x5WldOMHxZbkp2ZDNObGNnfGJHVm5ZV041TFdKeWIzZHpaWEl8WVc1dmJubHRiM1Z6fFpHVm1ZWFZzZEMxM2IzSnJjM0JoWTJVfGJHVm5ZV041TFdacGVIUjFjbVV0Ym05dVkyVXw5TTlfMFBZcVdpWEtNRU5QanpQaVdKSXdObnRsR3RDVHFIQklTVk5pajg0";
            case "attack/active/active-100" -> "zop_djJ8WVhSMFlXTnJ8WkdseVpXTjB8WVdOMGFYWmx8WVdOMGFYWmxMVEV3TUF8WVc1dmJubHRiM1Z6fFpHVm1ZWFZzZEMxM2IzSnJjM0JoWTJVfGJHVm5ZV041TFdacGVIUjFjbVV0Ym05dVkyVXxoeEMwWjNrSTYxdnVURVZ6QjRsQnJhT2RqNmw1b1pYUGhfMzVuZk1PZW44";
            case "attack/active/active-9" -> "zop_djJ8WVhSMFlXTnJ8WkdseVpXTjB8WVdOMGFYWmx8WVdOMGFYWmxMVGt8WVc1dmJubHRiM1Z6fFpHVm1ZWFZzZEMxM2IzSnJjM0JoWTJVfGJHVm5ZV041TFdacGVIUjFjbVV0Ym05dVkyVXxsdTlOQ3p1Y3ZZM1JyVDItZEdSWUFVVVd6SExhaHNybkFSUUhyblZibWRB";
            default -> throw new IllegalArgumentException("Missing legacy handle fixture");
        };
    }

    private void useScopes(String... scopes) {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                "test-client", "credentials", Arrays.stream(scopes)
                .map(scope -> new SimpleGrantedAuthority("SCOPE_" + scope)).toList()));
    }

    private String extractOperationId(String response) {
        for (String line : response.split("\\R")) {
            if (line.startsWith("Operation ID: ")) {
                return line.substring("Operation ID: ".length()).trim();
            }
        }
        throw new AssertionError("No operation ID found in response: " + response);
    }

    private PreparedAuthSession preparedFormSession(String sessionId, String targetUrl, String contextId, String userId) {
        return preparedSession(AuthBootstrapKind.FORM, sessionId, targetUrl, contextId, userId);
    }

    private PreparedAuthSession preparedSession(AuthBootstrapKind kind, String sessionId, String targetUrl,
                                               String contextId, String userId) {
        return new PreparedAuthSession(
                sessionId,
                "shop-form-auth",
                kind,
                "zap-form-login",
                new TargetDescriptor(TargetDescriptor.Kind.WEB, targetUrl, "shop-auth"),
                HttpOrigin.fromUrl(targetUrl),
                "env:SHOP_PASSWORD",
                "shop-auth",
                contextId,
                "zap-scan-user",
                userId,
                null,
                targetUrl + "/login",
                true
        );
    }
}
