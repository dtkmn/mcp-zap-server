package mcp.server.zap.integration;

import mcp.server.zap.core.configuration.ZapInitializationProperties;
import mcp.server.zap.core.service.queue.ObservationWriterGuard;
import tools.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.zaproxy.clientapi.core.ApiResponse;
import org.zaproxy.clientapi.core.ApiResponseElement;
import org.zaproxy.clientapi.core.ApiResponseSet;
import org.zaproxy.clientapi.core.ClientApi;
import org.zaproxy.clientapi.gen.Ascan;
import org.zaproxy.clientapi.gen.Core;
import org.zaproxy.clientapi.gen.Network;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;

public abstract class AbstractMcpProtectionIntegrationTest {
    protected static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    @LocalServerPort
    private int port;

    protected WebTestClient client() {
        return WebTestClient.bindToServer().baseUrl("http://localhost:" + port).build();
    }

    protected String initializeSession(String apiKey) throws Exception {
        String initializeRequest = OBJECT_MAPPER.writeValueAsString(Map.of(
                "jsonrpc", "2.0",
                "id", 0,
                "method", "initialize",
                "params", Map.of(
                        "protocolVersion", "2025-03-26",
                        "capabilities", Map.of(),
                        "clientInfo", Map.of(
                                "name", "protection-test",
                                "version", "1.0.0"
                        )
                )
        ));

        EntityExchangeResult<String> result = client().post()
                .uri("/mcp")
                .header("X-API-Key", apiKey)
                .header(HttpHeaders.ACCEPT, MediaType.APPLICATION_JSON_VALUE + "," + MediaType.TEXT_EVENT_STREAM_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(initializeRequest)
                .exchange()
                .expectStatus().isOk()
                .expectHeader().exists("Mcp-Session-Id")
                .expectBody(String.class)
                .returnResult();

        String sessionId = result.getResponseHeaders().getFirst("Mcp-Session-Id");
        assertThat(sessionId).isNotBlank();
        return sessionId;
    }

    protected EntityExchangeResult<String> listTools(String apiKey, String sessionId) {
        return client().post()
                .uri("/mcp")
                .header("X-API-Key", apiKey)
                .header("Mcp-Session-Id", sessionId)
                .header(HttpHeaders.ACCEPT, MediaType.APPLICATION_JSON_VALUE + "," + MediaType.TEXT_EVENT_STREAM_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"jsonrpc\":\"2.0\",\"method\":\"tools/list\",\"id\":1}")
                .exchange()
                .expectBody(String.class)
                .returnResult();
    }

    protected EntityExchangeResult<String> callTool(String apiKey,
                                                    String sessionId,
                                                    String toolName,
                                                    Map<String, Object> arguments) throws Exception {
        String request = OBJECT_MAPPER.writeValueAsString(Map.of(
                "jsonrpc", "2.0",
                "method", "tools/call",
                "id", 1,
                "params", Map.of(
                        "name", toolName,
                        "arguments", arguments
                )
        ));

        return client().post()
                .uri("/mcp")
                .header("X-API-Key", apiKey)
                .header("Mcp-Session-Id", sessionId)
                .header(HttpHeaders.ACCEPT, MediaType.APPLICATION_JSON_VALUE + "," + MediaType.TEXT_EVENT_STREAM_VALUE)
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(request)
                .exchange()
                .expectBody(String.class)
                .returnResult();
    }

    @TestConfiguration
    static class MockZapConfig {
        // These authorization and quota fixtures stand in for a healthy companion.
        // OriginalOperationReadDockerTest exercises real writer grants and readback.
        @Bean
        @Primary
        ObservationWriterGuard healthyWriter() {
            return mock(ObservationWriterGuard.class);
        }

        @Bean
        @Primary
        ClientApi mockZapClientApi(ZapInitializationProperties initializationProperties) throws Exception {
            String instance = UUID.randomUUID().toString();
            String session = UUID.randomUUID().toString();
            AtomicInteger scanCounter = new AtomicInteger();
            ClientApi clientApi = mock(ClientApi.class);
            Map<String, ApiResponse> identity = Map.of(
                    "instanceId", new ApiResponseElement("instanceId", instance),
                    "sessionId", new ApiResponseElement("sessionId", session));
            when(clientApi.callApi("POST", "mcpzap", "action", "reportContext", Map.of()))
                    .thenReturn(new ApiResponseSet("reportContext", identity));
            when(clientApi.callApi(eq("POST"), eq("mcpzap"), eq("action"), eq("scanStart"), anyMap()))
                    .thenAnswer(invocation -> {
                        Map<String, String> request = invocation.getArgument(4);
                        assertThat(request).containsEntry("instanceId", instance).containsEntry("sessionId", session);
                        Map<String, ApiResponse> response = new LinkedHashMap<>(identity);
                        String scanId = Integer.toString(scanCounter.incrementAndGet());
                        response.put("result", new ApiResponseElement("result", scanId));
                        response.put("scanId", new ApiResponseElement("scanId", scanId));
                        response.put("observationRunId", new ApiResponseElement("observationRunId", UUID.randomUUID().toString()));
                        return new ApiResponseSet("scanStart", response);
                    });

            Core core = mock(Core.class);
            when(core.version()).thenReturn(new ApiResponseElement("version", "2.17.0"));
            clientApi.core = core;

            Network network = mock(Network.class);
            when(network.getDefaultUserAgent()).thenReturn(new ApiResponseElement(
                    "defaultUserAgent", initializationProperties.getUserAgent()));
            when(network.getConnectionTimeout()).thenReturn(new ApiResponseElement(
                    "connectionTimeout", String.valueOf(initializationProperties.getConnectionTimeoutInSecs())));
            when(network.getDnsTtlSuccessfulQueries()).thenReturn(new ApiResponseElement(
                    "dnsTtlSuccessfulQueries", String.valueOf(initializationProperties.getDnsTtlSuccessfulQueries())));
            clientApi.network = network;

            Ascan ascan = mock(Ascan.class);
            when(ascan.status(nullable(String.class)))
                    .thenReturn(new ApiResponseElement("status", "0"));
            clientApi.ascan = ascan;

            return clientApi;
        }
    }
}
