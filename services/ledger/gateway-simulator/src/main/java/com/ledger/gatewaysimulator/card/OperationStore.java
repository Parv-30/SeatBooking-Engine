package com.ledger.gatewaysimulator.card;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * Idempotency for the card operations. Everything about one scope ({@code {objectId}:{operation}})
 * is serialised by a transaction-scoped advisory lock, and the effect commits together with the row
 * that records it: after an error there is neither, and the same key can be sent again.
 */
@Repository
@ConditionalOnProperty(name = "sim.card.enabled", havingValue = "true", matchIfMissing = true)
class OperationStore {

    static final String SUCCEEDED = "SUCCEEDED";
    static final String REFUSED = "REFUSED";
    static final String TOMBSTONED = "TOMBSTONED";

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String TOMBSTONE_BODY = JSON.writeValueAsString(
            new TokenController.ErrorBody("KEY_TOMBSTONED", "This operation was resolved as never applied"));

    /** What an effect decided. A refusal is definitive: nothing moved. */
    record Outcome(String status, int httpStatus, Map<String, Object> body) {

        static Outcome succeeded(Map<String, Object> body) {
            return new Outcome(SUCCEEDED, 200, body);
        }

        /** A declined authorization is an answer about a charge (200), but nothing moved. */
        static Outcome declined(Map<String, Object> body) {
            return new Outcome(REFUSED, 200, body);
        }

        static Outcome refused(int httpStatus, String code, String message) {
            return new Outcome(REFUSED, httpStatus, Map.of("code", code, "message", message));
        }
    }

    /** A stored operation, or a tombstone. {@code response} is JSON text. */
    record Result(String key, String status, int httpStatus, String response) {
        static Result tombstoned(String key) {
            return new Result(key, TOMBSTONED, 409, TOMBSTONE_BODY);
        }
    }

    private record Stored(Result result, String request) {
    }

    private static final String COLUMNS = "key, status, http_status, response::text AS response, request";

    private static final RowMapper<Stored> ROW = (rs, n) -> new Stored(new Result(rs.getString("key"),
            rs.getString("status"), rs.getInt("http_status"), rs.getString("response")), rs.getString("request"));

    private final JdbcTemplate jdbc;

    OperationStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Runs {@code effect} at most once per key, and successfully at most once per scope: a later
     * attempt number after a success gets that success again. Both replays come before any token,
     * deadline or state check. {@code request} describes what the key is used for; another
     * description under the same key is refused.
     */
    @Transactional
    public Result once(OperationKey key, String request, Supplier<Outcome> effect) {
        lock(key.scope());
        Optional<Stored> prior = find(key.value()).or(() -> succeeded(key.scope()));
        if (prior.isPresent()) {
            if (!prior.get().request().equals(request)) {
                throw new CardApiException(409, "IDEMPOTENCY_CONFLICT", "The key was used for a different request");
            }
            return prior.get().result();
        }
        if (tombstoned(key.scope())) {
            return Result.tombstoned(key.value());
        }
        Outcome outcome = effect.get();
        return jdbc.queryForObject("INSERT INTO sim_operation (key, scope, status, http_status, response, request) "
                        + "VALUES (?, ?, ?, ?, ?::jsonb, ?) RETURNING " + COLUMNS,
                ROW, key.value(), key.scope(), outcome.status(), outcome.httpStatus(),
                JSON.writeValueAsString(outcome.body()), request).result();
    }

    /**
     * Settles a key: the success of any attempt of the same operation, else this key's own refusal,
     * else a tombstone that stops every attempt, including one still on its way. A refusal covers
     * that attempt only; it writes no tombstone.
     */
    @Transactional
    public Result resolve(OperationKey key) {
        lock(key.scope());
        Optional<Stored> prior = succeeded(key.scope()).or(() -> find(key.value()));
        if (prior.isPresent()) {
            return prior.get().result();
        }
        jdbc.update("INSERT INTO sim_tombstone (scope) VALUES (?) ON CONFLICT (scope) DO NOTHING", key.scope());
        return Result.tombstoned(key.value());
    }

    /** What is known now. Empty is not "never": the operation may still be on its way. */
    Optional<Result> lookup(OperationKey key) {
        return find(key.value()).map(Stored::result)
                .or(() -> tombstoned(key.scope())
                        ? Optional.of(Result.tombstoned(key.value())) : Optional.empty());
    }

    private void lock(String scope) {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", rs -> {
        }, "sim:" + scope);
    }

    private Optional<Stored> find(String key) {
        return first(jdbc.query("SELECT " + COLUMNS + " FROM sim_operation WHERE key = ?", ROW, key));
    }

    private Optional<Stored> succeeded(String scope) {
        return first(jdbc.query("SELECT " + COLUMNS + " FROM sim_operation WHERE scope = ? AND status = ?",
                ROW, scope, SUCCEEDED));
    }

    private boolean tombstoned(String scope) {
        return !jdbc.queryForList("SELECT 1 FROM sim_tombstone WHERE scope = ?", scope).isEmpty();
    }

    private static Optional<Stored> first(List<Stored> rows) {
        return rows.stream().findFirst();
    }
}
