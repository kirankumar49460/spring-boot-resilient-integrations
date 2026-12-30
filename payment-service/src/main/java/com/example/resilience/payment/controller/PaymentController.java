package com.example.resilience.payment.controller;

import com.example.resilience.payment.application.PaymentApplicationService;
import com.example.resilience.payment.application.PaymentExecutionResult;
import com.example.resilience.payment.application.PaymentExecutionService;
import com.example.resilience.payment.application.PaymentOperationDeadline;
import com.example.resilience.payment.application.PaymentRegistration;
import com.example.resilience.payment.dto.CreatePaymentRequest;
import com.example.resilience.payment.dto.PaymentResponse;
import com.example.resilience.payment.dto.PaymentStatusResponse;
import com.example.resilience.payment.integration.RetryAfterPolicy;
import com.example.resilience.payment.observability.CorrelationIdResolver;
import com.example.resilience.payment.persistence.PaymentEntity;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.time.Duration;

@Validated
@RestController
@RequestMapping("/api/payments")
public class PaymentController {

    private static final String CORRELATION_HEADER = "X-Correlation-ID";

    private final PaymentApplicationService paymentService;
    private final PaymentExecutionService paymentExecutionService;
    private final CorrelationIdResolver correlationIdResolver;
    private final Duration operationTimeout;

    public PaymentController(
            PaymentApplicationService paymentService,
            PaymentExecutionService paymentExecutionService,
            CorrelationIdResolver correlationIdResolver,
            @Value("${payment.provider.operation-timeout}") Duration operationTimeout) {
        this.paymentService = paymentService;
        this.paymentExecutionService = paymentExecutionService;
        this.correlationIdResolver = correlationIdResolver;
        this.operationTimeout = operationTimeout;
    }

    @PostMapping
    public ResponseEntity<PaymentResponse> create(
            @RequestHeader("Idempotency-Key") @NotBlank @Size(max = 255) String idempotencyKey,
            @Valid @RequestBody CreatePaymentRequest request,
            Authentication authentication,
            HttpServletRequest httpRequest) {
        PaymentOperationDeadline deadline = PaymentOperationDeadline.after(operationTimeout);
        String clientScope = authentication.getName();
        String correlationId = correlationIdResolver.resolve(httpRequest);
        PaymentRegistration registration = paymentService.register(clientScope, idempotencyKey, request);
        PaymentExecutionResult execution = paymentExecutionService.execute(
                registration, clientScope, idempotencyKey, correlationId, deadline);
        PaymentResponse response = toResponse(execution.payment(), correlationId);
        ResponseEntity.BodyBuilder responseBuilder = ResponseEntity
                .status(execution.responseStatus())
                .header(CORRELATION_HEADER, correlationId);
        if (!registration.replayed()) {
            responseBuilder.location(URI.create("/api/payments/" + registration.payment().getPaymentId()));
        }
        if (isSafeRetryAfter(execution.retryAfter())) {
            responseBuilder.header(HttpHeaders.RETRY_AFTER, execution.retryAfter());
        }
        return responseBuilder.body(response);
    }

    @GetMapping("/{paymentId}")
    public ResponseEntity<PaymentResponse> get(
            @PathVariable String paymentId,
            Authentication authentication,
            HttpServletRequest httpRequest) {
        String correlationId = correlationIdResolver.resolve(httpRequest);
        return ResponseEntity.ok()
                .header(CORRELATION_HEADER, correlationId)
                .body(toResponse(paymentService.findByPaymentId(paymentId, authentication.getName()), correlationId));
    }

    @GetMapping("/{paymentId}/status")
    public ResponseEntity<PaymentStatusResponse> status(
            @PathVariable String paymentId,
            Authentication authentication,
            HttpServletRequest httpRequest) {
        String correlationId = correlationIdResolver.resolve(httpRequest);
        PaymentEntity payment = paymentService.findByPaymentId(paymentId, authentication.getName());
        return ResponseEntity.ok()
                .header(CORRELATION_HEADER, correlationId)
                .body(new PaymentStatusResponse(
                        payment.getPaymentId(), payment.getStatus(), payment.getFailureCode(), correlationId));
    }

    private PaymentResponse toResponse(PaymentEntity payment, String correlationId) {
        return new PaymentResponse(
                payment.getPaymentId(),
                payment.getOrderId(),
                payment.getAmount(),
                payment.getCurrency(),
                payment.getStatus(),
                payment.getProviderTransactionId(),
                payment.getFailureCode(),
                correlationId);
    }

    private boolean isSafeRetryAfter(String retryAfter) {
        return RetryAfterPolicy.isSafeToForward(
                retryAfter, java.time.Instant.now(), Duration.ofDays(1));
    }
}
