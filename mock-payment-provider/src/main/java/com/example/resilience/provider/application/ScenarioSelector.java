package com.example.resilience.provider.application;

import com.example.resilience.provider.domain.ProviderScenario;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicReference;

@Component
public class ScenarioSelector {

    private final AtomicReference<ProviderScenario> scenario;

    public ScenarioSelector(@Value("${mock-provider.scenario:SUCCESS}") ProviderScenario initialScenario) {
        this.scenario = new AtomicReference<>(initialScenario);
    }

    public ProviderScenario current() {
        return scenario.get();
    }

    public ProviderScenario changeTo(ProviderScenario nextScenario) {
        return scenario.getAndSet(nextScenario);
    }
}
