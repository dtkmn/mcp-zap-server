package mcp.server.zap.core.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import io.micrometer.core.instrument.MeterRegistry;
import mcp.server.zap.core.configuration.ApiKeyProperties;
import mcp.server.zap.core.configuration.ScanLimitProperties;
import mcp.server.zap.core.configuration.ZapApiConfig;
import mcp.server.zap.core.exception.ZapApiException;
import mcp.server.zap.core.gateway.EngineAjaxSpiderExecution.AjaxSpiderScanRequest;
import mcp.server.zap.core.gateway.EngineReportAccess.ReportGenerationRequest;
import mcp.server.zap.core.gateway.EngineRuntimeAccess.NetworkDefaults;
import mcp.server.zap.core.gateway.EngineScanExecution.ActiveScanRequest;
import mcp.server.zap.core.gateway.EngineScanExecution.ActiveScanRuleMutation;
import mcp.server.zap.core.gateway.EngineScanExecution.ClientSpiderScanRequest;
import mcp.server.zap.core.gateway.EngineScanExecution.SpiderScanRequest;
import mcp.server.zap.core.model.ScanEngineObservation;
import mcp.server.zap.core.model.ScanJob;
import mcp.server.zap.core.model.ScanJobStatus;
import mcp.server.zap.core.model.ScanJobType;
import mcp.server.zap.core.service.ActiveScanService;
import mcp.server.zap.core.service.AjaxSpiderService;
import mcp.server.zap.core.service.ClientSpiderService;
import mcp.server.zap.core.service.ScanJobQueueService;
import mcp.server.zap.core.service.SpiderScanService;
import mcp.server.zap.core.service.UrlValidationService;
import mcp.server.zap.core.service.auth.bootstrap.AuthSessionService;
import mcp.server.zap.core.service.jobstore.PostgresScanJobStore;
import mcp.server.zap.core.service.jobstore.TestPostgresJobStore;
import mcp.server.zap.core.service.protection.ClientWorkspaceResolver;
import mcp.server.zap.core.service.queue.ScanJobClaimToken;
import mcp.server.zap.core.service.queue.ScanJobLaunchSafety;
import mcp.server.zap.core.service.queue.ScanJobRouting;
import mcp.server.zap.core.service.queue.ObservationWriterGuard;
import mcp.server.zap.core.service.queue.ScanJobStartTarget;
import mcp.server.zap.core.service.queue.leadership.LeadershipDecision;
import mcp.server.zap.core.service.queue.leadership.QueueLeadershipCoordinator;
import mcp.server.zap.core.service.queue.leadership.SingleNodeQueueLeadershipCoordinator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.zaproxy.clientapi.core.ApiResponse;
import org.zaproxy.clientapi.core.ApiResponseElement;
import org.zaproxy.clientapi.core.ApiResponseSet;
import org.zaproxy.clientapi.core.ClientApi;
import org.zaproxy.clientapi.core.ClientApiException;
import org.zaproxy.clientapi.gen.AjaxSpider;
import org.zaproxy.clientapi.gen.Ascan;
import org.zaproxy.clientapi.gen.Autoupdate;
import org.zaproxy.clientapi.gen.ClientSpider;
import org.zaproxy.clientapi.gen.Context;
import org.zaproxy.clientapi.gen.Core;
import org.zaproxy.clientapi.gen.Network;
import org.zaproxy.clientapi.gen.Pscan;
import org.zaproxy.clientapi.gen.Reports;
import org.zaproxy.clientapi.gen.Spider;

class ZapInstanceRouterTest {

    private static final UUID INSTANCE_A = UUID.fromString("11111111-1111-4111-8111-111111111111");
    private static final UUID INSTANCE_B = UUID.fromString("22222222-2222-4222-8222-222222222222");
    private static final UUID INSTANCE_UNKNOWN = UUID.fromString("33333333-3333-4333-8333-333333333333");
    private static final UUID SESSION_A = UUID.fromString("aaaa1111-1111-4111-8111-111111111111");
    private static final UUID SESSION_B = UUID.fromString("bbbb2222-2222-4222-8222-222222222222");

    private static final ScanJob.AcceptanceOrigin ORIGIN_A = new ScanJob.AcceptanceOrigin(INSTANCE_A, SESSION_A);
    private static final ScanJob.AcceptanceOrigin ORIGIN_B = new ScanJob.AcceptanceOrigin(INSTANCE_B, SESSION_B);

    @Test
    void writerAcknowledgementMustMatchProtocolChallengeAndDestination() throws Exception {
        var client = mockClient();
        var reports = new ZapEngineReportAccess(client);
        var expected = new EngineReportAccess.ReportContext(INSTANCE_A, SESSION_A);
        var challenge = UUID.randomUUID();
        var params = Map.of("instanceId", INSTANCE_A.toString(), "sessionId", SESSION_A.toString(),
                "challenge", challenge.toString());
        var response = new LinkedHashMap<>(params);
        response.put("version", "1");
        when(client.callApi("POST", "mcpzap", "action", "observationProbe", params))
                .thenAnswer(call -> responseSet("observationProbe", response));
        assertThat(reports.probeObservationWriter(expected, challenge)).isTrue();
        for (String key : List.copyOf(response.keySet())) {
            String correct = response.put(key, UUID.randomUUID().toString());
            assertThat(reports.probeObservationWriter(expected, challenge)).as(key).isFalse();
            response.put(key, correct);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"spider", "clientSpider", "ascan"})
    void observedCrawlStopUsesTheAcceptedRunAndOnlyDispatchesAfterPreparation(String component) throws Exception {
        ClientApi a = mockClient();
        ClientApi b = mockClient();
        stubReportContext(a, INSTANCE_A, SESSION_A);
        stubReportContext(b, INSTANCE_B, SESSION_B);
        var execution = new ZapEngineScanExecution(ZapInstanceRouter.ofEndpoints(a, List.of(
                new ZapInstanceRouter.Endpoint(a, INSTANCE_A, "a"),
                new ZapInstanceRouter.Endpoint(b, INSTANCE_B, "b"))));
        var origin = new ScanJob.AcceptanceOrigin(INSTANCE_B, SESSION_B, UUID.randomUUID());
        var params = Map.of("component", component, "scanId", "7", "instanceId", INSTANCE_B.toString(),
                "sessionId", SESSION_B.toString(), "observationRunId", origin.observationRunId().toString());
        when(b.callApi("POST", "mcpzap", "action", "crawlStop", params))
                .thenReturn(new ApiResponseElement("crawlStop", "true"));

        Runnable stop = execution.prepareObservedCrawlStop(component, "7", origin);
        verify(b).callApi("POST", "mcpzap", "action", "reportContext", Map.of());
        verifyNoMoreInteractions(b);
        // A separate reservation for the same native ID must never redirect B's prepared stop.
        execution.prepareObservedCrawlStop(component, "7", new ScanJob.AcceptanceOrigin(INSTANCE_A, SESSION_A, UUID.randomUUID()));
        verify(a).callApi("POST", "mcpzap", "action", "reportContext", Map.of());
        stop.run();

        verify(b).callApi("POST", "mcpzap", "action", "crawlStop", params);
        verifyNoMoreInteractions(a, b);
        verifyNoInteractions(a.spider, a.clientSpider, b.spider, b.clientSpider);
    }

    @Test
    void observedCrawlStopRejectsIncompleteReceiptsUnsupportedEnginesAndReusedIds() throws Exception {
        ClientApi owner = mockClient();
        var execution = new ZapEngineScanExecution(owner);
        var origin = new ScanJob.AcceptanceOrigin(INSTANCE_A, SESSION_A, UUID.randomUUID());
        for (String component : List.of("Ascan", "ajaxSpider", "Spider")) {
            assertThatThrownBy(() -> execution.prepareObservedCrawlStop(component, "7", origin))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        for (String invalid : List.of("-1", "07", "2147483648", "7 ", "")) {
            assertThatThrownBy(() -> execution.prepareObservedCrawlStop("spider", invalid, origin))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> execution.prepareObservedCrawlStop("spider", "7", ORIGIN_A))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> execution.prepareObservedCrawlStop("spider", "7", null))
                .isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(owner);

        stubReportContext(owner, INSTANCE_A, SESSION_B);
        assertThatThrownBy(() -> execution.prepareObservedCrawlStop("spider", "7", origin))
                .isInstanceOf(ScanTrackingLostException.class);
        verify(owner).callApi("POST", "mcpzap", "action", "reportContext", Map.of());
        verifyNoMoreInteractions(owner);
        verifyNoInteractions(owner.spider, owner.clientSpider, owner.ajaxSpider, owner.ascan);
    }

    @Test
    void lostOrInvalidStopAcknowledgementNeverFallsBackToANativeStop() throws Exception {
        ClientApi owner = mockClient();
        stubReportContext(owner, INSTANCE_A, SESSION_A);
        var execution = new ZapEngineScanExecution(owner);
        var origin = new ScanJob.AcceptanceOrigin(INSTANCE_A, SESSION_A, UUID.randomUUID());
        when(owner.callApi(eq("POST"), eq("mcpzap"), eq("action"), eq("crawlStop"), anyMap()))
                .thenThrow(new ClientApiException("lost response"))
                .thenReturn(new ApiResponseElement("crawlStop", "false"), new ApiResponseElement("stopRequested", "true"));
        for (int i = 0; i < 3; i++) {
            Runnable stop = execution.prepareObservedCrawlStop("spider", "7", origin);
            clearInvocations(owner);
            assertThatThrownBy(stop::run).isInstanceOf(ZapApiException.class);
            verify(owner).callApi(eq("POST"), eq("mcpzap"), eq("action"), eq("crawlStop"), anyMap());
            verifyNoMoreInteractions(owner);
            verifyNoInteractions(owner.spider, owner.clientSpider);
        }
    }

    @Test
    void configurationParsesEndpointsReusesPrimaryAndRejectsInvalidValues() {
        ClientApi primary = mockClient();
        ZapInstanceRouter single = ZapInstanceRouter.fromConfiguration(
                primary, "zap-0", 8090, "secret", 5000, 10000, "  ", null);
        assertThat(single.isMultiInstance()).isFalse();
        assertThat(single.allClients()).containsExactly(primary);

        ZapInstanceRouter multi = ZapInstanceRouter.fromConfiguration(
                primary, "zap-0", 8090, "secret", 5000, 10000,
                INSTANCE_A + "=zap-0:8090, zap-1, [::1]:8091", null);
        assertThat(multi.isMultiInstance()).isTrue();
        assertThat(multi.allClients()).hasSize(3);
        assertThat(multi.allClients().getFirst()).isSameAs(primary);

        for (String invalid : List.of(
                " , ",
                "not-a-uuid=zap-0:8090",
                "http://zap-0:8090",
                "zap-0:99999",
                "zap-0:0",
                "zap-0/path",
                "zap-0:8090,zap-0:8090",
                INSTANCE_A + "=zap-0:8090," + INSTANCE_A + "=zap-1:8090",
                "2001:db8::1:8090")) {
            assertThatThrownBy(() -> ZapInstanceRouter.fromConfiguration(
                    primary, "zap-0", 8090, "secret", 5000, 10000, invalid, null))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void springConfigRegistersZapInstanceRouterWhenInstancesAreConfigured() {
        new ApplicationContextRunner()
                .withUserConfiguration(ZapApiConfig.class)
                .withBean(EngineMaintenanceGate.class, () -> mock(EngineMaintenanceGate.class))
                .withPropertyValues(
                        "zap.server.url=zap-0",
                        "zap.server.port=8090",
                        "zap.server.apiKey=test-key",
                        "zap.server.instances=zap-0:8090,zap-1:8090")
                .run(context -> {
                    assertThat(context).hasNotFailed().hasSingleBean(ZapInstanceRouter.class);
                    ZapInstanceRouter router = context.getBean(ZapInstanceRouter.class);
                    assertThat(router.isMultiInstance()).isTrue();
                    assertThat(router.allClients()).hasSize(2);
                    assertThat(router.allClients().getFirst()).isSameAs(context.getBean(ClientApi.class));
                });
    }

    @Test
    void discoversTargetInstanceEvenWhenPeerIsDownAndFailsClosedOnUnknownOrPinMismatch() throws Exception {
        ClientApi zapA = mockClient();
        ClientApi zapB = mockClient();
        when(zapA.callApi("POST", "mcpzap", "action", "reportContext", Map.of()))
                .thenThrow(new ClientApiException("zap-0 unreachable", null));
        stubReportContext(zapB, INSTANCE_B, SESSION_B);

        ZapInstanceRouter router = ZapInstanceRouter.ofEndpoints(zapA, List.of(
                new ZapInstanceRouter.Endpoint(zapA, null, "zap-0:8090"),
                new ZapInstanceRouter.Endpoint(zapB, null, "zap-1:8090")));

        assertThat(router.clientForRun(ORIGIN_B, "7")).isSameAs(zapB);
        assertThatThrownBy(() -> router.clientForRun(new ScanJob.AcceptanceOrigin(INSTANCE_UNKNOWN, SESSION_B), "7"))
                .isInstanceOf(ZapApiException.class)
                .hasMessageContaining(INSTANCE_UNKNOWN.toString());

        // Pin mismatch: endpoint pinned to INSTANCE_A reports INSTANCE_B -> fail closed for BOTH IDs.
        ClientApi misconfigured = mockClient();
        stubReportContext(misconfigured, INSTANCE_B, SESSION_B);
        ZapInstanceRouter pinned = ZapInstanceRouter.ofEndpoints(misconfigured, List.of(
                new ZapInstanceRouter.Endpoint(misconfigured, INSTANCE_A, "zap-0:8090")));
        assertThatThrownBy(() -> pinned.clientForRun(ORIGIN_A, "7")).isInstanceOf(ZapApiException.class);
        assertThatThrownBy(() -> pinned.clientForRun(ORIGIN_B, "7")).isInstanceOf(ZapApiException.class);

        // Single-instance wiped-ZAP protection: endpoint reports INSTANCE_B when job belongs to INSTANCE_A.
        ClientApi wipedPrimary = mockClient();
        stubReportContext(wipedPrimary, INSTANCE_B, SESSION_B);
        ZapInstanceRouter single = ZapInstanceRouter.single(wipedPrimary);
        assertThatThrownBy(() -> single.clientForRun(ORIGIN_A, "7")).isInstanceOf(ZapApiException.class);
        assertThat(single.clientForRun(ORIGIN_B, "7")).isSameAs(wipedPrimary);
    }

    @Test
    void identicalNativeIdAndSessionOnTwoInstancesUseTheirOwnProgressAndReport() throws Exception {
        ClientApi a = mockClient();
        ClientApi b = mockClient();
        stubReportContext(a, INSTANCE_A, SESSION_A);
        stubReportContext(b, INSTANCE_B, SESSION_A);
        when(a.ascan.status("7")).thenReturn(new ApiResponseElement("status", "35"));
        when(b.ascan.status("7")).thenReturn(new ApiResponseElement("status", "81"));
        UUID requestA = UUID.randomUUID();
        UUID requestB = UUID.randomUUID();
        stubExport(a, INSTANCE_A, SESSION_A, requestA, "a".repeat(64));
        stubExport(b, INSTANCE_B, SESSION_A, requestB, "b".repeat(64));
        var router = ZapInstanceRouter.ofEndpoints(a, List.of(
                new ZapInstanceRouter.Endpoint(a, INSTANCE_A, "a"),
                new ZapInstanceRouter.Endpoint(b, INSTANCE_B, "b")));
        var scans = new ZapEngineScanExecution(router);
        var reports = new ZapEngineReportAccess(router);
        assertThat(scans.readActiveScanProgressPercent("7", new ScanJob.AcceptanceOrigin(INSTANCE_B, SESSION_A)))
                .isEqualTo(81);
        assertThat(reports.exportRetainedReport(INSTANCE_B, SESSION_A, "7", requestB)).isEqualTo("b".repeat(64));
        verifyNoInteractions(a, a.ascan);
        assertThat(scans.readActiveScanProgressPercent("7", ORIGIN_A)).isEqualTo(35);
        assertThat(reports.exportRetainedReport(INSTANCE_A, SESSION_A, "7", requestA)).isEqualTo("a".repeat(64));
    }

    @Test
    void pinnedOwnerNeverProbesAnUnrelatedUnpinnedPeer() throws Exception {
        ClientApi owner = mockClient();
        ClientApi peer = mockClient();
        stubReportContext(owner, INSTANCE_A, SESSION_A);
        when(peer.callApi("POST", "mcpzap", "action", "reportContext", Map.of()))
                .thenThrow(new IllegalStateException("malformed identity response"));
        when(owner.ascan.status("7")).thenReturn(new ApiResponseElement("status", "35"));
        UUID request = UUID.randomUUID();
        stubExport(owner, INSTANCE_A, SESSION_A, request, "a".repeat(64));
        var router = ZapInstanceRouter.ofEndpoints(owner, List.of(
                new ZapInstanceRouter.Endpoint(peer, null, "peer"),
                new ZapInstanceRouter.Endpoint(owner, INSTANCE_A, "owner")));
        var scans = new ZapEngineScanExecution(router);
        var reports = new ZapEngineReportAccess(router);
        assertThat(reports.reportContext()).isEqualTo(new EngineReportAccess.ReportContext(INSTANCE_A, SESSION_A));
        assertThat(scans.readActiveScanProgressPercent("7", ORIGIN_A)).isEqualTo(35);
        scans.stopActiveScan("7", ORIGIN_A);
        verify(owner.ascan).stop("7");
        assertThat(reports.exportRetainedReport(INSTANCE_A, SESSION_A, "7", request)).isEqualTo("a".repeat(64));
        verifyNoInteractions(peer, peer.ascan);
    }

    @Test
    void malformedIdentityOnTheRequiredRouteFailsBeforeDispatch() throws Exception {
        ClientApi primary = mockClient();
        when(primary.callApi("POST", "mcpzap", "action", "reportContext", Map.of()))
                .thenReturn(responseSet("reportContext", Map.of("instanceId", INSTANCE_A.toString())));
        var launch = mock(NativeScanLaunch.class);
        var execution = new ZapEngineScanExecution(pinnedPrimary(primary));
        assertThatThrownBy(() -> execution.startActiveScan(activeRequest(), launch))
                .isInstanceOfSatisfying(ZapApiException.class, failure -> assertThat(failure.mayHaveDispatched()).isFalse());
        assertThatThrownBy(() -> execution.stopActiveScan("7", ORIGIN_A)).isInstanceOf(ZapApiException.class);
        verifyNoInteractions(launch, primary.ascan);
    }

    @Test
    void configuredEndpointNeverFallsBackToUnownedCallsOrUntrackedStarts() {
        ClientApi primary = mockClient();
        var router = pinnedPrimary(primary);
        var execution = new ZapEngineScanExecution(router);
        var ajax = new ZapEngineAjaxSpiderExecution(router);
        var reports = new ZapEngineReportAccess(router);
        assertThatThrownBy(() -> execution.startActiveScan(activeRequest())).isInstanceOf(ZapApiException.class);
        assertThatThrownBy(() -> execution.readActiveScanProgressPercent("7")).isInstanceOf(ZapApiException.class);
        assertThatThrownBy(() -> execution.stopActiveScan("7")).isInstanceOf(ZapApiException.class);
        assertThatThrownBy(ajax::readAjaxSpiderStatus).isInstanceOf(ZapApiException.class);
        assertThatThrownBy(ajax::stopAjaxSpider).isInstanceOf(ZapApiException.class);
        assertThatThrownBy(() -> reports.exportRetainedReport(SESSION_A, "7", UUID.randomUUID()))
                .isInstanceOf(ZapApiException.class);
        assertThatThrownBy(() -> reports.exportRetainedReport(null, SESSION_A, "7", UUID.randomUUID()))
                .isInstanceOf(ZapApiException.class);
        verifyNoInteractions(primary, primary.ascan, primary.ajaxSpider);
    }

    @Test
    void missingOrMisconfiguredPrimaryRejectsConfigurationAndStartBeforePreparation() throws Exception {
        ClientApi primary = mockClient();
        ClientApi other = mockClient();
        stubReportContext(primary, INSTANCE_B, SESSION_B);
        var omitted = ZapInstanceRouter.ofEndpoints(primary,
                List.of(new ZapInstanceRouter.Endpoint(other, null, "other")));
        var launch = mock(NativeScanLaunch.class);
        for (var router : List.of(omitted, pinnedPrimary(primary))) {
            assertThatThrownBy(() -> new ZapEngineRuntimeAccess(router)
                    .applyNetworkDefaults(new NetworkDefaults("mcp", 60, 60))).isInstanceOf(ZapApiException.class);
            assertThatThrownBy(() -> new ZapEngineScanExecution(router).startActiveScan(activeRequest(), launch))
                    .isInstanceOf(ZapApiException.class);
        }
        verifyNoInteractions(launch, primary.ascan, primary.network, other, other.ascan, other.network);
    }

    @Test
    void primaryOnlyOperationsRefuseAnOmittedOrMismatchedPrimaryBeforeAccess() throws Exception {
        ClientApi primary = mockClient();
        primary.autoupdate = mock(Autoupdate.class);
        primary.pscan = mock(Pscan.class);
        primary.context = mock(Context.class);
        primary.reports = mock(Reports.class);
        ClientApi peer = mockClient();
        stubReportContext(primary, INSTANCE_B, SESSION_B);
        var omitted = ZapInstanceRouter.ofEndpoints(primary,
                List.of(new ZapInstanceRouter.Endpoint(peer, null, "peer")));
        for (var router : List.of(omitted, pinnedPrimary(primary))) {
            var runtime = new ZapEngineRuntimeAccess(router);
            var policies = new ZapEngineScanExecution(router);
            var reports = new ZapEngineReportAccess(router);
            var addons = new ZapEngineAddonAccess(router);
            assertThatThrownBy(runtime::readVersion).isInstanceOf(ZapApiException.class);
            assertThatThrownBy(runtime::readScannerInventory).isInstanceOf(ZapApiException.class);
            assertThatThrownBy(policies::listActiveScanPolicyNames).isInstanceOf(ZapApiException.class);
            assertThatThrownBy(() -> policies.loadActiveScanPolicyCategories("Default")).isInstanceOf(ZapApiException.class);
            assertThatThrownBy(() -> policies.loadActiveScanPolicyRules("Default")).isInstanceOf(ZapApiException.class);
            assertThatThrownBy(() -> policies.updateActiveScanRuleState(
                    new ActiveScanRuleMutation("Default", List.of("1"), false, null, null)))
                    .isInstanceOf(ZapApiException.class);
            assertThatThrownBy(reports::listReportTemplates).isInstanceOf(ZapApiException.class);
            assertThatThrownBy(() -> reports.generateReport(reportRequest())).isInstanceOf(ZapApiException.class);
            assertThatThrownBy(() -> reports.generateScopedReport(reportRequest())).isInstanceOf(ZapApiException.class);
            assertThatThrownBy(addons::inventory).isInstanceOf(ZapApiException.class);
            assertThatThrownBy(addons::marketplace).isInstanceOf(ZapApiException.class);
            assertThatThrownBy(addons::passiveRules).isInstanceOf(ZapApiException.class);
            assertThatThrownBy(() -> addons.install("fixture")).isInstanceOf(ZapApiException.class);
            assertThatThrownBy(() -> addons.requireQuiescent(mock(EngineMaintenanceGate.class),
                    new ZapEngineAddonAccess.Inventory("fixture", List.of(), List.of())))
                    .isInstanceOf(ZapApiException.class);
        }
        verifyNoInteractions(primary.ascan, primary.network, primary.core, primary.autoupdate,
                primary.pscan, primary.context, primary.reports, primary.spider, peer);
    }

    @Test
    void reportPreparationNeverChangesOrRemovesAContextOnTheReplacementSession() throws Exception {
        ClientApi primary = mockClient();
        primary.context = mock(Context.class);
        primary.reports = mock(Reports.class);
        when(primary.callApi("POST", "mcpzap", "action", "reportContext", Map.of()))
                .thenReturn(context(INSTANCE_A, SESSION_A), context(INSTANCE_A, SESSION_B));
        var reports = new ZapEngineReportAccess(pinnedPrimary(primary));
        assertThatThrownBy(() -> reports.generateScopedReport(reportRequest())).isInstanceOf(ZapApiException.class);
        verify(primary.context).newContext(org.mockito.ArgumentMatchers.startsWith("mcp-report-"));
        verifyNoMoreInteractions(primary.context);
        verifyNoInteractions(primary.reports);
    }

    @Test
    void refusesConflictingAcknowledgementsAndNeverFallsBackToLegacyStart() throws Exception {
        for (var wrong : List.of(ORIGIN_B, new ScanJob.AcceptanceOrigin(INSTANCE_A, SESSION_B))) {
            ClientApi primary = mockClient();
            stubReportContext(primary, INSTANCE_A, SESSION_A);
            stubStartAck(primary, "scanStart", wrong.instanceId(), wrong.sessionId(), "7");
            var launch = mock(NativeScanLaunch.class);
            var execution = new ZapEngineScanExecution(pinnedPrimary(primary));
            assertThatThrownBy(() -> execution.startActiveScan(activeRequest(), launch))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("acknowledgement");
            verify(launch).beforeDispatch();
            verify(launch).preserveReport();
            verify(launch).expectedContext();
            verifyNoMoreInteractions(launch);
        }
        for (String code : List.of("bad_action", "no_implementor")) {
            ClientApi primary = mockClient();
            stubReportContext(primary, INSTANCE_A, SESSION_A);
            when(primary.callApi(eq("POST"), eq("mcpzap"), eq("action"), eq("scanStart"), anyMap()))
                    .thenThrow(new ClientApiException("Unsupported", code, null));
            var launch = mock(NativeScanLaunch.class);
            var execution = new ZapEngineScanExecution(pinnedPrimary(primary));
            assertThatThrownBy(() -> execution.startActiveScan(activeRequest(), launch))
                    .isInstanceOf(ZapApiException.class);
            verify(primary.ascan, never()).scan(activeRequest().targetUrl(), "true", "false", null, null, null);
            verify(launch).beforeDispatch();
            verify(launch).preserveReport();
            verify(launch).expectedContext();
            verifyNoMoreInteractions(launch);
        }
    }

    @Test
    void refusesToDispatchIfThePrimaryChangesSessionDuringPreparation() throws Exception {
        ClientApi primary = mockClient();
        when(primary.callApi("POST", "mcpzap", "action", "reportContext", Map.of()))
                .thenReturn(context(INSTANCE_A, SESSION_A), context(INSTANCE_A, SESSION_B));
        var launch = mock(NativeScanLaunch.class);
        var execution = new ZapEngineScanExecution(pinnedPrimary(primary));
        assertThatThrownBy(() -> execution.startActiveScan(activeRequest(), launch))
                .isInstanceOf(ZapApiException.class);
        verify(launch).expectedContext();
        verifyNoMoreInteractions(launch);
        verify(primary, never()).callApi(eq("POST"), eq("mcpzap"), eq("action"), eq("scanStart"), anyMap());
    }

    @Test
    void sessionChangeWhileSavingTheIntentCannotSendTheLaunchToTheNewSession() throws Exception {
        ClientApi primary = mockClient();
        AtomicBoolean saved = new AtomicBoolean();
        when(primary.callApi("POST", "mcpzap", "action", "reportContext", Map.of()))
                .thenAnswer(call -> context(INSTANCE_A, saved.get() ? SESSION_B : SESSION_A));
        var launch = new NativeScanLaunch() {
            @Override public void beforeDispatch() { saved.set(true); }
        };
        var scans = new ZapEngineScanExecution(pinnedPrimary(primary));
        assertThatThrownBy(() -> scans.startActiveScan(activeRequest(), launch))
                .isInstanceOfSatisfying(ZapApiException.class, failure -> assertThat(failure.mayHaveDispatched()).isFalse());
        assertThat(saved).isTrue();
        verify(primary, never()).callApi(eq("POST"), eq("mcpzap"), eq("action"), eq("scanStart"), anyMap());
    }

    @Test
    void maintenanceDuringIntentCommitDefersWithoutSendingTheStart() throws Exception {
        ClientApi primary = mockClient();
        var saved = new AtomicBoolean();
        when(primary.callApi("POST", "mcpzap", "action", "reportContext", Map.of())).thenAnswer(call -> {
            if (saved.get()) throw new EngineBusyException("maintenance", null);
            return context(INSTANCE_A, SESSION_A);
        });
        var launch = new NativeScanLaunch() {
            @Override public void beforeDispatch() { saved.set(true); }
        };
        var scans = new ZapEngineScanExecution(pinnedPrimary(primary));
        assertThatThrownBy(() -> scans.startActiveScan(activeRequest(), launch)).isInstanceOf(EngineBusyException.class);
        assertThat(saved).isTrue();
        verify(primary, never()).callApi(eq("POST"), eq("mcpzap"), eq("action"), eq("scanStart"), anyMap());
    }

    @Test
    void malformedObservationReferenceCannotDowngradeConfiguredAcceptanceToNativeOnly() throws Exception {
        ClientApi primary = mockClient();
        stubReportContext(primary, INSTANCE_A, SESSION_A);
        when(primary.callApi(eq("POST"), eq("mcpzap"), eq("action"), eq("scanStart"), anyMap()))
                .thenReturn(responseSet("scanStart", Map.of("instanceId", INSTANCE_A.toString(),
                        "sessionId", SESSION_A.toString(), "result", "7", "scanId", "7",
                        "observationRunId", "invalid")));
        var launch = mock(NativeScanLaunch.class);
        var execution = new ZapEngineScanExecution(pinnedPrimary(primary));
        assertThatThrownBy(() -> execution.startActiveScan(activeRequest(), launch))
                .isInstanceOf(IllegalStateException.class);
        verify(launch).beforeDispatch();
        verify(launch).preserveReport();
        verify(launch).expectedContext();
        verifyNoMoreInteractions(launch);
    }

    @Test
    void unreachablePinnedOwnerCannotBeReplacedByAnUnpinnedClaimant() throws Exception {
        ClientApi owner = mockClient();
        ClientApi peer = mockClient();
        when(owner.callApi("POST", "mcpzap", "action", "reportContext", Map.of()))
                .thenThrow(new ClientApiException("offline", null));
        stubReportContext(peer, INSTANCE_A, SESSION_A);
        var router = ZapInstanceRouter.ofEndpoints(peer, List.of(
                new ZapInstanceRouter.Endpoint(peer, null, "peer"),
                new ZapInstanceRouter.Endpoint(owner, INSTANCE_A, "owner")));
        var execution = new ZapEngineScanExecution(router);
        assertThatThrownBy(() -> execution.readActiveScanProgressPercent("7", ORIGIN_A))
                .isExactlyInstanceOf(ZapApiException.class);
        assertThatThrownBy(() -> new ZapEngineReportAccess(router).reportContext())
                .isExactlyInstanceOf(ZapApiException.class);
        assertThatThrownBy(() -> new ZapEngineReportAccess(router).reportSession())
                .isExactlyInstanceOf(ZapApiException.class);
        verifyNoInteractions(peer.ascan, owner.ascan);
        verify(peer, never()).callApi(eq("POST"), eq("mcpzap"), eq("action"), eq("reportSession"), anyMap());
    }

    @Test
    void peerDiscoveryMustNotLeaveAStaleSessionAuthorizedForNativeCalls() throws Exception {
        ClientApi owner = mockClient();
        ClientApi peer = mockClient();
        AtomicBoolean replaced = new AtomicBoolean();
        when(owner.callApi("POST", "mcpzap", "action", "reportContext", Map.of()))
                .thenAnswer(call -> context(INSTANCE_A, replaced.get() ? SESSION_B : SESSION_A));
        when(peer.callApi("POST", "mcpzap", "action", "reportContext", Map.of())).thenAnswer(call -> {
            replaced.set(true);
            return context(INSTANCE_B, SESSION_B);
        });
        var router = ZapInstanceRouter.ofEndpoints(owner, List.of(
                new ZapInstanceRouter.Endpoint(owner, null, "owner"),
                new ZapInstanceRouter.Endpoint(peer, null, "peer")));
        var scans = new ZapEngineScanExecution(router);
        assertThatThrownBy(() -> scans.stopActiveScan("7", ORIGIN_A)).isInstanceOf(ScanTrackingLostException.class);
        replaced.set(false);
        assertThatThrownBy(() -> scans.readActiveScanProgressPercent("7", ORIGIN_A))
                .isInstanceOf(ScanTrackingLostException.class);
        replaced.set(false);
        assertThatThrownBy(() -> new ZapEngineAjaxSpiderExecution(router).stopAjaxSpider(ORIGIN_A))
                .isInstanceOf(ZapApiException.class);
        replaced.set(false);
        assertThatThrownBy(() -> scans.startActiveScan(activeRequest(), recordingLaunch()))
                .isInstanceOf(ZapApiException.class);
        verifyNoInteractions(owner.ascan, owner.ajaxSpider, owner.core, peer.ascan, peer.ajaxSpider);
    }

    @Test
    void sessionTurnoverDiscardsInFlightProgressAndRefusesOldRunControlsOrExport() throws Exception {
        ClientApi primary = mockClient();
        when(primary.callApi("POST", "mcpzap", "action", "reportContext", Map.of()))
                .thenReturn(context(INSTANCE_A, SESSION_A), context(INSTANCE_A, SESSION_B));
        when(primary.ascan.status("7")).thenReturn(new ApiResponseElement("status", "100"));
        var router = pinnedPrimary(primary);
        var execution = new ZapEngineScanExecution(router);
        assertThatThrownBy(() -> execution.readActiveScanProgressPercent("7", ORIGIN_A))
                .isInstanceOf(ScanTrackingLostException.class);
        verify(primary.ascan).status("7");
        assertThatThrownBy(() -> execution.stopActiveScan("7", ORIGIN_A)).isInstanceOf(ScanTrackingLostException.class);
        verify(primary.ascan, never()).stop("7");
        var ajax = new ZapEngineAjaxSpiderExecution(router);
        assertThatThrownBy(() -> ajax.readAjaxSpiderStatus(ORIGIN_A)).isExactlyInstanceOf(ZapApiException.class);
        assertThatThrownBy(() -> ajax.stopAjaxSpider(ORIGIN_A)).isExactlyInstanceOf(ZapApiException.class);
        verifyNoInteractions(primary.ajaxSpider);
        assertThatThrownBy(() -> new ZapEngineReportAccess(router)
                .exportRetainedReport(INSTANCE_A, SESSION_A, "7", UUID.randomUUID())).isInstanceOf(ZapApiException.class);
        verify(primary, never()).callApi(eq("POST"), eq("mcpzap"), eq("action"), eq("retainedReportV3"), anyMap());
    }

    @Test
    void duplicateOrReplacedInstanceCannotInheritAnExistingRoute() throws Exception {
        ClientApi a = mockClient();
        ClientApi b = mockClient();
        stubReportContext(a, INSTANCE_A, SESSION_A);
        stubReportContext(b, INSTANCE_B, SESSION_B);
        var router = ZapInstanceRouter.ofEndpoints(a, List.of(
                new ZapInstanceRouter.Endpoint(a, null, "a"), new ZapInstanceRouter.Endpoint(b, null, "b")));
        assertThat(router.clientForRun(ORIGIN_A, "7")).isSameAs(a);
        stubReportContext(b, INSTANCE_A, SESSION_B);
        var execution = new ZapEngineScanExecution(router);
        assertThatThrownBy(() -> execution.readActiveScanProgressPercent("7", ORIGIN_A))
                .isExactlyInstanceOf(ZapApiException.class);
        assertThatThrownBy(() -> execution.startActiveScan(activeRequest(), recordingLaunch()))
                .isInstanceOf(ZapApiException.class);
        assertThatThrownBy(() -> new ZapEngineReportAccess(router)
                .exportRetainedReport(INSTANCE_A, SESSION_A, "7", UUID.randomUUID())).isInstanceOf(ZapApiException.class);
        stubReportContext(a, INSTANCE_UNKNOWN, SESSION_A);
        stubReportContext(b, INSTANCE_B, SESSION_B);
        assertThatThrownBy(() -> execution.stopActiveScan("7", ORIGIN_A)).isExactlyInstanceOf(ZapApiException.class);
        verifyNoInteractions(a.ascan, b.ascan);
    }

    private static ZapInstanceRouter pinnedPrimary(ClientApi primary) {
        return ZapInstanceRouter.ofEndpoints(primary,
                List.of(new ZapInstanceRouter.Endpoint(primary, INSTANCE_A, "primary")));
    }

    private static ActiveScanRequest activeRequest() {
        return new ActiveScanRequest("https://fixture.invalid", "true", null, 1, 1, 1);
    }

    private static ReportGenerationRequest reportRequest() {
        return new ReportGenerationRequest("test", "json", "", "", "", "https://fixture.invalid/",
                "", "", "", "test.json", "", "", "false");
    }

    private static void stubExport(ClientApi client, UUID instance, UUID session, UUID request, String digest)
            throws Exception {
        when(client.callApi("POST", "mcpzap", "action", "retainedReportV3", Map.of(
                "instanceId", instance.toString(), "sessionId", session.toString(),
                "scanId", "7", "requestId", request.toString())))
                .thenReturn(new ApiResponseElement("retainedReportV3", digest));
    }

    @Test
    void startPollStopAndRetainedReportsRouteStrictlyToOwningInstanceAcrossAllEngines() throws Exception {
        ClientApi zapA = mockClient();
        ClientApi zapB = mockClient();
        stubReportContext(zapA, INSTANCE_A, SESSION_A);
        stubReportContext(zapB, INSTANCE_B, SESSION_B);

        ZapInstanceRouter router = ZapInstanceRouter.ofEndpoints(zapA, List.of(
                new ZapInstanceRouter.Endpoint(zapA, null, "zap-0:8090"),
                new ZapInstanceRouter.Endpoint(zapB, null, "zap-1:8090")));
        ZapEngineScanExecution scanExec = new ZapEngineScanExecution(router);
        ZapEngineAjaxSpiderExecution ajaxExec = new ZapEngineAjaxSpiderExecution(router);
        ZapEngineReportAccess reportAccess = new ZapEngineReportAccess(router);
        ZapEngineRuntimeAccess runtimeAccess = new ZapEngineRuntimeAccess(router);

        // Defaults and every new start stay on the same verified primary.
        when(zapA.network.getDefaultUserAgent()).thenReturn(new ApiResponseElement("ua", "old"));
        when(zapA.network.getConnectionTimeout()).thenReturn(new ApiResponseElement("t", "10"));
        when(zapA.network.getDnsTtlSuccessfulQueries()).thenReturn(new ApiResponseElement("dns", "30"));
        runtimeAccess.applyNetworkDefaults(new NetworkDefaults("mcp-ua", 60, 60));
        verify(zapA.network).setDefaultUserAgent("mcp-ua");
        verifyNoInteractions(zapB.network);

        stubStartAck(zapA, "crawlStart", INSTANCE_A, SESSION_A, "7");
        scanExec.startSpiderScan(new SpiderScanRequest("https://a.example", 2, 2, 5, 10), recordingLaunch());
        scanExec.startClientSpiderScan(new ClientSpiderScanRequest("https://b.example", 2, 5), recordingLaunch());

        when(zapA.ajaxSpider.optionMaxDuration()).thenReturn(new ApiResponseElement("d", "15"));
        when(zapA.ajaxSpider.status()).thenReturn(new ApiResponseElement("status", "stopped"));
        when(zapA.ajaxSpider.setOptionNumberOfBrowsers(1)).thenReturn(new ApiResponseElement("r", "OK"));
        when(zapA.ajaxSpider.setOptionMaxDuration(15)).thenReturn(new ApiResponseElement("r", "OK"));
        stubAjaxStartAck(zapA, INSTANCE_A, SESSION_A);
        ajaxExec.startAjaxSpider(new AjaxSpiderScanRequest("https://a.example", 15), recordingLaunch());

        verify(zapA.spider).setOptionMaxDepth(2);
        verify(zapB.spider, never()).setOptionMaxDepth(2);
        verify(zapA).callApi("clientSpider", "action", "setOptionMaxDuration", Map.of("Integer", "5"));
        verify(zapB, never()).callApi("clientSpider", "action", "setOptionMaxDuration", Map.of("Integer", "5"));
        verify(zapB, never()).callApi(eq("POST"), eq("mcpzap"), eq("action"), eq("crawlStart"), anyMap());

        // Poll & stop route strictly to the owning ZAP instance even though both use scanId "7".
        when(zapA.spider.status("7")).thenReturn(new ApiResponseElement("status", "40"));
        when(zapB.clientSpider.status("7")).thenReturn(new ApiResponseElement("status", "80"));
        when(zapA.ajaxSpider.status()).thenReturn(new ApiResponseElement("status", "running"));
        when(zapA.ajaxSpider.numberOfResults()).thenReturn(new ApiResponseElement("n", "4"));

        assertThat(scanExec.readSpiderProgressPercent("7", ORIGIN_A)).isEqualTo(40);
        assertThat(scanExec.readClientSpiderProgressPercent("7", ORIGIN_B)).isEqualTo(80);
        assertThat(ajaxExec.readAjaxSpiderStatus(ORIGIN_A).running()).isTrue();
        verify(zapB.spider, never()).status("7");
        verify(zapA.clientSpider, never()).status("7");
        verify(zapB.ajaxSpider, never()).status();

        scanExec.stopSpiderScan("7", ORIGIN_A);
        scanExec.stopClientSpiderScan("7", ORIGIN_B);
        ajaxExec.stopAjaxSpider(ORIGIN_A);
        verify(zapA.spider).stop("7");
        verify(zapB.spider, never()).stop("7");
        verify(zapB.clientSpider).stop("7");
        verify(zapA.clientSpider, never()).stop("7");
        verify(zapA.ajaxSpider).stop();
        verify(zapB.ajaxSpider, never()).stop();

        // Retained report export routes strictly to INSTANCE_B.
        UUID reqId = UUID.randomUUID();
        when(zapB.callApi("POST", "mcpzap", "action", "retainedReportV3", Map.of(
                "instanceId", INSTANCE_B.toString(),
                "sessionId", SESSION_B.toString(),
                "scanId", "7",
                "requestId", reqId.toString())))
                .thenReturn(new ApiResponseElement("retainedReportV3", "a".repeat(64)));
        assertThat(reportAccess.exportRetainedReport(INSTANCE_B, SESSION_B, "7", reqId)).isEqualTo("a".repeat(64));
        verify(zapA, never()).callApi(eq("POST"), eq("mcpzap"), eq("action"), eq("retainedReportV3"), anyMap());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void queuedMultiZapActiveScansWithIdenticalNativeScanIdRoutePollsStopsAndReportsWithoutCrosstalk(
            boolean hasCompanionRun) throws Exception {
        TestPostgresJobStore.truncate();
        PostgresScanJobStore store = TestPostgresJobStore.freshStore();

        ClientApi zapA = mockClient();
        ClientApi zapB = mockClient();
        stubReportContext(zapA, INSTANCE_A, SESSION_A);
        stubReportContext(zapB, INSTANCE_B, SESSION_B);
        var originA = stubStartAck(zapA, "scanStart", INSTANCE_A, SESSION_A, "7");

        AtomicInteger progressA = new AtomicInteger(30);
        AtomicInteger progressB = new AtomicInteger(40);
        when(zapA.ascan.status("7")).thenAnswer(inv -> new ApiResponseElement("status", String.valueOf(progressA.get())));
        when(zapB.ascan.status("7")).thenAnswer(inv -> new ApiResponseElement("status", String.valueOf(progressB.get())));
        var originB = hasCompanionRun
                ? new ScanJob.AcceptanceOrigin(INSTANCE_B, SESSION_B, UUID.randomUUID()) : ORIGIN_B;

        ZapInstanceRouter router = ZapInstanceRouter.ofEndpoints(zapA, List.of(
                new ZapInstanceRouter.Endpoint(zapA, null, "zap-0:8090"),
                new ZapInstanceRouter.Endpoint(zapB, null, "zap-1:8090")));
        ZapEngineScanExecution scanExec = new ZapEngineScanExecution(router);
        ZapEngineReportAccess reportAccess = new ZapEngineReportAccess(router);

        ScanLimitProperties limits = new ScanLimitProperties();
        limits.setMaxConcurrentActiveScans(2);
        UrlValidationService urlValidation = mock(UrlValidationService.class);
        ActiveScanService active = new ActiveScanService(scanExec, urlValidation, limits);
        SpiderScanService spider = new SpiderScanService(scanExec, urlValidation, limits);
        AjaxSpiderService ajax = new AjaxSpiderService(new ZapEngineAjaxSpiderExecution(router), urlValidation, limits);
        ClientSpiderService clientSpider = new ClientSpiderService(scanExec, urlValidation, limits);

        var workspaces = new ClientWorkspaceResolver(new ApiKeyProperties());
        var safety = new ScanJobLaunchSafety(store,
                new ScanJobRouting(reportAccess, mock(AuthSessionService.class), workspaces, mock(ObservationWriterGuard.class)));
        ReflectionTestUtils.invokeMethod(safety, "configureReports", reportAccess, workspaces, true);
        safety.configureCrawlStops(scanExec);

        ScanJobQueueService queue = new ScanJobQueueService(
                active, spider, providerOf(ajax), providerOf(clientSpider), urlValidation, limits, store,
                providerOf(new SingleNodeQueueLeadershipCoordinator()), providerOf(null), safety,
                false, 15_000L, 1, 0L, 0L, 1.0, 1, 0L, 0L, 1.0, 180_000L, 30_000L);
        ReflectionTestUtils.invokeMethod(queue, "setClientWorkspaceResolver", workspaces);

        try {
            String jobAId = extractJobId(queue.queueActiveScan("https://a.example", "true", "Default", null));
            // A prior deployment accepted B. This queue must preserve that receipt across a primary change.
            String jobBId = saveExistingSecondaryJob(store, safety, originB);

            ScanJob jobA = store.load(jobAId).orElseThrow();
            ScanJob jobB = store.load(jobBId).orElseThrow();
            assertThat(jobA.getStatus()).isEqualTo(ScanJobStatus.RUNNING);
            assertThat(jobB.getStatus()).isEqualTo(ScanJobStatus.RUNNING);
            assertThat(jobA.getZapScanId()).isEqualTo("7");
            assertThat(jobB.getZapScanId()).isEqualTo("7");
            assertThat(jobA.acceptanceOrigin()).isEqualTo(originA);
            assertThat(jobB.acceptanceOrigin()).isEqualTo(originB);
            // Atomic scanStart origin prevents ReportBinding split-brain across instances.
            assertThat(jobA.getLaunchAttempt().report().instanceId()).isEqualTo(INSTANCE_A);
            assertThat(jobA.getLaunchAttempt().report().sessionId()).isEqualTo(SESSION_A);
            assertThat(jobB.getLaunchAttempt().report().instanceId()).isEqualTo(INSTANCE_B);
            assertThat(jobB.getLaunchAttempt().report().sessionId()).isEqualTo(SESSION_B);

            // Poll tick refreshes each job from its owning ZAP instance only.
            TestPostgresJobStore.saveObservation(jobA, ScanEngineObservation.EngineState.RUNNING, 30);
            if (hasCompanionRun) {
                TestPostgresJobStore.saveObservation(jobB, ScanEngineObservation.EngineState.RUNNING, 40);
            }
            queue.processQueue();
            awaitProgress(store, jobAId, 30);
            awaitProgress(store, jobBId, 40);

            // The same scan number on two engines must never authorize a numeric stop.
            if (hasCompanionRun) {
                var exact = Map.of("component", "ascan", "scanId", "7", "instanceId", INSTANCE_B.toString(),
                        "sessionId", SESSION_B.toString(), "observationRunId", originB.observationRunId().toString());
                when(zapB.callApi("POST", "mcpzap", "action", "crawlStop", exact))
                        .thenReturn(new ApiResponseElement("crawlStop", "true"));
                assertThat(queue.cancelScanJob(jobBId)).contains("Scan Stop Delivery: acknowledged");
                verify(zapB).callApi("POST", "mcpzap", "action", "crawlStop", exact);
                assertThat(store.loadStrict(jobBId).orElseThrow().getStatus()).isEqualTo(ScanJobStatus.RUNNING);
                assertThat(new JdbcTemplate(TestPostgresJobStore.dataSource()).update("""
                        UPDATE scan_engine_observations SET engine_state = 'STOPPED_OUTCOME_UNKNOWN',
                           observed_seq = 2, source_observed_at = CURRENT_TIMESTAMP WHERE observation_run_id = ?
                        """, originB.observationRunId().toString())).isEqualTo(1);
                assertThat(queue.getScanJobStatus(jobBId)).contains("Status: STOPPED", "Progress: 40%");
                assertThat(store.loadStrict(jobBId).orElseThrow().getStatus()).isEqualTo(ScanJobStatus.STOPPED);
            } else {
                assertThat(queue.cancelScanJob(jobBId)).contains("Scan Stop: unavailable");
                verify(zapB, never()).callApi(eq("POST"), eq("mcpzap"), eq("action"), eq("crawlStop"), anyMap());
                assertThat(store.loadStrict(jobBId).orElseThrow().isCancellationRequested()).isFalse();
            }
            assertThat(store.load(jobAId).orElseThrow().getStatus()).isEqualTo(ScanJobStatus.RUNNING);
            verify(zapA, never()).callApi(eq("POST"), eq("mcpzap"), eq("action"), eq("crawlStop"), anyMap());
            verify(zapB.ascan, never()).stop("7");
            verify(zapA.ascan, never()).stop("7");

            // Complete Job A on zapA -> transitions to SUCCEEDED; retainedReportV3 routes to zapA.
            progressA.set(100);
            var db = new JdbcTemplate(TestPostgresJobStore.dataSource());
            db.update("UPDATE scan_engine_observation_writers SET instance_id = ? WHERE writer_role = SESSION_USER",
                    INSTANCE_A.toString());
            assertThat(db.update("""
                    UPDATE scan_engine_observations SET engine_state = 'FINISHED', progress_percent = 100,
                       observed_seq = 2, source_observed_at = CURRENT_TIMESTAMP WHERE observation_run_id = ?
                    """, originA.observationRunId().toString())).isEqualTo(1);
            queue.processQueue();
            awaitStatus(store, jobAId, ScanJobStatus.SUCCEEDED);
            ScanJob completedA = store.load(jobAId).orElseThrow();

            UUID reqId = UUID.randomUUID();
            when(zapA.callApi("POST", "mcpzap", "action", "retainedReportV3", Map.of(
                    "instanceId", INSTANCE_A.toString(),
                    "sessionId", SESSION_A.toString(),
                    "scanId", "7",
                    "requestId", reqId.toString())))
                    .thenReturn(new ApiResponseElement("retainedReportV3", "b".repeat(64)));
            assertThat(reportAccess.exportRetainedReport(
                    completedA.getLaunchAttempt().report().instanceId(),
                    completedA.getLaunchAttempt().report().sessionId(),
                    completedA.getZapScanId(),
                    reqId)).isEqualTo("b".repeat(64));
            verify(zapB, never()).callApi(eq("POST"), eq("mcpzap"), eq("action"), eq("retainedReportV3"), anyMap());
        } finally {
            ReflectionTestUtils.invokeMethod(queue, "shutdownExecutor");
            safety.close();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void otherPodClaimsQueuedJobUsingOriginalDestinationDespiteReversedEndpointOrder(boolean submittedByA)
            throws Exception {
        var store = TestPostgresJobStore.freshStore();
        var a = mockClient();
        var b = mockClient();
        stubReportContext(a, INSTANCE_A, SESSION_A);
        stubReportContext(b, INSTANCE_B, SESSION_B);
        var owner = submittedByA ? a : b;
        var peer = submittedByA ? b : a;
        var expected = submittedByA ? ORIGIN_A : ORIGIN_B;
        var bound = stubStartAck(owner, "scanStart", expected.instanceId(), expected.sessionId(), "7");
        try (var submitter = pod(submittedByA, 0, owner, a, b);
             var worker = pod(!submittedByA, 1, owner, a, b)) {
            String id = submitter.submit("handover");
            var queued = store.loadStrict(id).orElseThrow();
            assertThat(queued.getStatus()).isEqualTo(ScanJobStatus.QUEUED);
            assertThat(queued.getClaimOwnerId()).isNull();
            assertThat(queued.getLaunchAttempt()).isNull();
            assertThat(queued.getRoutingIntent()).isEqualTo(new ScanJob.RoutingIntent(
                    expected.instanceId(), expected.sessionId(), null, "default-workspace"));
            verifyNoInteractions(owner.ascan, peer, peer.ascan);

            worker.tick();

            var running = store.loadStrict(id).orElseThrow();
            assertThat(running.getClaimOwnerId()).isEqualTo(submittedByA ? "pod-b" : "pod-a");
            assertThat(running.getRoutingIntent()).isEqualTo(queued.getRoutingIntent());
            assertThat(running.acceptanceOrigin()).isEqualTo(bound);
            assertThat(running.getZapScanId()).isEqualTo("7");
            TestPostgresJobStore.saveObservation(running, ScanEngineObservation.EngineState.RUNNING, 30);
            assertThat(submitter.queue().getScanJobStatus(id)).contains("Status: RUNNING");
            verify(owner).callApi(eq("POST"), eq("mcpzap"), eq("action"), eq("scanStart"),
                    argThat(params -> expected.instanceId().toString().equals(params.get("instanceId"))
                            && expected.sessionId().toString().equals(params.get("sessionId"))));
            verifyNoInteractions(peer, peer.ascan);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void replayPreservesIntentAndWorkerRefusesConflictingPrimaryOrChangedSession(boolean differentPrimary)
            throws Exception {
        var store = TestPostgresJobStore.freshStore();
        var a = mockClient();
        var b = mockClient();
        stubReportContext(a, INSTANCE_A, SESSION_A);
        // Same session number on a different instance must also be refused.
        stubReportContext(b, INSTANCE_B, SESSION_A);
        try (var submitter = pod(true, 0, a, a, b);
             var worker = pod(false, 1, differentPrimary ? b : a, a, b)) {
            String id = submitter.submit("conflict");
            var intent = store.loadStrict(id).orElseThrow().getRoutingIntent();
            assertThat(intent).isNotNull();
            if (!differentPrimary) stubReportContext(a, INSTANCE_A, SESSION_B);
            clearInvocations(a, b);
            assertThat(worker.submit("conflict")).isEqualTo(id);
            verifyNoInteractions(a, b, a.ascan, b.ascan);

            worker.tick();

            var refused = store.loadStrict(id).orElseThrow();
            assertThat(refused.getRoutingIntent()).isEqualTo(intent);
            assertThat(refused.acceptanceOrigin()).isNull();
            assertThat(submitter.queue().getScanJobStatus(id)).contains("Status: FAILED");
            assertThat(worker.submit("conflict")).isEqualTo(id);
            assertThat(store.loadStrict(id).orElseThrow().getRoutingIntent()).isEqualTo(intent);
            assertThat(refused.getLastError()).isNotBlank();
            assertThat(refused.getLaunchAttempt()).isNull();
            assertThat(refused.getClaimOwnerId()).isNull();
            assertThat(store.listUnfinished()).isEmpty();
            verifyNoInteractions(a.ascan, b.ascan, a.core, b.core);
            for (var endpoint : List.of(a, b)) {
                verify(endpoint, never()).callApi(eq("POST"), eq("mcpzap"), eq("action"), eq("scanStart"), anyMap());
            }
        }
    }

    @Test
    void simultaneousAdmissionsKeepOnlyTheWinningDestinationForTheSameKey() throws Exception {
        var store = TestPostgresJobStore.freshStore();
        var a = mockClient();
        var b = mockClient();
        // Both workers must pass the initial replay lookup before either inserts a row.
        var bothLookedUp = new CyclicBarrier(2);
        when(a.callApi("POST", "mcpzap", "action", "reportContext", Map.of())).thenAnswer(ignored -> {
            bothLookedUp.await(5, TimeUnit.SECONDS);
            return context(INSTANCE_A, SESSION_A);
        });
        when(b.callApi("POST", "mcpzap", "action", "reportContext", Map.of())).thenAnswer(ignored -> {
            bothLookedUp.await(5, TimeUnit.SECONDS);
            return context(INSTANCE_B, SESSION_B);
        });
        try (var first = pod(true, 0, a, a, b);
             var second = pod(false, 0, b, a, b);
             var workers = Executors.newFixedThreadPool(2)) {
            var left = workers.submit(() -> first.submit("race"));
            var right = workers.submit(() -> second.submit("race"));
            String id = left.get(10, TimeUnit.SECONDS);
            assertThat(right.get(10, TimeUnit.SECONDS)).isEqualTo(id);
            assertThat(store.listUnfinished()).extracting(ScanJob::getId).containsExactly(id);
            var winner = store.loadStrict(id).orElseThrow().getRoutingIntent();
            assertThat(winner).isIn(new ScanJob.RoutingIntent(INSTANCE_A, SESSION_A, null, "default-workspace"),
                    new ScanJob.RoutingIntent(INSTANCE_B, SESSION_B, null, "default-workspace"));
            clearInvocations(a, b);
            assertThat(first.submit("race")).isEqualTo(id);
            assertThat(second.submit("race")).isEqualTo(id);
            assertThat(store.loadStrict(id).orElseThrow().getRoutingIntent()).isEqualTo(winner);
            verifyNoInteractions(a, b, a.ascan, b.ascan);
        }
    }

    @Test
    void unboundLegacyQueueEntryFailsUnderOriginalIdAndReleasesCapacity() throws Exception {
        var store = TestPostgresJobStore.freshStore();
        var a = mockClient();
        var b = mockClient();
        stubReportContext(a, INSTANCE_A, SESSION_A);
        var bound = stubStartAck(a, "scanStart", INSTANCE_A, SESSION_A, "7");
        String id = UUID.randomUUID().toString();
        store.admitQueuedJob(new ScanJob(id, ScanJobType.ACTIVE_SCAN, Map.of("targetUrl", "https://legacy.example"),
                Instant.now(), 3, "anonymous", null));
        try (var worker = pod(false, 1, a, a, b)) {
            worker.tick();
            assertThat(worker.queue().getScanJobStatus(id)).contains("Status: FAILED");
            var refused = store.loadStrict(id).orElseThrow();
            assertThat(refused.getRoutingIntent()).isNull();
            assertThat(refused.getLaunchAttempt()).isNull();
            assertThat(store.listUnfinished()).isEmpty();
            verifyNoInteractions(a.ascan, b, b.ascan);
            verify(a, never()).callApi(eq("POST"), eq("mcpzap"), eq("action"), eq("scanStart"), anyMap());
            String next = worker.submit("fresh");
            assertThat(store.loadStrict(next).orElseThrow().acceptanceOrigin()).isEqualTo(bound);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void storedUserJobWithoutItsPreparedAuthReferenceIsRefusedBeforeEngineAccess(boolean byId) {
        var store = TestPostgresJobStore.freshStore();
        var a = mockClient();
        var b = mockClient();
        String id = UUID.randomUUID().toString();
        var job = new ScanJob(id, byId ? ScanJobType.ACTIVE_SCAN_AS_USER : ScanJobType.CLIENT_SPIDER,
                byId ? Map.of("targetUrl", "https://legacy.example", "contextId", "1", "userId", "2")
                        : Map.of("targetUrl", "https://legacy.example", "userName", "orphan"),
                Instant.now(), 3, "anonymous", null);
        job.restoreRoutingIntent(new ScanJob.RoutingIntent(INSTANCE_A, SESSION_A, null, "default-workspace"));
        store.admitQueuedJob(job);
        try (var worker = pod(false, 1, a, a, b)) {
            worker.tick();
            var refused = store.loadStrict(id).orElseThrow();
            assertThat(refused.getStatus()).isEqualTo(ScanJobStatus.FAILED);
            assertThat(refused.getLastError()).contains("authentication reference");
            assertThat(refused.getLaunchAttempt()).isNull();
            assertThat(store.listUnfinished()).isEmpty();
            verifyNoInteractions(a, a.ascan, b, b.ascan);
        }
    }

    @Test
    void anExpiredClaimBeforeTheStartBarrierIsNotEvidenceOfAnUnknownLaunch() throws Exception {
        var store = TestPostgresJobStore.freshStore();
        var a = mockClient();
        var b = mockClient();
        stubReportContext(a, INSTANCE_A, SESSION_A);
        var bound = stubStartAck(a, "scanStart", INSTANCE_A, SESSION_A, "7");
        String id;
        try (var issuer = pod(true, 0, a, a, b)) {
            id = issuer.submit("before-barrier");
        }
        var stranded = store.loadStrict(id).orElseThrow();
        var now = Instant.now();
        stranded.claim("pod-a", now.minusSeconds(20), now.minusSeconds(5));
        store.upsertAll(List.of(stranded));
        try (var worker = pod(false, 1, a, a, b)) {
            worker.tick();
            var job = store.loadStrict(id).orElseThrow();
            assertThat(job.getClaimOwnerId()).isEqualTo("pod-b");
            assertThat(job.acceptanceOrigin()).isEqualTo(bound);
            verify(a).callApi(eq("POST"), eq("mcpzap"), eq("action"), eq("scanStart"), anyMap());
            verifyNoInteractions(b, b.ascan);
        }
    }

    @Test
    void lostReplyHoldsCapacityAndRestartCannotTreatIntentAsAcceptance() throws Exception {
        var store = TestPostgresJobStore.freshStore();
        var a = mockClient();
        var b = mockClient();
        stubReportContext(a, INSTANCE_A, SESSION_A);
        when(a.callApi(eq("POST"), eq("mcpzap"), eq("action"), eq("scanStart"), anyMap()))
                .thenThrow(new ClientApiException("lost reply", null));
        String id;
        try (var submitter = pod(true, 0, a, a, b); var worker = pod(false, 1, a, a, b)) {
            id = submitter.submit("lost");
            worker.tick();
            assertThat(store.loadStrict(id).orElseThrow().getStatus()).isEqualTo(ScanJobStatus.START_OUTCOME_UNKNOWN);
        }
        try (var restarted = pod(true, 1, a, a, b)) {
            assertThat(restarted.submit("lost")).isEqualTo(id);
            String blocked = restarted.submit("waiting");
            restarted.tick();
            var held = store.loadStrict(id).orElseThrow();
            assertThat(held.getStatus()).isEqualTo(ScanJobStatus.START_OUTCOME_UNKNOWN);
            assertThat(held.getRoutingIntent().instanceId()).isEqualTo(INSTANCE_A);
            assertThat(held.getLaunchAttempt()).isNotNull();
            assertThat(held.acceptanceOrigin()).isNull();
            assertThat(store.loadStrict(blocked).orElseThrow().getStatus()).isEqualTo(ScanJobStatus.QUEUED);
            verify(a).callApi(eq("POST"), eq("mcpzap"), eq("action"), eq("scanStart"), anyMap());
            verifyNoInteractions(b, b.ascan);
        }
    }

    @Test
    void workerRefusesPreviouslyQueuedJobWhenWriterIsNowUnavailable() throws Exception {
        var store = TestPostgresJobStore.freshStore();
        var a = mockClient();
        var b = mockClient();
        stubReportContext(a, INSTANCE_A, SESSION_A);
        when(a.callApi(eq("POST"), eq("mcpzap"), eq("action"), eq("observationProbe"), anyMap()))
                .thenThrow(new ClientApiException("writer offline"));
        try (var submitter = pod(true, 0, a, a, b);
             var worker = pod(false, 1, a, a, b, new ObservationWriterGuard(new ZapEngineReportAccess(a), store))) {
            String id = submitter.submit("writer-lost");
            worker.tick();
            var refused = store.loadStrict(id).orElseThrow();
            assertThat(refused.getStatus()).isEqualTo(ScanJobStatus.FAILED);
            assertThat(refused.getLastError()).contains("Companion observation writer unavailable", "No start request");
            assertThat(refused.getLaunchAttempt()).isNull();
            assertThat(store.listUnfinished()).isEmpty();
            verify(a, never()).callApi(eq("POST"), eq("mcpzap"), eq("action"), eq("scanStart"), anyMap());
            verifyNoInteractions(a.ascan, b, b.ascan);
        }
    }

    @Test
    void missingBindingAfterAcceptanceKeepsTheReceiptAndCapacity() throws Exception {
        var store = TestPostgresJobStore.freshStore();
        var a = mockClient();
        var b = mockClient();
        stubReportContext(a, INSTANCE_A, SESSION_A);
        when(a.callApi(eq("POST"), eq("mcpzap"), eq("action"), eq("scanStart"), anyMap()))
                .thenReturn(responseSet("scanStart", Map.of("instanceId", INSTANCE_A.toString(),
                        "sessionId", SESSION_A.toString(), "result", "7", "scanId", "7")));
        try (var worker = pod(true, 1, a, a, b)) {
            String id = worker.submit("unbound");
            var held = store.loadStrict(id).orElseThrow();
            assertThat(held.getStatus()).isEqualTo(ScanJobStatus.TRACKING_LOST);
            assertThat(held.getZapScanId()).isEqualTo("7");
            assertThat(held.acceptanceOrigin()).isEqualTo(ORIGIN_A);
            assertThat(worker.submit("unbound")).isEqualTo(id);
            String next = worker.submit("following");
            worker.tick();
            assertThat(store.loadStrict(next).orElseThrow().getStatus()).isEqualTo(ScanJobStatus.QUEUED);
            verify(a).callApi(eq("POST"), eq("mcpzap"), eq("action"), eq("scanStart"), anyMap());
            verify(a.ascan, never()).status("7");
        }
    }

    private record QueuePod(ScanJobQueueService queue) implements AutoCloseable {
        String submit(String key) {
            return extractJobId(queue.queueActiveScan("https://fixture.example", "true", "Default", key));
        }

        void tick() {
            ReflectionTestUtils.invokeMethod(queue, "processQueueOnceForTesting");
        }

        @Override public void close() {
            ReflectionTestUtils.invokeMethod(queue, "shutdownExecutor");
        }
    }

    private static QueuePod pod(boolean podA, int slots, ClientApi primary, ClientApi a, ClientApi b) {
        return pod(podA, slots, primary, a, b, mock(ObservationWriterGuard.class));
    }

    private static QueuePod pod(boolean podA, int slots, ClientApi primary, ClientApi a, ClientApi b,
                                ObservationWriterGuard writer) {
        var endpoints = List.of(new ZapInstanceRouter.Endpoint(a, INSTANCE_A, "a"),
                new ZapInstanceRouter.Endpoint(b, INSTANCE_B, "b"));
        var router = ZapInstanceRouter.ofEndpoints(primary, podA ? endpoints : endpoints.reversed());
        var store = TestPostgresJobStore.sameDatabaseStore();
        var reports = new ZapEngineReportAccess(router);
        var workspaces = new ClientWorkspaceResolver(new ApiKeyProperties());
        var safety = new ScanJobLaunchSafety(store,
                new ScanJobRouting(reports, mock(AuthSessionService.class), workspaces, writer));
        ReflectionTestUtils.invokeMethod(safety, "configureReports", reports, workspaces, false);
        var limits = new ScanLimitProperties();
        limits.setMaxConcurrentActiveScans(slots);
        var validation = mock(UrlValidationService.class);
        var scans = new ZapEngineScanExecution(router);
        var leadership = mock(QueueLeadershipCoordinator.class);
        when(leadership.nodeId()).thenReturn(podA ? "pod-a" : "pod-b");
        when(leadership.evaluateLeadership()).thenReturn(LeadershipDecision.asFollower());
        var queue = new ScanJobQueueService(new ActiveScanService(scans, validation, limits),
                new SpiderScanService(scans, validation, limits), providerOf(null), providerOf(null),
                validation, limits, store, providerOf(leadership), providerOf(null), safety,
                false, 15_000L, 3, 0L, 0L, 1.0, 2, 0L, 0L, 1.0, 180_000L, 30_000L);
        ReflectionTestUtils.invokeMethod(queue, "setClientWorkspaceResolver", workspaces);
        return new QueuePod(queue);
    }

    private static String saveExistingSecondaryJob(PostgresScanJobStore store, ScanJobLaunchSafety safety,
                                                   ScanJob.AcceptanceOrigin origin) {
        String id = UUID.randomUUID().toString();
        Instant now = Instant.now();
        store.admitQueuedJob(new ScanJob(id, ScanJobType.ACTIVE_SCAN, Map.of("targetUrl", "https://b.example"),
                now, 1, "anonymous", null));
        var claimed = store.claimQueuedJobs(new SingleNodeQueueLeadershipCoordinator().nodeId(),
                Instant.now(), now.plusSeconds(30), 2, 1).getFirst();
        assertThat(claimed.getId()).isEqualTo(id);
        var attempt = safety.newAttempt(new ScanJobStartTarget(id, claimed.getType(),
                claimed.getParameters(), ScanJobClaimToken.from(claimed)));
        try {
            attempt.beforeDispatch();
            attempt.accepted("7", origin);
        } finally {
            attempt.finished();
        }
        return id;
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> providerOf(T value) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(value);
        when(provider.getIfAvailable(org.mockito.ArgumentMatchers.any())).thenAnswer(inv -> {
            if (value != null) return value;
            return ((java.util.function.Supplier<T>) inv.getArgument(0)).get();
        });
        return provider;
    }

    private static void awaitProgress(PostgresScanJobStore store, String jobId, int expected) throws InterruptedException {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (System.nanoTime() < deadline) {
            if (store.load(jobId).orElseThrow().getLastKnownProgress() == expected) {
                return;
            }
            Thread.sleep(25);
        }
        assertThat(store.load(jobId).orElseThrow().getLastKnownProgress()).isEqualTo(expected);
    }

    private static void awaitStatus(PostgresScanJobStore store, String jobId, ScanJobStatus expected) throws InterruptedException {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (System.nanoTime() < deadline) {
            if (store.load(jobId).orElseThrow().getStatus() == expected) {
                return;
            }
            Thread.sleep(25);
        }
        assertThat(store.load(jobId).orElseThrow().getStatus()).isEqualTo(expected);
    }

    private static ClientApi mockClient() {
        ClientApi client = mock(ClientApi.class);
        client.core = mock(Core.class);
        client.spider = mock(Spider.class);
        client.clientSpider = mock(ClientSpider.class);
        client.ascan = mock(Ascan.class);
        client.ajaxSpider = mock(AjaxSpider.class);
        client.network = mock(Network.class);
        return client;
    }

    private static ApiResponseSet responseSet(String name, Map<String, String> values) {
        Map<String, ApiResponse> fields = new LinkedHashMap<>();
        values.forEach((k, v) -> fields.put(k, new ApiResponseElement(k, v)));
        return new ApiResponseSet(name, fields);
    }

    private static void stubReportContext(ClientApi client, UUID instanceId, UUID sessionId) throws Exception {
        when(client.callApi("POST", "mcpzap", "action", "reportContext", Map.of()))
                .thenReturn(context(instanceId, sessionId));
    }

    private static ApiResponseSet context(UUID instanceId, UUID sessionId) {
        return responseSet("reportContext", Map.of(
                "instanceId", instanceId.toString(), "sessionId", sessionId.toString()));
    }

    private static ScanJob.AcceptanceOrigin stubStartAck(ClientApi client, String action, UUID instanceId, UUID sessionId, String scanId)
            throws Exception {
        var runId = UUID.randomUUID();
        when(client.callApi(eq("POST"), eq("mcpzap"), eq("action"), eq(action), anyMap()))
                .thenReturn(responseSet(action, Map.of(
                        "instanceId", instanceId.toString(),
                        "sessionId", sessionId.toString(),
                        "observationRunId", runId.toString(),
                        "result", scanId,
                        "scanId", scanId)));
        return new ScanJob.AcceptanceOrigin(instanceId, sessionId, runId);
    }

    private static void stubAjaxStartAck(ClientApi client, UUID instanceId, UUID sessionId) throws Exception {
        when(client.callApi(eq("POST"), eq("mcpzap"), eq("action"), eq("crawlStart"), anyMap()))
                .thenReturn(responseSet("crawlStart", Map.of(
                        "instanceId", instanceId.toString(),
                        "sessionId", sessionId.toString(),
                        "result", "OK")));
    }

    private static NativeScanLaunch recordingLaunch() {
        return new NativeScanLaunch() {
            @Override public void beforeDispatch() {}
            @Override public void accepted(String scanId) {}
        };
    }

    private static String extractJobId(String response) {
        return response.lines()
                .filter(line -> line.startsWith("Job ID: "))
                .map(line -> line.substring("Job ID: ".length()).trim())
                .findFirst()
                .orElseThrow(() -> new AssertionError("No Job ID in: " + response));
    }
}
