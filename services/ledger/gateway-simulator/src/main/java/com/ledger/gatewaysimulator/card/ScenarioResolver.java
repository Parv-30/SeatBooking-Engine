package com.ledger.gatewaysimulator.card;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Which failure scenario a call gets: the {@code X-Sim-Scenario} header (only when enabled), else
 * the test card's scenario for this operation, else the operation's setting, else success. This
 * class also performs the faults; {@link ChargeService} decides where around the operation they go.
 */
@Component
@ConditionalOnProperty(name = "sim.card.enabled", havingValue = "true", matchIfMissing = true)
class ScenarioResolver {

    /** {@code delayMs} is set for {@code SLOW} only. */
    record Injection(Scenario scenario, long delayMs) {

        boolean declines() {
            return scenario == Scenario.DECLINE || scenario == Scenario.INSUFFICIENT_FUNDS;
        }

        String declineCode() {
            return scenario == Scenario.DECLINE ? "DECLINED" : scenario.name();
        }
    }

    private static final Injection SUCCESS = new Injection(Scenario.SUCCESS, 0);
    private static final Pattern SLOW = Pattern.compile("SLOW:([0-9]{1,5})");

    private final boolean headerEnabled;
    private final long timeoutMs;
    private final Map<String, Injection> settings = new HashMap<>();

    ScenarioResolver(@Value("${sim.scenario-header.enabled:false}") boolean headerEnabled,
                     @Value("${sim.timeout-ms:10000}") long timeoutMs,
                     @Value("${sim.scenario.authorize:}") String authorize,
                     @Value("${sim.scenario.capture:}") String capture,
                     @Value("${sim.scenario.void:}") String voidCharge,
                     @Value("${sim.scenario.refund:}") String refund) {
        this.headerEnabled = headerEnabled;
        this.timeoutMs = timeoutMs;
        Map.of("authorize", authorize, "capture", capture, "void", voidCharge, "refund", refund)
                .forEach((operation, value) -> {
                    if (!value.isBlank()) {
                        settings.put(operation, parse(value).orElseThrow(() ->
                                new IllegalArgumentException("Unknown scenario in sim.scenario." + operation)));
                    }
                });
    }

    /**
     * @param header       the request's header value, or null
     * @param cardScenario {@code operation:SCENARIO} of the test card, or null
     */
    Injection resolve(String header, String cardScenario, String operation) {
        if (headerEnabled && header != null) {
            return parse(header).orElseThrow(() ->
                    new CardApiException(400, "INVALID_SCENARIO", "Unknown scenario"));
        }
        // To the card network, the provider's refund of a capture it could not void is a refund.
        String network = "void-refund".equals(operation) ? "refund" : operation;
        if (cardScenario != null && cardScenario.startsWith(network + ":")) {
            return parse(cardScenario.substring(network.length() + 1)).orElseThrow();
        }
        return settings.getOrDefault(network, SUCCESS);
    }

    /** Before the operation: nothing has happened yet and no row exists. */
    void beforeOperation(Injection injection) {
        switch (injection.scenario()) {
            case SLOW -> sleep(injection.delayMs());
            case TIMEOUT_NOT_APPLIED -> stall();
            case ERROR_500_NOT_APPLIED -> throw serverError();
            default -> {
            }
        }
    }

    /** After the commit of the call that performed the operation: only the answer is lost. */
    void afterOperation(Injection injection) {
        switch (injection.scenario()) {
            case TIMEOUT_APPLIED -> stall();
            case ERROR_500_APPLIED, UNKNOWN_THEN_SUCCESS -> throw serverError();
            default -> {
            }
        }
    }

    /** A caller that waits longer than the stall still learns nothing. */
    private void stall() {
        sleep(timeoutMs);
        throw new CardApiException(504, "SIM_TIMEOUT", "Simulated timeout: the outcome is unknown");
    }

    private static CardApiException serverError() {
        return new CardApiException(500, "SIM_ERROR", "Simulated error: the outcome is unknown");
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw serverError();
        }
    }

    private static Optional<Injection> parse(String value) {
        Matcher slow = SLOW.matcher(value);
        if (slow.matches()) {
            return Optional.of(new Injection(Scenario.SLOW, Long.parseLong(slow.group(1))));
        }
        return Arrays.stream(Scenario.values())
                .filter(scenario -> scenario != Scenario.SLOW && scenario.name().equals(value))
                .map(scenario -> new Injection(scenario, 0))
                .findFirst();
    }
}
