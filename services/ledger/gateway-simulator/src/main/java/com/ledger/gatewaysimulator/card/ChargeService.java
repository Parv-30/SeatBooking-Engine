package com.ledger.gatewaysimulator.card;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * Authorize, capture, void and refund. Every effect runs inside {@link OperationStore#once}, and
 * every change of a charge is a conditional update, so that operations with different keys on the
 * same charge are safe against each other too. A failure scenario's delay or error happens outside
 * that transaction: before it, or after its commit.
 */
@Service
@ConditionalOnProperty(name = "sim.card.enabled", havingValue = "true", matchIfMissing = true)
class ChargeService {

    private final JdbcTemplate jdbc;
    private final TokenService tokens;
    private final OperationStore operations;

    private final ScenarioResolver scenarios;

    ChargeService(JdbcTemplate jdbc, TokenService tokens, OperationStore operations, ScenarioResolver scenarios) {
        this.jdbc = jdbc;
        this.tokens = tokens;
        this.operations = operations;
        this.scenarios = scenarios;
    }

    OperationStore.Result authorize(OperationKey key, String token, long amountMinor, String currency,
                                    Instant captureBy, String scenarioHeader) {
        ScenarioResolver.Injection injection = scenarios.resolve(scenarioHeader,
                first("SELECT scenario FROM sim_card_token WHERE token = ?", token), key.operation());
        return injected(injection, key, amountMinor + " " + currency, () -> {
            TokenService.CardToken card;
            try {
                card = tokens.consume(token, key.value());
            } catch (InvalidTokenException e) {
                return OperationStore.Outcome.refused(422, "INVALID_TOKEN", e.getMessage());
            }
            UUID chargeId = UUID.randomUUID();
            String status = injection.declines() ? "DECLINED" : "AUTHORIZED";
            jdbc.update("INSERT INTO sim_charge (charge_id, object_id, amount_minor, currency, status, capture_by, "
                            + "scenario) VALUES (?, ?, ?, ?, ?, ?, ?)",
                    chargeId, key.objectId(), amountMinor, currency, status, captureBy.atOffset(ZoneOffset.UTC),
                    card.scenario());
            Map<String, Object> body = body(chargeId, "status", status);
            if (!injection.declines()) {
                return OperationStore.Outcome.succeeded(body);
            }
            body.put("declineCode", injection.declineCode());
            return OperationStore.Outcome.declined(body);
        });
    }

    OperationStore.Result capture(UUID chargeId, OperationKey key, String scenarioHeader) {
        requireOwnCharge(chargeId, key);
        ScenarioResolver.Injection injection = scenarioOf(chargeId, key, scenarioHeader);
        return injected(injection, key, chargeId.toString(), () -> {
            if (injection.declines()) {
                return declined(injection);
            }
            String status = lockedStatus(chargeId);
            int changed = jdbc.update("UPDATE sim_charge SET status = 'CAPTURED' "
                    + "WHERE charge_id = ? AND status = 'AUTHORIZED' AND now() <= capture_by", chargeId);
            if (changed == 1) {
                return OperationStore.Outcome.succeeded(body(chargeId, "status", "CAPTURED"));
            }
            return "AUTHORIZED".equals(status)
                    ? OperationStore.Outcome.refused(409, "CAPTURE_DEADLINE_PASSED", "The capture deadline has passed")
                    : OperationStore.Outcome.refused(409, "NOT_AUTHORIZED", "The charge is not authorized");
        });
    }

    /** Releases an authorization, or takes back a capture of which nothing was refunded. */
    OperationStore.Result voidCharge(UUID chargeId, OperationKey key, String scenarioHeader) {
        requireOwnCharge(chargeId, key);
        ScenarioResolver.Injection injection = scenarioOf(chargeId, key, scenarioHeader);
        return injected(injection, key, chargeId.toString(), () -> {
            if (injection.declines()) {
                return declined(injection);
            }
            int changed = jdbc.update("UPDATE sim_charge SET status = 'VOIDED' WHERE charge_id = ? "
                    + "AND (status = 'AUTHORIZED' OR (status = 'CAPTURED' AND refunded_minor = 0))", chargeId);
            return changed == 1
                    ? OperationStore.Outcome.succeeded(body(chargeId, "status", "VOIDED"))
                    : OperationStore.Outcome.refused(409, "NOT_VOIDABLE", "The charge cannot be voided");
        });
    }

    OperationStore.Result refund(UUID chargeId, OperationKey key, long amountMinor, String scenarioHeader) {
        // A refund has its own object id; a void-refund is an operation of the charge's own object.
        if ("void-refund".equals(key.operation())) {
            requireOwnCharge(chargeId, key);
        } else {
            objectOf(chargeId);
        }
        ScenarioResolver.Injection injection = scenarioOf(chargeId, key, scenarioHeader);
        return injected(injection, key, chargeId + " " + amountMinor, () -> {
            if (injection.declines()) {
                return declined(injection);
            }
            String status = lockedStatus(chargeId);
            // Compared by subtraction: adding a huge amount would overflow instead of being refused.
            List<Long> total = jdbc.queryForList("UPDATE sim_charge SET refunded_minor = refunded_minor + ? "
                            + "WHERE charge_id = ? AND status = 'CAPTURED' AND ? <= amount_minor - refunded_minor "
                            + "RETURNING refunded_minor",
                    Long.class, amountMinor, chargeId, amountMinor);
            if (!total.isEmpty()) {
                return OperationStore.Outcome.succeeded(body(chargeId, "refundedMinor", total.get(0)));
            }
            return "CAPTURED".equals(status)
                    ? OperationStore.Outcome.refused(409, "REFUND_EXCEEDS_CHARGE",
                    "Refunds would exceed the charge")
                    : OperationStore.Outcome.refused(409, "NOT_CAPTURED", "The charge is not captured");
        });
    }

    /**
     * {@link OperationStore#once} with the scenario around it. The fault after the commit hits only the
     * call that performed the operation: a replay answers normally.
     */
    private OperationStore.Result injected(ScenarioResolver.Injection injection, OperationKey key, String request,
                                           Supplier<OperationStore.Outcome> effect) {
        scenarios.beforeOperation(injection);
        AtomicBoolean performed = new AtomicBoolean();
        OperationStore.Result result = operations.once(key, request, () -> {
            performed.set(true);
            return effect.get();
        });
        if (performed.get()) {
            scenarios.afterOperation(injection);
        }
        return result;
    }

    private ScenarioResolver.Injection scenarioOf(UUID chargeId, OperationKey key, String scenarioHeader) {
        return scenarios.resolve(scenarioHeader,
                first("SELECT scenario FROM sim_charge WHERE charge_id = ?", chargeId), key.operation());
    }

    /** The first column of the first row, or null (no row, or a null column). */
    private String first(String sql, Object argument) {
        List<String> rows = jdbc.queryForList(sql, String.class, argument);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private static OperationStore.Outcome declined(ScenarioResolver.Injection injection) {
        return OperationStore.Outcome.refused(409, injection.declineCode(), "The card network refused the operation");
    }

    /** A tombstone is per object, so another object's key must not be able to act on this charge. */
    private void requireOwnCharge(UUID chargeId, OperationKey key) {
        if (!objectOf(chargeId).equals(key.objectId())) {
            throw new CardApiException(422, "KEY_MISMATCH", "The key names another object than the charge");
        }
    }

    private String objectOf(UUID chargeId) {
        return jdbc.queryForList("SELECT object_id FROM sim_charge WHERE charge_id = ?", String.class, chargeId)
                .stream().findFirst()
                .orElseThrow(() -> new CardApiException(404, "NOT_FOUND", "No such charge"));
    }

    /** Locks the row, so that the reason given for a refusal is the one that applied. */
    private String lockedStatus(UUID chargeId) {
        return jdbc.queryForObject("SELECT status FROM sim_charge WHERE charge_id = ? FOR UPDATE",
                String.class, chargeId);
    }

    private static Map<String, Object> body(UUID chargeId, String field, Object value) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("chargeId", chargeId.toString());
        body.put(field, value);
        return body;
    }
}
