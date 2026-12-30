package com.example.resilience.payment;

import com.example.resilience.payment.domain.PaymentStatus;
import com.example.resilience.payment.application.PaymentApplicationService;
import com.example.resilience.payment.application.PaymentReconciliationService;
import com.example.resilience.payment.application.PaymentRegistration;
import com.example.resilience.payment.domain.PaymentNotFoundException;
import com.example.resilience.payment.dto.CreatePaymentRequest;
import com.example.resilience.payment.persistence.PaymentEntity;
import com.example.resilience.payment.persistence.PaymentPersistenceWriter;
import com.example.resilience.payment.persistence.PaymentRepository;
import com.example.resilience.payment.persistence.PaymentStateHistoryRepository;
import com.example.resilience.payment.persistence.ReconciliationPersistenceWriter;
import com.example.resilience.payment.persistence.ReconciliationAttemptEntity;
import com.example.resilience.payment.persistence.ReconciliationAttemptRepository;
import com.example.resilience.payment.persistence.ReconciliationAttemptStatus;
import com.example.resilience.payment.persistence.ReconciliationWorkItem;
import com.example.resilience.payment.integration.ProviderCallResilience;
import com.example.resilience.payment.integration.ProviderPaymentClient;
import com.example.resilience.payment.integration.ProviderHttpResponse;
import com.example.resilience.payment.integration.ProviderPaymentResponse;
import com.example.resilience.payment.integration.ProviderPaymentResultStatus;
import com.github.tomakehurst.wiremock.WireMockServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.AfterAll;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientService;
import io.micrometer.core.instrument.MeterRegistry;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.springframework.http.HttpStatus;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;

@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("local")
class PaymentApiIntegrationTests {

    @Container
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:18-alpine");

    private static final String TEST_API_USERNAME = "payment-api-integration-test";
    private static final String TEST_API_PASSWORD = "integration-test-only-password";
    private static final Pattern PAYMENT_ID_PATTERN = Pattern.compile("\"paymentId\":\"([^\"]+)\"");
    private static final Pattern CORRELATION_ID_PATTERN = Pattern.compile("\"correlationId\":\"([^\"]+)\"");
    private static final HttpClient HTTP_CLIENT = HttpClient.newHttpClient();
    private static final WireMockServer wireMock = new WireMockServer(
            options().dynamicPort().templatingEnabled(true));

    static {
        wireMock.start();
    }

    @LocalServerPort
    private int port;

    @Autowired
    private PaymentPersistenceWriter persistenceWriter;

    @Autowired
    private PaymentRepository paymentRepository;

    @Autowired
    private PaymentStateHistoryRepository historyRepository;

    @Autowired
    private ReconciliationAttemptRepository reconciliationAttemptRepository;

    @Autowired
    private ReconciliationPersistenceWriter reconciliationPersistenceWriter;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private PaymentReconciliationService reconciliationService;

    @Autowired
    private PaymentApplicationService paymentApplicationService;

    @Autowired
    private OAuth2AuthorizedClientService authorizedClientService;

    @Autowired
    private MeterRegistry meterRegistry;

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("payment.security.local.username", () -> TEST_API_USERNAME);
        registry.add("payment.security.local.password", () -> TEST_API_PASSWORD);
        registry.add("payment.provider.base-url", () -> "http://localhost:" + wireMock.port());
        registry.add("spring.security.oauth2.client.provider.mock-payment-provider.token-uri",
                () -> "http://localhost:" + wireMock.port() + "/oauth/token");
        registry.add("spring.security.oauth2.client.registration.payment-provider.client-secret",
                () -> "test-only-secret");
        registry.add("management.tracing.sampling.probability", () -> "1.0");
        registry.add("payment.reconciliation.poll-initial-delay", () -> "1d");
        registry.add("payment.reconciliation.initial-delay", () -> "0s");
        registry.add("payment.provider.max-response-bytes", () -> "1024");
        registry.add("payment.resilience.circuit-breaker.sliding-window-size", () -> "1000");
        registry.add("payment.resilience.circuit-breaker.minimum-number-of-calls", () -> "1000");
    }

    @AfterAll
    static void stopWireMock() {
        wireMock.stop();
    }

    @BeforeEach
    void prepareProviderStubs() {
        jdbcTemplate.update("DELETE FROM payment_service.reconciliation_attempts");
        wireMock.resetAll();
        authorizedClientService.removeAuthorizedClient("payment-provider", "payment-service");
        wireMock.stubFor(com.github.tomakehurst.wiremock.client.WireMock.post(urlEqualTo("/oauth/token"))
                .withRequestBody(containing("grant_type=client_credentials"))
                .willReturn(aResponse()
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "access_token": "test-access-token",
                                  "token_type": "Bearer",
                                  "expires_in": 300
                                }
                                """)));
        wireMock.stubFor(com.github.tomakehurst.wiremock.client.WireMock.post(urlEqualTo("/provider/payments"))
                .willReturn(aResponse()
                        .withStatus(201)
                        .withHeader("Content-Type", "application/json")
                        .withTransformers("response-template")
                        .withBody("""
                                {
                                  "transactionReference": "{{jsonPath request.body '$.transactionReference'}}",
                                  "providerTransactionId": "TXN-wiremock-success",
                                  "status": "SUCCESS",
                                  "failureCode": null
                                }
                                """)));
    }

    @Test
    void createsPaymentAndPropagatesCorrelationAndTraceContext() throws Exception {
        String key = UUID.randomUUID().toString();
        String correlationId = "test-correlation:" + UUID.randomUUID();

        HttpResponse<String> created = createPayment(key, "150.00", correlationId, true);

        assertEquals(201, created.statusCode());
        assertEquals(correlationId, created.headers().firstValue("X-Correlation-ID").orElseThrow());
        assertEquals(correlationId, capture(CORRELATION_ID_PATTERN, created.body()));
        assertTrue(created.body().contains("\"status\":\"SUCCESS\""));
        String paymentId = capture(PAYMENT_ID_PATTERN, created.body());
        assertTrue(created.headers().firstValue("Location").orElseThrow().endsWith("/api/payments/" + paymentId));
        wireMock.verify(postRequestedFor(urlEqualTo("/provider/payments"))
                .withHeader("Idempotency-Key", equalTo(key))
                .withHeader("X-Correlation-ID", equalTo(correlationId))
                .withHeader("Authorization", equalTo("Bearer test-access-token"))
                .withHeader("traceparent", containing("-")));
        wireMock.verify(postRequestedFor(urlEqualTo("/oauth/token"))
                .withRequestBody(containing("grant_type=client_credentials")));

        HttpResponse<String> details = get("/api/payments/" + paymentId, null);
        HttpResponse<String> status = get("/api/payments/" + paymentId + "/status", null);

        assertEquals(200, details.statusCode());
        assertEquals(200, status.statusCode());
        assertTrue(details.body().contains("\"status\":\"SUCCESS\""));
        assertTrue(status.body().contains("\"status\":\"SUCCESS\""));
        assertNotEquals(correlationId, capture(CORRELATION_ID_PATTERN, status.body()));
    }

    @Test
    void retriesTransientProviderServerErrorWithTheSameIdempotencyKey() throws Exception {
        String key = UUID.randomUUID().toString();
        wireMock.stubFor(com.github.tomakehurst.wiremock.client.WireMock.post(urlEqualTo("/provider/payments"))
                .atPriority(1)
                .inScenario("provider-recovers")
                .whenScenarioStateIs(com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED)
                .willReturn(aResponse().withStatus(503))
                .willSetStateTo("recovered"));
        wireMock.stubFor(com.github.tomakehurst.wiremock.client.WireMock.post(urlEqualTo("/provider/payments"))
                .atPriority(1)
                .inScenario("provider-recovers")
                .whenScenarioStateIs("recovered")
                .willReturn(aResponse()
                        .withStatus(201)
                        .withHeader("Content-Type", "application/json")
                        .withTransformers("response-template")
                        .withBody("""
                                {
                                  "transactionReference": "{{jsonPath request.body '$.transactionReference'}}",
                                  "providerTransactionId": "TXN-after-retry",
                                  "status": "SUCCESS",
                                  "failureCode": null
                                }
                                """)));

        HttpResponse<String> response = createPayment(key, "150.00", null);

        assertEquals(201, response.statusCode());
        assertTrue(response.body().contains("\"status\":\"SUCCESS\""));
        wireMock.verify(2, postRequestedFor(urlEqualTo("/provider/payments"))
                .withHeader("Idempotency-Key", equalTo(key)));
        HttpResponse<String> metrics = get("/actuator/prometheus", null);
        assertTrue(metrics.body().contains("payment_provider_retries_total"));
    }

    @Test
    void retriesRateLimitAfterItsRetryAfterDelayAndReusesIdempotencyKey() throws Exception {
        String key = UUID.randomUUID().toString();
        wireMock.stubFor(com.github.tomakehurst.wiremock.client.WireMock.post(urlEqualTo("/provider/payments"))
                .atPriority(1)
                .inScenario("provider-rate-limit")
                .whenScenarioStateIs(com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED)
                .willReturn(aResponse()
                        .withStatus(429)
                        .withHeader("Retry-After", "1"))
                .willSetStateTo("rate-limit-cleared"));
        wireMock.stubFor(com.github.tomakehurst.wiremock.client.WireMock.post(urlEqualTo("/provider/payments"))
                .atPriority(1)
                .inScenario("provider-rate-limit")
                .whenScenarioStateIs("rate-limit-cleared")
                .willReturn(aResponse()
                        .withStatus(201)
                        .withHeader("Content-Type", "application/json")
                        .withTransformers("response-template")
                        .withBody("""
                                {
                                  "transactionReference": "{{jsonPath request.body '$.transactionReference'}}",
                                  "providerTransactionId": "TXN-after-rate-limit",
                                  "status": "SUCCESS",
                                  "failureCode": null
                                }
                                """)));

        long startedAt = System.nanoTime();
        HttpResponse<String> response = createPayment(key, "150.00", null);
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);

        assertEquals(201, response.statusCode());
        assertTrue(elapsedMillis >= 900, "The configured Retry-After delay was not honored");
        wireMock.verify(2, postRequestedFor(urlEqualTo("/provider/payments"))
                .withHeader("Idempotency-Key", equalTo(key)));
    }

    @Test
    void doesNotRetryRateLimitWhenRetryAfterExceedsConfiguredMaximum() throws Exception {
        String key = UUID.randomUUID().toString();
        wireMock.stubFor(com.github.tomakehurst.wiremock.client.WireMock.post(urlEqualTo("/provider/payments"))
                .atPriority(1)
                .willReturn(aResponse()
                        .withStatus(429)
                        .withHeader("Retry-After", "5")));

        HttpResponse<String> response = createPayment(key, "150.00", null);

        assertEquals(429, response.statusCode());
        assertEquals("5", response.headers().firstValue("Retry-After").orElseThrow());
        wireMock.verify(1, postRequestedFor(urlEqualTo("/provider/payments"))
                .withHeader("Idempotency-Key", equalTo(key)));
    }

    @Test
    void confirmedProviderDeclineIsRecordedWithoutRetry() throws Exception {
        String key = UUID.randomUUID().toString();
        wireMock.stubFor(com.github.tomakehurst.wiremock.client.WireMock.post(urlEqualTo("/provider/payments"))
                .atPriority(1)
                .willReturn(aResponse()
                        .withStatus(422)
                        .withHeader("Content-Type", "application/json")
                        .withTransformers("response-template")
                        .withBody("""
                                {
                                  "transactionReference": "{{jsonPath request.body '$.transactionReference'}}",
                                  "providerTransactionId": "TXN-declined",
                                  "status": "FAILED",
                                  "failureCode": "CARD_DECLINED"
                                }
                                """)));

        HttpResponse<String> response = createPayment(key, "150.00", null);

        assertEquals(422, response.statusCode());
        assertTrue(response.body().contains("\"status\":\"FAILED\""));
        assertTrue(response.body().contains("\"failureCode\":\"CARD_DECLINED\""));
        wireMock.verify(1, postRequestedFor(urlEqualTo("/provider/payments"))
                .withHeader("Idempotency-Key", equalTo(key)));
    }

    @Test
    void permanentProviderRequestRejectionIsNotRetried() throws Exception {
        String key = UUID.randomUUID().toString();
        wireMock.stubFor(com.github.tomakehurst.wiremock.client.WireMock.post(urlEqualTo("/provider/payments"))
                .atPriority(1)
                .willReturn(aResponse().withStatus(400)));

        HttpResponse<String> response = createPayment(key, "150.00", null);

        assertEquals(502, response.statusCode());
        assertTrue(response.body().contains("\"status\":\"FAILED\""));
        assertTrue(response.body().contains("\"failureCode\":\"PROVIDER_REQUEST_REJECTED\""));
        wireMock.verify(1, postRequestedFor(urlEqualTo("/provider/payments"))
                .withHeader("Idempotency-Key", equalTo(key)));
    }

    @Test
    void matchingKeyReturnsExistingPaymentAndCanonicalAmount() throws Exception {
        String key = UUID.randomUUID().toString();
        HttpResponse<String> first = createPayment(key, "150.0", null);
        HttpResponse<String> replay = createPayment(key, "150.00", null);

        assertEquals(201, first.statusCode());
        assertEquals(200, replay.statusCode());
        assertEquals(capture(PAYMENT_ID_PATTERN, first.body()), capture(PAYMENT_ID_PATTERN, replay.body()));
        wireMock.verify(1, postRequestedFor(urlEqualTo("/provider/payments")));
    }

    @Test
    void reusingKeyWithDifferentRequestReturnsConflict() throws Exception {
        String key = UUID.randomUUID().toString();
        assertEquals(201, createPayment(key, "150.00", null).statusCode());

        HttpResponse<String> conflict = createPayment(key, "151.00", null);

        assertEquals(409, conflict.statusCode());
        assertTrue(conflict.body().contains("different request"));
    }

    @Test
    void concurrentRequestsWithSameKeyCreateOnePayment() throws Exception {
        String key = UUID.randomUUID().toString();
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);

        try {
            Future<HttpResponse<String>> first = executor.submit(
                    () -> awaitGateAndCreate(ready, start, key));
            Future<HttpResponse<String>> second = executor.submit(
                    () -> awaitGateAndCreate(ready, start, key));
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();

            HttpResponse<String> firstResponse = first.get(10, TimeUnit.SECONDS);
            HttpResponse<String> secondResponse = second.get(10, TimeUnit.SECONDS);

            assertTrue(firstResponse.statusCode() == 200 || firstResponse.statusCode() == 201
                    || firstResponse.statusCode() == 202);
            assertTrue(secondResponse.statusCode() == 200 || secondResponse.statusCode() == 201
                    || secondResponse.statusCode() == 202);
            assertEquals(
                    capture(PAYMENT_ID_PATTERN, firstResponse.body()),
                    capture(PAYMENT_ID_PATTERN, secondResponse.body()));
            wireMock.verify(1, postRequestedFor(urlEqualTo("/provider/payments")));
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void invalidPayloadAndMissingIdempotencyKeyReturnBadRequest() throws Exception {
        HttpResponse<String> missingKey = post(
                null, null, "{\"orderId\":\"ORDER-1\",\"amount\":10.00,\"currency\":\"USD\"}");
        HttpResponse<String> invalidAmount = createPayment(UUID.randomUUID().toString(), "0", null);
        HttpResponse<String> invalidCurrency = post(
                UUID.randomUUID().toString(), null,
                "{\"orderId\":\"ORDER-1\",\"amount\":10.00,\"currency\":\"ZZZ\"}");

        assertEquals(400, missingKey.statusCode());
        assertEquals(400, invalidAmount.statusCode());
        assertEquals(400, invalidCurrency.statusCode());
    }

    @Test
    void missingPaymentReturnsNotFound() throws Exception {
        HttpResponse<String> response = get("/api/payments/PAY-" + UUID.randomUUID(), null);
        assertEquals(404, response.statusCode());
    }

    @Test
    void paymentApiRejectsUnauthenticatedRequests() throws Exception {
        HttpRequest request = HttpRequest.newBuilder(uri("/api/payments/PAY-" + UUID.randomUUID()))
                .GET()
                .build();

        HttpResponse<String> response = HTTP_CLIENT.send(request, HttpResponse.BodyHandlers.ofString());

        assertEquals(401, response.statusCode());
        assertTrue(response.headers().firstValue("X-Correlation-ID").isPresent());
    }

    @Test
    void paymentLookupIsScopedToAuthenticatedClient() throws Exception {
        String key = UUID.randomUUID().toString();
        HttpResponse<String> created = createPayment(key, "150.00", null);
        String paymentId = capture(PAYMENT_ID_PATTERN, created.body());

        assertEquals(201, created.statusCode());
        org.junit.jupiter.api.Assertions.assertThrows(
                PaymentNotFoundException.class,
                () -> paymentApplicationService.findByPaymentId(paymentId, "another-client"));
    }

    @Test
    void exportsLowCardinalityProviderAndPaymentMetrics() throws Exception {
        HttpResponse<String> created = createPayment(UUID.randomUUID().toString(), "150.00", null);
        assertEquals(201, created.statusCode());
        String paymentId = capture(PAYMENT_ID_PATTERN, created.body());

        HttpResponse<String> scrape = get("/actuator/prometheus", null);

        assertEquals(200, scrape.statusCode());
        assertTrue(scrape.body().contains("payment_provider_requests_total"));
        assertTrue(scrape.body().contains("payment_provider_request_duration_seconds_count"));
        assertTrue(scrape.body().contains("payment_provider_circuit_breaker_state"));
        assertTrue(scrape.body().contains("payment_status_transitions_total"));
        assertFalse(scrape.body().contains(paymentId));
    }

    @Test
    void delayedProviderResponseProducesUnknownOutcomeAndTimeoutMetric() throws Exception {
        wireMock.stubFor(com.github.tomakehurst.wiremock.client.WireMock.post(urlEqualTo("/provider/payments"))
                .atPriority(1)
                .willReturn(aResponse()
                        .withStatus(201)
                        .withFixedDelay(5_000)
                        .withHeader("Content-Type", "application/json")
                        .withTransformers("response-template")
                        .withBody("""
                                {
                                  "transactionReference": "{{jsonPath request.body '$.transactionReference'}}",
                                  "providerTransactionId": "TXN-delayed-response",
                                  "status": "SUCCESS",
                                  "failureCode": null
                                }
                                """)));

        HttpResponse<String> response = createPayment(UUID.randomUUID().toString(), "150.00", null);

        assertEquals(202, response.statusCode());
        assertTrue(response.body().contains("\"status\":\"UNKNOWN\""));
        HttpResponse<String> metrics = get("/actuator/prometheus", null);
        assertTrue(metrics.body().contains("payment_provider_timeouts_total"));
    }

    @Test
    void recoversStaleProcessingPaymentIntoDurableReconciliation() {
        PaymentRegistration registration = paymentApplicationService.register(
                TEST_API_USERNAME,
                UUID.randomUUID().toString(),
                new CreatePaymentRequest(
                        "ORDER-" + UUID.randomUUID(), new BigDecimal("150.00"), "USD"));
        PaymentEntity payment = registration.payment();
        assertTrue(persistenceWriter.tryStartProcessing(payment.getPaymentId()));

        Instant now = Instant.now();
        assertEquals(0, reconciliationPersistenceWriter.recoverStaleProcessingPayments(
                now.minusSeconds(1), 10));
        assertEquals(1, reconciliationPersistenceWriter.recoverStaleProcessingPayments(
                now.plusSeconds(1), 10));

        PaymentEntity recovered = paymentRepository.findByPaymentId(payment.getPaymentId()).orElseThrow();
        assertEquals(PaymentStatus.UNKNOWN, recovered.getStatus());
        assertEquals(3, historyRepository.countByPaymentId(payment.getId()));
        List<ReconciliationAttemptEntity> attempts = reconciliationAttemptRepository
                .findAllByPaymentIdOrderByAttemptNumberAsc(payment.getId());
        assertEquals(1, attempts.size());
        assertEquals(ReconciliationAttemptStatus.PENDING, attempts.getFirst().getStatus());
        Instant historyTimestamp = jdbcTemplate.queryForObject("""
                SELECT changed_at
                FROM payment_service.payment_state_history
                WHERE payment_id = ? AND reason = 'STALE_PROCESSING_RECOVERED'
                """, (resultSet, rowNumber) -> resultSet.getTimestamp(1).toInstant(), payment.getId());
        Instant scheduledAt = jdbcTemplate.queryForObject("""
                SELECT scheduled_at
                FROM payment_service.reconciliation_attempts
                WHERE payment_id = ? AND status = 'PENDING'
                """, (resultSet, rowNumber) -> resultSet.getTimestamp(1).toInstant(), payment.getId());
        assertEquals(recovered.getUpdatedAt(), historyTimestamp);
        assertEquals(recovered.getUpdatedAt(), scheduledAt);
        assertEquals(0, reconciliationPersistenceWriter.recoverStaleProcessingPayments(
                now.plusSeconds(1), 10));
        assertEquals(3, historyRepository.countByPaymentId(payment.getId()));
        reconciliationAttemptRepository.deleteAll(attempts);
    }

    @Test
    void reconcilesUnknownPaymentAfterProviderResponseWasLost() throws Exception {
        wireMock.stubFor(com.github.tomakehurst.wiremock.client.WireMock.post(urlEqualTo("/provider/payments"))
                .atPriority(1)
                .willReturn(aResponse().withFault(com.github.tomakehurst.wiremock.http.Fault.EMPTY_RESPONSE)));

        HttpResponse<String> response = createPayment(UUID.randomUUID().toString(), "150.00", null);

        assertEquals(202, response.statusCode());
        String paymentId = capture(PAYMENT_ID_PATTERN, response.body());
        PaymentEntity payment = paymentRepository.findByPaymentId(paymentId).orElseThrow();
        wireMock.stubFor(com.github.tomakehurst.wiremock.client.WireMock.get(
                        urlEqualTo("/provider/payments/" + payment.getTransactionReference()))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "transactionReference": "%s",
                                  "providerTransactionId": "TXN-reconciled",
                                  "status": "SUCCESS",
                                  "failureCode": null
                                }
                                """.formatted(payment.getTransactionReference()))));

        reconciliationService.runOnce();

        assertEquals(PaymentStatus.SUCCESS,
                paymentRepository.findByPaymentId(paymentId).orElseThrow().getStatus());
        ReconciliationAttemptEntity attempt = reconciliationAttemptRepository
                .findAllByPaymentIdOrderByAttemptNumberAsc(payment.getId()).getFirst();
        assertEquals(ReconciliationAttemptStatus.COMPLETED, attempt.getStatus());
        wireMock.verify(getRequestedFor(urlEqualTo("/provider/payments/" + payment.getTransactionReference()))
                .withHeader("X-Merchant-Id", equalTo("local-demo-merchant")));
    }

    @Test
    void schedulesAnotherReconciliationAttemptWhenProviderHasNoRecordYet() throws Exception {
        wireMock.stubFor(com.github.tomakehurst.wiremock.client.WireMock.post(urlEqualTo("/provider/payments"))
                .atPriority(1)
                .willReturn(aResponse().withFault(com.github.tomakehurst.wiremock.http.Fault.EMPTY_RESPONSE)));
        HttpResponse<String> response = createPayment(UUID.randomUUID().toString(), "150.00", null);
        String paymentId = capture(PAYMENT_ID_PATTERN, response.body());
        PaymentEntity payment = paymentRepository.findByPaymentId(paymentId).orElseThrow();
        wireMock.stubFor(com.github.tomakehurst.wiremock.client.WireMock.get(
                        urlEqualTo("/provider/payments/" + payment.getTransactionReference()))
                .willReturn(aResponse().withStatus(404)));

        reconciliationService.runOnce();

        List<ReconciliationAttemptEntity> attempts = reconciliationAttemptRepository
                .findAllByPaymentIdOrderByAttemptNumberAsc(payment.getId());
        assertEquals(2, attempts.size());
        assertEquals(ReconciliationAttemptStatus.COMPLETED, attempts.getFirst().getStatus());
        assertEquals(ReconciliationAttemptStatus.PENDING, attempts.getLast().getStatus());
        assertEquals(2, attempts.getLast().getAttemptNumber());
        assertEquals(PaymentStatus.UNKNOWN,
                paymentRepository.findByPaymentId(paymentId).orElseThrow().getStatus());
    }

    @Test
    void expiredReconciliationLeaseCanBeReclaimedAndFencesTheOldWorker() {
        PaymentEntity payment = createUnknownPayment();
        Instant firstClaimTime = Instant.now().plusSeconds(1);
        ReconciliationWorkItem firstClaim = reconciliationPersistenceWriter.claimDueAttempts(
                firstClaimTime, Duration.ofMillis(5), 3, 10).getFirst();
        ReconciliationWorkItem reclaimed = reconciliationPersistenceWriter.claimDueAttempts(
                firstClaimTime.plusSeconds(1), Duration.ofMillis(5), 3, 10).getFirst();

        assertEquals(2, reclaimed.attemptNumber());
        assertNotEquals(firstClaim.claimToken(), reclaimed.claimToken());
        assertFalse(reconciliationPersistenceWriter.recordResolution(
                firstClaim, PaymentStatus.SUCCESS, "TXN-stale-worker", null, "PROVIDER_CONFIRMED_SUCCESS"));
        assertTrue(reconciliationPersistenceWriter.recordResolution(
                reclaimed, PaymentStatus.SUCCESS, "TXN-current-worker", null, "PROVIDER_CONFIRMED_SUCCESS"));
        assertEquals(PaymentStatus.SUCCESS,
                paymentRepository.findByPaymentId(payment.getPaymentId()).orElseThrow().getStatus());
    }

    @Test
    void exhaustedReconciliationAttemptsRemainUnknownForManualInvestigation() throws Exception {
        PaymentEntity payment = createUnknownPayment();
        double before = meterRegistry.counter("payment.reconciliation.exhausted").count();
        ReconciliationWorkItem claim = reconciliationPersistenceWriter.claimDueAttempts(
                Instant.now().plusSeconds(1), Duration.ofSeconds(1), 1, 10).getFirst();

        assertFalse(reconciliationPersistenceWriter.scheduleRetry(
                claim, Instant.now().plusSeconds(1), 1, "PROVIDER_NOT_FOUND", "PROVIDER_PAYMENT_NOT_FOUND"));
        ReconciliationAttemptEntity attempt = reconciliationAttemptRepository
                .findAllByPaymentIdOrderByAttemptNumberAsc(payment.getId()).getFirst();
        assertEquals(ReconciliationAttemptStatus.MANUAL, attempt.getStatus());
        assertEquals(before + 1, meterRegistry.counter("payment.reconciliation.exhausted").count());
        assertTrue(meterRegistry.get("payment.reconciliation.manual.pending").gauge().value() >= 1);
        HttpResponse<String> scrape = get("/actuator/prometheus", null);
        assertEquals(200, scrape.statusCode());
        assertTrue(scrape.body().contains("payment_reconciliation_manual_pending"));
        assertTrue(scrape.body().contains("payment_reconciliation_exhausted_total"));
        assertEquals(PaymentStatus.UNKNOWN,
                paymentRepository.findByPaymentId(payment.getPaymentId()).orElseThrow().getStatus());
    }

    @Test
    void oversizedChunkedCreateResponseRemainsUnknownWithoutAnotherSubmission() throws Exception {
        wireMock.stubFor(com.github.tomakehurst.wiremock.client.WireMock.post(urlEqualTo("/provider/payments"))
                .atPriority(1)
                .willReturn(aResponse().withStatus(201).withHeader("Content-Type", "application/json")
                        .withChunkedDribbleDelay(4, 20).withBody("x".repeat(2048))));
        String key = UUID.randomUUID().toString();
        HttpResponse<String> response = createPayment(key, "150.00", null);
        assertEquals(202, response.statusCode());
        String paymentId = capture(PAYMENT_ID_PATTERN, response.body());
        assertEquals(PaymentStatus.UNKNOWN, paymentRepository.findByPaymentId(paymentId).orElseThrow().getStatus());
        createPayment(key, "150.00", null);
        wireMock.verify(1, postRequestedFor(urlEqualTo("/provider/payments")));
    }

    @Test
    void oversizedFixedLengthAndMalformedCreateResponsesRemainUnknown() throws Exception {
        for (String body : List.of("x".repeat(2048), "{not-json")) {
            wireMock.stubFor(com.github.tomakehurst.wiremock.client.WireMock.post(urlEqualTo("/provider/payments"))
                    .atPriority(1)
                    .willReturn(aResponse().withStatus(201).withHeader("Content-Type", "application/json")
                            .withBody(body)));
            HttpResponse<String> response = createPayment(UUID.randomUUID().toString(), "150.00", null);
            assertEquals(202, response.statusCode());
            assertEquals(PaymentStatus.UNKNOWN, paymentRepository.findByPaymentId(
                    capture(PAYMENT_ID_PATTERN, response.body())).orElseThrow().getStatus());
        }
    }

    @Test
    void oversizedAndMalformedReconciliationResponsesScheduleRetries() {
        PaymentEntity oversized = createUnknownPayment();
        wireMock.stubFor(com.github.tomakehurst.wiremock.client.WireMock.get(
                        urlEqualTo("/provider/payments/" + oversized.getTransactionReference()))
                .willReturn(aResponse().withStatus(200).withChunkedDribbleDelay(4, 20)
                        .withBody("x".repeat(2048))));
        reconciliationService.runOnce();
        assertEquals(PaymentStatus.UNKNOWN,
                paymentRepository.findByPaymentId(oversized.getPaymentId()).orElseThrow().getStatus());
        assertEquals(2, reconciliationAttemptRepository.findAllByPaymentIdOrderByAttemptNumberAsc(
                oversized.getId()).size());

        PaymentEntity malformed = createUnknownPayment();
        wireMock.stubFor(com.github.tomakehurst.wiremock.client.WireMock.get(
                        urlEqualTo("/provider/payments/" + malformed.getTransactionReference()))
                .willReturn(aResponse().withStatus(200).withBody("{not-json")));
        reconciliationService.runOnce();
        assertEquals(PaymentStatus.UNKNOWN,
                paymentRepository.findByPaymentId(malformed.getPaymentId()).orElseThrow().getStatus());
        assertEquals(2, reconciliationAttemptRepository.findAllByPaymentIdOrderByAttemptNumberAsc(
                malformed.getId()).size());
    }

    @Test
    void expiredLeaseCannotCompleteEvenBeforeReclaim() {
        PaymentEntity payment = createUnknownPayment();
        ReconciliationWorkItem claim = reconciliationPersistenceWriter.claimDueAttempts(
                Instant.now().plusSeconds(1), Duration.ofSeconds(30), 3, 1).getFirst();
        jdbcTemplate.update("UPDATE payment_service.reconciliation_attempts SET lease_expires_at = ? WHERE id = ?",
                java.sql.Timestamp.from(Instant.now().minusSeconds(1)), claim.attemptId());
        assertFalse(reconciliationPersistenceWriter.recordResolution(
                claim, PaymentStatus.SUCCESS, "old-result", null, "PROVIDER_CONFIRMED_SUCCESS"));
        ReconciliationWorkItem reclaimed = reconciliationPersistenceWriter.claimDueAttempts(
                Instant.now().plusSeconds(1), Duration.ofSeconds(30), 3, 1).getFirst();
        assertTrue(reconciliationPersistenceWriter.recordResolution(
                reclaimed, PaymentStatus.FAILED, null, "DECLINED", "PROVIDER_CONFIRMED_FAILURE"));
        assertFalse(reconciliationPersistenceWriter.recordResolution(
                claim, PaymentStatus.SUCCESS, "old-result", null, "PROVIDER_CONFIRMED_SUCCESS"));
        assertEquals(PaymentStatus.FAILED, paymentRepository.findByPaymentId(payment.getPaymentId()).orElseThrow().getStatus());
    }

    @Test
    void expiredFinalLeaseIsCountedAsExhaustedOnce() {
        PaymentEntity payment = createUnknownPayment();
        ReconciliationWorkItem claim = reconciliationPersistenceWriter.claimDueAttempts(
                Instant.now().plusSeconds(1), Duration.ofSeconds(30), 1, 1).getFirst();
        double before = meterRegistry.counter("payment.reconciliation.exhausted").count();
        jdbcTemplate.update("UPDATE payment_service.reconciliation_attempts SET lease_expires_at = ? WHERE id = ?",
                java.sql.Timestamp.from(Instant.now().minusSeconds(1)), claim.attemptId());
        assertTrue(reconciliationPersistenceWriter.claimDueAttempts(
                Instant.now(), Duration.ofSeconds(30), 1, 1).isEmpty());
        assertTrue(reconciliationPersistenceWriter.claimDueAttempts(
                Instant.now(), Duration.ofSeconds(30), 1, 1).isEmpty());
        assertEquals(before + 1, meterRegistry.counter("payment.reconciliation.exhausted").count());
        assertEquals(ReconciliationAttemptStatus.MANUAL,
                reconciliationAttemptRepository.findAllByPaymentIdOrderByAttemptNumberAsc(
                        payment.getId()).getFirst().getStatus());
    }

    @Test
    void concurrentWorkersReclaimSlowProviderCallWithoutStaleOverwrite() throws Exception {
        PaymentEntity payment = createUnknownPayment();
        ProviderPaymentClient client = mock(ProviderPaymentClient.class);
        ProviderCallResilience resilience = mock(ProviderCallResilience.class);
        CountDownLatch firstCallStarted = new CountDownLatch(1);
        CountDownLatch releaseFirstCall = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        when(resilience.execute(any(), any())).thenAnswer(invocation -> {
            if (calls.incrementAndGet() == 1) {
                firstCallStarted.countDown();
                if (!releaseFirstCall.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Timed out waiting to release slow provider");
                }
                return new ProviderHttpResponse(HttpStatus.OK, null, new ProviderPaymentResponse(
                        payment.getTransactionReference(), "stale", ProviderPaymentResultStatus.SUCCESS, null));
            }
            return new ProviderHttpResponse(HttpStatus.OK, null, new ProviderPaymentResponse(
                    payment.getTransactionReference(), "current", ProviderPaymentResultStatus.FAILED, "DECLINED"));
        });
        PaymentReconciliationService worker = new PaymentReconciliationService(
                reconciliationPersistenceWriter, client, resilience, meterRegistry, 3, 1,
                Duration.ofSeconds(30), Duration.ofSeconds(5), Duration.ofSeconds(1),
                Duration.ofSeconds(30), 0, Duration.ofSeconds(30));
        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<?> first = executor.submit(worker::runOnce);
            assertTrue(firstCallStarted.await(5, TimeUnit.SECONDS));
            jdbcTemplate.update("""
                    UPDATE payment_service.reconciliation_attempts SET lease_expires_at = ?
                    WHERE payment_id = ? AND status = 'IN_PROGRESS'
                    """, java.sql.Timestamp.from(Instant.now().minusSeconds(1)), payment.getId());
            try {
                executor.submit(worker::runOnce).get(5, TimeUnit.SECONDS);
            } finally {
                releaseFirstCall.countDown();
            }
            first.get(5, TimeUnit.SECONDS);
        }
        PaymentEntity resolved = paymentRepository.findByPaymentId(payment.getPaymentId()).orElseThrow();
        assertEquals(2, calls.get());
        assertEquals(PaymentStatus.FAILED, resolved.getStatus());
        assertEquals("current", resolved.getProviderTransactionId());
        assertEquals(4, historyRepository.countByPaymentId(payment.getId()));
    }

    @Test
    void slowLookupDoesNotLeaseUnstartedWorkAndAnotherWorkerCanClaimIt() throws Exception {
        PaymentEntity firstPayment = createUnknownPayment();
        PaymentEntity secondPayment = createUnknownPayment();
        ProviderPaymentClient client = mock(ProviderPaymentClient.class);
        ProviderCallResilience resilience = mock(ProviderCallResilience.class);
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(resilience.execute(any(), any())).thenAnswer(invocation -> {
            Supplier<ProviderHttpResponse> call = invocation.getArgument(1);
            return call.get();
        });
        when(client.getPayment(any(), any(), any())).thenAnswer(invocation -> {
            String reference = invocation.getArgument(0);
            if (reference.equals(firstPayment.getTransactionReference())) {
                firstStarted.countDown();
                if (!release.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Timed out waiting to release slow provider");
                }
            }
            return new ProviderHttpResponse(HttpStatus.OK, null, new ProviderPaymentResponse(
                    reference, "confirmed", ProviderPaymentResultStatus.SUCCESS, null));
        });
        PaymentReconciliationService worker = new PaymentReconciliationService(
                reconciliationPersistenceWriter, client, resilience, meterRegistry, 3, 2,
                Duration.ofSeconds(30), Duration.ofSeconds(5), Duration.ofSeconds(1),
                Duration.ofSeconds(30), 0, Duration.ofSeconds(30));
        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<?> first = executor.submit(worker::runOnce);
            assertTrue(firstStarted.await(5, TimeUnit.SECONDS));
            assertEquals(ReconciliationAttemptStatus.PENDING,
                    reconciliationAttemptRepository.findAllByPaymentIdOrderByAttemptNumberAsc(
                            secondPayment.getId()).getFirst().getStatus());
            try {
                executor.submit(worker::runOnce).get(5, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
            first.get(5, TimeUnit.SECONDS);
        }
        assertEquals(PaymentStatus.SUCCESS,
                paymentRepository.findByPaymentId(firstPayment.getPaymentId()).orElseThrow().getStatus());
        assertEquals(PaymentStatus.SUCCESS,
                paymentRepository.findByPaymentId(secondPayment.getPaymentId()).orElseThrow().getStatus());
    }

    @Test
    void servesOpenApiDocumentsBehindLocalAuthentication() throws Exception {
        HttpResponse<String> apiDocument = get("/v3/api-docs", null);
        HttpResponse<String> swaggerUi = get("/swagger-ui/index.html", null);

        assertEquals(200, apiDocument.statusCode());
        assertTrue(apiDocument.body().contains("\"/api/payments\""));
        assertEquals(200, swaggerUi.statusCode());
    }

    @Test
    void stateTransitionsAndHistoryAreCommittedTogether() throws Exception {
        String key = UUID.randomUUID().toString();
        PaymentRegistration registration = paymentApplicationService.register(
                TEST_API_USERNAME,
                key,
                new CreatePaymentRequest("ORDER-" + UUID.randomUUID(), new BigDecimal("150.00"), "USD"));
        String paymentId = registration.payment().getPaymentId();
        PaymentEntity payment = paymentRepository.findByPaymentId(paymentId).orElseThrow();

        persistenceWriter.transition(paymentId, PaymentStatus.PROCESSING, null, "PROVIDER_SUBMISSION");
        persistenceWriter.transition(paymentId, PaymentStatus.UNKNOWN, null, "AMBIGUOUS_TIMEOUT");
        persistenceWriter.transition(paymentId, PaymentStatus.SUCCESS, "TXN-" + UUID.randomUUID(), "RECONCILED");

        HttpResponse<String> recordedStatus = get("/api/payments/" + paymentId + "/status", null);
        assertEquals(200, recordedStatus.statusCode());
        assertTrue(recordedStatus.body().contains("\"status\":\"SUCCESS\""));
        assertEquals(4, historyRepository.countByPaymentId(payment.getId()));
    }

    private HttpResponse<String> createPayment(String key, String amount, String correlationId)
            throws IOException, InterruptedException {
        return createPayment(key, amount, correlationId, false);
    }

    private PaymentEntity createUnknownPayment() {
        PaymentRegistration registration = paymentApplicationService.register(
                TEST_API_USERNAME,
                UUID.randomUUID().toString(),
                new CreatePaymentRequest(
                        "ORDER-" + UUID.randomUUID(), new BigDecimal("150.00"), "USD"));
        String paymentId = registration.payment().getPaymentId();
        persistenceWriter.transition(paymentId, PaymentStatus.PROCESSING, null, "PROVIDER_SUBMISSION");
        persistenceWriter.transition(paymentId, PaymentStatus.UNKNOWN, null, "AMBIGUOUS_PROVIDER_RESPONSE");
        return paymentRepository.findByPaymentId(paymentId).orElseThrow();
    }


    private HttpResponse<String> createPayment(
            String key,
            String amount,
            String correlationId,
            boolean includeTraceContext)
            throws IOException, InterruptedException {
        String json = """
                {
                  "orderId": "ORDER-%s",
                  "amount": %s,
                  "currency": "USD"
                }
                """.formatted(UUID.nameUUIDFromBytes(key.getBytes()), amount);
        return post(key, correlationId, json, includeTraceContext);
    }

    private HttpResponse<String> post(String key, String correlationId, String json)
            throws IOException, InterruptedException {
        return post(key, correlationId, json, false);
    }

    private HttpResponse<String> post(String key, String correlationId, String json, boolean includeTraceContext)
            throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri("/api/payments"))
                .header("Content-Type", "application/json")
                .header("Authorization", testAuthorizationHeader());
        if (key != null) {
            request.header("Idempotency-Key", key);
        }
        if (correlationId != null) {
            request.header("X-Correlation-ID", correlationId);
        }
        if (includeTraceContext) {
            request.header("traceparent", "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01");
        }
        return HTTP_CLIENT.send(
                request.POST(HttpRequest.BodyPublishers.ofString(json)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(String path, String correlationId)
            throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri(path));
        request.header("Authorization", testAuthorizationHeader());
        if (correlationId != null) {
            request.header("X-Correlation-ID", correlationId);
        }
        return HTTP_CLIENT.send(request.GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> awaitGateAndCreate(
            CountDownLatch ready,
            CountDownLatch start,
            String key) throws IOException, InterruptedException {
        ready.countDown();
        if (!start.await(5, TimeUnit.SECONDS)) {
            throw new IllegalStateException("Concurrent test did not release its start gate");
        }
        return createPayment(key, "150.00", null);
    }

    private URI uri(String path) {
        return URI.create("http://localhost:" + port + path);
    }

    private String testAuthorizationHeader() {
        String credentials = TEST_API_USERNAME + ":" + TEST_API_PASSWORD;
        return "Basic " + Base64.getEncoder().encodeToString(credentials.getBytes(StandardCharsets.UTF_8));
    }

    private String capture(Pattern pattern, String body) {
        Matcher matcher = pattern.matcher(body);
        assertTrue(matcher.find(), "Response did not contain the expected value");
        return matcher.group(1);
    }
}
