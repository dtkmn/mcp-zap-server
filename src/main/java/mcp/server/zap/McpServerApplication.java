package mcp.server.zap;

import java.util.ArrayList;
import java.util.List;
import mcp.server.zap.core.service.SecurityMcpToolsService;
import mcp.server.zap.core.service.AuthSessionMcpToolsService;
import mcp.server.zap.core.service.PassiveScanMcpToolsService;
import mcp.server.zap.core.service.ScanHistoryMcpToolsService;
import mcp.server.zap.core.service.ScanJobReconciliationMcpToolsService;
import mcp.server.zap.core.service.AddonMaintenanceMcpToolsService;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.annotation.EnableScheduling;

// Queue stores own the connections used for their claims and transactions.
@SpringBootApplication(exclude = DataSourceAutoConfiguration.class)
@EnableScheduling
public class McpServerApplication {
    public static void main(String[] args) {
        SpringApplication.run(McpServerApplication.class, args);
    }

    @Bean
    public ToolCallbackProvider toolCallbackProvider(SecurityMcpToolsService securityMcpToolsService,
                                                     AuthSessionMcpToolsService authSessionMcpToolsService,
                                                     PassiveScanMcpToolsService passiveScanMcpToolsService,
                                                     ScanHistoryMcpToolsService scanHistoryMcpToolsService,
                                                     AddonMaintenanceMcpToolsService addonMaintenanceMcpToolsService,
                                                     ScanJobReconciliationMcpToolsService reconciliation) {
        List<Object> tools = new ArrayList<>(List.of(securityMcpToolsService, authSessionMcpToolsService,
                passiveScanMcpToolsService, scanHistoryMcpToolsService, addonMaintenanceMcpToolsService));
        if (reconciliation.isEnabled()) {
            tools.add(reconciliation);
        }
        return MethodToolCallbackProvider.builder()
                .toolObjects(tools.toArray())
                .build();
    }

}
