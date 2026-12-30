package mcp.server.zap.core.service.authz;

import java.util.List;
import mcp.gateway.core.tool.McpToolDescriptor;
import mcp.gateway.core.tool.McpToolSurface;
import mcp.server.zap.RetiredExpertTools;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ToolScopeRegistryTest {
    private final ToolScopeRegistry registry = new ToolScopeRegistry();

    @Test
    void registersAllToolsOnTheDefaultSurface() {
        assertThat(registry.getToolRegistry().names()).hasSize(30)
                .containsExactlyInAnyOrderElementsOf(registry.getRequiredScopesByTool().keySet());
        assertThat(registry.getToolRegistry().descriptorsForSurface(McpToolSurface.of("default")))
                .map(McpToolDescriptor::name)
                .containsExactlyInAnyOrderElementsOf(registry.getToolRegistry().names())
                .contains("zap_crawl_start", "zap_attack_start", "zap_report_read",
                        "zap_findings_snapshot", "zap_findings_diff");
        assertThat(registry.getToolRegistry().descriptorsForSurface(McpToolSurface.EXPERT)).isEmpty();
    }

    @Test
    void onlyCrawlAndAttackStartsCarryScanAdmissionCapability() {
        assertThat(registry.getToolNamesByCapability(ToolScopeRegistry.SCAN_ADMISSION_CAPABILITY))
                .containsExactlyInAnyOrder("zap_crawl_start", "zap_attack_start");
        assertThat(registry.hasCapability("zap_report_read", ToolScopeRegistry.SCAN_ADMISSION_CAPABILITY)).isFalse();
        for (String retired : RetiredExpertTools.NAMES) assertThat(registry.getRequiredScopes(retired)).isNull();
    }

    @Test
    void retainedFindingsAndLifecycleToolsKeepTheirReadAndStopScopes() {
        assertThat(registry.getRequiredScopes("zap_findings_snapshot")).containsExactly("zap:alerts:read");
        assertThat(registry.getRequiredScopes("zap_findings_diff")).containsExactly("zap:alerts:read");
        assertThat(registry.getRequiredScopes("zap_passive_scan_replay")).containsExactly("zap:scan:passive:replay");
        assertThat(registry.getRequiredScopes("zap_operation_status")).containsExactly("zap:scan:read");
        assertThat(registry.getRequiredScopes("zap_operation_stop")).containsExactly("zap:scan:stop");
        assertThat(registry.getRequiredScopes("zap_scan_job_reconcile")).containsExactly("zap:scan:queue:reconcile");
        assertThat(registry.getRequiredScopes("zap_recorded_run_status")).containsExactly("zap:scan:read");
        assertThat(registry.getRequiredScopes("zap_recorded_run_report_chunk")).containsExactly("zap:report:read");
        assertThat(registry.getRequiredScopes("zap_scan_job_reconciliation_status")).isNull();
    }

    @Test
    void policyInspectionHasPolicyReadScopeWithoutScanAdmissionCapability() {
        assertThat(registry.getToolRegistry().descriptorsForSurface(McpToolSurface.of("default")))
                .map(McpToolDescriptor::name).contains("zap_scan_policies_list", "zap_scan_policy_view");
        for (String tool : List.of("zap_scan_policies_list", "zap_scan_policy_view")) {
            assertThat(registry.getRequiredScopes(tool)).containsExactly("zap:scan:policy:read");
            assertThat(registry.hasCapability(tool, ToolScopeRegistry.SCAN_ADMISSION_CAPABILITY)).isFalse();
        }
        assertThat(registry.getRequiredScopes("zap_scan_policy_rule_set")).isNull();
    }
}
