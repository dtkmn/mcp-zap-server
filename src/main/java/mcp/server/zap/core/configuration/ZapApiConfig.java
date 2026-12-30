package mcp.server.zap.core.configuration;

import mcp.server.zap.core.gateway.EngineMaintenanceGate;
import mcp.server.zap.core.gateway.TimeoutZapClientApi;
import mcp.server.zap.core.gateway.ZapInstanceRouter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.zaproxy.clientapi.core.ClientApi;

@Configuration
public class ZapApiConfig {

    /**
     * Build the primary ZAP client API instance from configured connection settings.
     */
    @Bean
    public ClientApi zapClientApi(
            @Value("${zap.server.url:localhost}") String zapApiUrl,
            @Value("${zap.server.port:8090}") int zapApiPort,
            @Value("${zap.server.apiKey}") String zapApiKey,
            @Value("${zap.server.connect-timeout-ms:5000}") int connectTimeoutMs,
            @Value("${zap.server.read-timeout-ms:10000}") int readTimeoutMs,
            EngineMaintenanceGate maintenanceGate
    ) {
        return new TimeoutZapClientApi(zapApiUrl, zapApiPort, zapApiKey, connectTimeoutMs, readTimeoutMs, maintenanceGate);
    }

    /**
     * Build the multi-instance ZAP router. Uses the primary client alone unless {@code zap.server.instances} is set.
     */
    @Bean
    public ZapInstanceRouter zapInstanceRouter(
            ClientApi zapClientApi,
            @Value("${zap.server.url:localhost}") String zapApiUrl,
            @Value("${zap.server.port:8090}") int zapApiPort,
            @Value("${zap.server.apiKey}") String zapApiKey,
            @Value("${zap.server.connect-timeout-ms:5000}") int connectTimeoutMs,
            @Value("${zap.server.read-timeout-ms:10000}") int readTimeoutMs,
            @Value("${zap.server.instances:}") String configuredInstances,
            EngineMaintenanceGate maintenanceGate
    ) {
        return ZapInstanceRouter.fromConfiguration(
                zapClientApi,
                zapApiUrl,
                zapApiPort,
                zapApiKey,
                connectTimeoutMs,
                readTimeoutMs,
                configuredInstances,
                maintenanceGate
        );
    }

}
