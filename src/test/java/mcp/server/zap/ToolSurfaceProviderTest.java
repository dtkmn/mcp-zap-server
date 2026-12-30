package mcp.server.zap;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;
import mcp.gateway.core.tool.McpToolSurface;
import mcp.server.zap.core.configuration.ScanLaunchSafetyProperties;
import mcp.server.zap.core.configuration.ToolAuthorizationProperties;
import mcp.server.zap.core.service.AddonMaintenanceMcpToolsService;
import mcp.server.zap.core.service.AuthSessionMcpToolsService;
import mcp.server.zap.core.service.SecurityMcpToolsService;
import mcp.server.zap.core.service.PassiveReplayMcpToolsService;
import mcp.server.zap.core.service.PassiveScanMcpToolsService;
import mcp.server.zap.core.service.ScanHistoryMcpToolsService;
import mcp.server.zap.core.service.RecordedRunMcpToolsService;
import mcp.server.zap.core.service.ScanJobQueueService;
import mcp.server.zap.core.service.ScanJobReconciliationMcpToolsService;
import mcp.server.zap.core.service.authz.ToolAuthorizationService;
import mcp.server.zap.core.service.authz.ToolScopeRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class ToolSurfaceProviderTest {
    private static final Set<String> EXPECTED = Set.of(
            "zap_addon_inspect",
            "zap_addon_update",
            "zap_addon_update_status",
            "zap_attack_start",
            "zap_auth_session_prepare",
            "zap_auth_session_validate",
            "zap_crawl_start",
            "zap_findings_details",
            "zap_findings_diff",
            "zap_findings_snapshot",
            "zap_findings_summary",
            "zap_operation_status",
            "zap_operation_stop",
            "zap_passive_scan_status",
            "zap_passive_scan_wait",
            "zap_report_generate",
            "zap_report_read",
            "zap_report_read_chunk",
            "zap_scan_history_customer_handoff",
            "zap_scan_history_export",
            "zap_scan_history_get",
            "zap_scan_history_list",
            "zap_scan_history_release_evidence",
            "zap_scan_policies_list",
            "zap_scan_policy_view",
            "zap_target_import"
    );

    @Test
    void defaultToolSurfaceOmitsOptInTools() {
        Set<String> callbacks = names(provider(recordedRuns("", true, "api-key", ToolAuthorizationProperties.Mode.ENFORCE)));
        ToolScopeRegistry registry = new ToolScopeRegistry();
        assertThat(callbacks).containsExactlyInAnyOrderElementsOf(EXPECTED);
        assertThat(registry.getToolRegistry().names()).hasSize(EXPECTED.size() + 4).contains("zap_passive_scan_replay")
                .containsAll(EXPECTED).contains("zap_scan_job_reconcile", "zap_recorded_run_status", "zap_recorded_run_report_chunk")
                .doesNotContain("zap_scan_job_reconciliation_status");
        assertThat(registry.getToolRegistry().descriptorsForSurface(McpToolSurface.EXPERT)).isEmpty();
    }

    @Test
    void advertisesRecordedReadsOnlyWithConfiguredStorageAndEnforcedAuthentication(@TempDir Path root) {
        for (String mode : Set.of("api-key", "jwt")) {
            var enabled = recordedRuns(root.toString(), true, mode, ToolAuthorizationProperties.Mode.ENFORCE);
            assertThat(names(provider(enabled))).hasSize(EXPECTED.size() + 2).containsAll(EXPECTED)
                    .contains("zap_recorded_run_status", "zap_recorded_run_report_chunk");
        }
        assertThat(recordedRuns(root.toString(), false, "api-key", ToolAuthorizationProperties.Mode.ENFORCE).isEnabled()).isFalse();
        assertThat(recordedRuns(root.toString(), true, "none", ToolAuthorizationProperties.Mode.ENFORCE).isEnabled()).isFalse();
        for (var mode : Set.of(ToolAuthorizationProperties.Mode.WARN, ToolAuthorizationProperties.Mode.OFF)) {
            assertThat(recordedRuns(root.toString(), true, "jwt", mode).isEnabled()).isFalse();
        }
    }

    @Test
    void retiredNamesAreNeitherRegisteredNorDescribed() {
        assertThat(RetiredExpertTools.NAMES).hasSize(57);
        assertThat(names(provider(mock(RecordedRunMcpToolsService.class)))).doesNotContainAnyElementsOf(RetiredExpertTools.NAMES);
        assertThat(new ToolScopeRegistry().getToolRegistry().names()).doesNotContainAnyElementsOf(RetiredExpertTools.NAMES);
    }

    private RecordedRunMcpToolsService recordedRuns(String directory, boolean secure, String mode,
                                                   ToolAuthorizationProperties.Mode enforcement) {
        var properties = new ToolAuthorizationProperties();
        properties.setMode(enforcement);
        var env = new MockEnvironment().withProperty("zap.observations.directory", directory)
                .withProperty("mcp.server.security.enabled", Boolean.toString(secure))
                .withProperty("mcp.server.security.mode", mode);
        return new RecordedRunMcpToolsService(env, new ToolAuthorizationService(new ToolScopeRegistry(), properties));
    }

    @Test
    void rejectsObservationDirectoryAccessibleThroughGenericReportReads(@TempDir Path root) throws IOException {
        Path reports = Files.createDirectory(root.resolve("reports"));
        Path alias = Files.createSymbolicLink(root.resolve("alias"), reports);
        var env = new MockEnvironment().withProperty("zap.report.directory", reports.toString())
                .withProperty("zap.observations.directory", alias.resolve("workspaces/shared").toString());
        assertThatThrownBy(() -> new RecordedRunMcpToolsService(env, mock(ToolAuthorizationService.class)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("separate");
    }

    private ToolCallbackProvider provider(RecordedRunMcpToolsService recordedRuns) {
        var reconciliation = new ScanJobReconciliationMcpToolsService(mock(ScanJobQueueService.class),
                new ScanLaunchSafetyProperties(), new ToolAuthorizationProperties(), new MockEnvironment());
        return new McpServerApplication().toolCallbackProvider(
                mock(SecurityMcpToolsService.class), mock(AuthSessionMcpToolsService.class),
                mock(PassiveScanMcpToolsService.class), mock(ScanHistoryMcpToolsService.class),
                mock(AddonMaintenanceMcpToolsService.class), reconciliation, recordedRuns,
                new PassiveReplayMcpToolsService(new MockEnvironment(), mock(ToolAuthorizationService.class)));
    }

    private Set<String> names(ToolCallbackProvider provider) {
        return Arrays.stream(provider.getToolCallbacks()).map(callback -> callback.getToolDefinition().name())
                .collect(Collectors.toSet());
    }
}
