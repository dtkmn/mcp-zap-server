package mcp.server.zap.core.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import mcp.server.zap.core.configuration.AddonMaintenanceProperties;
import mcp.server.zap.core.configuration.ScanLimitProperties;
import mcp.server.zap.core.configuration.ZapInitializationProperties;
import mcp.server.zap.core.gateway.EngineMaintenanceGate;
import mcp.server.zap.core.gateway.EngineScanExecution;
import mcp.server.zap.core.gateway.TimeoutZapClientApi;
import mcp.server.zap.core.gateway.ZapEngineRuntimeAccess;
import mcp.server.zap.core.gateway.ZapEngineScanExecution;
import mcp.server.zap.core.gateway.ZapInstanceRouter;
import mcp.server.zap.core.model.ScanJob;
import mcp.server.zap.core.model.ScanJobStatus;
import mcp.server.zap.core.service.jobstore.TestPostgresJobStore;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;

/** Exercises the real queued service, initialization aspect, engine adapter and guarded transport. */
class AddonMaintenanceQueueIntegrationTest {
    @RegisterExtension final GuardedQueueTestSupport launches = new GuardedQueueTestSupport();
    @TempDir Path directory;

    @ParameterizedTest
    @CsvSource({"false,false", "true,false", "true,true"})
    void maintenanceDefersQueuedStartsWithoutHttpOrRetryConsumptionAndReleaseAllowsStart(
            boolean networkDefaultsNeedUpdate, boolean pinned) throws Exception {
        var properties = new AddonMaintenanceProperties();
        properties.setStateDirectory(directory.toString());
        properties.setUpdatesEnabled(true);
        var gate = new EngineMaintenanceGate(properties);
        var defaults = new ZapInitializationProperties();
        defaults.setUserAgent("maintenance-test-agent");
        var actionRequests = new AtomicInteger();
        var scanStarts = new AtomicInteger();
        var origin = new ScanJob.AcceptanceOrigin(UUID.randomUUID(), UUID.randomUUID());
        String identity = "<instanceId>" + origin.instanceId() + "</instanceId><sessionId>"
                + origin.sessionId() + "</sessionId>";
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try (var httpExecutor = Executors.newVirtualThreadPerTaskExecutor()) {
            server.setExecutor(httpExecutor);
            server.createContext("/", exchange -> {
                String path = exchange.getRequestURI().getPath();
                if (path.contains("/action/")) actionRequests.incrementAndGet();
                String value = switch (path) {
                    case "/xml/core/view/version/" -> "2.17.0";
                    case "/xml/network/view/getDefaultUserAgent/" -> networkDefaultsNeedUpdate ? "stale-agent" : defaults.getUserAgent();
                    case "/xml/network/view/getConnectionTimeout/" -> String.valueOf(defaults.getConnectionTimeoutInSecs());
                    case "/xml/network/view/getDnsTtlSuccessfulQueries/" -> String.valueOf(defaults.getDnsTtlSuccessfulQueries());
                    case "/xml/spider/action/scan/" -> {
                        scanStarts.incrementAndGet();
                        yield "77";
                    }
                    default -> "OK";
                };
                String response = switch (path) {
                    case "/xml/mcpzap/action/reportContext/" -> "<reportContext type=\"set\">" + identity + "</reportContext>";
                    case "/xml/mcpzap/action/crawlStart/" -> {
                        if (!pinned) yield "<Result type=\"exception\" code=\"no_implementor\">Missing companion</Result>";
                        scanStarts.incrementAndGet();
                        yield "<crawlStart type=\"set\">" + identity + "<result>77</result><scanId>77</scanId></crawlStart>";
                    }
                    default -> "<Result>" + value + "</Result>";
                };
                byte[] body = response.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                try (var output = exchange.getResponseBody()) { output.write(body); }
            });
            server.start();
            var client = new TimeoutZapClientApi("127.0.0.1", server.getAddress().getPort(), "test-key", 500, 1000, gate);
            var router = ZapInstanceRouter.fromConfiguration(client, "127.0.0.1", server.getAddress().getPort(),
                    "test-key", 500, 1000, pinned ? origin.instanceId() + "=127.0.0.1" : "", gate);
            var initialization = new ZapInitializationService(new ZapEngineRuntimeAccess(router), defaults);
            var proxy = new AspectJProxyFactory(new ZapEngineScanExecution(router));
            proxy.setProxyTargetClass(true);
            proxy.addAspect(initialization);
            EngineScanExecution execution = proxy.getProxy();
            var limits = new ScanLimitProperties();
            var validation = mock(UrlValidationService.class);
            var spider = new SpiderScanService(execution, validation, limits);
            var queue = launches.guarded(new ScanJobQueueService(mock(ActiveScanService.class), spider, null, validation, limits,
                    new ScanJobQueueService.RetryPolicy(1, 0, 0, 1),
                    new ScanJobQueueService.RetryPolicy(1, 0, 0, 1), false, TestPostgresJobStore.freshStore()));
            try {
                String jobId = gate.withMaintenance(() -> {
                    String response = queue.queueSpiderScan("http://fixture.invalid", null);
                    String queuedJobId = response.lines().filter(line -> line.startsWith("Job ID: "))
                            .map(line -> line.substring("Job ID: ".length()).trim()).findFirst().orElseThrow();
                    queue.processQueueOnceForTesting();
                    var waiting = queue.getJobForTesting(queuedJobId);
                    assertThat(waiting.getStatus()).isEqualTo(ScanJobStatus.QUEUED);
                    assertThat(waiting.getAttempts()).isZero();
                    assertThat(waiting.getBusyWaitCount()).isGreaterThanOrEqualTo(2);
                    assertThat(actionRequests.get()).isZero();
                    assertThat(scanStarts.get()).isZero();
                    assertThat(gate.isQuarantined()).isFalse();
                    return queuedJobId;
                });
                queue.processQueueOnceForTesting();
                var running = queue.getJobForTesting(jobId);
                assertThat(running.getStatus()).isEqualTo(ScanJobStatus.RUNNING);
                assertThat(running.getAttempts()).isEqualTo(1);
                assertThat(running.getZapScanId()).isEqualTo("77");
                assertThat(running.acceptanceOrigin()).isEqualTo(pinned ? origin : null);
                assertThat(scanStarts.get()).isEqualTo(1);
                assertThat(actionRequests.get()).isPositive();
                assertThat(gate.isQuarantined()).isFalse();
            } finally { queue.shutdownExecutor(); }
        } finally { server.stop(0); }
    }
}
