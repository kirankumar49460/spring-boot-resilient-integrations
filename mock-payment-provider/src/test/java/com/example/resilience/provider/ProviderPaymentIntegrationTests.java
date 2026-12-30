package com.example.resilience.provider;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("local")
class ProviderPaymentIntegrationTests {

    @Container
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:18-alpine");

    private static final Pattern TRANSACTION_ID_PATTERN =
            Pattern.compile("\"providerTransactionId\":\"([^\"]+)\"");

    private static final HttpClient HTTP_CLIENT = HttpClient.newHttpClient();

    @LocalServerPort
    private int port;

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("mock-provider.oauth.client-id", () -> "integration-client");
        registry.add("MOCK_OAUTH_CLIENT_SECRET", () -> "test-only-secret");
    }

    @BeforeEach
    void resetScenario() throws IOException, InterruptedException {
        changeScenario("SUCCESS");
    }

    @Test
    void matchingIdempotencyKeyReplaysStoredProviderPayment() throws Exception {
        String key = UUID.randomUUID().toString();
        String reference = "ref-" + UUID.randomUUID();

        HttpResponse<String> first = createPayment(key, reference, "150.00");
        HttpResponse<String> replay = createPayment(key, reference, "150.00");

        assertEquals(201, first.statusCode());
        assertEquals(200, replay.statusCode());
        assertEquals(transactionId(first.body()), transactionId(replay.body()));

        HttpResponse<String> lookup = get("/provider/payments/" + reference);
        assertEquals(200, lookup.statusCode());
        assertTrue(lookup.body().contains(reference));
        assertTrue(lookup.body().contains(transactionId(first.body())));
    }

    @Test
    void paymentLookupIsScopedToTheMerchant() throws Exception {
        String reference = "ref-" + UUID.randomUUID();
        assertEquals(201, createPayment(UUID.randomUUID().toString(), reference, "150.00").statusCode());

        assertEquals(200, get("/provider/payments/" + reference).statusCode());
        assertEquals(404, get("/provider/payments/" + reference, "another-merchant").statusCode());
    }

    @Test
    void idempotencyKeyCannotBeReusedWithDifferentPayload() throws Exception {
        String key = UUID.randomUUID().toString();
        String reference = "ref-" + UUID.randomUUID();
        assertEquals(201, createPayment(key, reference, "150.00").statusCode());

        HttpResponse<String> conflictingRequest = createPayment(key, reference, "151.00");

        assertEquals(409, conflictingRequest.statusCode());
        assertTrue(conflictingRequest.body().contains("different request"));
    }

    @Test
    void concurrentRequestsWithSameIdempotencyKeyResolveToOneStoredPayment() throws Exception {
        String key = UUID.randomUUID().toString();
        String reference = "ref-" + UUID.randomUUID();
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);

        try {
            Future<HttpResponse<String>> first = executor.submit(
                    () -> awaitGateAndCreate(ready, start, key, reference));
            Future<HttpResponse<String>> second = executor.submit(
                    () -> awaitGateAndCreate(ready, start, key, reference));
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();

            HttpResponse<String> firstResponse = first.get(10, TimeUnit.SECONDS);
            HttpResponse<String> secondResponse = second.get(10, TimeUnit.SECONDS);

            assertTrue(firstResponse.statusCode() == 200 || firstResponse.statusCode() == 201);
            assertTrue(secondResponse.statusCode() == 200 || secondResponse.statusCode() == 201);
            assertEquals(transactionId(firstResponse.body()), transactionId(secondResponse.body()));
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void transientFailuresDoNotPersistAndCanBeRetriedWithTheSameKey() throws Exception {
        String key = UUID.randomUUID().toString();
        String reference = "ref-" + UUID.randomUUID();
        changeScenario("TEMPORARY_FAILURE");

        HttpResponse<String> unavailable = createPayment(key, reference, "150.00");
        assertEquals(503, unavailable.statusCode());
        assertEquals(404, get("/provider/payments/" + reference).statusCode());

        changeScenario("SUCCESS");
        HttpResponse<String> recovered = createPayment(key, reference, "150.00");
        assertEquals(201, recovered.statusCode());
        assertEquals(200, get("/provider/payments/" + reference).statusCode());
    }

    @Test
    void permanentFailureIsStoredAndReplayed() throws Exception {
        String key = UUID.randomUUID().toString();
        String reference = "ref-" + UUID.randomUUID();
        changeScenario("PERMANENT_FAILURE");

        HttpResponse<String> first = createPayment(key, reference, "150.00");
        changeScenario("SUCCESS");
        HttpResponse<String> replay = createPayment(key, reference, "150.00");

        assertEquals(422, first.statusCode());
        assertEquals(422, replay.statusCode());
        assertEquals(transactionId(first.body()), transactionId(replay.body()));
        assertTrue(replay.body().contains("\"status\":\"FAILED\""));
    }

    @Test
    void rateLimitIncludesRetryAfterAndAuthorizationFailureIsNotPersisted() throws Exception {
        String rateLimitedReference = "ref-" + UUID.randomUUID();
        changeScenario("RATE_LIMITED");

        HttpResponse<String> rateLimited = createPayment(
                UUID.randomUUID().toString(), rateLimitedReference, "150.00");
        assertEquals(429, rateLimited.statusCode());
        assertEquals("1", rateLimited.headers().firstValue("Retry-After").orElse(null));

        String unauthorizedReference = "ref-" + UUID.randomUUID();
        changeScenario("UNAUTHORIZED");
        HttpResponse<String> unauthorized = createPayment(
                UUID.randomUUID().toString(), unauthorizedReference, "150.00");
        assertEquals(401, unauthorized.statusCode());
        assertEquals(404, get("/provider/payments/" + unauthorizedReference).statusCode());
    }

    @Test
    void connectionFailureIsNotPersisted() throws Exception {
        String reference = "ref-" + UUID.randomUUID();
        changeScenario("CONNECTION_FAILURE");

        HttpResponse<String> unavailable = createPayment(
                UUID.randomUUID().toString(), reference, "150.00");

        assertEquals(502, unavailable.statusCode());
        assertEquals(404, get("/provider/payments/" + reference).statusCode());
    }

    @Test
    void localOAuthTokenFixtureAcceptsConfiguredClientCredentials() throws Exception {
        String form = "grant_type=client_credentials&client_id="
                + URLEncoder.encode("integration-client", StandardCharsets.UTF_8)
                + "&client_secret=" + URLEncoder.encode("test-only-secret", StandardCharsets.UTF_8);
        HttpRequest validRequest = HttpRequest.newBuilder(uri("/oauth/token"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form))
                .build();
        HttpResponse<String> validResponse = HTTP_CLIENT.send(
                validRequest, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, validResponse.statusCode());
        assertTrue(validResponse.body().contains("\"token_type\":\"Bearer\""));
        assertTrue(validResponse.body().contains("\"expires_in\":300"));

        HttpRequest invalidRequest = HttpRequest.newBuilder(uri("/oauth/token"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form.replace(
                        "test-only-secret", "incorrect-secret")))
                .build();
        HttpResponse<String> invalidResponse = HTTP_CLIENT.send(
                invalidRequest, HttpResponse.BodyHandlers.ofString());
        assertEquals(401, invalidResponse.statusCode());
    }

    @Test
    void slowResponseScenarioReturnsThePersistedResult() throws Exception {
        changeScenario("SLOW_RESPONSE");

        HttpResponse<String> response = createPayment(
                UUID.randomUUID().toString(), "ref-" + UUID.randomUUID(), "150.00");

        assertEquals(201, response.statusCode());
        assertTrue(response.body().contains("\"status\":\"SUCCESS\""));
    }

    @Test
    void lostResponseCanBeRecoveredByRepeatingTheSameRequest() throws Exception {
        String key = UUID.randomUUID().toString();
        String reference = "ref-" + UUID.randomUUID();
        changeScenario("SUCCESS_WITH_LOST_RESPONSE");

        boolean responseWasLost;
        try {
            HttpResponse<String> first = createPayment(key, reference, "150.00");
            responseWasLost = first.body().isBlank();
        } catch (IOException expectedWhenConnectionClosesBeforeBody) {
            responseWasLost = true;
        }

        assertTrue(responseWasLost);
        changeScenario("SUCCESS");
        HttpResponse<String> recovered = createPayment(key, reference, "150.00");
        assertTrue(recovered.statusCode() == 200 || recovered.statusCode() == 201);
        assertTrue(recovered.body().contains("\"status\":\"SUCCESS\""));
        assertFalse(recovered.body().isBlank());
    }

    private HttpResponse<String> createPayment(String key, String reference, String amount)
            throws IOException, InterruptedException {
        String json = """
                {
                  "transactionReference": "%s",
                  "orderId": "order-%s",
                  "amount": %s,
                  "currency": "USD"
                }
                """.formatted(reference, reference, amount);
        HttpRequest request = HttpRequest.newBuilder(uri("/provider/payments"))
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", key)
                .header("X-Merchant-Id", "integration-test-merchant")
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build();
        return HTTP_CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> awaitGateAndCreate(
            CountDownLatch ready,
            CountDownLatch start,
            String key,
            String reference) throws IOException, InterruptedException {
        ready.countDown();
        if (!start.await(5, TimeUnit.SECONDS)) {
            throw new IllegalStateException("Concurrent test did not release its start gate");
        }
        return createPayment(key, reference, "150.00");
    }

    private HttpResponse<String> get(String path) throws IOException, InterruptedException {
        return get(path, "integration-test-merchant");
    }

    private HttpResponse<String> get(String path, String merchantId) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(uri(path))
                .header("X-Merchant-Id", merchantId)
                .GET()
                .build();
        return HTTP_CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private void changeScenario(String scenario) throws IOException, InterruptedException {
        String json = "{\"scenario\":\"" + scenario + "\"}";
        HttpRequest request = HttpRequest.newBuilder(uri("/provider/admin/scenario"))
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(json))
                .build();
        HttpResponse<String> response = HTTP_CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
    }

    private URI uri(String path) {
        return URI.create("http://localhost:" + port + path);
    }

    private String transactionId(String body) {
        Matcher matcher = TRANSACTION_ID_PATTERN.matcher(body);
        assertTrue(matcher.find(), "Provider response must include a transaction identifier");
        return matcher.group(1);
    }
}
