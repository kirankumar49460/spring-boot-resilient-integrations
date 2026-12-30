package com.example.resilience.payment.application;

import java.time.Duration;

public record PaymentOperationDeadline(long deadlineNanos) {

    public static PaymentOperationDeadline after(Duration budget) {
        return new PaymentOperationDeadline(System.nanoTime() + budget.toNanos());
    }

    public Duration remaining() {
        return Duration.ofNanos(Math.max(0, deadlineNanos - System.nanoTime()));
    }

    public boolean isExpired() {
        return deadlineNanos - System.nanoTime() <= 0;
    }
}
