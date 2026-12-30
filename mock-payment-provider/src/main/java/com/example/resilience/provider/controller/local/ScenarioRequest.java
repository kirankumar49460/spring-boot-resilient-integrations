package com.example.resilience.provider.controller.local;

import com.example.resilience.provider.domain.ProviderScenario;
import jakarta.validation.constraints.NotNull;

public record ScenarioRequest(@NotNull ProviderScenario scenario) {
}
