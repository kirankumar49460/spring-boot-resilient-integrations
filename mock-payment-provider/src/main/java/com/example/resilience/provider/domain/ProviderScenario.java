package com.example.resilience.provider.domain;

public enum ProviderScenario {
    SUCCESS,
    SLOW_RESPONSE,
    TEMPORARY_FAILURE,
    PERMANENT_FAILURE,
    CONNECTION_FAILURE,
    SUCCESS_WITH_LOST_RESPONSE,
    RATE_LIMITED,
    UNAUTHORIZED
}
