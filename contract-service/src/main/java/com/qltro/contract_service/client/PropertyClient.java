package com.qltro.contract_service.client;

import com.qltro.contract_service.exception.ServiceUnavailableException;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.util.Map;

@Component
@RequiredArgsConstructor
@Slf4j
public class PropertyClient {

    private final RestClient restClient;

    @Value("${app.client.retry.max-attempts:2}")
    private int retryMaxAttempts = 2;

    @Value("${app.client.retry.backoff-ms:300}")
    private long retryBackoffMs = 300L;

    @CircuitBreaker(name = "propertyService", fallbackMethod = "checkRoomFallback")
    public Boolean isRoomAvailable(Long roomId) {
        int maxAttempts = Math.max(1, retryMaxAttempts);
        long backoffMs = Math.max(0L, retryBackoffMs);

        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            long startNanos = System.nanoTime();
            try {
                Boolean available = restClient.get()
                        .uri("/api/v1/rooms/internal/check-status/{id}", roomId)
                        .retrieve()
                        .body(Boolean.class);
                long durationMs = (System.nanoTime() - startNanos) / 1_000_000;
                log.info("Gọi GET property-service/api/v1/rooms/internal/check-status/{} thành công (attempt={}/{}, durationMs={})",
                        roomId, attempt, maxAttempts, durationMs);
                return available;
            } catch (RestClientResponseException e) {
                int status = e.getStatusCode().value();
                boolean retryable = status == HttpStatus.BAD_GATEWAY.value()
                        || status == HttpStatus.SERVICE_UNAVAILABLE.value()
                        || status == HttpStatus.GATEWAY_TIMEOUT.value();
                if (retryable && attempt < maxAttempts) {
                    log.warn("property-service trả {} khi kiểm tra phòng {} (attempt={}/{}), thử lại sau {}ms...",
                            status, roomId, attempt, maxAttempts, backoffMs);
                    sleepBackoff(backoffMs);
                    continue;
                }
                throw e;
            } catch (IllegalStateException | RestClientException e) {
                if (attempt < maxAttempts) {
                    log.warn("Lỗi kết nối/timeout khi kiểm tra phòng {} (attempt={}/{}): {}. Thử lại sau {}ms...",
                            roomId, attempt, maxAttempts, e.getMessage(), backoffMs);
                    sleepBackoff(backoffMs);
                    continue;
                }
                throw e;
            }
        }
        throw new ServiceUnavailableException("Dịch vụ quản lý phòng đang tạm gián đoạn. Vui lòng thử lại sau.");
    }

    @CircuitBreaker(name = "propertyService", fallbackMethod = "updateStatusFallback")
    public void updateRoomStatus(Long roomId, String status) {
        // Không retry thao tác ghi PATCH để tránh thay đổi trạng thái ngoài ý muốn
        restClient.patch()
                .uri("/api/v1/rooms/internal/{roomId}/status", roomId)
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("status", status))
                .retrieve()
                .toBodilessEntity();
    }

    private void sleepBackoff(long backoffMs) {
        if (backoffMs <= 0) {
            return;
        }
        try {
            Thread.sleep(backoffMs);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    private Boolean checkRoomFallback(Long roomId, Throwable ex) {
        log.error("CircuitBreaker fallback - checkRoomAvailable(roomId={}): {}", roomId, ex.getMessage());
        throw new ServiceUnavailableException("Dịch vụ quản lý phòng đang tạm gián đoạn. Vui lòng thử lại sau.");
    }

    private void updateStatusFallback(Long roomId, String status, Throwable ex) {
        log.error("CircuitBreaker fallback - updateRoomStatus(roomId={}, status={}): {}", roomId, status, ex.getMessage());
        throw new ServiceUnavailableException("Không thể cập nhật trạng thái phòng do dịch vụ đang gián đoạn.");
    }
}