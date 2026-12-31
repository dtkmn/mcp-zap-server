package mcp.server.zap.core.service;

import java.io.IOException;
import java.util.UUID;
import mcp.server.zap.core.configuration.ScanLimitProperties;
import mcp.server.zap.core.gateway.EngineScanExecution;
import mcp.server.zap.core.gateway.EngineScanExecution.AuthenticatedSpiderScanRequest;
import mcp.server.zap.core.gateway.EngineScanExecution.SpiderScanRequest;
import mcp.server.zap.core.gateway.NativeScanLaunch;
import mcp.server.zap.core.model.ScanJob.AcceptanceOrigin;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.io.ClassPathResource;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;


class SpiderScanServiceTest {
    private EngineScanExecution engineScanExecution;
    private SpiderScanService service;
    private UrlValidationService urlValidationService;
    private ScanLimitProperties scanLimitProperties;
    private NativeScanLaunch launch;

    @BeforeEach
    void setup() {
        engineScanExecution = mock(EngineScanExecution.class);
        urlValidationService = mock(UrlValidationService.class);
        scanLimitProperties = new ScanLimitProperties();
        launch = mock(NativeScanLaunch.class);

        service = new SpiderScanService(engineScanExecution, urlValidationService, scanLimitProperties);
    }

    @Test
    void startSpiderScanJobPassesSharedLimitsAndLaunchOwnership() {
        when(engineScanExecution.startSpiderScan(new SpiderScanRequest("http://example.com", 10, 5, 15), launch))
                .thenReturn("55");

        String result = service.startSpiderScanJob("http://example.com", launch);

        assertEquals("55", result);
        verify(urlValidationService).validateUrl("http://example.com");
        verify(engineScanExecution).startSpiderScan(new SpiderScanRequest("http://example.com", 10, 5, 15, 1000), launch);
    }

    @Test
    void startSpiderScanAsUserJobPassesAuthenticationDefaultsAndLaunchOwnership() {
        when(engineScanExecution.startSpiderScanAsUser(new AuthenticatedSpiderScanRequest(
                "2", "9", "http://example.com", "1000", "true", "false", 5, 15), launch))
                .thenReturn("77");

        String result = service.startSpiderScanAsUserJob("2", "9", "http://example.com", null, null, null, launch);

        assertEquals("77", result);
        verify(urlValidationService).validateUrl("http://example.com");
        verify(engineScanExecution).startSpiderScanAsUser(new AuthenticatedSpiderScanRequest(
                "2", "9", "http://example.com", "1000", "true", "false", 5, 15, 10), launch);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", " 7 "})
    void authenticatedChildOverrideDoesNotOverrideConfiguredDepth(String maxChildren) {
        service.startSpiderScanAsUserJob(" 2 ", " 9 ", "http://example.com", maxChildren, "false", "true", launch);

        verify(engineScanExecution).startSpiderScanAsUser(new AuthenticatedSpiderScanRequest(
                "2", "9", "http://example.com", maxChildren.trim(), "false", "true", 5, 15, 10), launch);
    }

    @ParameterizedTest
    @CsvSource({",,1000,10", "10,,10,10", ",7,1000,7", "3,7,3,7", "0,0,0,0"})
    void shippedLimitsAndOperatorOverridesReachBothHttpRequests(
            String children, String depth, int expectedChildren, int expectedDepth) throws IOException {
        var env = new MockEnvironment();
        if (children != null) {
            env.setProperty("ZAP_SPIDER_MAX_CHILDREN", children);
        }
        if (depth != null) {
            env.setProperty("ZAP_SPIDER_MAX_DEPTH", depth);
        }
        new YamlPropertySourceLoader().load("application", new ClassPathResource("application.yml"))
                .forEach(source -> env.getPropertySources().addLast(source));
        var limits = Binder.get(env).bind("zap.scan.limits", ScanLimitProperties.class).get();
        var configured = new SpiderScanService(engineScanExecution, urlValidationService, limits);

        configured.startSpiderScanJob("http://example.com", launch);
        configured.startSpiderScanAsUserJob("2", "9", "http://example.com", null, null, null, launch);

        verify(engineScanExecution).startSpiderScan(
                new SpiderScanRequest("http://example.com", expectedDepth, 5, 15, expectedChildren), launch);
        verify(engineScanExecution).startSpiderScanAsUser(new AuthenticatedSpiderScanRequest(
                "2", "9", "http://example.com", Integer.toString(expectedChildren), "true", "false", 5, 15, expectedDepth), launch);
    }

    @ParameterizedTest
    @ValueSource(strings = {"-1", "invalid", "2147483648"})
    void invalidAuthenticatedChildLimitsDoNotLaunchCrawls(String maxChildren) {
        assertThatThrownBy(() -> service.startSpiderScanAsUserJob(
                "2", "9", "http://example.com", maxChildren, null, null, launch))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("maxChildren");
        verifyNoInteractions(engineScanExecution);
    }

    @Test
    void negativeConfiguredDepthDoesNotLaunchEitherHttpCrawl() {
        scanLimitProperties.setSpiderMaxDepth(-1);

        assertThatThrownBy(() -> service.startSpiderScanJob("http://example.com", launch))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.startSpiderScanAsUserJob(
                "2", "9", "http://example.com", null, null, null, launch))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(engineScanExecution);
    }

    @Test
    void progressAndStopDelegateWithAcceptanceOrigin() {
        var origin = new AcceptanceOrigin(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        when(engineScanExecution.readSpiderProgressPercent("1", origin)).thenReturn(80);

        assertEquals(80, service.getSpiderScanProgressPercent("1", origin));
        service.stopSpiderScanJob("9", origin);

        verify(engineScanExecution).readSpiderProgressPercent("1", origin);
        verify(engineScanExecution).stopSpiderScan("9", origin);
    }

}
