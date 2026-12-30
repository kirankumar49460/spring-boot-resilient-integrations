package com.example.resilience.payment.application;

import com.example.resilience.payment.dto.CreatePaymentRequest;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Collectors;

@Component
public class PaymentRequestFingerprinter {

    public String fingerprint(String clientScope, CreatePaymentRequest request) {
        String canonicalRequest = List.of(
                "CREATE_PAYMENT",
                clientScope,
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
