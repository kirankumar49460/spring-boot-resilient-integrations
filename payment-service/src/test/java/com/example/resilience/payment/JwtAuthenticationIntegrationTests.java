package com.example.resilience.payment;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.annotation.DirtiesContext;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.Date;
import java.util.List;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.junit.jupiter.api.Assertions.assertEquals;

@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class JwtAuthenticationIntegrationTests {

    @Container
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:18-alpine");
    private static final WireMockServer issuer = new WireMockServer(options().dynamicPort());
    private static final RSAKey signingKey = generateKey();
    private static final RSAKey otherKey = generateKey();
    private static final String AUDIENCE = "payment-api";
    private static final HttpClient CLIENT = HttpClient.newHttpClient();

    static {
        issuer.start();
        issuer.stubFor(get(urlEqualTo("/.well-known/openid-configuration"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody("{\"issuer\":\"" + issuer.baseUrl()
                                + "\",\"jwks_uri\":\"" + issuer.baseUrl() + "/jwks\"}")));
        issuer.stubFor(get(urlEqualTo("/jwks"))
                .willReturn(aResponse().withHeader("Content-Type", "application/json")
                        .withBody(new JWKSet(signingKey.toPublicJWK()).toString())));
    }

    @LocalServerPort
    int port;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        registry.add("PAYMENT_JWT_ISSUER_URI", issuer::baseUrl);
        registry.add("PAYMENT_JWT_AUDIENCE", () -> AUDIENCE);
        registry.add("payment.reconciliation.poll-initial-delay", () -> "1d");
        registry.add("spring.security.oauth2.client.registration.payment-provider.client-secret", () -> "test-only");
    }

    @AfterAll
    static void stopIssuer() {
        issuer.stop();
    }

    @Test
    void acceptsValidSignedTokenAndEnforcesScope() throws Exception {
        assertEquals(404, request(token(claims(), signingKey)));
        assertEquals(403, request(token(claims().claim("scope", "payments.write"), signingKey)));
    }

    @Test
    void rejectsWrongOrMissingAudienceAndInvalidSignature() throws Exception {
        assertEquals(401, request(token(claims().audience("other-api"), signingKey)));
        assertEquals(401, request(token(claims().audience(List.of()), signingKey)));
        assertEquals(401, request(token(claims(), otherKey)));
    }

    @Test
    void rejectsWrongIssuerExpiredNotYetValidAndMissingExpiry() throws Exception {
        assertEquals(401, request(token(claims().issuer("https://wrong.example"), signingKey)));
        assertEquals(401, request(token(claims().expirationTime(Date.from(Instant.now().minusSeconds(120))), signingKey)));
        assertEquals(401, request(token(claims().notBeforeTime(Date.from(Instant.now().plusSeconds(120))), signingKey)));
        assertEquals(401, request(token(claims().expirationTime(null), signingKey)));
        assertEquals(401, request(null));
    }

    private static JWTClaimsSet.Builder claims() {
        return new JWTClaimsSet.Builder()
                .issuer(issuer.baseUrl())
                .subject("test-client")
                .audience(AUDIENCE)
                .expirationTime(Date.from(Instant.now().plusSeconds(300)))
                .notBeforeTime(Date.from(Instant.now().minusSeconds(1)))
                .claim("scope", "payments.read");
    }

    private static String token(JWTClaimsSet.Builder claims, RSAKey key) throws Exception {
        SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256)
                .keyID(signingKey.getKeyID()).build(), claims.build());
        jwt.sign(new RSASSASigner(key));
        return jwt.serialize();
    }

    private int request(String token) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(
                URI.create("http://localhost:" + port + "/api/payments/not-found"));
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        return CLIENT.send(request.GET().build(), HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    private static RSAKey generateKey() {
        try {
            return new RSAKeyGenerator(2048).keyID("test-key").generate();
        } catch (Exception exception) {
            throw new IllegalStateException("Could not create test signing key", exception);
        }
    }
}
