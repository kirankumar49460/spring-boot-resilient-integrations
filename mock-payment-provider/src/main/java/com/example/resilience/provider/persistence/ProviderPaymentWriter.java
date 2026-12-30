package com.example.resilience.provider.persistence;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ProviderPaymentWriter {

    private final ProviderPaymentRepository repository;

    public ProviderPaymentWriter(ProviderPaymentRepository repository) {
        this.repository = repository;
    }

    @Transactional
    public ProviderPaymentEntity persist(ProviderPaymentEntity payment) {
        return repository.saveAndFlush(payment);
    }
}
