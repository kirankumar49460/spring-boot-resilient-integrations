package com.example.resilience.payment.domain;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

public final class PaymentStateMachine {

    private static final Map<PaymentStatus, Set<PaymentStatus>> ALLOWED_TRANSITIONS = transitions();

    private PaymentStateMachine() {
    }

    public static boolean canTransition(PaymentStatus from, PaymentStatus to) {
        return ALLOWED_TRANSITIONS.getOrDefault(from, Set.of()).contains(to);
    }

    public static void requireTransition(PaymentStatus from, PaymentStatus to) {
        if (!canTransition(from, to)) {
            throw new IllegalStateException("Payment state cannot transition from " + from + " to " + to);
        }
    }

    private static Map<PaymentStatus, Set<PaymentStatus>> transitions() {
        EnumMap<PaymentStatus, Set<PaymentStatus>> transitions = new EnumMap<>(PaymentStatus.class);
        transitions.put(PaymentStatus.CREATED, EnumSet.of(PaymentStatus.PROCESSING));
        transitions.put(PaymentStatus.PROCESSING,
                EnumSet.of(PaymentStatus.CREATED, PaymentStatus.SUCCESS, PaymentStatus.FAILED, PaymentStatus.UNKNOWN));
        transitions.put(PaymentStatus.UNKNOWN, EnumSet.of(PaymentStatus.SUCCESS, PaymentStatus.FAILED));
        return Map.copyOf(transitions);
    }
}
