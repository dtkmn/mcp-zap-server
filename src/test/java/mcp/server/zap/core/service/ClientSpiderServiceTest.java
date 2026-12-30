package mcp.server.zap.core.service;

import java.util.UUID;
import mcp.server.zap.core.configuration.ScanLimitProperties;
import mcp.server.zap.core.exception.ZapApiException;
import mcp.server.zap.core.gateway.EngineScanExecution;
import mcp.server.zap.core.gateway.EngineScanExecution.ClientSpiderScanRequest;
import mcp.server.zap.core.gateway.NativeScanLaunch;
import mcp.server.zap.core.model.ScanJob.AcceptanceOrigin;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ClientSpiderServiceTest {

    private EngineScanExecution engine;
    private UrlValidationService urlValidation;
    private NativeScanLaunch launch;
    private ClientSpiderService service;
    private ScanLimitProperties scanLimits;

    @BeforeEach
    void setup() {
        engine = mock(EngineScanExecution.class);
        urlValidation = mock(UrlValidationService.class);
        launch = mock(NativeScanLaunch.class);
        scanLimits = new ScanLimitProperties();
        service = new ClientSpiderService(engine, urlValidation, scanLimits);
    }

    @Test
    void trackedJobStartUsesSharedDepthDefaultAndPassesLaunchOwnership() {
        when(engine.startClientSpiderScan(new ClientSpiderScanRequest("http://example.com", 10, 15), launch)).thenReturn("7");

        assertThat(service.startClientSpiderJob("http://example.com", null, null, null, launch)).isEqualTo("7");

        verify(urlValidation).validateUrl("http://example.com");
        verify(engine).startClientSpiderScan(new ClientSpiderScanRequest("http://example.com", 10, 15), launch);
    }

    @Test
    void queuedStartUsesRequestedDepthWithoutRegisteringADirectOperation() {
        when(engine.startClientSpiderScan(new ClientSpiderScanRequest("http://example.com", 0, 15), launch)).thenReturn("8");

        assertThat(service.startClientSpiderJob("http://example.com", 0, null, null, launch)).isEqualTo("8");

    }

    @Test
    void authenticatedTrackedJobStartUsesNormalizedNamesAndPassesLaunchOwnership() {
        ClientSpiderScanRequest request = new ClientSpiderScanRequest(
                "http://example.com", 10, 15, "member-context", "member-user");
        when(engine.startClientSpiderScan(request, launch)).thenReturn("9");

        assertThat(service.startClientSpiderJob("http://example.com", null, " member-context ", " member-user ", launch))
                .isEqualTo("9");

        verify(engine).startClientSpiderScan(request, launch);
    }

    @Test
    void authenticatedQueuedStartPassesNamesAndSharedLimitsWithoutRegisteringADirectOperation() {
        scanLimits.setMaxSpiderScanDurationInMins(2);
        ClientSpiderScanRequest request = new ClientSpiderScanRequest(
                "http://example.com", 3, 2, "member-context", "member-user");
        when(engine.startClientSpiderScan(request, launch)).thenReturn("10");

        assertThat(service.startClientSpiderJob("http://example.com", 3, "member-context", "member-user", launch))
                .isEqualTo("10");

        verify(engine).startClientSpiderScan(request, launch);
    }

    @Test
    void blankAuthenticationNamesPreserveAnonymousCrawls() {
        ClientSpiderScanRequest request = new ClientSpiderScanRequest("http://example.com", 10, 15);
        when(engine.startClientSpiderScan(request, launch)).thenReturn("11");

        assertThat(service.startClientSpiderJob("http://example.com", null, " ", " ", launch))
                .isEqualTo("11");

        verify(engine).startClientSpiderScan(request, launch);
    }

    @Test
    void rejectsIncompleteAuthenticationNamesBeforeLaunchingAScan() {
        assertThatThrownBy(() -> service.startClientSpiderJob("http://example.com", null, "context", null, launch))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("contextName and userName");
        assertThatThrownBy(() -> service.startClientSpiderJob("http://example.com", null, null, "user", launch))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("contextName and userName");
        assertThatThrownBy(() -> service.startClientSpiderJob("http://example.com", null, "context", " ", launch))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("contextName and userName");
        assertThatThrownBy(() -> service.startClientSpiderJob("http://example.com", null, " ", "user", launch))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("contextName and userName");

        verifyNoInteractions(engine, launch);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 2})
    void trackedAndUntrackedJobStartsUseTheExistingSpiderDurationSetting(int minutes) {
        scanLimits.setMaxSpiderScanDurationInMins(minutes);
        ClientSpiderScanRequest request = new ClientSpiderScanRequest("http://example.com", 10, minutes);
        when(engine.startClientSpiderScan(request, launch)).thenReturn("7");
        when(engine.startClientSpiderScan(request)).thenReturn("8");

        assertThat(service.startClientSpiderJob("http://example.com", null, null, null, launch)).isEqualTo("7");
        assertThat(service.startClientSpiderJob("http://example.com", null, null, null, NativeScanLaunch.UNTRACKED)).isEqualTo("8");

        verify(engine).startClientSpiderScan(request, launch);
        verify(engine).startClientSpiderScan(request);
    }

    @Test
    void rejectsNegativeDurationBeforeStartingACrawl() {
        scanLimits.setMaxSpiderScanDurationInMins(-1);

        assertThatThrownBy(() -> service.startClientSpiderJob("http://example.com", null, null, null, launch))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("maxSpiderScanDurationInMins");
        verifyNoInteractions(engine, launch);
    }

    @Test
    void rejectsInvalidInputBeforeLaunchingTheBrowser() {
        assertThatThrownBy(() -> service.startClientSpiderJob("http://example.com", -1, null, null, launch))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("maxDepth");
        doThrow(new IllegalArgumentException("URL not allowed")).when(urlValidation).validateUrl("http://blocked");
        assertThatThrownBy(() -> service.startClientSpiderJob("http://blocked", 1, null, null, launch))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("URL not allowed");

        verifyNoInteractions(engine);
    }

    @Test
    void progressAndStopNormalizeScanIdAndForwardAcceptanceOrigin() {
        var origin = new AcceptanceOrigin(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        when(engine.readClientSpiderProgressPercent("7", origin)).thenReturn(30);
        ZapApiException failure = new ZapApiException("Unavailable", new IllegalStateException());
        doThrow(failure).when(engine).stopClientSpiderScan("7", origin);

        assertThat(service.getClientSpiderProgressPercent(" 7 ", origin)).isEqualTo(30);
        assertThatThrownBy(() -> service.stopClientSpiderJob(" 7 ", origin)).isSameAs(failure);

        service.stopClientSpiderJob(" 8 ", origin);
        verify(engine).stopClientSpiderScan("8", origin);
    }

    @Test
    void rejectsBlankScanIdsBeforeProgressOrStopCalls() {
        assertThatThrownBy(() -> service.getClientSpiderProgressPercent(" ")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.stopClientSpiderJob(null)).isInstanceOf(IllegalArgumentException.class);

        verifyNoInteractions(engine);
    }
}
