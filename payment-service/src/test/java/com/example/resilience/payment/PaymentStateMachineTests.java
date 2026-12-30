package com.example.resilience.payment;

import com.example.resilience.payment.domain.PaymentStateMachine;
import com.example.resilience.payment.domain.PaymentStatus;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PaymentStateMachineTests {

    @Test
    void permitsDocumentedPaymentTransitions() {
        assertTrue(PaymentStateMachine.canTransition(PaymentStatus.CREATED, PaymentStatus.PROCESSING));
        assertTrue(PaymentStateMachine.canTransition(PaymentStatus.PROCESSING, PaymentStatus.SUCCESS));
        assertTrue(PaymentStateMachine.canTransition(PaymentStatus.PROCESSING, PaymentStatus.FAILED));
        assertTrue(PaymentStateMachine.canTransition(PaymentStatus.PROCESSING, PaymentStatus.UNKNOWN));
        assertTrue(PaymentStateMachine.canTransition(PaymentStatus.UNKNOWN, PaymentStatus.SUCCESS));
        assertTrue(PaymentStateMachine.canTransition(PaymentStatus.UNKNOWN, PaymentStatus.FAILED));
    }

    @Test
    void rejectsUndocumentedPaymentTransitions() {
        assertFalse(PaymentStateMachine.canTransition(PaymentStatus.CREATED, PaymentStatus.SUCCESS));
        assertFalse(PaymentStateMachine.canTransition(PaymentStatus.SUCCESS, PaymentStatus.FAILED));
        assertFalse(PaymentStateMachine.canTransition(PaymentStatus.UNKNOWN, PaymentStatus.PROCESSING));
        assertThrows(IllegalStateException.class,
                () -> PaymentStateMachine.requireTransition(PaymentStatus.CREATED, PaymentStatus.SUCCESS));
    }
}
