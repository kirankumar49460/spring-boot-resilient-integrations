package com.example.resilience.provider.application;

import com.example.resilience.provider.dto.CreateProviderPaymentRequest;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Collectors;

@Component
public class ProviderRequestFingerprinter {

    public String fingerprint(String merchantId, CreateProviderPaymentRequest request) {
        String canonicalRequest = List.of(
                merchantId,
                request.transactionReference(),
                request.orderId(),
                request.amount().stripTrailingZeros().toPlainString(),
                request.currency()).stream()
                .map(value -> value.length() + ":" + value)
                .collect(Collectors.joining());
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(canonicalRequest.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }
}
