package dev.seatflow.payment.store;

import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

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

    /** Publishing is one at a time: holds until the transaction ends. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void lockForPublish() {
        jdbc.queryForObject("SELECT pg_advisory_xact_lock(hashtextextended('refund-policy-publish', 0))::text",
                String.class);
    }

    /** Deactivates the active version and inserts the next one as the active one; append-only otherwise. */
    @Transactional(propagation = Propagation.MANDATORY)
    public PolicyRow publish(UUID policyId, String slabsJson, String adminId) {
        jdbc.update("UPDATE refund_policy SET active = false WHERE active");
        int version = jdbc.queryForObject("SELECT coalesce(max(version), 0) + 1 FROM refund_policy", Integer.class);
        jdbc.update("INSERT INTO refund_policy (policy_id, version, slabs, active, created_by) "
                + "VALUES (?, ?, ?::jsonb, true, ?)", policyId, version, slabsJson, adminId);
        return new PolicyRow(policyId, version, slabsJson);
    }
}
