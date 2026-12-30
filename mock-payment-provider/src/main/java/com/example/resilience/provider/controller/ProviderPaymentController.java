package com.example.resilience.provider.controller;

import com.example.resilience.provider.application.ProviderPaymentService;
import com.example.resilience.provider.application.ProviderPaymentSubmission;
import com.example.resilience.provider.domain.ProviderPaymentStatus;
import com.example.resilience.provider.dto.CreateProviderPaymentRequest;
import com.example.resilience.provider.dto.ProviderPaymentResponse;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;

@Validated
@RestController
@RequestMapping("/provider/payments")
public class ProviderPaymentController {

    private final ProviderPaymentService paymentService;

    public ProviderPaymentController(ProviderPaymentService paymentService) {
        this.paymentService = paymentService;
    }

    @PostMapping
    public ResponseEntity<ProviderPaymentResponse> create(
            @RequestHeader("Idempotency-Key") @NotBlank @Size(max = 255) String idempotencyKey,
            @RequestHeader("X-Merchant-Id") @NotBlank @Size(max = 120) String merchantId,
            @Valid @RequestBody CreateProviderPaymentRequest request,
            HttpServletResponse servletResponse) throws IOException {
        ProviderPaymentSubmission submission = paymentService.create(merchantId, idempotencyKey, request);
        if (submission.responseLost()) {
            servletResponse.setStatus(HttpStatus.OK.value());
            servletResponse.setContentType(MediaType.APPLICATION_JSON_VALUE);
            servletResponse.setHeader(HttpHeaders.CONNECTION, "close");
            servletResponse.setHeader(HttpHeaders.CONTENT_LENGTH, "1024");
            servletResponse.flushBuffer();
            servletResponse.getOutputStream().close();
            return null;
        }
        if (submission.response().status() == ProviderPaymentStatus.FAILED) {
            return ResponseEntity.unprocessableEntity().body(submission.response());
        }
        return submission.replayed()
                ? ResponseEntity.ok(submission.response())
                : ResponseEntity.status(HttpStatus.CREATED).body(submission.response());
    }

    @GetMapping("/{transactionReference}")
    public ProviderPaymentResponse getByTransactionReference(
            @RequestHeader("X-Merchant-Id") @NotBlank @Size(max = 120) String merchantId,
            @PathVariable String transactionReference) {
        return paymentService.findByTransactionReference(merchantId, transactionReference);
    }
}
