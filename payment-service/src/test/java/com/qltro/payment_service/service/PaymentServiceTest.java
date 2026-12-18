package com.qltro.payment_service.service;

import com.qltro.payment_service.dto.request.PaymentCreateRequest;
import com.qltro.payment_service.dto.response.InvoiceSummary;
import com.qltro.payment_service.dto.response.PaymentResponse;
import com.qltro.payment_service.entity.PaymentTransaction;
import com.qltro.payment_service.enums.PaymentMethod;
import com.qltro.payment_service.enums.PaymentStatus;
import com.qltro.payment_service.exception.BadRequestException;
import com.qltro.payment_service.exception.ResourceNotFoundException;
import com.qltro.payment_service.repository.PaymentTransactionRepository;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Answers;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpHeaders;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class PaymentServiceTest {

    @Mock
    private PaymentTransactionRepository paymentRepository;
    @Mock(answer = Answers.RETURNS_DEEP_STUBS)
    private RestClient billingServiceRestClient;
    @Mock(answer = Answers.RETURNS_DEEP_STUBS)
    private RestClient contractServiceRestClient;
    @Mock
    private VnPayService vnPayService;
    @Mock
    private ApplicationEventPublisher eventPublisher;
    @Mock
    private HttpServletRequest httpRequest;

    private PaymentService paymentService;

    @BeforeEach
    void setUp() {
        paymentService = new PaymentService(
                paymentRepository,
                billingServiceRestClient,
                contractServiceRestClient,
                vnPayService,
                eventPublisher);
    }

    private Jwt landlordJwt() {
        return new Jwt(
                "token",
                Instant.now(),
                Instant.now().plusSeconds(3600),
                Map.of("alg", "HS256"),
                Map.of("sub", "landlord", "role", "LANDLORD"));
    }

    @Test
    void createPayment_returnsExistingTransactionOnIdempotentReplay() {
        PaymentCreateRequest req = new PaymentCreateRequest();
        req.setInvoiceId(10L);
        req.setMethod(PaymentMethod.BANK_TRANSFER);

        PaymentTransaction existing = PaymentTransaction.builder()
                .id(55L)
                .transactionCode("PAY20261218000001ABCDEF")
                .idempotencyKey("idem-key-001")
                .invoiceId(10L)
                .contractId(3L)
                .amount(new BigDecimal("3500000"))
                .method(PaymentMethod.BANK_TRANSFER)
                .status(PaymentStatus.PENDING)
                .build();

        when(paymentRepository.findByIdempotencyKey("idem-key-001"))
                .thenReturn(Optional.of(existing));

        PaymentResponse res = paymentService.createPayment(req, "idem-key-001", landlordJwt(), httpRequest);

        assertEquals(55L, res.getId());
        assertEquals("PAY20261218000001ABCDEF", res.getTransactionCode());
        assertEquals("idem-key-001", res.getIdempotencyKey());
        assertEquals(Boolean.TRUE, res.getIdempotentReplay());
        verify(paymentRepository, never()).save(any());
        verifyNoInteractions(billingServiceRestClient);
    }

    @Test
    void createPayment_rejectsIdempotencyKeyReuseWithDifferentInvoice() {
        PaymentCreateRequest req = new PaymentCreateRequest();
        req.setInvoiceId(99L);
        req.setMethod(PaymentMethod.BANK_TRANSFER);

        PaymentTransaction existing = PaymentTransaction.builder()
                .id(55L)
                .transactionCode("PAY20261218000001ABCDEF")
                .idempotencyKey("idem-key-001")
                .invoiceId(10L)
                .method(PaymentMethod.BANK_TRANSFER)
                .status(PaymentStatus.PENDING)
                .build();

        when(paymentRepository.findByIdempotencyKey("idem-key-001"))
                .thenReturn(Optional.of(existing));

        assertThrows(BadRequestException.class,
                () -> paymentService.createPayment(req, "idem-key-001", landlordJwt(), httpRequest));
        verify(paymentRepository, never()).save(any());
    }

    @Test
    void createPayment_retriesTransientBillingErrorAndSucceeds() {
        PaymentCreateRequest req = new PaymentCreateRequest();
        req.setInvoiceId(10L);
        req.setMethod(PaymentMethod.BANK_TRANSFER);

        when(paymentRepository.findByIdempotencyKey("idem-key-002")).thenReturn(Optional.empty());
        when(billingServiceRestClient.get()
                .uri("/api/v1/invoices/{id}", 10L)
                .retrieve()
                .body(InvoiceSummary.class))
                .thenThrow(new ResourceAccessException("Read timed out"))
                .thenReturn(new InvoiceSummary(10L, 3L, "P.101", new BigDecimal("3500000"), "UNPAID"));
        when(paymentRepository.existsByInvoiceIdAndStatus(10L, PaymentStatus.SUCCESS)).thenReturn(false);
        when(paymentRepository.findByInvoiceIdAndStatus(10L, PaymentStatus.PENDING)).thenReturn(List.of());
        when(paymentRepository.save(any(PaymentTransaction.class))).thenAnswer(inv -> {
            PaymentTransaction tx = inv.getArgument(0);
            tx.setId(88L);
            return tx;
        });

        PaymentResponse res = paymentService.createPayment(req, "idem-key-002", landlordJwt(), httpRequest);

        assertEquals(88L, res.getId());
        assertEquals("idem-key-002", res.getIdempotencyKey());
        assertEquals(Boolean.FALSE, res.getIdempotentReplay());
        verify(paymentRepository).save(any(PaymentTransaction.class));
    }

    @Test
    void createPayment_doesNotRetryOnBilling404() {
        PaymentCreateRequest req = new PaymentCreateRequest();
        req.setInvoiceId(999L);
        req.setMethod(PaymentMethod.BANK_TRANSFER);

        when(billingServiceRestClient.get()
                .uri("/api/v1/invoices/{id}", 999L)
                .retrieve()
                .body(InvoiceSummary.class))
                .thenThrow(new RestClientResponseException(
                        "Not Found", 404, "Not Found", HttpHeaders.EMPTY, new byte[0], StandardCharsets.UTF_8));

        assertThrows(ResourceNotFoundException.class,
                () -> paymentService.createPayment(req, null, landlordJwt(), httpRequest));
        verify(paymentRepository, never()).save(any());
    }
}
