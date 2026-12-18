package com.qltro.billing_service.config;

import com.qltro.billing_service.filter.CorrelationIdLoggingFilter;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.client.loadbalancer.LoadBalanced;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.client.RestClient;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.time.Duration;

@Configuration
public class AppConfig {

    private static final String SIMULATE_DELAY_HEADER = "X-Simulate-Delay-Ms";

    @Bean
    @LoadBalanced
    public RestClient.Builder loadBalancedRestClientBuilder() {
        return RestClient.builder();
    }

    @Bean
    @Primary
    public RestClient.Builder restClientBuilder() {
        return RestClient.builder();
    }

    @Bean
    public RestClient contractServiceRestClient(
            @Value("${contract.service.url}") String baseUrl,
            @LoadBalanced RestClient.Builder builder) {
        return buildInternalClient(builder, baseUrl, false);
    }

    @Bean
    public RestClient propertyServiceRestClient(
            @LoadBalanced RestClient.Builder builder,
            @Value("${property.service.url}") String baseUrl) {
        return buildInternalClient(builder, baseUrl, true);
    }

    private RestClient buildInternalClient(RestClient.Builder builder, String baseUrl, boolean forwardSimulateDelay) {
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory();
        factory.setReadTimeout(Duration.ofSeconds(3));

        return builder.clone()
                .baseUrl(baseUrl)
                .requestFactory(factory)
                .requestInterceptor((request, body, execution) -> {
                    Authentication auth = SecurityContextHolder.getContext().getAuthentication();
                    if (auth != null && auth.getPrincipal() instanceof Jwt jwt) {
                        request.getHeaders().setBearerAuth(jwt.getTokenValue());
                    }
                    String correlationId = MDC.get(CorrelationIdLoggingFilter.MDC_KEY);
                    if (correlationId != null && !correlationId.isBlank()) {
                        request.getHeaders().set(CorrelationIdLoggingFilter.CORRELATION_ID_HEADER, correlationId);
                    }
                    if (forwardSimulateDelay) {
                        forwardHeaderFromCurrentRequest(SIMULATE_DELAY_HEADER, request);
                    }
                    return execution.execute(request, body);
                })
                .build();
    }

    private void forwardHeaderFromCurrentRequest(String headerName, org.springframework.http.HttpRequest outboundRequest) {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs) {
            HttpServletRequest currentRequest = attrs.getRequest();
            String value = currentRequest.getHeader(headerName);
            if (value != null && !value.isBlank()) {
                outboundRequest.getHeaders().set(headerName, value.trim());
            }
        }
    }
}
