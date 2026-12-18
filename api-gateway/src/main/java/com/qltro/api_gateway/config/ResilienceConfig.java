package com.qltro.api_gateway.config;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.timelimiter.TimeLimiterConfig;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.ReactiveHealthIndicator;
import org.springframework.cloud.circuitbreaker.resilience4j.ReactiveResilience4JCircuitBreakerFactory;
import org.springframework.cloud.circuitbreaker.resilience4j.Resilience4JConfigBuilder;
import org.springframework.cloud.client.circuitbreaker.Customizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

@Configuration
public class ResilienceConfig {

    @Bean
    public Customizer<ReactiveResilience4JCircuitBreakerFactory> defaultCustomizer() {
        return factory -> factory.configureDefault(id -> new Resilience4JConfigBuilder(id)
                .circuitBreakerConfig(CircuitBreakerConfig.custom()
                        .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                        .slidingWindowSize(10)
                        .minimumNumberOfCalls(5)
                        .failureRateThreshold(50)
                        .waitDurationInOpenState(Duration.ofSeconds(20))
                        .permittedNumberOfCallsInHalfOpenState(3)
                        .build())
                .timeLimiterConfig(TimeLimiterConfig.custom()
                        .timeoutDuration(Duration.ofSeconds(3))
                        .build())
                .build());
    }

    @Bean("circuitBreakers")
    public ReactiveHealthIndicator circuitBreakersHealthIndicator(
            ReactiveResilience4JCircuitBreakerFactory factory) {
        return () -> Mono.fromSupplier(() -> {
            Health.Builder builder = Health.up();
            for (CircuitBreaker cb : factory.getCircuitBreakerRegistry().getAllCircuitBreakers()) {
                CircuitBreaker.Metrics m = cb.getMetrics();
                Map<String, Object> details = new LinkedHashMap<>();
                details.put("state", cb.getState().name());
                details.put("failureRate", m.getFailureRate() + "%");
                details.put("bufferedCalls", m.getNumberOfBufferedCalls());
                details.put("failedCalls", m.getNumberOfFailedCalls());
                details.put("notPermittedCalls", m.getNumberOfNotPermittedCalls());
                builder.withDetail(cb.getName(), details);
            }
            return builder.build();
        });
    }
}
