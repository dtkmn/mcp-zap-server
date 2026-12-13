package mcp.server.zap.core.configuration;

import java.util.Set;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

@Getter
@Setter
@ConfigurationProperties(prefix = "zap.scan.jobs.launch-safety")
public class ScanLaunchSafetyProperties {
    private Set<String> trackingLostOperatorClientIds = Set.of();
}
