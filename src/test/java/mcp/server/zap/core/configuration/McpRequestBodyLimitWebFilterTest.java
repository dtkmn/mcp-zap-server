package mcp.server.zap.core.configuration;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import mcp.gateway.spring.webflux.McpGatewayWebFluxProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class McpRequestBodyLimitWebFilterTest {
    private static final int LIMIT = 1024;
    private static final Duration TIMEOUT = Duration.ofSeconds(3);
    private final McpRequestBodyLimitWebFilter filter = new McpRequestBodyLimitWebFilter(
            new DefaultListableBeanFactory().getBeanProvider(ObjectMapper.class),
            new McpGatewayWebFluxProperties("/mcp", LIMIT, 0));

    @Test
    void propagatesDownstreamBufferFailureWithoutWritingARequestError() {
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.post("/mcp")
                .body("{\"jsonrpc\":\"2.0\",\"method\":\"tools/list\",\"id\":1}"));
        var failure = new DataBufferLimitException("downstream response limit");

        assertThatThrownBy(() -> filter.filter(exchange, next -> Mono.error(failure)).block(TIMEOUT))
                .isSameAs(failure);
        assertThat(exchange.getResponse().isCommitted()).isFalse();
        assertThat(exchange.getResponse().getStatusCode()).isNull();
    }

    @ParameterizedTest(name = "replay {0} bytes, chunked={1}")
    @CsvSource({"0, false", "0, true", "1024, true"})
    void replaysOnceWithExactLengthAndNoTransferEncoding(int size, boolean chunked) {
        var request = MockServerHttpRequest.post("/mcp").header("X-Correlation-Id", "keep-me");
        if (chunked) {
            request.header(HttpHeaders.TRANSFER_ENCODING, "chunked");
        } else {
            request.contentLength(size);
        }
        String body = size == 0 ? "" : "a".repeat(size - 1) + "b";
        var exchange = MockServerWebExchange.from(request.body(chunks(body)));
        var calls = new AtomicInteger();

        filter.filter(exchange, next -> {
            calls.incrementAndGet();
            HttpHeaders headers = next.getRequest().getHeaders();
            assertThat(headers.get(HttpHeaders.CONTENT_LENGTH)).containsExactly(Integer.toString(size));
            assertThat(headers.containsHeader(HttpHeaders.TRANSFER_ENCODING)).isFalse();
            assertThat(headers.getFirst("X-Correlation-Id")).isEqualTo("keep-me");
            return next.getResponse().writeWith(next.getRequest().getBody());
        }).block(TIMEOUT);

        assertThat(calls.get()).isOne();
        assertThat(exchange.getResponse().getBodyAsString().block(TIMEOUT)).isEqualTo(body);
    }

    @ParameterizedTest(name = "overflow, declared length={0}")
    @ValueSource(booleans = {true, false})
    void stopsBeforeDispatchOnDeclaredOrStreamedOverflow(boolean declareLength) {
        var request = MockServerHttpRequest.post("/mcp");
        if (declareLength) {
            request.contentLength(LIMIT + 1);
        } else {
            request.header(HttpHeaders.TRANSFER_ENCODING, "chunked");
        }
        var subscriptions = new AtomicInteger();
        var exchange = MockServerWebExchange.from(request.body(chunks("x".repeat(LIMIT + 1))
                .doOnSubscribe(subscription -> subscriptions.incrementAndGet())));

        filter.filter(exchange, next -> {
            throw new AssertionError("An oversized request reached the next filter");
        }).block(TIMEOUT);

        assertThat(subscriptions.get()).isEqualTo(declareLength ? 0 : 1);
        assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.CONTENT_TOO_LARGE);
    }

    private static Flux<DataBuffer> chunks(String body) {
        if (body.isEmpty()) {
            return Flux.empty();
        }
        var buffers = DefaultDataBufferFactory.sharedInstance;
        int split = body.length() - 1;
        return Flux.just(buffers.wrap(body.substring(0, split).getBytes(StandardCharsets.UTF_8)),
                buffers.wrap(body.substring(split).getBytes(StandardCharsets.UTF_8)));
    }
}
