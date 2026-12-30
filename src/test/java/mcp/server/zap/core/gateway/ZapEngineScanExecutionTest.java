package mcp.server.zap.core.gateway;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import mcp.server.zap.core.exception.ZapApiException;
import mcp.server.zap.core.gateway.EngineScanExecution.ActiveScanRequest;
import mcp.server.zap.core.gateway.EngineScanExecution.ActiveScanRuleMutation;
import mcp.server.zap.core.gateway.EngineScanExecution.AuthenticatedActiveScanRequest;
import mcp.server.zap.core.gateway.EngineScanExecution.AuthenticatedSpiderScanRequest;
import mcp.server.zap.core.gateway.EngineScanExecution.ClientSpiderScanRequest;
import mcp.server.zap.core.gateway.EngineScanExecution.ScannerRuleSnapshot;
import mcp.server.zap.core.gateway.EngineScanExecution.SpiderScanRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.zaproxy.clientapi.core.ApiResponse;
import org.zaproxy.clientapi.core.ApiResponseElement;
import org.zaproxy.clientapi.core.ApiResponseList;
import org.zaproxy.clientapi.core.ApiResponseSet;
import org.zaproxy.clientapi.core.ClientApi;
import org.zaproxy.clientapi.core.ClientApiException;
import org.zaproxy.clientapi.gen.Ascan;
import org.zaproxy.clientapi.gen.ClientSpider;
import org.zaproxy.clientapi.gen.Core;
import org.zaproxy.clientapi.gen.Spider;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ZapEngineScanExecutionTest {

    private ClientApi clientApi;
    private Core core;
    private Spider spider;
    private Ascan ascan;
    private ClientSpider clientSpider;
    private ZapEngineScanExecution execution;

    @BeforeEach
    void setup() throws Exception {
        clientApi = mock(ClientApi.class);
        when(clientApi.callApi(eq("POST"), eq("mcpzap"), eq("action"), eq("scanStart"), anyMap()))
                .thenThrow(new ClientApiException("Missing companion", "no_implementor", null));
        when(clientApi.callApi(eq("POST"), eq("mcpzap"), eq("action"), eq("crawlStart"), anyMap()))
                .thenThrow(new ClientApiException("Missing companion", "no_implementor", null));
        core = mock(Core.class);
        spider = mock(Spider.class);
        ascan = mock(Ascan.class);
        clientSpider = mock(ClientSpider.class);
        clientApi.core = core;
        clientApi.spider = spider;
        clientApi.ascan = ascan;
        clientApi.clientSpider = clientSpider;
        execution = new ZapEngineScanExecution(clientApi);
    }

    @Test
    void mapsDepthAndChildrenIndependentlyThroughTheRealClientApi() throws Exception {
        clientApi.spider = new Spider(clientApi);
        Map<String, String> launchParameters = Map.of(
                "url", "http://example.com", "maxChildren", "2", "recurse", "true",
                "contextName", "", "subtreeOnly", "false");
        when(clientApi.callApi("spider", "action", "scan", launchParameters))
                .thenReturn(new ApiResponseElement("scan", "55"));

        String scanId = execution.startSpiderScan(new SpiderScanRequest("http://example.com", 7, 3, 12, 2));

        assertThat(scanId).isEqualTo("55");
        var ordered = inOrder(clientApi, core);
        ordered.verify(clientApi).callApi("spider", "action", "setOptionMaxDepth",
                Map.of("Integer", "7"));
        ordered.verify(clientApi).callApi("spider", "action", "setOptionThreadCount", Map.of("Integer", "3"));
        ordered.verify(clientApi).callApi("spider", "action", "setOptionMaxDuration", Map.of("Integer", "12"));
        ordered.verify(core).accessUrl("http://example.com", "true");
        ordered.verify(clientApi).callApi("spider", "action", "scan", launchParameters);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "2"})
    void configuresDepthForAuthenticatedCrawlsWithoutChangingExplicitChildren(String maxChildren) throws Exception {
        clientApi.spider = new Spider(clientApi);
        Map<String, String> launchParameters = Map.of(
                "contextId", "1", "userId", "2", "url", "http://example.com",
                "maxChildren", maxChildren, "recurse", "false", "subtreeOnly", "true");
        when(clientApi.callApi("spider", "action", "scanAsUser", launchParameters))
                .thenReturn(new ApiResponseElement("scan", "56"));

        String scanId = execution.startSpiderScanAsUser(new AuthenticatedSpiderScanRequest(
                "1", "2", "http://example.com", maxChildren, "false", "true", 3, 12, 7));

        assertThat(scanId).isEqualTo("56");
        var ordered = inOrder(clientApi);
        ordered.verify(clientApi).callApi("spider", "action", "setOptionMaxDepth", Map.of("Integer", "7"));
        ordered.verify(clientApi).callApi("spider", "action", "scanAsUser", launchParameters);
        verifyNoInteractions(core);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void depthConfigurationFailurePreventsTargetAccessAndCrawlLaunch(boolean authenticated) throws Exception {
        clientApi.spider = new Spider(clientApi);
        ClientApiException failure = new ClientApiException("Bad Action", "bad_action", null);
        when(clientApi.callApi("spider", "action", "setOptionMaxDepth", Map.of("Integer", "7")))
                .thenThrow(failure);

        assertThatThrownBy(() -> {
            if (authenticated) {
                execution.startSpiderScanAsUser(new AuthenticatedSpiderScanRequest(
                        "1", "2", "http://example.com", "2", "true", "false", 3, 12, 7));
            } else {
                execution.startSpiderScan(new SpiderScanRequest("http://example.com", 7, 3, 12, 2));
            }
        }).isExactlyInstanceOf(ZapApiException.class).hasCause(failure);

        verify(clientApi).callApi("spider", "action", "setOptionMaxDepth", Map.of("Integer", "7"));
        verifyNoMoreInteractions(clientApi);
        verifyNoInteractions(core);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"Default Policy", "Restricted Policy"})
    void startsActiveScanWithoutChangingTheSelectedPolicy(String policy) throws Exception {
        NativeScanLaunch launch = mock(NativeScanLaunch.class);
        when(ascan.scan("http://example.com", "true", "false", policy, null, null))
                .thenReturn(new ApiResponseElement("scan", "101"));

        String scanId = execution.startActiveScan(new ActiveScanRequest(
                "http://example.com",
                "true",
                policy,
                30,
                5,
                10
        ), launch);

        assertThat(scanId).isEqualTo("101");
        var ordered = inOrder(ascan, launch);
        ordered.verify(launch).expectedContext();
        ordered.verify(ascan).setOptionMaxScanDurationInMins(30);
        ordered.verify(ascan).setOptionHostPerScan(5);
        ordered.verify(ascan).setOptionThreadPerHost(10);
        ordered.verify(launch).beforeDispatch();
        ordered.verify(launch).preserveReport();
        ordered.verify(ascan).scan("http://example.com", "true", "false", policy, null, null);
        ordered.verify(launch).accepted("101");
        verifyNoMoreInteractions(ascan, launch);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"Default Policy", "Restricted Policy"})
    void startsAuthenticatedActiveScanWithoutChangingTheSelectedPolicy(String policy) throws Exception {
        NativeScanLaunch launch = mock(NativeScanLaunch.class);
        when(ascan.scanAsUser("http://example.com", "1", "2", "false", policy, null, null))
                .thenReturn(new ApiResponseElement("scan", "102"));

        String scanId = execution.startActiveScanAsUser(new AuthenticatedActiveScanRequest(
                "1", "2", "http://example.com", "false", policy, 30, 5, 10), launch);

        assertThat(scanId).isEqualTo("102");
        var ordered = inOrder(ascan, launch);
        ordered.verify(launch).expectedContext();
        ordered.verify(ascan).setOptionMaxScanDurationInMins(30);
        ordered.verify(ascan).setOptionHostPerScan(5);
        ordered.verify(ascan).setOptionThreadPerHost(10);
        ordered.verify(launch).beforeDispatch();
        ordered.verify(launch).preserveReport();
        ordered.verify(ascan).scanAsUser("http://example.com", "1", "2", "false", policy, null, null);
        ordered.verify(launch).accepted("102");
        verifyNoMoreInteractions(ascan, launch);
    }

    @Test
    void startsAndControlsClientSpiderByNativeScanId() throws Exception {
        when(clientSpider.scan("firefox-headless", "http://example.com", null, null, null,
                "7", null, "1", null)).thenReturn(new ApiResponseElement("scan", "55"));
        when(clientSpider.status("55")).thenReturn(new ApiResponseElement("status", "42"));

        String scanId = execution.startClientSpiderScan(new ClientSpiderScanRequest("http://example.com", 7, 15));

        assertThat(scanId).isEqualTo("55");
        assertThat(execution.readClientSpiderProgressPercent(scanId)).isEqualTo(42);
        execution.stopClientSpiderScan(scanId);
        verify(clientSpider).stop("55");
    }

    @Test
    void startsAuthenticatedClientSpiderWithContextAndUserNames() throws Exception {
        when(clientSpider.scan("firefox-headless", "http://example.com", "member-context", "member-user", null,
                "7", null, "1", null)).thenReturn(new ApiResponseElement("scan", "56"));

        String scanId = execution.startClientSpiderScan(new ClientSpiderScanRequest(
                "http://example.com", 7, 15, "member-context", "member-user"));

        assertThat(scanId).isEqualTo("56");
        var ordered = inOrder(clientApi, clientSpider);
        ordered.verify(clientApi).callApi("clientSpider", "action", "setOptionMaxDuration",
                Map.of("Integer", "15"));
        ordered.verify(clientSpider).scan("firefox-headless", "http://example.com", "member-context", "member-user", null,
                "7", null, "1", null);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 15})
    void configuresNativeClientSpiderDurationBeforeLaunching(int minutes) throws Exception {
        when(clientSpider.scan("firefox-headless", "http://example.com", null, null, null,
                "7", null, "1", null)).thenReturn(new ApiResponseElement("scan", "55"));

        execution.startClientSpiderScan(new ClientSpiderScanRequest("http://example.com", 7, minutes));

        var ordered = inOrder(clientApi, clientSpider);
        ordered.verify(clientApi).callApi("clientSpider", "action", "setOptionMaxDuration",
                Map.of("Integer", Integer.toString(minutes)));
        ordered.verify(clientSpider).scan("firefox-headless", "http://example.com", null, null, null,
                "7", null, "1", null);
    }

    @Test
    void unsupportedDurationOptionPreventsAnUnboundedClientCrawl() throws Exception {
        ClientApiException failure = new ClientApiException("Bad Action", "bad_action", null);
        when(clientApi.callApi("clientSpider", "action", "setOptionMaxDuration", Map.of("Integer", "15")))
                .thenThrow(failure);

        assertThatThrownBy(() -> execution.startClientSpiderScan(new ClientSpiderScanRequest("http://example.com", 7, 15)))
                .isExactlyInstanceOf(ZapApiException.class)
                .hasMessageContaining("0.27.0 or newer")
                .hasCause(failure);
        verifyNoInteractions(clientSpider);
    }

    @Test
    void reportsMissingClientAddonFromTheSpecificApiError() throws Exception {
        ClientApiException failure = new ClientApiException("No Implementor", "no_implementor", null);
        when(clientSpider.scan("firefox-headless", "http://example.com", null, null, null,
                "7", null, "1", null)).thenThrow(failure);

        assertThatThrownBy(() -> execution.startClientSpiderScan(new ClientSpiderScanRequest("http://example.com", 7, 15)))
                .isExactlyInstanceOf(ZapApiException.class)
                .hasMessageContaining("Client Side Integration (client)")
                .hasCause(failure);
    }

    @Test
    void rejectsBlankClientSpiderScanIds() throws Exception {
        when(clientSpider.scan("firefox-headless", "http://example.com", null, null, null,
                "7", null, "1", null)).thenReturn(new ApiResponseElement("scan", " "));

        assertThatThrownBy(() -> execution.startClientSpiderScan(new ClientSpiderScanRequest("http://example.com", 7, 15)))
                .isInstanceOf(ZapApiException.class)
                .hasMessageContaining("blank scan ID");
    }

    @Test
    void mapsExplicitBusyRejectionsForEveryScanLaunch() throws Exception {
        assertScanLaunchFailures(new ClientApiException("Scan In Progress", "scan_in_progress", null),
                EngineBusyException.class);
    }

    @Test
    void preservesInternalErrorsForEveryScanLaunch() throws Exception {
        assertScanLaunchFailures(new ClientApiException("Scan In Progress", "internal_error", null),
                ZapApiException.class);
    }

    @Test
    void doesNotInferBusyFromAnErrorMessage() throws Exception {
        assertScanLaunchFailures(new ClientApiException("scan_in_progress"), ZapApiException.class);
    }

    @Test
    void doesNotTreatConfigurationFailuresAsBusyLaunchRejections() throws Exception {
        ClientApiException failure = new ClientApiException("Scan In Progress", "scan_in_progress", null);
        NativeScanLaunch launch = mock(NativeScanLaunch.class);
        when(spider.setOptionThreadCount(3)).thenThrow(failure);
        when(ascan.setOptionMaxScanDurationInMins(30)).thenThrow(failure);
        when(clientApi.callApi("clientSpider", "action", "setOptionMaxDuration", Map.of("Integer", "15")))
                .thenThrow(failure);

        assertThatThrownBy(() -> execution.startSpiderScan(new SpiderScanRequest("http://example.com", 7, 3, 12)))
                .isExactlyInstanceOf(ZapApiException.class).hasCause(failure);
        assertThatThrownBy(() -> execution.startActiveScan(
                new ActiveScanRequest("http://example.com", "true", "Default Policy", 30, 5, 10), launch))
                .isExactlyInstanceOf(ZapApiException.class).hasCause(failure);
        assertThatThrownBy(() -> execution.startActiveScanAsUser(
                new AuthenticatedActiveScanRequest("1", "2", "http://example.com", "true", "Default Policy", 30, 5, 10), launch))
                .isExactlyInstanceOf(ZapApiException.class).hasCause(failure);
        assertThatThrownBy(() -> execution.startClientSpiderScan(new ClientSpiderScanRequest("http://example.com", 7, 15)))
                .isExactlyInstanceOf(ZapApiException.class).hasCause(failure);
        verify(ascan, times(2)).setOptionMaxScanDurationInMins(30);
        verifyNoMoreInteractions(ascan);
        verify(launch, times(2)).expectedContext();
        verifyNoMoreInteractions(launch);
        verifyNoInteractions(clientSpider);
    }

    @Test
    void doesNotTreatReadOrStopFailuresAsBusyLaunchRejections() throws Exception {
        ClientApiException failure = new ClientApiException("Scan In Progress", "scan_in_progress", null);
        when(spider.status("1")).thenThrow(failure);
        when(spider.stop("1")).thenThrow(failure);
        when(ascan.status("1")).thenThrow(failure);
        when(ascan.stop("1")).thenThrow(failure);
        when(clientSpider.status("1")).thenThrow(failure);
        when(clientSpider.stop("1")).thenThrow(failure);

        assertThatThrownBy(() -> execution.readSpiderProgressPercent("1"))
                .isExactlyInstanceOf(ZapApiException.class).hasCause(failure);
        assertThatThrownBy(() -> execution.stopSpiderScan("1"))
                .isExactlyInstanceOf(ZapApiException.class).hasCause(failure);
        assertThatThrownBy(() -> execution.readActiveScanProgressPercent("1"))
                .isExactlyInstanceOf(ZapApiException.class).hasCause(failure);
        assertThatThrownBy(() -> execution.stopActiveScan("1"))
                .isExactlyInstanceOf(ZapApiException.class).hasCause(failure);
        assertThatThrownBy(() -> execution.readClientSpiderProgressPercent("1"))
                .isExactlyInstanceOf(ZapApiException.class).hasCause(failure);
        assertThatThrownBy(() -> execution.stopClientSpiderScan("1"))
                .isExactlyInstanceOf(ZapApiException.class).hasCause(failure);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "-1", "-0", "+1", "1.0", " 1", "scan-7", "2147483648"})
    void invalidIdsCannotQueryAnotherScanOrBeClassifiedAsTrackingLost(String scanId) {
        assertThatThrownBy(() -> execution.readActiveScanProgressPercent(scanId))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> execution.readSpiderProgressPercent(scanId))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> execution.readClientSpiderProgressPercent(scanId))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(ascan, spider, clientSpider);
    }

    @Test
    void rejectsNonNumericSpiderProgressValues() throws Exception {
        when(spider.status("1")).thenReturn(new ApiResponseElement("status", "running"));

        assertThatThrownBy(() -> execution.readSpiderProgressPercent("1"))
                .isInstanceOf(ZapApiException.class)
                .hasMessageContaining("spider.status()")
                .hasMessageNotContaining("running")
                .hasCauseInstanceOf(NumberFormatException.class);
    }

    @Test
    void rejectsNonNumericActiveScanProgressValues() throws Exception {
        when(ascan.status("1")).thenReturn(new ApiResponseElement("status", "running"));

        assertThatThrownBy(() -> execution.readActiveScanProgressPercent("1"))
                .isInstanceOf(ZapApiException.class)
                .hasMessageContaining("ascan.status()")
                .hasMessageNotContaining("running")
                .hasCauseInstanceOf(NumberFormatException.class);
    }

    @Test
    void rejectsNonNumericClientSpiderProgressValues() throws Exception {
        when(clientSpider.status("1")).thenReturn(new ApiResponseElement("status", "running"));

        assertThatThrownBy(() -> execution.readClientSpiderProgressPercent("1"))
                .isInstanceOf(ZapApiException.class)
                .hasMessageContaining("clientSpider.status()")
                .hasMessageNotContaining("running")
                .hasCauseInstanceOf(NumberFormatException.class);
    }

    @Test
    void parsesActiveScanPolicyRulesAtTheAdapterBoundary() throws Exception {
        when(ascan.scanners("Default Policy", null)).thenReturn(new ApiResponseList("scanners", List.of(
                scannerRule("40018", "SQL Injection", "4", true, "DEFAULT", "DEFAULT"),
                scannerRule("6", "Path Traversal", "0", false, "LOW", "HIGH")
        )));

        List<ScannerRuleSnapshot> rules = execution.loadActiveScanPolicyRules("Default Policy");

        assertThat(rules).extracting(ScannerRuleSnapshot::id).containsExactly("6", "40018");
        assertThat(rules.getFirst().hasOverride()).isTrue();
        assertThat(rules.getFirst().dependencies()).isEmpty();
    }

    @Test
    void updatesActiveScanPolicyRulesAtTheAdapterBoundary() throws Exception {
        execution.updateActiveScanRuleState(new ActiveScanRuleMutation(
                "Default Policy",
                List.of("40012", "40018"),
                false,
                "LOW",
                "HIGH"
        ));

        verify(ascan).disableScanners("40012,40018", "Default Policy");
        verify(ascan).setScannerAttackStrength("40012", "LOW", "Default Policy");
        verify(ascan).setScannerAttackStrength("40018", "LOW", "Default Policy");
        verify(ascan).setScannerAlertThreshold("40012", "HIGH", "Default Policy");
        verify(ascan).setScannerAlertThreshold("40018", "HIGH", "Default Policy");
    }

    private void assertScanLaunchFailures(ClientApiException failure, Class<? extends RuntimeException> expected)
            throws Exception {
        when(spider.scan("http://example.com", "7", "true", "", "false")).thenThrow(failure);
        when(spider.scanAsUser("1", "2", "http://example.com", "7", "true", "false")).thenThrow(failure);
        when(ascan.scan("http://example.com", "true", "false", "Default Policy", null, null)).thenThrow(failure);
        when(ascan.scanAsUser("http://example.com", "1", "2", "true", "Default Policy", null, null))
                .thenThrow(failure);
        when(clientSpider.scan("firefox-headless", "http://example.com", null, null, null,
                "7", null, "1", null)).thenThrow(failure);

        assertThatThrownBy(() -> execution.startSpiderScan(new SpiderScanRequest("http://example.com", 7, 3, 12, 7)))
                .isExactlyInstanceOf(expected).hasCause(failure);
        assertThatThrownBy(() -> execution.startSpiderScanAsUser(
                new AuthenticatedSpiderScanRequest("1", "2", "http://example.com", "7", "true", "false", 3, 12)))
                .isExactlyInstanceOf(expected).hasCause(failure);
        assertThatThrownBy(() -> execution.startActiveScan(
                new ActiveScanRequest("http://example.com", "true", "Default Policy", 30, 5, 10)))
                .isExactlyInstanceOf(expected).hasCause(failure);
        assertThatThrownBy(() -> execution.startActiveScanAsUser(
                new AuthenticatedActiveScanRequest("1", "2", "http://example.com", "true", "Default Policy", 30, 5, 10)))
                .isExactlyInstanceOf(expected).hasCause(failure);
        assertThatThrownBy(() -> execution.startClientSpiderScan(new ClientSpiderScanRequest("http://example.com", 7, 15)))
                .isExactlyInstanceOf(expected).hasCause(failure);
    }

    private ApiResponseSet scannerRule(String id,
                                       String name,
                                       String policyId,
                                       boolean enabled,
                                       String attackStrength,
                                       String alertThreshold) {
        Map<String, ApiResponse> values = new LinkedHashMap<>();
        values.put("id", new ApiResponseElement("id", id));
        values.put("name", new ApiResponseElement("name", name));
        values.put("policyId", new ApiResponseElement("policyId", policyId));
        values.put("enabled", new ApiResponseElement("enabled", Boolean.toString(enabled)));
        values.put("attackStrength", new ApiResponseElement("attackStrength", attackStrength));
        values.put("alertThreshold", new ApiResponseElement("alertThreshold", alertThreshold));
        values.put("quality", new ApiResponseElement("quality", "release"));
        values.put("status", new ApiResponseElement("status", "release"));
        values.put("dependencies", new ApiResponseList("dependencies", List.of()));
        return new ApiResponseSet("scanner", values);
    }
}
