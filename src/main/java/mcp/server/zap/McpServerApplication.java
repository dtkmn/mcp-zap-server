package mcp.server.zap;

import java.util.ArrayList;
import java.util.List;
import mcp.server.zap.core.bootstrap.PostgresLocalBootstrapper;
import mcp.server.zap.core.service.SecurityMcpToolsService;
import mcp.server.zap.core.service.AuthSessionMcpToolsService;
import mcp.server.zap.core.service.PassiveReplayMcpToolsService;
import mcp.server.zap.core.service.PassiveScanMcpToolsService;
import mcp.server.zap.core.service.ScanHistoryMcpToolsService;
import mcp.server.zap.core.service.RecordedRunMcpToolsService;
import mcp.server.zap.core.service.ScanJobReconciliationMcpToolsService;
import mcp.server.zap.core.service.AddonMaintenanceMcpToolsService;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class McpServerApplication {
    public static void main(String[] args) {
        if (PostgresLocalBootstrapper.handleCliArgs(args)) {
            return;
        }
        SpringApplication.run(McpServerApplication.class, args);
    }

    @Bean
    public ToolCallbackProvider toolCallbackProvider(SecurityMcpToolsService securityMcpToolsService,
                                                     AuthSessionMcpToolsService authSessionMcpToolsService,
                                                     PassiveScanMcpToolsService passiveScanMcpToolsService,
                                                     ScanHistoryMcpToolsService scanHistoryMcpToolsService,
                                                     AddonMaintenanceMcpToolsService addonMaintenanceMcpToolsService,
                                                     ScanJobReconciliationMcpToolsService reconciliation,
                                                     RecordedRunMcpToolsService recordedRuns,
                                                     PassiveReplayMcpToolsService passiveReplay) {
        List<Object> tools = new ArrayList<>(List.of(securityMcpToolsService, authSessionMcpToolsService,
                passiveScanMcpToolsService, scanHistoryMcpToolsService, addonMaintenanceMcpToolsService));
        if (reconciliation.isEnabled()) {
            tools.add(reconciliation);
        }
        if (recordedRuns.isEnabled()) {
            tools.add(recordedRuns);
        }
        if (passiveReplay.isEnabled()) {
            tools.add(passiveReplay);
        }
        return MethodToolCallbackProvider.builder()
                .toolObjects(tools.toArray())
                .build();
    }

}
