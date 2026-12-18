package com.qltro.api_gateway.filter;

import lombok.extern.slf4j.Slf4j;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.util.UUID;

@Component
@Slf4j
public class CorrelationIdFilter implements GlobalFilter, Ordered {

    public static final String CORRELATION_ID_HEADER = "X-Correlation-Id";
    private static final int MAX_CORRELATION_ID_LENGTH = 64;

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        String incoming = exchange.getRequest().getHeaders().getFirst(CORRELATION_ID_HEADER);
        String correlationId = resolveCorrelationId(incoming);

        ServerHttpRequest mutatedRequest = exchange.getRequest()
                .mutate()
                .header(CORRELATION_ID_HEADER, correlationId)
                .build();

        ServerWebExchange mutatedExchange = exchange.mutate()
                .request(mutatedRequest)
                .build();

        mutatedExchange.getResponse().beforeCommit(() -> {
            mutatedExchange.getResponse().getHeaders().set(CORRELATION_ID_HEADER, correlationId);
            return Mono.empty();
        });

        long startNanos = System.nanoTime();
        String method = mutatedRequest.getMethod() != null ? mutatedRequest.getMethod().name() : "UNKNOWN";
        String path = mutatedRequest.getURI().getPath();

        return chain.filter(mutatedExchange).doFinally(signalType -> {
            long durationMs = (System.nanoTime() - startNanos) / 1_000_000;
            HttpStatusCode statusCode = mutatedExchange.getResponse().getStatusCode();
            int status = statusCode != null ? statusCode.value() : 0;

            if (path.startsWith("/actuator/health")) {
                log.debug("[api-gateway,cid={}] {} {} -> status={} durationMs={}",
                        correlationId, method, path, status, durationMs);
            } else if (status >= 500) {
                log.error("[api-gateway,cid={}] {} {} -> status={} durationMs={}",
                        correlationId, method, path, status, durationMs);
            } else if (status >= 400) {
                log.warn("[api-gateway,cid={}] {} {} -> status={} durationMs={}",
                        correlationId, method, path, status, durationMs);
            } else {
                log.info("[api-gateway,cid={}] {} {} -> status={} durationMs={}",
                        correlationId, method, path, status, durationMs);
            }
        });
    }

    private String resolveCorrelationId(String incoming) {
        if (incoming == null || incoming.isBlank()) {
            return UUID.randomUUID().toString();
        }
        String trimmed = incoming.trim();
        return trimmed.length() > MAX_CORRELATION_ID_LENGTH
                ? trimmed.substring(0, MAX_CORRELATION_ID_LENGTH)
                : trimmed;
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }
}
