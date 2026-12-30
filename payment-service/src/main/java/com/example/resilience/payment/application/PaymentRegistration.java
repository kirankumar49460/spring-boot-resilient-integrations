package com.example.resilience.payment.application;

import com.example.resilience.payment.persistence.PaymentEntity;

public record PaymentRegistration(PaymentEntity payment, boolean replayed) {
}
