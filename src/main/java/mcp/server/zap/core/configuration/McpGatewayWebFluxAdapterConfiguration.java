package mcp.server.zap.core.configuration;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.Arrays;
import java.util.Optional;
import mcp.gateway.core.audit.GatewayAuditSink;
import mcp.gateway.core.tool.McpToolRegistry;
import mcp.gateway.spring.webflux.McpGatewayAuditObservers;
import mcp.gateway.spring.webflux.McpGatewayAuthorizationMode;
import mcp.gateway.spring.webflux.McpGatewayCorrelationIdResolver;
import mcp.gateway.spring.webflux.McpGatewayWebFluxGovernanceFilter;
import mcp.gateway.spring.webflux.McpGatewayWebFluxProperties;
import mcp.server.zap.core.logging.RequestLogContext;
import mcp.server.zap.core.observability.ObservabilityService;
import mcp.server.zap.core.service.authz.ToolAuthorizationService;
import mcp.server.zap.core.service.authz.ToolScopeRegistry;
import mcp.server.zap.core.service.protection.ClientWorkspaceResolver;
import mcp.server.zap.core.service.protection.McpAbuseProtectionService;
import org.springframework.ai.mcp.server.common.autoconfigure.McpServerJsonMapperAutoConfiguration;
import org.springframework.ai.mcp.server.common.autoconfigure.properties.McpServerModernProperties;
import org.springframework.ai.mcp.server.common.autoconfigure.properties.McpServerStreamableHttpProperties;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.web.server.SecurityWebFiltersOrder;
import tools.jackson.databind.json.JsonMapper;

/**
 * Wires the public Spring WebFlux adapter to the OSS ZAP/security runtime.
 */
@Configuration
public class McpGatewayWebFluxAdapterConfiguration {

    // Keep explicit null arguments until MCP schema validation. Dropping operationId=null
    // would turn a request for one run into a request for the entire session.
    @Bean(defaultCandidate = false)
    JsonMapper mcpServerJsonMapper() {
        return new McpServerJsonMapperAutoConfiguration().mcpServerJsonMapper().rebuild()
                .changeDefaultPropertyInclusion(inclusion -> inclusion.withContentInclusion(JsonInclude.Include.ALWAYS))
                .build();
    }

    @Bean
    McpToolRegistry mcpActiveToolRegistry(ToolCallbackProvider toolCallbackProvider,
                                        ToolScopeRegistry toolScopeRegistry) {
        // Derive callable availability from the same provider used by Spring AI;
        // permission declarations alone do not register tools.
        return toolScopeRegistry.getToolAccessRegistry().activeToolRegistry(
                Arrays.stream(toolCallbackProvider.getToolCallbacks())
                        .map(callback -> callback.getToolDefinition().name())
                        .toList());
    }

    @Bean
    McpGatewayWebFluxProperties mcpGatewayWebFluxProperties(
            Optional<McpServerModernProperties> modern,
            Optional<McpServerStreamableHttpProperties> streamable,
            @Value("${mcp.server.request.max-body-bytes:262144}") int maxBodyBytes) {
        // Spring AI registers the properties for the active transport only.
        String endpoint = modern.map(McpServerModernProperties::getMcpEndpoint)
                .or(() -> streamable.map(McpServerStreamableHttpProperties::getMcpEndpoint))
                .orElse(McpGatewayWebFluxProperties.DEFAULT_MCP_ENDPOINT);
        return new McpGatewayWebFluxProperties(
                endpoint, maxBodyBytes, SecurityWebFiltersOrder.AUTHORIZATION.getOrder() + 1);
    }

    @Bean
    McpGatewayWebFluxGovernanceFilter mcpGatewayWebFluxGovernanceFilter(
            ObjectProvider<JsonMapper> jsonMapperProvider,
            McpToolRegistry mcpActiveToolRegistry,
            ClientWorkspaceResolver clientWorkspaceResolver,
            ToolAuthorizationService toolAuthorizationService,
            McpAbuseProtectionService protectionService,
            ObservabilityService observabilityService,
            GatewayAuditSink auditEventSink,
            McpGatewayWebFluxProperties properties,
            @Value("${mcp.server.security.enabled:true}") boolean securityEnabled,
            @Value("${mcp.server.security.mode:api-key}") String securityMode) {
        McpGatewayCorrelationIdResolver correlationIdResolver = RequestLogContext::correlationId;
        McpGatewayAuditObservers audits = McpGatewayAuditObservers.of(auditEventSink);
        return McpGatewayWebFluxGovernanceFilter.builder(
                        jsonMapperProvider.getIfAvailable(() -> JsonMapper.builder().build()),
                        (authentication, exchange, invocation) ->
                                clientWorkspaceResolver.resolveToolExecutionContext(
                                        authentication,
                                        correlationIdResolver.resolve(exchange),
                                        invocation,
                                        null
                                )
                )
                .properties(properties)
                .authorization(
                        () -> authorizationMode(securityEnabled, securityMode, toolAuthorizationService),
                        toolAuthorizationService::authorize
                )
                .protection(protectionService::isEnabled, protectionService::evaluate)
                .toolRegistry(mcpActiveToolRegistry)
                .authorizationObserver(observation -> {
                    observabilityService.recordAuthorizationMetrics(
                            observation.actionName(), observation.outcome(), observation.reason());
                    audits.record(observation);
                })
                .protectionRejectionObserver((decision, context) -> {
                    observabilityService.recordProtectionRejectionMetrics(decision);
                    audits.rejected(decision, context);
                })
                .correlationIdResolver(correlationIdResolver)
                .invalidRequestObserver((reason, requestId, correlationId) -> {
                    observabilityService.recordInvalidMcpRequestMetrics(reason);
                    audits.rejected(reason, requestId, correlationId);
                })
                .adapterRejectionObserver((reason, requestId, correlationId) -> {
                    observabilityService.recordAdapterRejectionMetrics(reason);
                    audits.rejected(reason, requestId, correlationId);
                })
                .build();
    }

    private static McpGatewayAuthorizationMode authorizationMode(
            boolean securityEnabled,
            String securityMode,
            ToolAuthorizationService toolAuthorizationService) {
        if (!securityEnabled || securityModeIsNone(securityMode) || toolAuthorizationService.isDisabled()) {
            return McpGatewayAuthorizationMode.DISABLED;
        }
        return toolAuthorizationService.isWarnOnly()
                ? McpGatewayAuthorizationMode.WARN
                : McpGatewayAuthorizationMode.ENFORCE;
    }

    private static boolean securityModeIsNone(String securityMode) {
        return securityMode != null && "none".equalsIgnoreCase(securityMode.trim());
    }
}
