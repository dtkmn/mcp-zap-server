package mcp.server.zap.core.configuration;

import tools.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import mcp.gateway.spring.webflux.McpGatewayWebFluxProperties;
import mcp.server.zap.core.logging.RequestLogContext;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferFactory;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.core.io.buffer.DataBuffers;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpRequestDecorator;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Applies the hard MCP request body cap before auth, authorization, or protection filters run.
 */
@Component
public class McpRequestBodyLimitWebFilter implements WebFilter, Ordered {
    private final ObjectMapper objectMapper;
    private final PathPattern mcpEndpoint;
    private final int maxBodyBytes;

    public McpRequestBodyLimitWebFilter(ObjectProvider<ObjectMapper> objectMapperProvider,
                                        McpGatewayWebFluxProperties properties) {
        this.objectMapper = objectMapperProvider.getIfAvailable(ObjectMapper::new);
        this.mcpEndpoint = PathPatternParser.defaultInstance.parse(properties.mcpEndpoint());
        this.maxBodyBytes = properties.maxBodyBytes();
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        if (!isRelevantRequest(exchange)) {
            return chain.filter(exchange);
        }
        if (contentLengthExceedsLimit(exchange)) {
            return writePayloadTooLarge(exchange);
        }

        return DataBufferUtils.join(exchange.getRequest().getBody(), maxBodyBytes)
                .map(dataBuffer -> {
                    try {
                        byte[] bodyBytes = new byte[dataBuffer.readableByteCount()];
                        dataBuffer.read(bodyBytes);
                        return bodyBytes;
                    } finally {
                        DataBuffers.release(dataBuffer);
                    }
                })
                .defaultIfEmpty(new byte[0])
                // A 413 must complete without replay, and downstream failures must propagate.
                .onErrorResume(DataBufferLimitException.class,
                        ignored -> writePayloadTooLarge(exchange).then(Mono.empty()))
                .flatMap(bodyBytes -> chain.filter(decorateExchange(exchange, bodyBytes)));
    }

    private boolean contentLengthExceedsLimit(ServerWebExchange exchange) {
        long contentLength = exchange.getRequest().getHeaders().getContentLength();
        return contentLength > maxBodyBytes;
    }

    private boolean isRelevantRequest(ServerWebExchange exchange) {
        return HttpMethod.POST.equals(exchange.getRequest().getMethod())
                && mcpEndpoint.matches(exchange.getRequest().getPath().pathWithinApplication());
    }

    private Mono<Void> writePayloadTooLarge(ServerWebExchange exchange) {
        exchange.getResponse().setStatusCode(HttpStatus.CONTENT_TOO_LARGE);
        exchange.getResponse().getHeaders().setContentType(MediaType.APPLICATION_JSON);

        Map<String, Object> body = new HashMap<>();
        body.put("timestamp", Instant.now().toString());
        body.put("status", HttpStatus.CONTENT_TOO_LARGE.value());
        body.put("error", "request_body_too_large");
        body.put("reason", "MCP request body exceeds the configured limit");
        body.put("maxBodyBytes", maxBodyBytes);
        body.put("correlationId", RequestLogContext.correlationId(exchange));
        body.put("requestId", exchange.getRequest().getId());

        try {
            byte[] bytes = objectMapper.writeValueAsBytes(body);
            return exchange.getResponse().writeWith(Mono.just(exchange.getResponse().bufferFactory().wrap(bytes)));
        } catch (Exception e) {
            byte[] fallback = "{\"error\":\"request_body_too_large\"}".getBytes(StandardCharsets.UTF_8);
            return exchange.getResponse().writeWith(Mono.just(exchange.getResponse().bufferFactory().wrap(fallback)));
        }
    }

    private ServerWebExchange decorateExchange(ServerWebExchange exchange, byte[] bodyBytes) {
        DataBufferFactory bufferFactory = exchange.getResponse().bufferFactory();
        ServerHttpRequest decoratedRequest = new ServerHttpRequestDecorator(exchange.getRequest()) {
            @Override
            public HttpHeaders getHeaders() {
                HttpHeaders headers = new HttpHeaders();
                headers.putAll(super.getHeaders());
                headers.remove(HttpHeaders.CONTENT_LENGTH);
                headers.remove(HttpHeaders.TRANSFER_ENCODING);
                headers.setContentLength(bodyBytes.length);
                return headers;
            }

            @Override
            public Flux<DataBuffer> getBody() {
                return Flux.defer(() -> Flux.just(bufferFactory.wrap(bodyBytes)));
            }
        };
        return exchange.mutate().request(decoratedRequest).build();
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 20;
    }
}
