package com.example.resilience.payment;

import com.example.resilience.payment.application.PaymentApplicationService;
import com.example.resilience.payment.application.PaymentRegistration;
import com.example.resilience.payment.application.PaymentReconciliationService;
import com.example.resilience.payment.application.PaymentRegistration;
import com.example.resilience.payment.dto.CreatePaymentRequest;
import com.example.resilience.payment.persistence.PaymentEntity;
import com.example.resilience.payment.persistence.PaymentPersistenceWriter;
import com.example.resilience.payment.persistence.PaymentRepository;
import com.example.resilience.payment.persistence.ReconciliationPersistenceWriter;
import com.github.tomakehurst.wiremock.WireMockServer;
import org.springframework.dao.DataIntegrityViolationException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Testcontainers(disabledWithoutDocker = true)
class PaymentRecoveryRestartIntegrationTests {

    @Container
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:18-alpine");

    private static final WireMockServer provider = new WireMockServer(options().dynamicPort());

    @BeforeAll
    static void startProvider() {
        provider.start();
        provider.stubFor(post(urlEqualTo("/oauth/token"))
                .withRequestBody(containing("grant_type=client_credentials"))
                .willReturn(aResponse()
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "access_token": "restart-test-token",
                                  "token_type": "Bearer",
                                  "expires_in": 300
                                }
                                """)));
    }

    @AfterAll
    static void stopProvider() {
        provider.stop();
    }

    @Test
    void restartedApplicationRecoversAndReconcilesPaymentFromPostgres() {
        String scope = "restart-test-client";
        PaymentEntity payment;
        try (ConfigurableApplicationContext firstProcess = startApplication()) {
            PaymentApplicationService application = firstProcess.getBean(PaymentApplicationService.class);
            payment = application.register(
                    scope,
                    UUID.randomUUID().toString(),
                    new CreatePaymentRequest(
                            "ORDER-" + UUID.randomUUID(), new BigDecimal("150.00"), "USD"))
                    .payment();
            assertTrue(firstProcess.getBean(PaymentPersistenceWriter.class)
                    .tryStartProcessing(payment.getPaymentId()));

            firstProcess.getBean(JdbcTemplate.class).update("""
                    UPDATE payment_service.payments
                    SET updated_at = ?
                    WHERE id = ?
                    """, Timestamp.from(Instant.now().minus(Duration.ofMinutes(1))), payment.getId());
        }

        provider.stubFor(get(urlEqualTo("/provider/payments/" + payment.getTransactionReference()))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Content-Type", "application/json")
                        .withBody("""
                                {
                                  "transactionReference": "%s",
                                  "providerTransactionId": "TXN-after-restart",
                                  "status": "SUCCESS",
                                  "failureCode": null
                                }
                                """.formatted(payment.getTransactionReference()))));

        try (ConfigurableApplicationContext restartedProcess = startApplication()) {
            JdbcTemplate jdbcTemplate = restartedProcess.getBean(JdbcTemplate.class);
            PaymentRepository payments = restartedProcess.getBean(PaymentRepository.class);
            PaymentReconciliationService reconciliation =
                    restartedProcess.getBean(PaymentReconciliationService.class);

            reconciliation.runOnce();
            PaymentEntity recovered = payments.findByPaymentId(payment.getPaymentId()).orElseThrow();
            assertEquals("UNKNOWN", recovered.getStatus().name());
            assertEquals(1, jdbcTemplate.queryForObject("""
                    SELECT COUNT(*)
                    FROM payment_service.reconciliation_attempts
                    WHERE payment_id = ? AND status = 'PENDING'
                    """, Integer.class, payment.getId()));

            reconciliation.runOnce();

            PaymentEntity resolved = payments.findByPaymentId(payment.getPaymentId()).orElseThrow();
            assertEquals("SUCCESS", resolved.getStatus().name());
            assertEquals("TXN-after-restart", resolved.getProviderTransactionId());
            assertEquals(List.of("CREATED", "PROCESSING", "UNKNOWN", "SUCCESS"),
                    jdbcTemplate.queryForList("""
                            SELECT to_status
                            FROM payment_service.payment_state_history
                            WHERE payment_id = ?
                            ORDER BY changed_at, id
                            """, String.class, payment.getId()));
            assertEquals(1, jdbcTemplate.queryForObject("""
                    SELECT COUNT(*)
                    FROM payment_service.payment_state_history
                    WHERE payment_id = ? AND reason = 'STALE_PROCESSING_RECOVERED'
                    """, Integer.class, payment.getId()));
            assertEquals(1, jdbcTemplate.queryForObject("""
                    SELECT COUNT(*)
                    FROM payment_service.reconciliation_attempts
                    WHERE payment_id = ? AND status = 'COMPLETED'
                    """, Integer.class, payment.getId()));
        }
    }

    @Test
    void concurrentRecoveryWorkersCreateOnlyOneTransitionAndAttempt() throws Exception {
        try (ConfigurableApplicationContext application = startApplication()) {
            PaymentRegistration registration = registerProcessingPayment(application);
            PaymentEntity payment = registration.payment();
            ReconciliationPersistenceWriter recovery =
                    application.getBean(ReconciliationPersistenceWriter.class);

            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch start = new CountDownLatch(1);
            try (ExecutorService workers = Executors.newFixedThreadPool(2)) {
                Future<Integer> first = workers.submit(() -> recoverWhenStarted(recovery, ready, start));
                Future<Integer> second = workers.submit(() -> recoverWhenStarted(recovery, ready, start));
                assertTrue(ready.await(5, TimeUnit.SECONDS));
                start.countDown();
                assertEquals(1, first.get(10, TimeUnit.SECONDS) + second.get(10, TimeUnit.SECONDS));
            }

            JdbcTemplate jdbc = application.getBean(JdbcTemplate.class);
            PaymentEntity recovered = application.getBean(PaymentRepository.class)
                    .findByPaymentId(payment.getPaymentId()).orElseThrow();
            assertEquals("UNKNOWN", recovered.getStatus().name());
            assertEquals(3, countHistory(jdbc, payment.getId()));
            assertEquals(1, countAttempts(jdbc, payment.getId()));
            jdbc.update("DELETE FROM payment_service.reconciliation_attempts WHERE payment_id = ?",
                    payment.getId());
        }
    }

    @Test
    void reconciliationInsertFailureRollsBackRecoveryAndRetrySucceeds() {
        try (ConfigurableApplicationContext application = startApplication()) {
            PaymentRegistration registration = registerProcessingPayment(application);
            PaymentEntity payment = registration.payment();
            JdbcTemplate jdbc = application.getBean(JdbcTemplate.class);
            ReconciliationPersistenceWriter recovery =
                    application.getBean(ReconciliationPersistenceWriter.class);
            String constraintName = "chk_recovery_insert_failure_" + payment.getId().toString().replace("-", "");

            jdbc.execute("""
                    ALTER TABLE payment_service.reconciliation_attempts
                    ADD CONSTRAINT %s CHECK (payment_id <> '%s')
                    """.formatted(constraintName, payment.getId()));
            try {
                assertThrows(DataIntegrityViolationException.class,
                        () -> recovery.recoverStaleProcessingPayments(Instant.now().plusSeconds(1), 10));
            } finally {
                jdbc.execute("ALTER TABLE payment_service.reconciliation_attempts DROP CONSTRAINT "
                        + constraintName);
            }

            assertEquals("PROCESSING", application.getBean(PaymentRepository.class)
                    .findByPaymentId(payment.getPaymentId()).orElseThrow().getStatus().name());
            assertEquals(2, countHistory(jdbc, payment.getId()));
            assertEquals(0, countAttempts(jdbc, payment.getId()));

            assertEquals(1, recovery.recoverStaleProcessingPayments(Instant.now().plusSeconds(1), 10));
            assertEquals("UNKNOWN", application.getBean(PaymentRepository.class)
                    .findByPaymentId(payment.getPaymentId()).orElseThrow().getStatus().name());
            assertEquals(3, countHistory(jdbc, payment.getId()));
            assertEquals(1, countAttempts(jdbc, payment.getId()));
            jdbc.update("DELETE FROM payment_service.reconciliation_attempts WHERE payment_id = ?",
                    payment.getId());
        }
    }

    private PaymentRegistration registerProcessingPayment(ConfigurableApplicationContext application) {
        PaymentRegistration registration = application.getBean(PaymentApplicationService.class).register(
                "recovery-test-client",
                UUID.randomUUID().toString(),
                new CreatePaymentRequest(
                        "ORDER-" + UUID.randomUUID(), new BigDecimal("150.00"), "USD"));
        assertTrue(application.getBean(PaymentPersistenceWriter.class)
                .tryStartProcessing(registration.payment().getPaymentId()));
        application.getBean(JdbcTemplate.class).update("""
                UPDATE payment_service.payments
                SET updated_at = ?
                WHERE id = ?
                """, Timestamp.from(Instant.now().minus(Duration.ofMinutes(1))),
                registration.payment().getId());
        return registration;
    }

    private int recoverWhenStarted(
            ReconciliationPersistenceWriter recovery,
            CountDownLatch ready,
            CountDownLatch start) throws InterruptedException {
        ready.countDown();
        if (!start.await(5, TimeUnit.SECONDS)) {
            throw new IllegalStateException("Timed out waiting to start concurrent recovery");
        }
        return recovery.recoverStaleProcessingPayments(Instant.now().plusSeconds(1), 10);
    }

    private int countHistory(JdbcTemplate jdbc, UUID paymentId) {
        return jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM payment_service.payment_state_history
                WHERE payment_id = ?
                """, Integer.class, paymentId);
    }

    private int countAttempts(JdbcTemplate jdbc, UUID paymentId) {
        return jdbc.queryForObject("""
                SELECT COUNT(*)
                FROM payment_service.reconciliation_attempts
                WHERE payment_id = ?
                """, Integer.class, paymentId);
    }

    private ConfigurableApplicationContext startApplication() {
        Map<String, Object> properties = Map.ofEntries(
                Map.entry("spring.datasource.url", postgres.getJdbcUrl()),
                Map.entry("spring.datasource.username", postgres.getUsername()),
                Map.entry("spring.datasource.password", postgres.getPassword()),
                Map.entry("spring.main.banner-mode", "off"),
                Map.entry("server.port", "0"),
                Map.entry("payment.security.local.username", "restart-test-user"),
                Map.entry("payment.security.local.password", "restart-test-password"),
                Map.entry("payment.provider.base-url", "http://localhost:" + provider.port()),
                Map.entry("spring.security.oauth2.client.provider.mock-payment-provider.token-uri",
                        "http://localhost:" + provider.port() + "/oauth/token"),
                Map.entry("spring.security.oauth2.client.registration.payment-provider.client-secret", "test-secret"),
                Map.entry("payment.reconciliation.poll-interval", "1d"),
                Map.entry("payment.reconciliation.poll-initial-delay", "1d"),
                Map.entry("payment.reconciliation.initial-delay", "0s"));
        return new SpringApplicationBuilder(PaymentServiceApplication.class)
                .profiles("local")
                .web(WebApplicationType.SERVLET)
                .run(properties.entrySet().stream()
                        .map(entry -> "--" + entry.getKey() + "=" + entry.getValue())
                        .toArray(String[]::new));
    }
}
