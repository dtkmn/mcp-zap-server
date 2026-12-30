package mcp.server.zap.core.service;

import mcp.server.zap.core.configuration.ApiKeyProperties;
import mcp.server.zap.core.configuration.AuthBootstrapProperties;
import mcp.server.zap.core.configuration.ScanLimitProperties;
import mcp.server.zap.core.gateway.EngineReportAccess;
import mcp.server.zap.core.gateway.GatewayRecordFactory;
import mcp.server.zap.core.gateway.NativeScanLaunch;
import mcp.server.zap.core.gateway.ZapEngineAdapter;
import mcp.server.zap.core.gateway.ZapEngineAjaxSpiderExecution;
import mcp.server.zap.core.gateway.ZapEngineContextAccess;
import mcp.server.zap.core.gateway.ZapEngineScanExecution;
import mcp.server.zap.core.model.ScanJobStatus;
import mcp.server.zap.core.model.ScanJobType;
import mcp.server.zap.core.service.auth.bootstrap.AuthProfileResolver;
import mcp.server.zap.core.service.auth.bootstrap.CredentialReferenceResolver;
import mcp.server.zap.core.service.auth.bootstrap.FormLoginAuthBootstrapProvider;
import mcp.server.zap.core.service.auth.bootstrap.AuthSessionService;
import mcp.server.zap.core.service.authz.ToolActionAvailability;
import mcp.server.zap.core.service.auth.bootstrap.PreparedAuthSessionRegistry;
import mcp.server.zap.core.service.protection.ClientWorkspaceResolver;
import mcp.server.zap.core.service.jobstore.PostgresScanJobStore;
import mcp.server.zap.core.service.jobstore.TestPostgresJobStore;
import mcp.server.zap.core.service.queue.leadership.SingleNodeQueueLeadershipCoordinator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;
import org.zaproxy.clientapi.core.ApiResponseElement;
import org.zaproxy.clientapi.core.ApiResponseList;
import org.zaproxy.clientapi.core.ApiResponseSet;
import org.zaproxy.clientapi.core.ClientApi;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@Tag("docker")
@Testcontainers
class DirectScanServicesDockerTest {
    @RegisterExtension
    final GuardedQueueTestSupport launches = new GuardedQueueTestSupport();

    private static final Network NETWORK = Network.newNetwork();

    @Container
    static final GenericContainer<?> TARGET =
            new GenericContainer<>(DockerImageName.parse("nginx:1.27-alpine"))
                    .withNetwork(NETWORK)
                    .withNetworkAliases("direct-scan-target")
                    .withCopyToContainer(Transferable.of("""
                            server {
                                listen 80;
                                root /usr/share/nginx/html;
                                index index.html;
                                location = /http-slow { limit_rate 1024; }
                                location / { try_files $uri $uri/ =404; }
                            }
                            """), "/etc/nginx/conf.d/default.conf")
                    .withCopyToContainer(Transferable.of("""
                            <!doctype html>
                            <html><body><h1>Client Spider fixture</h1>
                            <script>
                            fetch('/' + ['client', 'discovered'].join('-') + location.search);
                            </script></body></html>
                            """), "/usr/share/nginx/html/client-crawl.html")
                    .withCopyToContainer(Transferable.of("""
                            <!doctype html>
                            <html><body><a href="/http-slow">Finite slow response</a>
                            <script>
                            fetch('/' + ['client', 'discovered'].join('-') + location.search);
                            </script></body></html>
                            """), "/usr/share/nginx/html/http-stop.html")
                    .withCopyToContainer(Transferable.of("x".repeat(64 * 1024)),
                            "/usr/share/nginx/html/http-slow")
                    .withCopyToContainer(Transferable.of("Discovered through JavaScript"),
                            "/usr/share/nginx/html/client-discovered")
                    .withCopyToContainer(Transferable.of("<!doctype html><html><body></body></html>"),
                            "/usr/share/nginx/html/client-idle.html")
                    .withCopyToContainer(Transferable.of("""
                            <!doctype html>
                            <html><body><script>
                            const next = new URL(location.href);
                            const step = Number(next.searchParams.get('step') || 0) + 1;
                            next.searchParams.set('step', step);
                            const link = document.createElement('a');
                            link.href = next.href;
                            link.textContent = 'Continue to page ' + step;
                            document.body.appendChild(link);
                            </script></body></html>
                            """), "/usr/share/nginx/html/client-duration.html")
                    .withExposedPorts(80)
                    .waitingFor(Wait.forHttp("/"));

    @Container
    static final GenericContainer<?> AUTH_TARGET =
            new GenericContainer<>(DockerImageName.parse("python:3.13-alpine"))
                    .withNetwork(NETWORK)
                    .withNetworkAliases("client-auth-target")
                    .withCopyToContainer(MountableFile.forClasspathResource("client-spider/form-login.py"),
                            "/form-login.py")
                    .withCommand("python", "/form-login.py")
                    .withExposedPorts(8080)
                    .waitingFor(Wait.forHttp("/"));

    @Container
    static final GenericContainer<?> ZAP = ZapDockerTestSupport.zapContainer()
            .withNetwork(NETWORK)
            .dependsOn(TARGET, AUTH_TARGET)
            .withSharedMemorySize(512 * 1024 * 1024L);

    private static ClientApi clientApi;
    private static ActiveScanService activeScanService;
    private static SpiderScanService spiderScanService;
    private static ClientSpiderService clientSpiderService;
    private boolean discardStockFixture;
    private boolean freshFixture;

    @BeforeEach
    void replaceDisposedFixture() throws Exception {
        if (!ZAP.isRunning()) {
            ZAP.start();
            setupServices();
            freshFixture = true;
        }
    }

    @AfterEach
    void disposeUnboundFixture() {
        // Stock ZAP has no companion. Dispose of the test container instead of
        // bypassing the refusal by stopping an unverified number through the API.
        if (discardStockFixture) ZAP.stop();
    }

    @BeforeAll
    static void setupServices() throws Exception {
        clientApi = ZapDockerTestSupport.clientApi(ZAP);
        ZapDockerTestSupport.awaitZapApiReady(clientApi);
        System.out.println("Crawler test ZAP core: " + clientApi.core.version().toString(0));
        System.out.println("Crawler test installed add-ons: " + clientApi.autoupdate.installedAddons().toString(0));
        String firefoxPath = ((ApiResponseElement) clientApi.selenium.optionFirefoxBinaryPath()).getValue();
        String driverPath = ((ApiResponseElement) clientApi.selenium.optionFirefoxDriverPath()).getValue();
        printBrowserVersion("Firefox", firefoxPath.isBlank() ? "firefox" : firefoxPath);
        printBrowserVersion("WebDriver", driverPath.isBlank() ? "geckodriver" : driverPath);

        ScanLimitProperties scanLimitProperties = new ScanLimitProperties();
        scanLimitProperties.setMaxActiveScanDurationInMins(1);
        scanLimitProperties.setHostPerScan(2);
        scanLimitProperties.setThreadPerHost(2);
        scanLimitProperties.setSpiderThreadCount(2);
        scanLimitProperties.setMaxSpiderScanDurationInMins(1);
        scanLimitProperties.setSpiderMaxDepth(5);

        UrlValidationService urlValidationService = mock(UrlValidationService.class);
        ZapEngineScanExecution engineScanExecution = new ZapEngineScanExecution(clientApi);
        activeScanService = new ActiveScanService(engineScanExecution, urlValidationService, scanLimitProperties);
        spiderScanService = new SpiderScanService(engineScanExecution, urlValidationService, scanLimitProperties);
        clientSpiderService = new ClientSpiderService(engineScanExecution, urlValidationService, scanLimitProperties);
    }

    @ParameterizedTest
    @ValueSource(strings = {"http", "client", "browser", "auto"})
    void queuedCrawlerSelectionKeepsNativeLifecycleAndMeasuredJavaScriptCoverage(
            String strategy) throws Exception {
        discardStockFixture = !"browser".equals(strategy);
        if ("browser".equals(strategy) && !freshFixture) {
            // AJAX stop status does not prove that its global engine is idle. Give these
            // independent contract cases a fresh class-owned engine; this is test isolation,
            // not production recovery or a guarantee that restarting preserves scan state.
            ZAP.stop();
            ZAP.start();
            setupServices();
        }
        String effectiveStrategy = "auto".equals(strategy) ? "http" : strategy;
        String query = "?crawl=matrix-QUEUE-" + strategy;
        String origin = "http://direct-scan-target";
        boolean browserCrawl = !"http".equals(effectiveStrategy);
        String targetUrl = origin + (browserCrawl ? "/client-crawl.html" : "/http-stop.html") + query;
        String discoveredUrl = origin + "/client-discovered" + query;
        PostgresScanJobStore store = TestPostgresJobStore.freshStore();
        AjaxSpiderService ajaxSpider = new AjaxSpiderService(
                new ZapEngineAjaxSpiderExecution(clientApi), mock(UrlValidationService.class));
        ajaxSpider.setScanJobStore(store);
        var retryPolicy = new ScanJobQueueService.RetryPolicy(1, 0, 0, 1.0);
        ScanJobQueueService queue = launches.guarded(new ScanJobQueueService(
                activeScanService, spiderScanService, ajaxSpider, clientSpiderService,
                mock(UrlValidationService.class), new ScanLimitProperties(), retryPolicy, retryPolicy,
                false, store, new SingleNodeQueueLeadershipCoordinator()));
        ScanWorkflowService scanWorkflow = new ScanWorkflowService(
                queue, mock(AuthSessionService.class), new ZapEngineAdapter(), new GatewayRecordFactory(),
                mock(ToolActionAvailability.class),
                TestOperationSupport.ids(), mock(ApiImportReceipts.class));
        String operationId = null;
        try {
            String started = scanWorkflow.startCrawl(targetUrl, strategy, null, null);
            operationId = extractResponseValue(started, "Operation ID: ");
            assertTrue(started.contains("Strategy: " + effectiveStrategy), started);
            assertTrue(started.contains("Execution Mode: queue"), started);
            String jobId = extractResponseValue(started, "Job ID: ");
            String operationToPoll = operationId;
            // Queue admission can precede backend startup. Poll through normal dispatch.
            await().atMost(Duration.ofSeconds(90)).pollInterval(Duration.ofMillis(250)).untilAsserted(() -> {
                String queuedStatus = scanWorkflow.getOperationStatus(operationToPoll);
                var pending = store.load(jobId).orElseThrow();
                assertTrue(pending.getZapScanId() != null && !pending.getZapScanId().isBlank(), queuedStatus);
            });
            var job = store.load(jobId).orElseThrow();
            ScanJobType expectedType = switch (effectiveStrategy) {
                case "client" -> ScanJobType.CLIENT_SPIDER;
                case "browser" -> ScanJobType.AJAX_SPIDER;
                default -> ScanJobType.SPIDER_SCAN;
            };
            assertEquals(expectedType, job.getType());
            String scanId = job.getZapScanId();
            String status = scanWorkflow.getOperationStatus(operationId);
            assertTrue(status.contains("Strategy: " + effectiveStrategy), status);
            assertTrue(status.contains("Job ID: " + jobId), status);
            String label = "browser".equals(effectiveStrategy) ? "MCP-local AJAX tracking ID: " : "ZAP Scan ID: ";
            assertTrue(status.contains(label + scanId), status);
            if (browserCrawl) {
                await().atMost(Duration.ofSeconds(90)).pollInterval(Duration.ofMillis(500))
                        .until(() -> recordedUrls(origin).contains(discoveredUrl));
                if ("client".equals(effectiveStrategy)) {
                    assertTrue(clientSpiderService.getClientSpiderProgressPercent(scanId) < 100,
                            "Client crawl must still be running when cancellation is requested");
                } else {
                    assertTrue(ajaxSpider.isAjaxSpiderRunning(),
                            "AJAX crawl must still be running when cancellation is requested");
                }
            } else {
                await().atMost(Duration.ofSeconds(45)).pollInterval(Duration.ofMillis(250))
                        .until(() -> {
                            int progress = spiderScanService.getSpiderScanProgressPercent(scanId);
                            return progress > 0 && progress < 100;
                        });
                assertFalse(recordedUrls(origin).contains(discoveredUrl),
                        "An HTTP or auto crawl must not be treated as JavaScript coverage");
                assertTrue(spiderScanService.getSpiderScanProgressPercent(scanId) < 100,
                        "HTTP crawl must still be running when cancellation is requested");
            }
            String operationToStop = operationId;
            if (!"browser".equals(effectiveStrategy)) {
                assertStockStopUnavailable(scanWorkflow, store, jobId, operationToStop);
                return;
            }
            assertTrue(scanWorkflow.stopOperation(operationToStop).contains("Crawl stop requested."));
            await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(500)).untilAsserted(() -> {
                String stopped = scanWorkflow.getOperationStatus(operationToStop);
                assertFalse(ajaxSpider.isAjaxSpiderRunning());
                assertEquals(ScanJobStatus.CANCELLED, store.load(jobId).orElseThrow().getStatus());
                assertFalse(stopped.contains("Continue security testing: call zap_attack_start"), stopped);
            });
        } finally {
            try {
                if (!discardStockFixture && operationId != null) {
                    scanWorkflow.stopOperation(operationId);
                }
            } finally {
                queue.shutdownExecutor();
            }
        }
    }

    private static void assertStockStopUnavailable(ScanWorkflowService workflow, PostgresScanJobStore store,
                                                   String jobId, String operationId) {
        assertFalse(store.loadStrict(jobId).orElseThrow().hasObservationRun());
        String reply = workflow.stopOperation(operationId);
        assertTrue(reply.startsWith("Crawl stop unavailable."));
        assertTrue(reply.contains("Crawl Stop: unavailable"));
        assertFalse(reply.contains("Status: CANCELLED"));
        String current = workflow.getOperationStatus(operationId);
        assertTrue(current.contains("Operation ID: " + operationId));
        assertTrue(current.contains("Job ID: " + jobId));
        var saved = store.loadStrict(jobId).orElseThrow();
        assertNull(saved.getCancelRequestedAt());
        assertNotEquals(ScanJobStatus.CANCELLED, saved.getStatus());
    }

    private static void printBrowserVersion(String name, String executable) throws Exception {
        var result = ZAP.execInContainer(executable, "--version");
        System.out.printf("Crawler test %s (exit %d): %s %s%n", name, result.getExitCode(),
                result.getStdout().trim(), result.getStderr().trim());
    }

    private static List<String> recordedUrls(String origin) throws Exception {
        return ((ApiResponseList) clientApi.core.urls(origin)).getItems().stream()
                .map(ApiResponseElement.class::cast).map(ApiResponseElement::getValue).toList();
    }

    private static String extractResponseValue(String response, String prefix) {
        return response.lines().filter(line -> line.startsWith(prefix))
                .map(line -> line.substring(prefix.length()).trim()).findFirst().orElseThrow();
    }

    @Test
    void clientSpiderDiscoversJavaScriptTrafficAndStopsOnlyTheRequestedScan() throws Exception {
        String stoppedScanId = clientSpiderService.startClientSpiderJob(
                "http://direct-scan-target/client-crawl.html?crawl=stop", 1, null, null, NativeScanLaunch.UNTRACKED);
        String continuingScanId = clientSpiderService.startClientSpiderJob(
                "http://direct-scan-target/client-crawl.html?crawl=continue", 1, null, null, NativeScanLaunch.UNTRACKED);

        try {
            assertNotEquals(stoppedScanId, continuingScanId);
            assertTrue(clientSpiderService.getClientSpiderProgressPercent(continuingScanId) >= 0);

            clientSpiderService.stopClientSpiderJob(stoppedScanId);
            assertTrue(clientSpiderService.getClientSpiderProgressPercent(continuingScanId) < 100,
                    "Stopping one Client Spider scan must leave the other scan running");

            await().atMost(Duration.ofSeconds(90)).pollInterval(Duration.ofMillis(500))
                    .until(() -> clientSpiderService.getClientSpiderProgressPercent(stoppedScanId) == 100);
            await().atMost(Duration.ofSeconds(90)).pollInterval(Duration.ofMillis(500))
                    .until(() -> clientSpiderService.getClientSpiderProgressPercent(continuingScanId) == 100);

            ApiResponseList urlsResponse = (ApiResponseList) clientApi.core.urls("http://direct-scan-target/");
            List<String> discoveredUrls = urlsResponse.getItems().stream()
                    .map(ApiResponseElement.class::cast)
                    .map(ApiResponseElement::getValue)
                    .toList();
            assertTrue(discoveredUrls.contains("http://direct-scan-target/client-discovered?crawl=continue"),
                    () -> "The remaining crawl must execute JavaScript and send its discovered request through ZAP.\n"
                            + "Discovered URLs: " + discoveredUrls);
        } finally {
            clientSpiderService.stopClientSpiderJob(stoppedScanId);
            clientSpiderService.stopClientSpiderJob(continuingScanId);
        }
    }

    @Test
    void queuedClientSpiderUsesPreparedBrowserSessionForProtectedJavaScriptTraffic(
            @TempDir Path temporaryDirectory)
            throws Exception {
        assertPreparedBrowserSessionCrawl(temporaryDirectory, false);
    }

    @Test
    void queuedClientSpiderValidatesAndCrawlsWithBearerTokenStoredInLocalStorage(
            @TempDir Path temporaryDirectory)
            throws Exception {
        assertPreparedBrowserSessionCrawl(temporaryDirectory, true);
    }

    private void assertPreparedBrowserSessionCrawl(Path temporaryDirectory, boolean bearerSession) throws Exception {
        discardStockFixture = true;
        // Browser authentication's auto-detected header/cookie replay depends on passive
        // session detection. Do not carry a previous duration test's backlog into login.
        System.out.println("Browser authentication fixture passive records before setup: "
                + clientApi.pscan.recordsToScan().toString(0));
        await().atMost(Duration.ofSeconds(120)).pollInterval(Duration.ofMillis(500))
                .until(() -> "0".equals(((ApiResponseElement) clientApi.pscan.recordsToScan()).getValue()));
        String targetOrigin = "http://client-auth-target:8080";
        String authFlavor = bearerSession ? "bearer" : "cookie";
        String crawlQuery = "?crawl=QUEUE";
        String crawlPath = bearerSession ? "/bearer/app" : "/protected";
        String verificationPath = bearerSession ? "/bearer/user" : "/protected";
        String discoveredPath = bearerSession ? "/bearer/client-discovered" : "/protected/client-discovered";
        String loginPath = bearerSession ? "/bearer/login" : "/login";
        String expectedAuthHeader = bearerSession ? "Authorization: Bearer " : "Cookie: session=";
        String targetUrl = targetOrigin + crawlPath + crawlQuery;
        String verificationUrl = targetOrigin + verificationPath;
        String localOrigin = "http://" + AUTH_TARGET.getHost() + ":" + AUTH_TARGET.getMappedPort(8080);
        try (HttpClient http = HttpClient.newHttpClient()) {
            assertEquals(403, http.send(HttpRequest.newBuilder(URI.create(localOrigin + verificationPath)).GET().build(),
                    HttpResponse.BodyHandlers.discarding()).statusCode(),
                    "The verification endpoint must require a login");
            assertEquals(403, http.send(HttpRequest.newBuilder(URI.create(localOrigin + discoveredPath))
                            .GET().build(), HttpResponse.BodyHandlers.discarding()).statusCode(),
                    "The JavaScript resource must also require a login");
            assertEquals(403, http.send(HttpRequest.newBuilder(URI.create(localOrigin + loginPath))
                            .POST(HttpRequest.BodyPublishers.ofString(bearerSession
                                    ? "{\"username\":\"scan-user\",\"password\":\"wrong\"}"
                                    : "username=scan-user&password=wrong"))
                            .header("Content-Type", bearerSession ? "application/json" : "application/x-www-form-urlencoded").build(),
                    HttpResponse.BodyHandlers.discarding()).statusCode(),
                    "The fixture must reject incorrect credentials");
        }

        Path passwordFile = Files.writeString(temporaryDirectory.resolve("password"), "fixture-password");
        AuthBootstrapProperties.Profile profile = new AuthBootstrapProperties.Profile();
        profile.setId("client-browser-auth-" + authFlavor + "-QUEUE");
        profile.setKind("browser");
        profile.setAllowedOrigin(targetOrigin);
        profile.setCredentialReference("file:" + passwordFile);
        profile.setLoginUrl(targetOrigin + loginPath);
        profile.setUsername("scan-user");
        profile.setZapUserName("client-browser-user-" + authFlavor + "-QUEUE");
        profile.setLoggedInIndicatorRegex("Signed in as scan-user");
        profile.setLoggedOutIndicatorRegex("Login required");
        AuthBootstrapProperties authProperties = new AuthBootstrapProperties();
        authProperties.setProfiles(List.of(profile));
        // Browser authentication is synchronous; deployments can select this existing API read timeout.
        ClientApi browserAuthApi = ZapDockerTestSupport.clientApi(ZAP, 60000);
        FormLoginAuthBootstrapProvider authProvider = new FormLoginAuthBootstrapProvider(
                new ContextUserService(new ZapEngineContextAccess(browserAuthApi)),
                new CredentialReferenceResolver(), mock(UrlValidationService.class));
        // This stock engine fixture has no companion. Supply only its stable test identity here.
        EngineReportAccess identity = mock(EngineReportAccess.class);
        when(identity.reportContext()).thenReturn(new EngineReportAccess.ReportContext(UUID.randomUUID(), UUID.randomUUID()));
        var registry = new PreparedAuthSessionRegistry(new JdbcTemplate(TestPostgresJobStore.dataSource()),
                new ClientWorkspaceResolver(new ApiKeyProperties()), authProperties, false, "none");
        AuthSessionService authSessions = new AuthSessionService(
                List.of(authProvider), registry, new AuthProfileResolver(authProperties), identity);
        String prepared = authSessions.prepareSession(profile.getId(), verificationUrl);
        String sessionId = prepared.lines().filter(line -> line.startsWith("Session ID: "))
                .map(line -> line.substring("Session ID: ".length())).findFirst().orElseThrow();
        String validated = authSessions.validateSession(sessionId);
        assertTrue(validated.contains("Valid: true"), validated);
        assertTrue(validated.contains("Outcome: authenticated"), validated);
        if (bearerSession) {
            var session = authSessions.getPreparedSession(sessionId);
            ApiResponseSet nativePoll = (ApiResponseSet) browserAuthApi.users.pollAsUser(session.contextId(), session.userId());
            assertEquals("true", nativePoll.getStringValue("pollSuccessful"),
                    "ZAP must replay the browser's bearer token when verifying authentication outside the browser");
            assertTrue(nativePoll.getStringValue("responseHeader").contains(" 200 "));
            assertTrue(nativePoll.getStringValue("responseBody").contains("Signed in as scan-user"));
        }

        PostgresScanJobStore store = TestPostgresJobStore.freshStore();
        var retryPolicy = new ScanJobQueueService.RetryPolicy(1, 0, 0, 1.0);
        ScanJobQueueService queue = launches.guarded(new ScanJobQueueService(
                activeScanService, spiderScanService, mock(AjaxSpiderService.class), clientSpiderService,
                mock(UrlValidationService.class), new ScanLimitProperties(), retryPolicy, retryPolicy,
                false, store, new SingleNodeQueueLeadershipCoordinator()));
        ScanWorkflowService scanWorkflow = new ScanWorkflowService(
                queue, authSessions,
                new ZapEngineAdapter(), new GatewayRecordFactory(), mock(ToolActionAvailability.class),
                TestOperationSupport.ids(), mock(ApiImportReceipts.class));
        try {
            String started = scanWorkflow.startCrawl(targetUrl, "client", null, sessionId);
            String operationId = started.lines().filter(line -> line.startsWith("Operation ID: "))
                    .map(line -> line.substring("Operation ID: ".length())).findFirst().orElseThrow();
            String jobId = store.list().getFirst().getId();
            assertTrue(started.contains("Authenticated Session: " + sessionId));
            String status = scanWorkflow.getOperationStatus(operationId);
            assertTrue(status.contains("Strategy: client"));
            if (jobId != null) {
                var job = store.load(jobId).orElseThrow();
                assertEquals(ScanJobType.CLIENT_SPIDER, job.getType());
                assertEquals(ScanJobStatus.RUNNING, job.getStatus());
                assertEquals(profile.getId() + "-auth", job.getParameters().get("contextName"));
                assertEquals(profile.getZapUserName(), job.getParameters().get("userName"));
                assertTrue(status.contains("Job ID: " + jobId));
                assertTrue(status.contains("ZAP Scan ID: " + job.getZapScanId()));
            }
            await().atMost(Duration.ofSeconds(90)).pollInterval(Duration.ofMillis(500)).untilAsserted(() -> {
                ApiResponseList messages = (ApiResponseList) clientApi.core.messages(
                        targetOrigin + discoveredPath + crawlQuery, "0", "100");
                assertTrue(messages.getItems().stream().map(ApiResponseSet.class::cast).anyMatch(message ->
                                message.getStringValue("requestHeader").contains(discoveredPath + crawlQuery)
                                        && message.getStringValue("requestHeader").contains(expectedAuthHeader)
                                        && message.getStringValue("responseHeader").contains(" 200 ")
                                        && message.getStringValue("responseBody")
                                                .contains("authenticated JavaScript resource")),
                        "Client Spider must fetch this crawl's protected JavaScript resource with its browser user's session");
            });
            String scanId = store.load(jobId).orElseThrow().getZapScanId();
            assertTrue(clientSpiderService.getClientSpiderProgressPercent(scanId) < 100,
                    "The refusal must be exercised while the crawl is running");
            assertStockStopUnavailable(scanWorkflow, store, jobId, operationId);
        } finally {
            queue.shutdownExecutor();
        }

        if (bearerSession) {
            return;
        }

        String unexpectedPrepared = authSessions.prepareSession(profile.getId(), targetOrigin + "/unexpected-response");
        String unexpectedSessionId = unexpectedPrepared.lines().filter(line -> line.startsWith("Session ID: "))
                .map(line -> line.substring("Session ID: ".length())).findFirst().orElseThrow();
        String unexpectedValidation = authSessions.validateSession(unexpectedSessionId);
        assertTrue(unexpectedValidation.contains("Valid: false"), unexpectedValidation);
        assertTrue(unexpectedValidation.contains("Outcome: authentication_unconfirmed"), unexpectedValidation);

        var unexpectedSession = authSessions.getPreparedSession(unexpectedSessionId);
        ApiResponseSet unexpectedPoll = (ApiResponseSet) browserAuthApi.users.pollAsUser(
                unexpectedSession.contextId(), unexpectedSession.userId());
        assertEquals("true", unexpectedPoll.getStringValue("pollSuccessful"),
                "ZAP's native verdict alone accepts a response without either configured indicator");
        assertTrue(unexpectedPoll.getStringValue("responseHeader").contains(" 500 "));
        assertTrue(unexpectedPoll.getStringValue("responseBody").contains("Temporarily unavailable"));
    }

    @Test
    void clientSpiderDurationExpiresWithoutReceivingNewNodes() throws Exception {
        String previousInitialLoadTime = ((ApiResponseElement) clientApi.callApi(
                "clientSpider", "view", "optionInitialLoadTimeInSecs", Map.of())).getValue();
        String previousPageLoadTime = ((ApiResponseElement) clientApi.callApi(
                "clientSpider", "view", "optionPageLoadTimeInSecs", Map.of())).getValue();
        String durationStatistic = "stats.client.spider.event.max.time";
        String scanId = null;
        try {
            // Client 0.33 schedules the deadline independently of new-node events. A finite,
            // blank page with a longer initial wait must expire before that wait finishes.
            clientApi.callApi("clientSpider", "action", "setOptionInitialLoadTimeInSecs", Map.of("Integer", "120"));
            clientApi.callApi("clientSpider", "action", "setOptionPageLoadTimeInSecs", Map.of("Integer", "120"));
            clientApi.stats.clearStats(durationStatistic);
            scanId = clientSpiderService.startClientSpiderJob("http://direct-scan-target/client-idle.html", 1,
                    null, null, NativeScanLaunch.UNTRACKED);
            String scanToExpire = scanId;
            await().atMost(Duration.ofSeconds(100)).pollInterval(Duration.ofSeconds(1))
                    .until(() -> clientSpiderService.getClientSpiderProgressPercent(scanToExpire) == 100);
            ApiResponseSet statistics = (ApiResponseSet) clientApi.stats.stats(durationStatistic);
            String expirations = statistics.getStringValue(durationStatistic);
            assertTrue(expirations != null && Long.parseLong(expirations) > 0,
                    "The idle crawl must finish because ZAP enforced its duration, without new-node activity");
        } finally {
            try {
                if (scanId != null) {
                    clientSpiderService.stopClientSpiderJob(scanId);
                }
            } finally {
                clientApi.callApi("clientSpider", "action", "setOptionInitialLoadTimeInSecs",
                        Map.of("Integer", previousInitialLoadTime));
                clientApi.callApi("clientSpider", "action", "setOptionPageLoadTimeInSecs",
                        Map.of("Integer", previousPageLoadTime));
            }
        }
    }

    @Test
    void clientSpiderDurationExpiresWithoutChangingAnotherScansLimit() throws Exception {
        String previousPageLoadTime = ((ApiResponseElement) clientApi.callApi(
                "clientSpider", "view", "optionPageLoadTimeInSecs", Map.of())).getValue();
        String durationStatistic = "stats.client.spider.event.max.time";
        String limitedScanId = null;
        String unlimitedScanId = null;
        try {
            clientApi.callApi("clientSpider", "action", "setOptionPageLoadTimeInSecs", Map.of("Integer", "2"));
            clientApi.stats.clearStats(durationStatistic);

            limitedScanId = clientSpiderService.startClientSpiderJob(
                    "http://direct-scan-target/client-duration.html?crawl=limited", 0, null, null, NativeScanLaunch.UNTRACKED);

            ScanLimitProperties unlimitedProperties = new ScanLimitProperties();
            unlimitedProperties.setMaxSpiderScanDurationInMins(0);
            ClientSpiderService unlimitedService = new ClientSpiderService(
                    new ZapEngineScanExecution(clientApi), mock(UrlValidationService.class), unlimitedProperties);
            unlimitedScanId = unlimitedService.startClientSpiderJob(
                    "http://direct-scan-target/client-duration.html?crawl=unlimited", 0, null, null, NativeScanLaunch.UNTRACKED);

            String scanToExpire = limitedScanId;
            await().atMost(Duration.ofSeconds(100)).pollInterval(Duration.ofSeconds(1))
                    .until(() -> clientSpiderService.getClientSpiderProgressPercent(scanToExpire) == 100);

            ApiResponseSet statistics = (ApiResponseSet) clientApi.stats.stats(durationStatistic);
            String expirations = statistics.getStringValue(durationStatistic);
            assertTrue(expirations != null && Long.parseLong(expirations) > 0,
                    "The limited crawl must finish because ZAP enforced its duration, not because the fixture ended");
            assertTrue(unlimitedService.getClientSpiderProgressPercent(unlimitedScanId) < 100,
                    "A subsequent unlimited crawl must stay running without removing the first scan's saved limit");
        } finally {
            if (limitedScanId != null) {
                clientSpiderService.stopClientSpiderJob(limitedScanId);
            }
            if (unlimitedScanId != null) {
                clientSpiderService.stopClientSpiderJob(unlimitedScanId);
            }
            clientApi.callApi("clientSpider", "action", "setOptionPageLoadTimeInSecs",
                    Map.of("Integer", previousPageLoadTime));
        }
    }

    @Test
    void spiderAndActiveScanJobsRetainNativeProgressAndStopSupport() throws Exception {
        String spiderScanId = spiderScanService.startSpiderScanJob("http://direct-scan-target/", NativeScanLaunch.UNTRACKED);
        assertTrue(spiderScanService.getSpiderScanProgressPercent(spiderScanId) >= 0);

        clientApi.core.accessUrl("http://direct-scan-target/", "true");
        String activeScanId = activeScanService.startActiveScanJob("http://direct-scan-target/", "true", null, NativeScanLaunch.UNTRACKED);
        assertTrue(activeScanService.getActiveScanProgressPercent(activeScanId) >= 0);

        activeScanService.stopActiveScanJob(activeScanId);
        spiderScanService.stopSpiderScanJob(spiderScanId);
    }
}
