package mcp.server.zap.core.service.queue;

import mcp.server.zap.core.model.ScanJobType;
import mcp.server.zap.core.gateway.NativeScanLaunch;
import mcp.server.zap.core.service.ActiveScanService;
import mcp.server.zap.core.service.AjaxSpiderService;
import mcp.server.zap.core.service.ClientSpiderService;
import mcp.server.zap.core.service.SpiderScanService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ScanJobRuntimeExecutorTest {
    private final NativeScanLaunch launch = mock(NativeScanLaunch.class);
    private final ScanJobClaimToken claim = new ScanJobClaimToken("worker", "fence");

    private final ActiveScanService activeScanService = mock(ActiveScanService.class);
    private final SpiderScanService spiderScanService = mock(SpiderScanService.class);
    private final AjaxSpiderService ajaxSpiderService = mock(AjaxSpiderService.class);
    private final ClientSpiderService clientSpiderService = mock(ClientSpiderService.class);
    private final ScanJobRuntimeExecutor executor =
            new ScanJobRuntimeExecutor(activeScanService, spiderScanService, ajaxSpiderService, clientSpiderService);

    private String start(ScanJobType type, Map<String, String> parameters) {
        return executor.startScan(new ScanJobStartTarget("queued-job", type, parameters, claim), launch);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", " ", "not-a-number", "1.5", "2147483648"})
    void rejectsMalformedStoredClientSpiderDepthBeforeStartingCrawl(String storedDepth) {
        Map<String, String> parameters = new HashMap<>();
        parameters.put(ScanJobParameterNames.TARGET_URL, "https://example.com");
        parameters.put(ScanJobParameterNames.MAX_DEPTH, storedDepth);

        IllegalArgumentException exception = assertThrows(IllegalArgumentException.class,
                () -> start(ScanJobType.CLIENT_SPIDER, parameters));

        assertEquals("Stored Client Spider maxDepth must be a valid integer", exception.getMessage());
        assertInstanceOf(NumberFormatException.class, exception.getCause());
        verifyNoInteractions(activeScanService, spiderScanService, clientSpiderService, ajaxSpiderService);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(ints = {0, 4, Integer.MAX_VALUE})
    void forwardsOptionalClientSpiderDepthWithoutStoppingTheRun(Integer storedDepth) {
        var parameters = new HashMap<String, String>();
        parameters.put(ScanJobParameterNames.TARGET_URL, "https://example.com");
        if (storedDepth != null) parameters.put(ScanJobParameterNames.MAX_DEPTH, storedDepth.toString());
        when(clientSpiderService.startClientSpiderJob("https://example.com", storedDepth, null, null, launch))
                .thenReturn("client-17");

        assertEquals("client-17", start(ScanJobType.CLIENT_SPIDER, parameters));
        verify(clientSpiderService).startClientSpiderJob("https://example.com", storedDepth, null, null, launch);
        verify(clientSpiderService, never()).stopClientSpiderJob("client-17");
    }

    @Test
    void routesAuthenticatedClientSpiderUsingStoredContextAndUserNames() {
        when(clientSpiderService.startClientSpiderJob("https://example.com", null, "Application", "alice", launch))
                .thenReturn("client-user-17");

        String scanId = start(ScanJobType.CLIENT_SPIDER, Map.of(
                ScanJobParameterNames.TARGET_URL, "https://example.com",
                ScanJobParameterNames.CONTEXT_NAME, "Application",
                ScanJobParameterNames.USER_NAME, "alice"));

        assertEquals("client-user-17", scanId);
        verify(clientSpiderService).startClientSpiderJob("https://example.com", null, "Application", "alice", launch);
    }

    @Test
    void startsActiveScanAndNormalizesBlankPolicy() {
        Map<String, String> parameters = Map.of(
                ScanJobParameterNames.TARGET_URL, "https://example.com",
                ScanJobParameterNames.RECURSE, "false",
                ScanJobParameterNames.POLICY, "   "
        );
        when(activeScanService.startActiveScanJob("https://example.com", "false", null, launch))
                .thenReturn("active-direct-1");

        String scanId = start(ScanJobType.ACTIVE_SCAN, parameters);

        assertEquals("active-direct-1", scanId);
        verify(activeScanService).startActiveScanJob("https://example.com", "false", null, launch);
        verify(activeScanService, never()).stopActiveScanJob("active-direct-1");
    }

    @Test
    void startsActiveScanAsUserWithNormalizedPolicy() {
        Map<String, String> parameters = Map.of(
                ScanJobParameterNames.CONTEXT_ID, "ctx-1",
                ScanJobParameterNames.USER_ID, "user-1",
                ScanJobParameterNames.TARGET_URL, "https://example.com",
                ScanJobParameterNames.RECURSE, "true",
                ScanJobParameterNames.POLICY, "   "
        );
        when(activeScanService.startActiveScanAsUserJob("ctx-1", "user-1", "https://example.com", "true", null, launch))
                .thenReturn("active-1");

        String scanId = start(ScanJobType.ACTIVE_SCAN_AS_USER, parameters);

        assertEquals("active-1", scanId);
        verify(activeScanService).startActiveScanAsUserJob("ctx-1", "user-1", "https://example.com", "true", null, launch);
    }

    @Test
    void startsSpiderScanAsUserAndNormalizesBlankMaxChildren() {
        Map<String, String> parameters = Map.of(
                ScanJobParameterNames.CONTEXT_ID, "ctx-1",
                ScanJobParameterNames.USER_ID, "user-1",
                ScanJobParameterNames.TARGET_URL, "https://example.com",
                ScanJobParameterNames.MAX_CHILDREN, "   ",
                ScanJobParameterNames.RECURSE, "false",
                ScanJobParameterNames.SUBTREE_ONLY, "true"
        );
        when(spiderScanService.startSpiderScanAsUserJob("ctx-1", "user-1", "https://example.com", null, "false", "true", launch))
                .thenReturn("spider-user-1");

        String scanId = start(ScanJobType.SPIDER_SCAN_AS_USER, parameters);

        assertEquals("spider-user-1", scanId);
        verify(spiderScanService).startSpiderScanAsUserJob("ctx-1", "user-1", "https://example.com", null, "false", "true", launch);
        verify(spiderScanService, never()).stopSpiderScanJob("spider-user-1");
    }

    @Test
    void startsSpiderScanThroughSpiderService() {
        when(spiderScanService.startSpiderScanJob("https://example.com", launch)).thenReturn("spider-1");

        String scanId = start(ScanJobType.SPIDER_SCAN,
                Map.of(ScanJobParameterNames.TARGET_URL, "https://example.com")
        );

        assertEquals("spider-1", scanId);
        verify(spiderScanService).startSpiderScanJob("https://example.com", launch);
        verify(spiderScanService, never()).stopSpiderScanJob("spider-1");
    }

    @Test
    void rejectsAjaxSpiderWhenRuntimeDoesNotProvideAjaxService() {
        var noAjax = new ScanJobRuntimeExecutor(activeScanService, spiderScanService, null);
        var target = new ScanJobStartTarget("queued-job", ScanJobType.AJAX_SPIDER,
                Map.of(ScanJobParameterNames.TARGET_URL, "https://example.com"), claim);

        var exception = assertThrows(IllegalStateException.class, () -> noAjax.startScan(target, launch));
        assertEquals("AJAX Spider service is not available in this runtime", exception.getMessage());
    }

    @Test
    void routesAjaxSpiderLifecycleWhenServiceIsAvailable() {
        when(ajaxSpiderService.startAjaxSpiderJobTracked("https://example.com", "queued-job", claim, launch)).thenReturn("ajax-1");
        when(ajaxSpiderService.isAjaxSpiderRunning()).thenReturn(true, false);

        String scanId = start(ScanJobType.AJAX_SPIDER,
                Map.of(ScanJobParameterNames.TARGET_URL, "https://example.com")
        );
        assertThrows(IllegalStateException.class, () -> executor.stopAjaxSpider(null));
        executor.stopAjaxSpider(null);

        assertEquals("ajax-1", scanId);
        verify(ajaxSpiderService, times(2)).stopAjaxSpiderJob();
        verify(ajaxSpiderService, times(2)).isAjaxSpiderRunning();
    }

    @Test
    void queuedAjaxStartForwardsDurableOwnershipAndOriginalLaunchCallbacks() {
        ScanJobStartTarget target = new ScanJobStartTarget("ajax-job", ScanJobType.AJAX_SPIDER,
                Map.of(ScanJobParameterNames.TARGET_URL, "https://example.com"), claim);
        when(ajaxSpiderService.startAjaxSpiderJobTracked("https://example.com", "ajax-job", claim, launch))
                .thenAnswer(invocation -> {
                    NativeScanLaunch forwarded = invocation.getArgument(3);
                    forwarded.beforeDispatch();
                    forwarded.accepted("ajax-1");
                    return "ajax-1";
                });

        assertEquals("ajax-1", executor.startScan(target, launch));

        verify(ajaxSpiderService).startAjaxSpiderJobTracked("https://example.com", "ajax-job", claim, launch);
        verify(launch).beforeDispatch();
        verify(launch).accepted("ajax-1");
    }

    @Test
    void missingLaunchOwnershipIsRejectedBeforeCallingAnyScanService() {
        ScanJobStartTarget target = new ScanJobStartTarget("queued-job", ScanJobType.ACTIVE_SCAN,
                Map.of(ScanJobParameterNames.TARGET_URL, "https://example.com"), claim);

        assertThrows(NullPointerException.class, () -> executor.startScan(target, null));

        verifyNoInteractions(activeScanService, spiderScanService, clientSpiderService, ajaxSpiderService);
    }
}
