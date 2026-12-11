package mcp.server.zap.core.configuration;

import mcp.server.zap.core.history.ScanHistoryStore;
import mcp.server.zap.core.service.jobstore.ScanJobStore;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties(ScanHistoryLedgerProperties.class)
public class ScanHistoryLedgerConfiguration {

    @Bean
    ScanHistoryStore scanHistoryStore(ScanJobStore jobStore) {
        return jobStore.historyStore();
    }
}
