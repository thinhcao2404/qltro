package com.qltro.billing_service.service;

import com.qltro.billing_service.dto.ContractCreatedEvent;
import com.qltro.billing_service.dto.PaymentCompletedEvent;
import com.qltro.billing_service.dto.request.InvoiceCreateRequest;
import com.qltro.billing_service.dto.response.*;
import com.qltro.billing_service.entity.BillInvoice;
import com.qltro.billing_service.entity.UtilityConfig;
import com.qltro.billing_service.enums.InvoiceStatus;
import com.qltro.billing_service.exception.BadRequestException;
import com.qltro.billing_service.exception.ExternalServiceException;
import com.qltro.billing_service.exception.ResourceNotFoundException;
import com.qltro.billing_service.exception.ServiceUnavailableException;
import com.qltro.billing_service.mapper.BillingMapper;
import com.qltro.billing_service.repository.BillInvoiceRepository;
import com.qltro.billing_service.repository.UtilityConfigRepository;
import com.qltro.billing_service.util.PageResponseUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

@Service
@RequiredArgsConstructor
@Slf4j
public class BillingService {
    private final BillInvoiceRepository billInvoiceRepository;
    private final UtilityConfigRepository utilityConfigRepository;
    private final RestClient contractServiceRestClient;
    private final RestClient propertyServiceRestClient;
    private final BillingMapper  billingMapper;

    @Value("${app.client.retry.max-attempts:2}")
    private int retryMaxAttempts = 2;

    @Value("${app.client.retry.backoff-ms:300}")
    private long retryBackoffMs = 300L;

    public InvoiceDetailResponse getTotalAmount(Long billingId) {
        BillInvoice bill = billInvoiceRepository.findById(billingId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy hóa đơn."));
        return billingMapper.invoicetoInvoiceDetailResponse(bill);
    }

    public InvoiceDetailResponse getInvoiceForUser(Long billingId, Jwt jwt) {
        BillInvoice bill = billInvoiceRepository.findById(billingId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy hóa đơn."));

        String role = jwt != null ? jwt.getClaimAsString("role") : null;
        if ("LANDLORD".equals(role) || "ROLE_LANDLORD".equals(role)) {
            return billingMapper.invoicetoInvoiceDetailResponse(bill);
        }
        if ("TENANT".equals(role) || "ROLE_TENANT".equals(role)) {
            List<Long> contractIds = fetchCurrentTenantContractIds();
            if (!contractIds.contains(bill.getContractId())) {
                throw new AccessDeniedException("Bạn không có quyền truy cập hóa đơn này.");
            }
            return billingMapper.invoicetoInvoiceDetailResponse(bill);
        }
        throw new AccessDeniedException("Không có quyền truy cập hóa đơn.");
    }
    @Transactional
    public void createDepositInvoice(ContractCreatedEvent event) {
        if (event == null || event.getContractId() == null) {
            throw new IllegalArgumentException("ContractCreatedEvent thiếu contractId");
        }
        if (event.getDeposit() != null && event.getDeposit().compareTo(BigDecimal.ZERO) < 0) {
            throw new IllegalArgumentException("Tiền cọc không được âm");
        }

        // Quy ước month = 0 là hóa đơn cọc ban đầu
        if (billInvoiceRepository.existsByContractIdAndMonth(event.getContractId(), 0)) {
            return;
        }

        BigDecimal deposit = event.getDeposit() != null
                ? event.getDeposit()
                : BigDecimal.ZERO;
        String roomNumber = fetchRoomNumberQuietly(event.getRoomId());

        BillInvoice depositInvoice = BillInvoice.builder()
                .contractId(event.getContractId())
                .roomNumber(roomNumber)
                .month(0)
                .year(LocalDate.now().getYear())
                .oldElec(BigDecimal.ZERO)
                .newElec(BigDecimal.ZERO)
                .elecCost(BigDecimal.ZERO)
                .waterCost(BigDecimal.ZERO)
                .roomCost(deposit)
                .otherCost(BigDecimal.ZERO)
                .totalAmount(deposit)
                .status("UNPAID")
                .build();

        billInvoiceRepository.save(depositInvoice);
    }


    @Transactional
    public InvoiceDetailResponse createMonthlyInvoice(InvoiceCreateRequest request) {
        if (request.getNewElec().compareTo(request.getOldElec()) < 0) {
            throw new BadRequestException("Số điện mới không thể nhỏ hơn số cũ.");
        }
        BigDecimal otherCost = request.getOtherCost() != null ? request.getOtherCost() : BigDecimal.ZERO;
        if (otherCost.compareTo(BigDecimal.ZERO) < 0) {
            throw new BadRequestException("Chi phí khác không được âm.");
        }
        if (billInvoiceRepository.existsByContractIdAndMonthAndYear(
                request.getContractId(), request.getMonth(), request.getYear())) {
            throw new BadRequestException("Tháng này đã lập hóa đơn.");
        }

        ContractSummary contract = fetchExternal(
                contractServiceRestClient, "/api/v1/contracts/{contractId}",
                ContractSummary.class, "hợp đồng ID: " + request.getContractId(), "contract-service",
                request.getContractId());
        if (!"ACTIVE".equalsIgnoreCase(contract.status())) {
            throw new BadRequestException("Hợp đồng không ở trạng thái ACTIVE.");
        }

        RoomSummary room = fetchExternal(
                propertyServiceRestClient,
                "/api/v1/rooms/{id}",
                RoomSummary.class,
                "phòng ID: " + contract.roomId(),
                "property-service",
                contract.roomId());
        if (room.price() == null) {
            throw new ExternalServiceException("Không lấy được giá phòng từ property-service.");
        }

        UtilityConfig elecConfig = getActiveUtility("ELEC", "điện");
        UtilityConfig waterConfig = getActiveUtility("WATER", "nước");

        BigDecimal elecCost = request.getNewElec()
                .subtract(request.getOldElec())
                .multiply(elecConfig.getUnitPrice());
        BigDecimal waterCost = "FIXED".equalsIgnoreCase(waterConfig.getUnitType())
                ? waterConfig.getUnitPrice()
                : request.getWaterUsageOrCost().multiply(waterConfig.getUnitPrice());
        BigDecimal roomCost = room.price();
        BigDecimal totalAmount = elecCost.add(waterCost).add(roomCost).add(otherCost);

        BillInvoice saved = billInvoiceRepository.save(BillInvoice.builder()
                .contractId(request.getContractId())
                .roomNumber(room.roomNumber())
                .month(request.getMonth())
                .year(request.getYear())
                .oldElec(request.getOldElec())
                .newElec(request.getNewElec())
                .elecCost(elecCost)
                .waterCost(waterCost)
                .roomCost(roomCost)
                .otherCost(otherCost)
                .totalAmount(totalAmount)
                .status("UNPAID")
                .build());

        return InvoiceDetailResponse.builder()
                .id(saved.getId())
                .contractId(saved.getContractId())
                .roomNumber(room.roomNumber())
                .month(saved.getMonth())
                .year(saved.getYear())
                .oldElec(saved.getOldElec())
                .newElec(saved.getNewElec())
                .elecCost(saved.getElecCost())
                .waterCost(saved.getWaterCost())
                .roomCost(saved.getRoomCost())
                .otherCost(saved.getOtherCost())
                .totalAmount(saved.getTotalAmount())
                .status(saved.getStatus())
                .paymentDate(saved.getPaymentDate())
                .createdAt(saved.getCreatedAt())
                .build();
    }

    private UtilityConfig getActiveUtility(String serviceCode, String label) {
        return utilityConfigRepository.findByServiceCode(serviceCode)
                .filter(c -> Boolean.TRUE.equals(c.getIsActive()))
                .orElseThrow(() -> new BadRequestException(
                        "Chưa cấu hình đơn giá " + label + " (" + serviceCode + ") đang hoạt động."));
    }

    private <T> T fetchExternal(
            RestClient client, String uri, Class<T> type, String entityLabel, String serviceName, Object... uriVars) {
        int maxAttempts = Math.max(1, retryMaxAttempts);
        long backoffMs = Math.max(0L, retryBackoffMs);

        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            long startNanos = System.nanoTime();
            try {
                T result = client.get().uri(uri, uriVars).retrieve().body(type);
                long durationMs = (System.nanoTime() - startNanos) / 1_000_000;
                if (result == null) {
                    throw new ResourceNotFoundException("Không tìm thấy " + entityLabel);
                }
                log.info("Gọi GET {}{} thành công (attempt={}/{}, durationMs={})",
                        serviceName, uri, attempt, maxAttempts, durationMs);
                return result;
            } catch (RestClientResponseException e) {
                long durationMs = (System.nanoTime() - startNanos) / 1_000_000;
                int status = e.getStatusCode().value();
                if (e.getStatusCode() == HttpStatus.NOT_FOUND) {
                    log.warn("Provider {} trả 404 cho GET {} (durationMs={}), không retry.", serviceName, uri, durationMs);
                    throw new ResourceNotFoundException("Không tìm thấy " + entityLabel);
                }
                boolean retryableStatus = status == HttpStatus.BAD_GATEWAY.value()
                        || status == HttpStatus.SERVICE_UNAVAILABLE.value()
                        || status == HttpStatus.GATEWAY_TIMEOUT.value();
                if (retryableStatus && attempt < maxAttempts) {
                    log.warn("Provider {} trả {} cho GET {} (attempt={}/{}, durationMs={}), thử lại sau {}ms...",
                            serviceName, status, uri, attempt, maxAttempts, durationMs, backoffMs);
                    sleepBackoff(backoffMs);
                    continue;
                }
                if (e.getStatusCode() == HttpStatus.SERVICE_UNAVAILABLE) {
                    log.error("Provider {} trả 503 sau {} lần gọi GET {} (durationMs={}).",
                            serviceName, attempt, uri, durationMs);
                    throw new ServiceUnavailableException(serviceName + " hiện không khả dụng.");
                }
                log.error("Provider {} trả lỗi HTTP {} cho GET {} (durationMs={}), không retry.",
                        serviceName, status, uri, durationMs);
                throw new ExternalServiceException("Lỗi từ " + serviceName + ": " + status);
            } catch (IllegalStateException | RestClientException e) {
                long durationMs = (System.nanoTime() - startNanos) / 1_000_000;
                if (attempt < maxAttempts) {
                    log.warn("Lỗi kết nối/timeout khi gọi GET {}{} (attempt={}/{}, durationMs={}): {}. Thử lại sau {}ms...",
                            serviceName, uri, attempt, maxAttempts, durationMs, e.getMessage(), backoffMs);
                    sleepBackoff(backoffMs);
                    continue;
                }
                log.error("Gọi GET {}{} thất bại sau {} lần thử (durationMs={}): {}",
                        serviceName, uri, attempt, durationMs, e.getMessage());
                throw new ServiceUnavailableException(serviceName + " hiện không khả dụng.");
            }
        }
        throw new ServiceUnavailableException(serviceName + " hiện không khả dụng.");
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

    public PageResponse<InvoiceDetailResponse> getInvoicesForLandLord(
            Integer month,
            Integer year,
            String status,
            int page,
            int size,
            String sort) {

        validatePagination(page, size);

        // Xây dựng điều kiện lọc
        Specification<BillInvoice> spec = (root, query, cb) ->
                cb.conjunction();

        if (month != null) {
            if (month < 0 || month > 12) throw new BadRequestException("Tháng phải nằm trong khoảng 0 đến 12.");
            spec = spec.and((root, query, cb) -> cb.equal(root.get("month"), month));
        }
        if (year != null) {
            if (year < 2020) throw new BadRequestException("Năm phải >= 2020.");
            spec = spec.and((root, query, cb) -> cb.equal(root.get("year"), year));
        }

        if (status != null && !status.isBlank()) {
            try {
                InvoiceStatus enumStatus = InvoiceStatus.valueOf(status.trim().toUpperCase());
                spec = spec.and((root, query, cb) -> cb.equal(root.get("status"), enumStatus.name()));
            } catch (IllegalArgumentException e) {
                throw new BadRequestException("Trạng thái hóa đơn '" + status + "' không hợp lệ.");
            }
        }

        // Xác định trường sắp xếp
        String[] sortParams = (sort == null || sort.isBlank()) ? new String[0] : sort.split(",");
        String rawField = sortParams.length > 0 ? sortParams[0].trim() : "id";

        // Chỉ cho phép các trường được hỗ trợ
        String sortField = switch (rawField) {
            case "id", "month", "year", "status" -> rawField;
            default -> "id";
        };

        Sort.Direction direction =
                sortParams.length > 1
                        && "desc".equalsIgnoreCase(sortParams[1].trim())
                        ? Sort.Direction.DESC
                        : Sort.Direction.ASC;
        Sort sorting = Sort.by(direction, sortField);

        // Tạo thông tin phân trang
        Pageable pageable = PageRequest.of(page, size, sorting);

        // Database lọc, sắp xếp và phân trang
        Page<BillInvoice> billPage = billInvoiceRepository.findAll(spec, pageable);
        Page<InvoiceDetailResponse> responsePage = billPage.map(billingMapper::invoicetoInvoiceDetailResponse);
        return PageResponseUtil.from(responsePage);
    }

    public PageResponse<InvoiceDetailResponse> getInvoicesForTenant(Long tenantId, int page, int size) {
        if (tenantId == null) {
            throw new BadRequestException("Thiếu thông tin tenantId.");
        }
        validatePagination(page, size);

        List<Long> contractIds = fetchCurrentTenantContractIds();

        Pageable pageable = PageRequest.of(page, size, Sort.by(Sort.Direction.DESC, "year", "month", "id"));
        if (contractIds.isEmpty()) {
            return PageResponseUtil.from(Page.empty(pageable));
        }

        Page<BillInvoice> billPage = billInvoiceRepository.findByContractIdIn(contractIds, pageable);
        Page<InvoiceDetailResponse> responsePage = billPage.map(billingMapper::invoicetoInvoiceDetailResponse);
        return PageResponseUtil.from(responsePage);
    }

    private List<Long> fetchCurrentTenantContractIds() {
        ContractSummary[] contracts = fetchExternal(
                contractServiceRestClient, "/api/v1/contracts/my-contracts",
                ContractSummary[].class, "danh sách hợp đồng", "contract-service");
        return Arrays.stream(contracts)
                .map(ContractSummary::id)
                .filter(Objects::nonNull)
                .toList();
    }

    private void validatePagination(int page, int size) {
        if (page < 0 || size <= 0 || size > 100) {
            throw new BadRequestException("Page phải >= 0 và size phải trong khoảng 1..100.");
        }
    }

    public RevenueReportResponse getRevenueReport(Integer month, Integer year) {
        int targetMonth = (month != null) ? month : LocalDate.now().getMonthValue();
        int targetYear = (year != null) ? year : LocalDate.now().getYear();
        if (targetYear < 2020) {
            throw new BadRequestException("Năm không hợp lệ.");
        }
        if  (targetMonth < 0 || targetMonth > 12) {
            throw new BadRequestException("Tháng không hợp lệ.");
        }
        List<Object[]> rows = billInvoiceRepository.getRevenueReportByMonthAndYear(targetMonth, targetYear);
        Object[] row = rows.isEmpty() ? new Object[6] : rows.get(0);

        long totalPaidInvoices = (row[0] instanceof Number n) ? n.longValue() : 0L;
        BigDecimal roomRev  = toBigDecimal(row[1]);
        BigDecimal elecRev  = toBigDecimal(row[2]);
        BigDecimal waterRev = toBigDecimal(row[3]);
        BigDecimal otherRev = toBigDecimal(row[4]);
        BigDecimal grandRev = toBigDecimal(row[5]);

        return RevenueReportResponse.builder()
                                    .month(targetMonth)
                                    .year(targetYear)
                                    .grandTotalRevenue(grandRev)
                                    .totalElecRevenue(elecRev)
                                    .totalWaterRevenue(waterRev)
                                    .totalOtherRevenue(otherRev)
                                    .totalRoomRevenue(roomRev)
                                    .totalPaidInvoices(totalPaidInvoices)
                                    .build();
    }

    private BigDecimal toBigDecimal(Object value) {
        if (value instanceof BigDecimal bd) return bd;
        if (value instanceof Number n) return BigDecimal.valueOf(n.longValue());
        return BigDecimal.ZERO;
    }

    @Transactional
    public InvoiceDetailResponse updateInvoiceStatus(Long id, String status) {
        BillInvoice billInvoice = billInvoiceRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy hóa đơn."));
        if (!"UNPAID".equalsIgnoreCase(billInvoice.getStatus())) {
            throw new BadRequestException("Chỉ có thể cập nhật hóa đơn đang ở trạng thái UNPAID.");
        }
        if (status == null || status.isBlank()) {
            throw new BadRequestException("Trạng thái hóa đơn không được để trống.");
        }
        try {
            InvoiceStatus invoiceStatus = InvoiceStatus.valueOf(status.trim().toUpperCase());
            billInvoice.setStatus(invoiceStatus.name());
            if (invoiceStatus == InvoiceStatus.PAID) {
                billInvoice.setPaymentDate(LocalDateTime.now());
            }
        } catch (IllegalArgumentException e) {
            throw new BadRequestException("Trạng thái hóa đơn '" + status + "' không hợp lệ.");
        }
        BillInvoice saved = billInvoiceRepository.save(billInvoice);

        return billingMapper.invoicetoInvoiceDetailResponse(saved);
    }

    @Transactional
    public void markInvoicePaid(PaymentCompletedEvent event) {
        BillInvoice billInvoice = billInvoiceRepository.findById(event.getInvoiceId())
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy hóa đơn ID: " + event.getInvoiceId()));

        if ("PAID".equalsIgnoreCase(billInvoice.getStatus())) {
            log.info("Hóa đơn ID={} đã ở trạng thái PAID, bỏ qua event trùng (transactionCode={}).",
                    event.getInvoiceId(), event.getTransactionCode());
            return;
        }
        if (!"UNPAID".equalsIgnoreCase(billInvoice.getStatus())) {
            log.warn("Hóa đơn ID={} đang ở trạng thái {}, không thể gạch nợ.",
                    event.getInvoiceId(), billInvoice.getStatus());
            return;
        }

        billInvoice.setStatus(InvoiceStatus.PAID.name());
        billInvoice.setPaymentDate(event.getPaidAt() != null ? event.getPaidAt() : LocalDateTime.now());
        billInvoiceRepository.save(billInvoice);
        log.info("Đã gạch nợ hóa đơn ID={} sang PAID (transactionCode={}).",
                event.getInvoiceId(), event.getTransactionCode());
    }

    private String fetchRoomNumberQuietly(Long roomId) {
        if (roomId == null) {
            return null;
        }
        try {
            RoomSummary room = propertyServiceRestClient.get()
                    .uri("/api/v1/rooms/{id}", roomId)
                    .retrieve()
                    .body(RoomSummary.class);
            return room != null ? room.roomNumber() : null;
        } catch (Exception ex) {
            log.warn("Không lấy được roomNumber cho roomId={} khi tạo hóa đơn cọc: {}", roomId, ex.getMessage());
            return null;
        }
    }
}
