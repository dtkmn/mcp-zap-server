package mcp.server.zap.core.gateway;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import mcp.server.zap.core.configuration.AddonMaintenanceProperties;
import mcp.server.zap.core.exception.ZapApiException;
import mcp.server.zap.core.model.ScanJob.AcceptanceOrigin;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.zaproxy.clientapi.core.ApiResponse;
import org.zaproxy.clientapi.core.ApiResponseElement;
import org.zaproxy.clientapi.core.ClientApi;
import org.zaproxy.clientapi.core.ClientApiException;

import java.io.IOException;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.InputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.net.URLDecoder;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class TimeoutZapClientApiTest {
    private HttpServer server;
    private ExecutorService executor;
    private ClientApi client;
    private final CountDownLatch releaseResponse = new CountDownLatch(1);

    private void serve(String path, HttpHandler handler) throws IOException {
        if (server == null) {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            executor = Executors.newVirtualThreadPerTaskExecutor();
            server.setExecutor(executor);
            server.start();
            client = new TimeoutZapClientApi("127.0.0.1", server.getAddress().getPort(), "test-key", 500, 200);
        }
        server.createContext(path, handler);
    }

    @AfterEach
    void tearDown() {
        releaseResponse.countDown();
        if (server != null) server.stop(0);
        if (executor != null) executor.shutdownNow();
    }

    @Test
    void generatedEndpointsPreserveProxyRoutingKeyAndEncodedParameters() throws Exception {
        AtomicReference<Map<String, String>> received = new AtomicReference<>();
        serve("/xml/core/action/accessUrl/", exchange -> {
            received.set(Map.of("key", exchange.getRequestHeaders().getFirst("X-ZAP-API-Key"),
                    "host", exchange.getRequestHeaders().getFirst("Host"),
                    "method", exchange.getRequestMethod(), "query", exchange.getRequestURI().getRawQuery()));
            respond(exchange, 200, "<Result>OK</Result>");
        });
        String target = "http://example.test/a?q=spaces + &unicode=你好";
        ApiResponseElement result = (ApiResponseElement) client.core.accessUrl(target, "true");

        assertEquals("OK", result.getValue());
        assertEquals("test-key", received.get().get("key"));
        assertEquals("zap", received.get().get("host"));
        assertEquals("GET", received.get().get("method"));
        assertEquals(Map.of("url", target, "followRedirects", "true"), decode(received.get().get("query")));
    }

    @ParameterizedTest
    @CsvSource({
            "spider, does_not_exist, scanId, true",
            "ascan, does_not_exist, , true",
            "clientSpider, illegal_parameter, scanId, true",
            "clientSpider, illegal_parameter, , true",
            "clientSpider, illegal_parameter, otherParam, false",
            "clientSpider, does_not_exist, scanId, false",
            "spider, illegal_parameter, scanId, false",
            "ascan, does_not_exist, policyName, false",
            "ascan, bad_api_key, , false"
    })
    void classifiesOnlyMissingIdsFromTheMatchingStatusEndpoint(
            String component, String code, String detail, boolean missing) throws IOException {
        AtomicReference<String> query = new AtomicReference<>();
        serve("/xml/" + component + "/view/status/", exchange -> {
            query.set(exchange.getRequestURI().getRawQuery());
            String detailAttribute = detail == null ? "" : " detail=\"" + detail + "\"";
            respond(exchange, 400, "<Result type=\"exception\" code=\"" + code + "\"" + detailAttribute
                    + ">Status lookup failed</Result>");
        });
        ZapEngineScanExecution engine = new ZapEngineScanExecution(client);
        String id = "7";
        Executable poll = switch (component) {
            case "spider" -> () -> engine.readSpiderProgressPercent(id);
            case "ascan" -> () -> engine.readActiveScanProgressPercent(id);
            case "clientSpider" -> () -> engine.readClientSpiderProgressPercent(id);
            default -> throw new AssertionError(component);
        };

        if (missing) {
            assertEquals(id, assertThrowsExactly(ScanTrackingLostException.class, poll).scanId());
        } else {
            assertThrowsExactly(ZapApiException.class, poll);
        }
        assertEquals(Map.of("scanId", id), decode(query.get()));
    }

    @ParameterizedTest
    @MethodSource("scanStartFailures")
    void generatedScanStartsDoNotReplayAfterTheCompleteRequestLosesItsResponse(ScanStart endpoint, LostReply reply) throws Exception {
        try (LostResponseServer lost = new LostResponseServer(reply)) {
            ClientApi scanClient = new TimeoutZapClientApi("127.0.0.1", lost.port(), "test-key", 500, 200);

            ClientApiException error = assertTimeoutPreemptively(Duration.ofSeconds(3),
                    () -> assertThrows(ClientApiException.class, () -> endpoint.start(scanClient)));

            if (reply == LostReply.TIMEOUT_HEADERS || reply == LostReply.TIMEOUT_BODY) {
                assertInstanceOf(SocketTimeoutException.class, error.getCause());
            }
            assertEquals(1, lost.requests.get(), "A possibly accepted scan START must not be sent again");
            assertEquals(1, lost.accepted.get(), "A replay must not hide behind a stalled response handler");
            assertNull(lost.failure.get());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"openapi-file", "openapi-url", "graphql-file", "graphql-url", "soap-file", "soap-url"})
    void generatedImportsMustNotReplayWhenTheAcknowledgementIsLost(String endpoint) throws Exception {
        try (LostResponseServer lost = new LostResponseServer(LostReply.EOF)) {
            var api = new TimeoutZapClientApi("127.0.0.1", lost.port(), "test-key", 500, 500);
            String url = "https://definition.invalid/";
            Executable send = switch (endpoint) {
                case "openapi-file" -> () -> api.openapi.importFile("fixture", null);
                case "openapi-url" -> () -> api.openapi.importUrl(url, null);
                case "graphql-file" -> () -> api.graphql.importFile(url, "fixture");
                case "graphql-url" -> () -> api.graphql.importUrl(url, url);
                case "soap-file" -> () -> api.soap.importFile("fixture");
                case "soap-url" -> () -> api.soap.importUrl(url);
                default -> throw new AssertionError(endpoint);
            };
            assertThrows(ClientApiException.class, send);
            assertEquals(1, lost.requests.get(), "One receipt must not represent a replayed import");
            assertEquals(1, lost.accepted.get());
            assertNull(lost.failure.get());
        }
    }

    static Stream<Arguments> scanStartFailures() {
        // Every route must reject a replay. After routing, all XML starts share one transport per verb.
        return Arrays.stream(ScanStart.values()).flatMap(endpoint -> Arrays.stream(LostReply.values())
                .filter(reply -> reply == LostReply.EOF || endpoint == ScanStart.ACTIVE
                        || endpoint == ScanStart.COMPANION_CRAWL)
                .map(reply -> Arguments.of(endpoint, reply)));
    }

    @ParameterizedTest
    @EnumSource(ScanStart.class)
    void generatedScanStartsKeepSuccessfulXmlReplies(ScanStart endpoint) throws Exception {
        AtomicInteger requests = new AtomicInteger();
        AtomicReference<String> method = new AtomicReference<>();
        String value = endpoint == ScanStart.AJAX_SPIDER || endpoint == ScanStart.AJAX_SPIDER_AS_USER ? "OK" : "123";
        serve("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            requests.incrementAndGet();
            method.set(exchange.getRequestMethod());
            respond(exchange, 200, "<Result>" + value + "</Result>");
        });

        ApiResponseElement result = (ApiResponseElement) endpoint.start(client);

        assertEquals(endpoint == ScanStart.COMPANION_CRAWL ? "POST" : "GET", method.get());
        assertEquals(value, result.getValue());
        assertEquals(1, requests.get());
    }

    @ParameterizedTest
    @ValueSource(strings = {"spider", "clientSpider", "ajaxSpider"})
    void companionCrawlAcknowledgementPreservesItsOriginThroughTheXmlTransport(String component) throws Exception {
        UUID instance = UUID.randomUUID();
        UUID session = UUID.randomUUID();
        AtomicReference<Map<String, String>> received = new AtomicReference<>();
        AtomicReference<String> method = new AtomicReference<>();
        AtomicReference<String> apiKey = new AtomicReference<>();
        AtomicInteger requests = new AtomicInteger();
        boolean ajax = "ajaxSpider".equals(component);
        serve("/xml/mcpzap/action/crawlStart/", exchange -> {
            requests.incrementAndGet();
            method.set(exchange.getRequestMethod());
            apiKey.set(exchange.getRequestHeaders().getFirst("X-ZAP-API-Key"));
            received.set(decode(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            respond(exchange, 200, "<crawlStart type=\"set\"><instanceId>" + instance
                    + "</instanceId><sessionId>" + session + "</sessionId><result>"
                    + (ajax ? "OK" : "7") + "</result>"
                    + (ajax ? "" : "<scanId>7</scanId>") + "</crawlStart>");
        });
        AtomicInteger intents = new AtomicInteger();
        AtomicReference<AcceptanceOrigin> acceptedOrigin = new AtomicReference<>();
        NativeScanLaunch launch = new NativeScanLaunch() {
            @Override public void beforeDispatch() { intents.incrementAndGet(); }
            @Override public void accepted(String scanId) { fail("Origin must remain attached to the acknowledgement"); }
            @Override public void accepted(String scanId, AcceptanceOrigin origin) { acceptedOrigin.set(origin); }
        };
        String target = "http://fixture.invalid/a?q=spaces + &unicode=你好";

        var acknowledgement = CrawlStartAcknowledgement.start(ZapInstanceRouter.single(client).selectClientForStart(launch),
                component, "scan", Map.of("url", target),
                launch, () -> { throw new AssertionError("A successful companion reply must not start again"); });
        acknowledgement.accepted(launch, ajax ? "ajax-spider:local" : "7");

        assertEquals("POST", method.get());
        assertEquals("test-key", apiKey.get());
        assertEquals(Map.of("component", component, "action", "scan", "url", target), received.get());
        assertEquals(1, requests.get());
        assertEquals(1, intents.get());
        assertEquals(new AcceptanceOrigin(instance, session), acceptedOrigin.get());
    }

    @Test
    void generatedScanStartPreservesGetKeyAndEncodedParameters() throws Exception {
        AtomicReference<Map<String, String>> received = new AtomicReference<>();
        serve("/", exchange -> {
            received.set(Map.of("key", exchange.getRequestHeaders().getFirst("X-ZAP-API-Key"),
                    "host", exchange.getRequestHeaders().getFirst("Host"),
                    "method", exchange.getRequestMethod(), "query", exchange.getRequestURI().getRawQuery()));
            respond(exchange, 200, "<Result>123</Result>");
        });
        String target = "http://fixture.invalid/a?q=spaces + &unicode=你好";

        assertEquals("123", ((ApiResponseElement) client.ascan.scan(target, "true", "false", "policy + café", null, null)).getValue());

        assertEquals("GET", received.get().get("method"));
        assertEquals("test-key", received.get().get("key"));
        assertEquals("zap", received.get().get("host"));
        assertEquals(target, decode(received.get().get("query")).get("url"));
        assertEquals("policy + café", decode(received.get().get("query")).get("scanPolicyName"));
    }

    @ParameterizedTest
    @CsvSource({"302,false", "307,false", "308,false", "401,false", "407,false", "307,true"})
    void singleAttemptActionsDoNotFollowRedirectsOrAuthenticationChallenges(int status, boolean stop) throws Exception {
        AtomicInteger requests = new AtomicInteger();
        serve("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            requests.incrementAndGet();
            if (status < 400) exchange.getResponseHeaders().set("Location", "http://zap/xml/ascan/action/scan/");
            if (status == 401) exchange.getResponseHeaders().set("WWW-Authenticate", "Basic realm=\"fixture\"");
            if (status == 407) exchange.getResponseHeaders().set("Proxy-Authenticate", "Basic realm=\"fixture\"");
            respond(exchange, status, status < 400 ? "<Result>123</Result>"
                    : "<Result type=\"exception\" code=\"bad_api_key\" detail=\"challenge\">Authentication required</Result>");
        });

        ClientApiException failure = assertThrows(ClientApiException.class, () -> {
            if (stop) client.callApi("POST", "mcpzap", "action", "crawlStop", Map.of());
            else ScanStart.ACTIVE.start(client);
        });

        if (status < 400) assertInstanceOf(IOException.class, failure.getCause());
        else assertEquals("bad_api_key", failure.getCode());
        assertEquals(1, requests.get());
    }

    @Test
    void lostStopAcknowledgementDoesNotReplayTheRequest() throws Exception {
        try (LostResponseServer lost = new LostResponseServer(LostReply.EOF)) {
            ClientApi api = new TimeoutZapClientApi("127.0.0.1", lost.port(), "test-key", 500, 200);
            assertThrows(ClientApiException.class, () -> api.callApi("POST", "mcpzap", "action", "crawlStop", Map.of()));
            assertEquals(1, lost.requests.get());
            assertEquals(1, lost.accepted.get());
            assertNull(lost.failure.get());
        }
    }

    @Test
    void slowStopReplyCannotKeepTheReceiptLockIndefinitely() throws IOException {
        AtomicInteger requests = new AtomicInteger();
        serve("/", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                requests.incrementAndGet();
                exchange.sendResponseHeaders(200, 0);
                for (int i = 0; i < 70 && !releaseResponse.await(100, TimeUnit.MILLISECONDS); i++) {
                    exchange.getResponseBody().write(' ');
                    exchange.getResponseBody().flush();
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        });
        var api = new TimeoutZapClientApi("127.0.0.1", server.getAddress().getPort(), "test-key", 5000, 10000);
        assertTimeoutPreemptively(Duration.ofSeconds(5), () ->
                assertThrows(ClientApiException.class, () -> api.callApi("POST", "mcpzap", "action", "crawlStop", Map.of())));
        assertEquals(1, requests.get());
    }

    @ParameterizedTest
    @ValueSource(strings = {"true", "false", "unknown"})
    void onlyUncertainStopDeliveryQuarantinesMaintenanceActions(String reply, @TempDir Path directory) throws Exception {
        var origin = new AcceptanceOrigin(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        var params = new AtomicReference<Map<String, String>>();
        boolean unknown = "unknown".equals(reply);
        serve("/xml/mcpzap/action/reportContext/", exchange -> respond(exchange, 200,
                "<reportContext type=\"set\"><instanceId>" + origin.instanceId() + "</instanceId><sessionId>"
                        + origin.sessionId() + "</sessionId></reportContext>"));
        serve("/xml/mcpzap/action/crawlStop/", exchange -> {
            params.set(decode(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            respond(exchange, unknown ? 500 : 200, unknown
                    ? "<Result type=\"exception\" code=\"bad_state\">Unknown</Result>"
                    : "<crawlStop>" + reply + "</crawlStop>");
        });
        var gate = maintenanceGate(directory);
        var api = new TimeoutZapClientApi("127.0.0.1", server.getAddress().getPort(), "test-key", 500, 1000, gate);
        var stop = new ZapEngineScanExecution(api).prepareObservedCrawlStop("spider", "7", origin);
        if ("true".equals(reply)) stop.run();
        else assertThrows(ZapApiException.class, stop::run);
        assertEquals(Map.of("instanceId", origin.instanceId().toString(), "sessionId", origin.sessionId().toString(),
                "observationRunId", origin.observationRunId().toString(), "component", "spider", "scanId", "7"), params.get());
        assertEquals(unknown, gate.isQuarantined());
        if (unknown) assertThrows(ClientApiException.class, () -> ZapInstanceRouter.readContext(api));
        else assertEquals(origin.sessionId(), ZapInstanceRouter.readContext(api).sessionId());
    }

    @ParameterizedTest
    @CsvSource({"xml,GET", "xml,POST", "JSON,GET", "other,GET", "other,POST"})
    void everyScanStartResponseEntryPointUsesTheNoReplayTransport(String format, String method) throws Exception {
        try (LostResponseServer lost = new LostResponseServer(LostReply.EOF)) {
            ClientApi scanClient = new TimeoutZapClientApi("127.0.0.1", lost.port(), "test-key", 500, 200);
            Map<String, String> params = Map.of("url", "http://fixture.invalid");
            Executable start = switch (format) {
                case "xml" -> () -> scanClient.callApi(method, "ascan", "action", "scan", params);
                case "JSON" -> () -> scanClient.callApiJson("ascan", "action", "scan", params);
                case "other" -> () -> scanClient.callApiOther(method, "ascan", "action", "scan", params);
                default -> fail("Unknown response format");
            };
            assertThrows(ClientApiException.class, start);
            assertEquals(1, lost.requests.get());
            assertNull(lost.failure.get());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void emptyScanStartPostParametersAreNotReplayed(boolean nullParameters) throws Exception {
        try (LostResponseServer lost = new LostResponseServer(LostReply.EOF)) {
            ClientApi scanClient = new TimeoutZapClientApi("127.0.0.1", lost.port(), null, 500, 200);
            assertThrows(ClientApiException.class,
                    () -> scanClient.callApi("POST", "ajaxSpider", "action", "scan", nullParameters ? null : Map.of()));
            assertEquals(1, lost.requests.get());
            assertNull(lost.failure.get());
        }
    }

    @Test
    void scanStartPostPreservesFormEncodingKeyAndErrorCodes() throws Exception {
        AtomicReference<Map<String, String>> received = new AtomicReference<>();
        AtomicReference<String> body = new AtomicReference<>();
        serve("/", exchange -> {
            received.set(Map.of("key", exchange.getRequestHeaders().getFirst("X-ZAP-API-Key"),
                    "method", exchange.getRequestMethod(), "contentType", exchange.getRequestHeaders().getFirst("Content-Type")));
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(exchange, 400, "<Result type=\"exception\" code=\"scan_in_progress\" detail=\"busy\">Scan running</Result>");
        });
        Map<String, String> params = new LinkedHashMap<>();
        params.put("url", "http://fixture.invalid/a?q=+ &unicode=你好");
        params.put("optional", null);

        ClientApiException error = assertThrows(ClientApiException.class,
                () -> client.callApi("POST", "spider", "action", "scan", params));

        assertEquals("POST", received.get().get("method"));
        assertEquals("test-key", received.get().get("key"));
        assertEquals("application/x-www-form-urlencoded", received.get().get("contentType"));
        assertEquals(Map.of("url", params.get("url"), "optional", ""), decode(body.get()));
        assertEquals("scan_in_progress", error.getCode());
        assertEquals("busy", error.getDetail());
    }

    @ParameterizedTest
    @CsvSource({"automation,action,runPlan", "openapi,action,importUrl", "reports,action,generate",
            "autoupdate,action,installAddon", "ascan,action,stop", "spider,action,stop", "ajaxSpider,action,stop",
            "clientSpider,action,stop", "ascan,view,status", "clientSpider,action,scanAsUser", "unrelated,action,scan"})
    void otherOperationsKeepTheirGetParameters(String component, String type, String method) throws Exception {
        AtomicReference<String> receivedMethod = new AtomicReference<>();
        AtomicReference<String> query = new AtomicReference<>();
        serve("/", exchange -> {
            receivedMethod.set(exchange.getRequestMethod());
            query.set(exchange.getRequestURI().getRawQuery());
            respond(exchange, 200, "<Result>OK</Result>");
        });

        assertEquals("OK", ((ApiResponseElement) client.callApi(component, type, method, Map.of("value", "a+b & café"))).getValue());
        assertEquals("GET", receivedMethod.get());
        assertEquals(Map.of("value", "a+b & café"), decode(query.get()));
    }

    @Test
    void maintenanceGateCoversGeneratedXmlPostOtherAndJsonActionsBeforeHttpDispatch(@TempDir Path directory) throws Exception {
        AtomicInteger httpRequests = new AtomicInteger();
        serve("/", exchange -> {
            httpRequests.incrementAndGet();
            respond(exchange, 200, "<Result>OK</Result>");
        });
        var gate = maintenanceGate(directory);
        ClientApi guarded = new TimeoutZapClientApi("127.0.0.1", server.getAddress().getPort(), "test-key", 500, 200, gate);
        gate.withMaintenance(() -> {
            var attempts = executor.submit(() -> {
                assertThrows(EngineBusyException.class, () -> guarded.core.accessUrl("http://fixture.invalid", "true"));
                assertThrows(EngineBusyException.class, () -> guarded.callApi("POST", "openapi", "action", "importFile", Map.of()));
                assertThrows(EngineBusyException.class, () -> guarded.callApi("POST", "mcpzap", "action", "crawlStop", Map.of()));
                assertThrows(EngineBusyException.class, () -> guarded.callApiOther("reports", "action", "generate", Map.of()));
                assertThrows(EngineBusyException.class, () -> guarded.callApiJson("authentication", "action", "test", Map.of()));
            });
            assertDoesNotThrow(() -> attempts.get(5, TimeUnit.SECONDS));
            return null;
        });
        assertEquals(0, httpRequests.get());
    }

    @Test
    void generatedScanBusyResponseRemainsRetriableWithMaintenanceEnabled(@TempDir Path directory) throws Exception {
        serve("/xml/spider/action/scan/", exchange -> respond(exchange, 400,
                "<Result type=\"exception\" code=\"scan_in_progress\" detail=\"busy\">Scan running</Result>"));
        serve("/xml/core/action/accessUrl/", exchange -> respond(exchange, 200, "<Result>OK</Result>"));
        var gate = maintenanceGate(directory);
        ClientApi guarded = new TimeoutZapClientApi("127.0.0.1", server.getAddress().getPort(), "test-key", 500, 200, gate);
        ClientApiException failure = assertThrows(ClientApiException.class,
                () -> guarded.spider.scan("http://fixture.invalid", "1", "true", "", "false"));
        assertEquals("scan_in_progress", failure.getCode());
        assertFalse(gate.isQuarantined());
        assertEquals("OK", ((ApiResponseElement) guarded.core.accessUrl("http://fixture.invalid", "true")).getValue());
    }

    @Test
    void postRequestsKeepFormBodyAndXmlErrorCodes() throws Exception {
        AtomicReference<String> body = new AtomicReference<>();
        AtomicReference<String> method = new AtomicReference<>();
        AtomicReference<String> contentType = new AtomicReference<>();
        serve("/", exchange -> {
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            method.set(exchange.getRequestMethod());
            contentType.set(exchange.getRequestHeaders().getFirst("Content-Type"));
            respond(exchange, 400, "<Result type=\"exception\" code=\"scan_in_progress\" detail=\"busy\">Scan running</Result>");
        });
        Map<String, String> params = new LinkedHashMap<>();
        params.put("contents", "a+b & café\nsecond line");
        params.put("optional", null);

        ClientApiException error = assertThrows(ClientApiException.class,
                () -> client.callApi("POST", "automation", "action", "runPlan", params));

        assertEquals("POST", method.get());
        assertEquals("application/x-www-form-urlencoded", contentType.get());
        assertEquals(Map.of("contents", params.get("contents"), "optional", ""), decode(body.get()));
        assertEquals("scan_in_progress", error.getCode());
        assertEquals("busy", error.getDetail());
        assertEquals("Scan running", error.getMessage());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void emptyPostRequestsSendFormContentTypeAndZeroContentLength(boolean nullParameters) throws Exception {
        AtomicReference<Map<String, String>> received = new AtomicReference<>();
        AtomicReference<String> body = new AtomicReference<>();
        serve("/xml/mcpzap/action/reportSession/", exchange -> {
            received.set(Map.of(
                    "method", exchange.getRequestMethod(),
                    "contentType", String.valueOf(exchange.getRequestHeaders().getFirst("Content-Type")),
                    "contentLength", String.valueOf(exchange.getRequestHeaders().getFirst("Content-Length"))));
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(exchange, 200, "<reportSession>session-123</reportSession>");
        });

        ApiResponseElement result = (ApiResponseElement) client.callApi(
                "POST", "mcpzap", "action", "reportSession", nullParameters ? null : Map.of());

        assertEquals("reportSession", result.getName());
        assertEquals("session-123", result.getValue());
        assertEquals("POST", received.get().get("method"));
        assertEquals("application/x-www-form-urlencoded", received.get().get("contentType"));
        assertEquals("0", received.get().get("contentLength"));
        assertEquals("", body.get());
    }

    @Test
    void otherAndJsonResponsesRetainTheirBytes() throws Exception {
        byte[] report = {0, 1, 2, (byte) 255};
        serve("/other/", exchange -> {
            exchange.sendResponseHeaders(200, report.length);
            try (var output = exchange.getResponseBody()) {
                output.write(report);
            }
        });
        serve("/JSON/", exchange -> respond(exchange, 200, "{\"name\":\"café\"}"));

        assertArrayEquals(report, client.callApiOther("core", "other", "report", null));
        assertEquals("{\"name\":\"café\"}", client.callApiJson("core", "view", "version", Map.of()));
    }

    @ParameterizedTest
    @CsvSource({"xml,false", "xml,true", "other,false", "other,true", "JSON,false", "JSON,true"})
    void stalledHeadersAndBodiesTimeOutWithoutRetrying(String format, boolean sendPartialBody) throws IOException {
        AtomicInteger requests = new AtomicInteger();
        CountDownLatch requestReceived = new CountDownLatch(1);
        serve("/", exchange -> {
            requests.incrementAndGet();
            requestReceived.countDown();
            try (exchange) {
                if (sendPartialBody) {
                    exchange.sendResponseHeaders(200, 100);
                    exchange.getResponseBody().write('<');
                    exchange.getResponseBody().flush();
                }
                try {
                    releaseResponse.await(3, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        });

        ClientApiException error = assertTimeoutPreemptively(Duration.ofSeconds(2),
                () -> assertThrows(ClientApiException.class, () -> {
                    switch (format) {
                        case "xml" -> client.core.version();
                        case "other" -> client.callApiOther("core", "other", "report", null);
                        case "JSON" -> client.callApiJson("core", "view", "version", null);
                        default -> fail("Unknown response format");
                    }
                }));

        assertEquals(0, requestReceived.getCount());
        assertInstanceOf(SocketTimeoutException.class, error.getCause());
        assertEquals(1, requests.get());
        assertEquals(1, releaseResponse.getCount(), "Request returned while the server still withheld data");
    }

    @Test
    void rejectsXmlExternalEntities() throws IOException {
        serve("/", exchange -> respond(exchange, 200,
                "<!DOCTYPE version [<!ENTITY xxe SYSTEM 'http://127.0.0.1/forbidden'>]><version>&xxe;</version>"));

        ClientApiException error = assertThrows(ClientApiException.class, () -> client.core.version());

        assertTrue(error.getCause().getMessage().contains("DOCTYPE"));
    }

    private static EngineMaintenanceGate maintenanceGate(Path directory) {
        var properties = new AddonMaintenanceProperties();
        properties.setUpdatesEnabled(true);
        properties.setStateDirectory(directory.toString());
        return new EngineMaintenanceGate(properties);
    }

    private static Map<String, String> decode(String encoded) {
        Map<String, String> params = new LinkedHashMap<>();
        for (String pair : encoded.split("&")) {
            String[] parts = pair.split("=", 2);
            params.put(URLDecoder.decode(parts[0], StandardCharsets.UTF_8),
                    URLDecoder.decode(parts[1], StandardCharsets.UTF_8));
        }
        return params;
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        try (var output = exchange.getResponseBody()) {
            output.write(bytes);
        }
    }

    private enum ScanStart {
        COMPANION_CRAWL {
            @Override ApiResponse start(ClientApi api) throws ClientApiException {
                return api.callApi("POST", "mcpzap", "action", "crawlStart",
                        Map.of("component", "ajaxSpider", "action", "scan", "url", "http://fixture.invalid"));
            }
        },
        ACTIVE {
            @Override ApiResponse start(ClientApi api) throws ClientApiException {
                return api.ascan.scan("http://fixture.invalid", "true", "false", "", null, null);
            }
        },
        ACTIVE_AS_USER {
            @Override ApiResponse start(ClientApi api) throws ClientApiException {
                return api.ascan.scanAsUser("http://fixture.invalid", "1", "2", "true", "", null, null);
            }
        },
        HTTP_SPIDER {
            @Override ApiResponse start(ClientApi api) throws ClientApiException {
                return api.spider.scan("http://fixture.invalid", "1", "true", "", "false");
            }
        },
        HTTP_SPIDER_AS_USER {
            @Override ApiResponse start(ClientApi api) throws ClientApiException {
                return api.spider.scanAsUser("1", "2", "http://fixture.invalid", "1", "true", "false");
            }
        },
        AJAX_SPIDER {
            @Override ApiResponse start(ClientApi api) throws ClientApiException {
                return api.ajaxSpider.scan("http://fixture.invalid", "false", "", "false");
            }
        },
        AJAX_SPIDER_AS_USER {
            @Override ApiResponse start(ClientApi api) throws ClientApiException {
                return api.ajaxSpider.scanAsUser("fixture-context", "fixture-user", "http://fixture.invalid", "false");
            }
        },
        CLIENT_SPIDER {
            @Override ApiResponse start(ClientApi api) throws ClientApiException {
                return api.clientSpider.scan("firefox-headless", "http://fixture.invalid", null, null, null, "1", null, "1", null);
            }
        };

        abstract ApiResponse start(ClientApi api) throws ClientApiException;
    }

    private enum LostReply { EOF, RESET, MALFORMED_HEADERS, MALFORMED_XML, TRUNCATED_BODY, TIMEOUT_HEADERS, TIMEOUT_BODY }

    /** Reads the complete request before dropping its response, and keeps accepting to detect a replay. */
    private static final class LostResponseServer implements AutoCloseable {
        private final ServerSocket listener = new ServerSocket();
        private final ExecutorService acceptor = Executors.newSingleThreadExecutor();
        private final ExecutorService handlers = Executors.newFixedThreadPool(4, Thread.ofVirtual().factory());
        private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
        private final AtomicInteger accepted = new AtomicInteger();
        private final AtomicInteger requests = new AtomicInteger();
        private final AtomicReference<Throwable> failure = new AtomicReference<>();
        private final CountDownLatch release = new CountDownLatch(1);
        private volatile boolean closed;

        LostResponseServer(LostReply reply) throws IOException {
            listener.bind(new InetSocketAddress("127.0.0.1", 0));
            acceptor.submit(() -> {
                while (!closed) {
                    try {
                        Socket socket = listener.accept();
                        if (accepted.incrementAndGet() > 8) {
                            socket.close();
                            throw new IOException("Too many fixture connections");
                        }
                        sockets.add(socket);
                        handlers.submit(() -> handle(socket, reply));
                    } catch (SocketException e) {
                        if (!closed) failure.compareAndSet(null, e);
                    } catch (Exception e) {
                        if (!closed) failure.compareAndSet(null, e);
                    }
                }
            });
        }

        private void handle(Socket socket, LostReply reply) {
            try (socket) {
                socket.setSoTimeout(1000);
                InputStream input = socket.getInputStream();
                String headers = readHeaders(input);
                int contentLength = 0;
                for (String line : headers.split("\\r\\n")) {
                    if (line.regionMatches(true, 0, "Content-Length:", 0, 15)) {
                        contentLength = Integer.parseInt(line.substring(15).trim());
                    }
                }
                if (contentLength < 0 || contentLength > 65536) throw new IOException("Oversized fixture request body");
                if (input.readNBytes(contentLength).length != contentLength) {
                    throw new EOFException("Incomplete request body");
                }
                requests.incrementAndGet();
                switch (reply) {
                    case EOF -> { }
                    case RESET -> socket.setSoLinger(true, 0);
                    case MALFORMED_HEADERS -> socket.getOutputStream().write("invalid HTTP response\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                    case MALFORMED_XML -> socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 6\r\nConnection: close\r\n\r\n<scan>".getBytes(StandardCharsets.US_ASCII));
                    case TRUNCATED_BODY -> socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 100\r\nConnection: close\r\n\r\n<scan>".getBytes(StandardCharsets.US_ASCII));
                    case TIMEOUT_HEADERS -> release.await(2, TimeUnit.SECONDS);
                    case TIMEOUT_BODY -> {
                        socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 100\r\nConnection: close\r\n\r\n<".getBytes(StandardCharsets.US_ASCII));
                        socket.getOutputStream().flush();
                        release.await(2, TimeUnit.SECONDS);
                    }
                }
            } catch (Exception e) {
                if (!closed) failure.compareAndSet(null, e);
            } finally {
                sockets.remove(socket);
            }
        }

        int port() { return listener.getLocalPort(); }

        private static String readHeaders(InputStream input) throws IOException {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            int matched = 0;
            byte[] end = {'\r', '\n', '\r', '\n'};
            while (matched < end.length) {
                int next = input.read();
                if (next < 0) throw new EOFException("Incomplete request headers");
                if (bytes.size() >= 16384) throw new IOException("Oversized fixture request");
                bytes.write(next);
                matched = next == end[matched] ? matched + 1 : next == '\r' ? 1 : 0;
            }
            return bytes.toString(StandardCharsets.ISO_8859_1);
        }

        @Override public void close() throws IOException {
            closed = true;
            release.countDown();
            try {
                listener.close();
                for (Socket socket : sockets) socket.close();
            } finally {
                acceptor.shutdownNow();
                handlers.shutdownNow();
                try {
                    assertTrue(acceptor.awaitTermination(2, TimeUnit.SECONDS));
                    assertTrue(handlers.awaitTermination(2, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException(e);
                }
            }
        }
    }
}
