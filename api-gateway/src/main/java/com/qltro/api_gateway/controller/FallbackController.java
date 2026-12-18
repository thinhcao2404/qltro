package com.qltro.api_gateway.controller;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.springframework.cloud.circuitbreaker.resilience4j.ReactiveResilience4JCircuitBreakerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

@RestController
@RequestMapping("/fallback")
public class FallbackController {

    private final ReactiveResilience4JCircuitBreakerFactory circuitBreakerFactory;

    public FallbackController(ReactiveResilience4JCircuitBreakerFactory circuitBreakerFactory) {
        this.circuitBreakerFactory = circuitBreakerFactory;
    }

    @GetMapping("/circuitbreakers")
    public Mono<ResponseEntity<Map<String, Object>>> getCircuitBreakers() {
        Map<String, Object> result = new LinkedHashMap<>();
        for (CircuitBreaker cb : circuitBreakerFactory.getCircuitBreakerRegistry().getAllCircuitBreakers()) {
            CircuitBreaker.Metrics m = cb.getMetrics();
            Map<String, Object> info = new LinkedHashMap<>();
            info.put("state", cb.getState().name());
            info.put("failureRate", m.getFailureRate());
            info.put("bufferedCalls", m.getNumberOfBufferedCalls());
            info.put("failedCalls", m.getNumberOfFailedCalls());
            info.put("successfulCalls", m.getNumberOfSuccessfulCalls());
            info.put("notPermittedCalls", m.getNumberOfNotPermittedCalls());
            result.put(cb.getName(), info);
        }
        return Mono.just(ResponseEntity.ok(result));
    }

    @RequestMapping("/{service}")
    public Mono<ResponseEntity<Map<String, Object>>> fallback(@PathVariable String service) {
        return Mono.just(ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of(
                "timestamp", Instant.now().toString(),
                "status", 503,
                "error", "Service Unavailable",
                "message", "Dịch vụ " + service + " hiện đang tạm gián đoạn. Vui lòng thử lại sau."
        )));
    }
}
