package dev.seatflow.payment.store;

import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** The versioned, append-only refund policy table; exactly one version is active. */
@Repository
public class PolicyStore {

    /** The slabs stay as the stored JSON text; the service parses them. */
    public record PolicyRow(UUID policyId, int version, String slabsJson) {
    }

    private final JdbcTemplate jdbc;

    public PolicyStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<PolicyRow> active() {
        return jdbc.query("SELECT policy_id, version, slabs::text AS slabs FROM refund_policy WHERE active",
                (rs, n) -> new PolicyRow(rs.getObject("policy_id", UUID.class), rs.getInt("version"),
                        rs.getString("slabs"))).stream().findFirst();
    }
}
