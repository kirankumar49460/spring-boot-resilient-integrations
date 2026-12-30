package com.example.resilience.payment.domain;

public class InvalidCurrencyException extends RuntimeException {

    public InvalidCurrencyException() {
        super("Currency must be a supported ISO 4217 code");
    }
}
