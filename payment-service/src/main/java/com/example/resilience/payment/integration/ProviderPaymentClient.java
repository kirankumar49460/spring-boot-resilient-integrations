package com.example.resilience.payment.integration;

import com.example.resilience.payment.persistence.PaymentEntity;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatusCode;
import org.springframework.security.oauth2.client.OAuth2AuthorizeRequest;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.core.OAuth2AuthorizationException;
import org.springframework.stereotype.Component;
import org.springframework.util.Assert;
import org.springframework.web.client.RestClient;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

@Component
public class ProviderPaymentClient {

    private static final String REGISTRATION_ID = "payment-provider";
    private static final String PRINCIPAL_NAME = "payment-service";

    private final RestClient restClient;
    private final OAuth2AuthorizedClientManager authorizedClientManager;
    private final ObjectMapper objectMapper;
    private final String merchantId;
    private final MeterRegistry meterRegistry;
    private final int maximumResponseBytes;

    public ProviderPaymentClient(
            @Qualifier("providerRestClient") RestClient restClient,
            OAuth2AuthorizedClientManager authorizedClientManager,
            ObjectMapper objectMapper,
            @Value("${payment.provider.merchant-id}") String merchantId,
            @Value("${payment.provider.max-response-bytes:65536}") int maximumResponseBytes,
            MeterRegistry meterRegistry) {
        this.restClient = restClient;
        this.authorizedClientManager = authorizedClientManager;
        this.objectMapper = objectMapper;
        this.merchantId = merchantId;
        Assert.isTrue(maximumResponseBytes > 0 && maximumResponseBytes < Integer.MAX_VALUE,
                "payment.provider.max-response-bytes must be between 1 and 2147483646");
        this.maximumResponseBytes = maximumResponseBytes;
        this.meterRegistry = meterRegistry;
    }

    public OAuth2AuthorizedClient authorize() {
        try {
            OAuth2AuthorizedClient client = authorizedClientManager.authorize(
                    OAuth2AuthorizeRequest.withClientRegistrationId(REGISTRATION_ID)
                            .principal(PRINCIPAL_NAME)
                            .build());
            if (client == null) {
                throw new ProviderAuthenticationException("Provider client authorization is unavailable");
            }
            return client;
        } catch (OAuth2AuthorizationException exception) {
            throw new ProviderAuthenticationException("Provider client authorization failed");
        }
    }

    public ProviderHttpResponse createPayment(
            PaymentEntity payment,
            String idempotencyKey,
            String correlationId,
            OAuth2AuthorizedClient authorizedClient) {
        return executeMeasured(() -> restClient.post()
                .uri("/provider/payments")
                .header("Idempotency-Key", idempotencyKey)
                .header("X-Merchant-Id", merchantId)
                .header("X-Correlation-ID", correlationId)
                .headers(headers -> headers.setBearerAuth(
                        authorizedClient.getAccessToken().getTokenValue()))
                .body(new ProviderPaymentRequest(
                        payment.getTransactionReference(),
                        payment.getOrderId(),
                        payment.getAmount(),
                        payment.getCurrency()))
                .exchange((request, response) -> {
                    HttpStatusCode status = response.getStatusCode();
                    String retryAfter = response.getHeaders().getFirst("Retry-After");
                    String responseBody = readResponse(response.getBody());
                    return new ProviderHttpResponse(
                            status, retryAfter, parsePaymentResponse(status, responseBody));
                }));
    }

    public ProviderHttpResponse getPayment(
            String transactionReference,
            String correlationId,
            OAuth2AuthorizedClient authorizedClient) {
        return executeMeasured(() -> restClient.get()
                .uri("/provider/payments/{transactionReference}", transactionReference)
                .header("X-Merchant-Id", merchantId)
                .header("X-Correlation-ID", correlationId)
                .headers(headers -> headers.setBearerAuth(
                        authorizedClient.getAccessToken().getTokenValue()))
                .exchange((request, response) -> {
                    HttpStatusCode status = response.getStatusCode();
                    String retryAfter = response.getHeaders().getFirst("Retry-After");
                    String responseBody = readResponse(response.getBody());
                    return new ProviderHttpResponse(
                            status, retryAfter, parsePaymentResponse(status, responseBody));
                }));
    }

    private String readResponse(InputStream body) throws IOException {
        byte[] bytes = body.readNBytes(maximumResponseBytes + 1);
        if (bytes.length > maximumResponseBytes) {
            throw new ProviderProtocolException("Provider response exceeds configured size limit");
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private ProviderHttpResponse executeMeasured(Supplier<ProviderHttpResponse> providerCall) {
        Timer.Sample sample = Timer.start(meterRegistry);
        String outcome = "error";
        try {
            ProviderHttpResponse providerResponse = providerCall.get();
            outcome = outcomeFor(providerResponse.status());
            return providerResponse;
        } catch (org.springframework.web.client.ResourceAccessException exception) {
            outcome = "transport_error";
            if (isTimeout(exception)) {
                meterRegistry.counter("payment.provider.timeouts").increment();
            }
            throw exception;
        } finally {
            sample.stop(Timer.builder("payment.provider.request.duration")
                    .tag("outcome", outcome)
                    .register(meterRegistry));
            meterRegistry.counter("payment.provider.requests", "outcome", outcome).increment();
        }
    }

    private ProviderPaymentResponse parsePaymentResponse(HttpStatusCode status, String responseBody)
            throws IOException {
        if (responseBody.isBlank() || (!status.is2xxSuccessful() && status.value() != 422)) {
            return null;
        }
        try {
            return objectMapper.readValue(responseBody, ProviderPaymentResponse.class);
        } catch (JacksonException exception) {
            throw new ProviderProtocolException("Provider returned an invalid payment response", exception);
        }
    }

    private String outcomeFor(HttpStatusCode status) {
        if (status.is2xxSuccessful()) {
            return "success";
        }
        if (status.value() == 429) {
            return "rate_limited";
        }
        if (status.is5xxServerError()) {
            return "server_error";
        }
        if (status.is4xxClientError()) {
            return "client_error";
        }
        return "other";
    }

    private boolean isTimeout(Throwable exception) {
        for (Throwable cause = exception; cause != null; cause = cause.getCause()) {
            if (cause instanceof TimeoutException
                    || cause.getClass().getSimpleName().contains("Timeout")) {
                return true;
            }
        }
        return false;
    }
}
