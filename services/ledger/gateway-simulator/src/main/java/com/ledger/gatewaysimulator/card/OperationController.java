package com.ledger.gatewaysimulator.card;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** What became of a keyed operation, for a caller that did not get an answer. Internal connector only. */
@RestController
@RequestMapping("/v1/operations/by-key/{key}")
@ConditionalOnProperty(name = "sim.card.enabled", havingValue = "true", matchIfMissing = true)
class OperationController {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    record OperationView(String key, String status, int httpStatus, JsonNode response) {
    }

    private final OperationStore operations;

    OperationController(OperationStore operations) {
        this.operations = operations;
    }

    @GetMapping
    OperationView find(@PathVariable("key") String key) {
        return operations.lookup(OperationKey.parse(key))
                .map(OperationController::view)
                .orElseThrow(() -> new CardApiException(404, "NOT_FOUND", "No operation with this key"));
    }

    @PostMapping("/resolve")
    OperationView resolve(@PathVariable("key") String key) {
        return view(operations.resolve(OperationKey.parse(key)));
    }

    private static OperationView view(OperationStore.Result result) {
        return new OperationView(result.key(), result.status(), result.httpStatus(),
                JSON.readTree(result.response()));
    }
}
