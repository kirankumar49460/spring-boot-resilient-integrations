package com.example.resilience.provider.controller.local;

import com.example.resilience.provider.application.ScenarioSelector;
import com.example.resilience.provider.domain.ProviderScenario;
import jakarta.validation.Valid;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@Profile("local")
@RestController
@RequestMapping("/provider/admin/scenario")
public class ScenarioController {

    private final ScenarioSelector selector;

    public ScenarioController(ScenarioSelector selector) {
        this.selector = selector;
    }

    @GetMapping
    public ScenarioRequest current() {
        return new ScenarioRequest(selector.current());
    }

    @PutMapping
    public ResponseEntity<ScenarioRequest> change(@Valid @RequestBody ScenarioRequest request) {
        selector.changeTo(request.scenario());
        return ResponseEntity.ok(new ScenarioRequest(selector.current()));
    }
}
