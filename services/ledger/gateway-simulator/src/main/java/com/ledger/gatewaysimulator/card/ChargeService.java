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

/**
 * Authorize, capture, void and refund. Every effect runs inside {@link OperationStore#once}, and
 * every change of a charge is a conditional update, so that operations with different keys on the
 * same charge are safe against each other too.
 */
@Service
@ConditionalOnProperty(name = "sim.card.enabled", havingValue = "true", matchIfMissing = true)
class ChargeService {

    private final JdbcTemplate jdbc;
    private final TokenService tokens;
    private final OperationStore operations;

    ChargeService(JdbcTemplate jdbc, TokenService tokens, OperationStore operations) {
        this.jdbc = jdbc;
        this.tokens = tokens;
        this.operations = operations;
    }

    OperationStore.Result authorize(OperationKey key, String token, long amountMinor, String currency,
                                    Instant captureBy) {
        return operations.once(key, amountMinor + " " + currency, () -> {
            TokenService.CardToken card;
            try {
                card = tokens.consume(token, key.value());
            } catch (InvalidTokenException e) {
                return OperationStore.Outcome.refused(422, "INVALID_TOKEN", e.getMessage());
            }
            UUID chargeId = UUID.randomUUID();
            jdbc.update("INSERT INTO sim_charge (charge_id, object_id, amount_minor, currency, status, capture_by, "
                            + "scenario) VALUES (?, ?, ?, ?, 'AUTHORIZED', ?, ?)",
                    chargeId, key.objectId(), amountMinor, currency, captureBy.atOffset(ZoneOffset.UTC),
                    card.scenario());
            return OperationStore.Outcome.succeeded(body(chargeId, "status", "AUTHORIZED"));
        });
    }

    OperationStore.Result capture(UUID chargeId, OperationKey key) {
        requireOwnCharge(chargeId, key);
        return operations.once(key, chargeId.toString(), () -> {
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
    OperationStore.Result voidCharge(UUID chargeId, OperationKey key) {
        requireOwnCharge(chargeId, key);
        return operations.once(key, chargeId.toString(), () -> {
            int changed = jdbc.update("UPDATE sim_charge SET status = 'VOIDED' WHERE charge_id = ? "
                    + "AND (status = 'AUTHORIZED' OR (status = 'CAPTURED' AND refunded_minor = 0))", chargeId);
            return changed == 1
                    ? OperationStore.Outcome.succeeded(body(chargeId, "status", "VOIDED"))
                    : OperationStore.Outcome.refused(409, "NOT_VOIDABLE", "The charge cannot be voided");
        });
    }

    OperationStore.Result refund(UUID chargeId, OperationKey key, long amountMinor) {
        // A refund has its own object id; a void-refund is an operation of the charge's own object.
        if ("void-refund".equals(key.operation())) {
            requireOwnCharge(chargeId, key);
        } else {
            objectOf(chargeId);
        }
        return operations.once(key, chargeId + " " + amountMinor, () -> {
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
