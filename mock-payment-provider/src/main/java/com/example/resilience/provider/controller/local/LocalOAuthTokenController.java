package com.example.resilience.provider.controller.local;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.UUID;

@Profile("local")
@RestController
public class LocalOAuthTokenController {

    private final String expectedClientId;
    private final String expectedClientSecret;

    public LocalOAuthTokenController(
            @Value("${mock-provider.oauth.client-id:payment-service}") String expectedClientId,
            @Value("${MOCK_OAUTH_CLIENT_SECRET:}") String expectedClientSecret) {
        this.expectedClientId = expectedClientId;
        this.expectedClientSecret = expectedClientSecret;
    }

    @PostMapping(path = "/oauth/token", consumes = "application/x-www-form-urlencoded")
    public ResponseEntity<?> token(
            @RequestParam("grant_type") String grantType,
            @RequestParam("client_id") String clientId,
            @RequestParam("client_secret") String clientSecret) {
        if (!"client_credentials".equals(grantType)) {
            return ResponseEntity.badRequest().body(
                    ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, "Unsupported grant type"));
        }
        if (!StringUtils.hasText(expectedClientSecret)) {
            throw new ResponseStatusException(
                    HttpStatus.SERVICE_UNAVAILABLE, "Local OAuth client secret is not configured");
        }
        if (!expectedClientId.equals(clientId) || !expectedClientSecret.equals(clientSecret)) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(
                    ProblemDetail.forStatusAndDetail(HttpStatus.UNAUTHORIZED, "Invalid client credentials"));
        }
        return ResponseEntity.ok(new TokenResponse(
                "local-" + UUID.randomUUID(),
                "Bearer",
                300));
    }

    private record TokenResponse(String access_token, String token_type, int expires_in) {
    }
}
