package com.qltro.property_service.controller;

import com.qltro.property_service.dto.response.PageResponse;
import com.qltro.property_service.entity.Room;
import com.qltro.property_service.dto.request.RoomRequest;
import com.qltro.property_service.service.PropertyService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.*;


@RestController
@RequestMapping("/api/v1/rooms")
@RequiredArgsConstructor
@Slf4j
public class RoomController {

    private static final long MAX_SIMULATED_DELAY_MS = 15000L;

    private final PropertyService propertyService;

    @Value("${app.test.simulate-delay-enabled:true}")
    private boolean simulateDelayEnabled = true;

    @Value("${app.test.default-delay-ms:0}")
    private long defaultDelayMs = 0L;

    @GetMapping
    public ResponseEntity<PageResponse<Room>> getRooms(
            @RequestParam(required = false) String search,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) Integer floor,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "4") int size,
            @RequestParam(defaultValue = "id,asc") String sort){
        PageResponse<Room> response = propertyService.getRooms(search, status, floor, page, size, sort);
        return ResponseEntity.ok(response);
    }

    @GetMapping("internal/check-status/{id}")
    @PreAuthorize("hasRole('LANDLORD')")
    public ResponseEntity<Boolean> checkStatus(
            @PathVariable Long id,
            @RequestHeader(value = "X-Simulate-Delay-Ms", required = false) Long simulateDelayMs){
        applyTestDelayIfConfigured(false, simulateDelayMs, "GET /api/v1/rooms/internal/check-status/" + id);
        return ResponseEntity.ok(propertyService.checkStatus(id));
    }

    @GetMapping("/{id}")
    public ResponseEntity<?> getRoomById(
            @PathVariable Long id,
            @RequestParam(value = "slow",defaultValue = "false") boolean slow,
            @RequestHeader(value = "X-Simulate-Delay-Ms", required = false) Long simulateDelayMs)
    {
        applyTestDelayIfConfigured(slow, simulateDelayMs, "GET /api/v1/rooms/" + id);
        Room room = propertyService.findRoomById(id);
        return ResponseEntity.ok(room);
    }

    private void applyTestDelayIfConfigured(boolean slowParam, Long headerDelayMs, String endpoint) {
        if (!simulateDelayEnabled) {
            return;
        }
        long delayMs = 0L;
        if (headerDelayMs != null && headerDelayMs > 0) {
            delayMs = Math.min(headerDelayMs, MAX_SIMULATED_DELAY_MS);
        } else if (slowParam) {
            delayMs = 10000L;
        } else if (defaultDelayMs > 0) {
            delayMs = Math.min(defaultDelayMs, MAX_SIMULATED_DELAY_MS);
        }
        if (delayMs > 0) {
            log.warn("[TEST-ONLY] Mô phỏng Provider chậm {}ms tại {}", delayMs, endpoint);
            try {
                Thread.sleep(delayMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @PostMapping
    @PreAuthorize("hasRole('LANDLORD')")
    public ResponseEntity<Room> createRoom(@Valid @RequestBody RoomRequest request) {
        Room room = propertyService.createRoom(request);
        return ResponseEntity.status(HttpStatus.CREATED).body(room);
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasRole('LANDLORD')")
    public ResponseEntity<Room> updateRoom(@PathVariable Long id,
                                           @Valid @RequestBody RoomRequest request) {
        Room room = propertyService.updateRoom(id, request);
        return ResponseEntity.ok(room);
    }

    @PatchMapping("internal/{id}/status")
    @PreAuthorize("hasRole('LANDLORD')")
    public ResponseEntity<?> updateRoomStatus(
            @PathVariable Long id,
            @RequestBody RoomRequest request) {
        Room room = propertyService.updateStatus(id,request);
        return ResponseEntity.ok(room);
    }

    @PatchMapping("/{id}")
    @PreAuthorize("hasRole('LANDLORD')")
    public ResponseEntity<Room> patchRoom(@PathVariable Long id, @RequestBody Map<String, Object> updates) {
        Room room = propertyService.patchRoom(id,updates);
        return ResponseEntity.ok(room);
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasRole('LANDLORD')")
    public ResponseEntity<Void> deleteRoom(@PathVariable Long id) {
        propertyService.deleteRoom(id);
        return ResponseEntity.noContent().build();
    }
}