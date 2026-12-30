package com.example.resilience.payment.integration;

import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Optional;

public final class RetryAfterPolicy {

    private RetryAfterPolicy() {
    }

    public static Optional<Duration> parse(String value, Instant now) {
        if (value == null || value.isBlank()) {
            return Optional.empty();
        }
        String header = value.trim();
        if (header.matches("[0-9]+")) {
            try {
                return Optional.of(Duration.ofSeconds(Long.parseLong(header)));
            } catch (NumberFormatException exception) {
                return Optional.empty();
            }
        }
        try {
            Instant retryAt = ZonedDateTime.parse(header, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
            Duration delay = Duration.between(now, retryAt);
            return Optional.of(delay.isNegative() ? Duration.ZERO : delay);
        } catch (DateTimeParseException | ArithmeticException exception) {
            return Optional.empty();
        }
    }

    public static boolean isSafeToForward(String value, Instant now, Duration maximumDelay) {
        return parse(value, now)
                .filter(delay -> delay.compareTo(maximumDelay) <= 0)
                .isPresent();
    }
}
