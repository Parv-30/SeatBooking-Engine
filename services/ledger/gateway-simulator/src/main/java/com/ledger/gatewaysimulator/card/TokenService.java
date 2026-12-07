package com.ledger.gatewaysimulator.card;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.List;

/** Single-use card tokens, valid for 15 minutes by the database clock. */
@Service
@ConditionalOnProperty(name = "sim.card.enabled", havingValue = "true", matchIfMissing = true)
public class TokenService {

    public record CardToken(String token, String merchant, String last4, String brand, String scenario,
                            Instant expiresAt) {
        /** A token pays for something: keep it out of framework debug logs. */
        @Override
        public String toString() {
            return "CardToken[redacted]";
        }
    }

    private static final String COLUMNS = "token, merchant, last4, brand, scenario, expires_at";

    private static final RowMapper<CardToken> ROW = (rs, n) -> new CardToken(rs.getString("token"),
            rs.getString("merchant"), rs.getString("last4"), rs.getString("brand"), rs.getString("scenario"),
            rs.getObject("expires_at", OffsetDateTime.class).toInstant());

    private final JdbcTemplate jdbc;
    private final String merchant;
    private final SecureRandom random = new SecureRandom();

    TokenService(JdbcTemplate jdbc, @Value("${sim.merchant:seatflow}") String merchant) {
        this.jdbc = jdbc;
        this.merchant = merchant;
    }

    /** Only values that are safe to store are accepted: never the number itself. */
    CardToken create(String last4, String brand, String scenario) {
        byte[] bytes = new byte[16];
        random.nextBytes(bytes);
        return jdbc.queryForObject("INSERT INTO sim_card_token (token, merchant, last4, brand, scenario, expires_at) "
                        + "VALUES (?, ?, ?, ?, ?, now() + interval '15 minutes') RETURNING " + COLUMNS,
                ROW, "tok_" + HexFormat.of().formatHex(bytes), merchant, last4, brand, scenario);
    }

    /**
     * Binds the token to one operation key in a single statement. A second key is refused; the same
     * key gets the row again, also after expiry, so that a replay is never turned into a refusal.
     */
    public CardToken consume(String token, String operationKey) {
        // A null would be stored as "not consumed" and leave the token usable again.
        if (operationKey == null || operationKey.isBlank()) {
            throw new IllegalArgumentException("operationKey is required");
        }
        List<CardToken> rows = jdbc.query("UPDATE sim_card_token SET consumed_by_key = ? WHERE token = ? "
                        + "AND (consumed_by_key = ? OR (consumed_by_key IS NULL AND expires_at > now())) "
                        + "RETURNING " + COLUMNS,
                ROW, operationKey, token, operationKey);
        if (rows.isEmpty()) {
            throw new InvalidTokenException();
        }
        return rows.get(0);
    }
}
