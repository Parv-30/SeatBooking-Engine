package dev.seatflow.platform.admin;

import dev.seatflow.events.Actor;
import dev.seatflow.platform.web.Failures;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * <b>Contract: call {@link #run} outside any transaction.</b> The failure audit runs in its own
 * transaction and takes the {@code aggregate_seq} row of the target; called inside the endpoint's
 * transaction, which may already hold that row, it would wait for a lock that this very thread
 * holds (and needs a second pool connection). {@code run} therefore fails fast with an
 * {@link IllegalStateException} if a transaction is active; open the transaction inside {@code work}.
 *
 * <p>Wraps the work of an admin endpoint. A failure is audited as {@code AdminActionFailed} in a new
 * transaction (so it survives the rollback of the business one), then rethrown. Success is audited
 * by the business event itself (a read calls {@link #viewed}); denials by {@link AdminDeniedAuditor}.
 */
public final class AdminGuard {

    private static final Logger LOG = LoggerFactory.getLogger(AdminGuard.class);

    private final AdminAudit audit;

    AdminGuard(AdminAudit audit) {
        this.audit = audit;
    }

    public <T> T run(Authentication auth, String action, String targetId, String reasonCode, Supplier<T> work) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException(
                    "AdminGuard.run must be called outside a transaction (open it inside the work supplier)");
        }
        try {
            return work.get();
        } catch (RuntimeException e) {
            String result = e instanceof ApiException api ? api.code() : "INTERNAL";
            try {
                audit.write("AdminActionFailed", actor(auth), action, targetId, result, reasonCode);
            } catch (RuntimeException failure) {
                // The original failure is what the caller must see.
                LOG.atError()
                        .addKeyValue("exceptionType", failure.getClass().getName())
                        .addKeyValue("stack", Failures.stack(failure))
                        .log("failed admin action was not audited");
            }
            throw e;
        }
    }

    /**
     * Records that an admin read data ({@code AdminViewed}). Call it before returning the data: if it cannot be
     * written this throws and nothing is returned.
     */
    public void viewed(Authentication auth, String action, String targetId) {
        audit.viewed(actor(auth), action, targetId);
    }

    private static Actor actor(Authentication auth) {
        String role = "system";
        if (auth != null) {
            for (String candidate : new String[] {"admin", "support", "customer"}) {
                if (auth.getAuthorities().stream().map(GrantedAuthority::getAuthority)
                        .anyMatch(("ROLE_" + candidate)::equals)) {
                    role = candidate;
                    break;
                }
            }
        }
        return new Actor(auth == null ? "system" : auth.getName(), role);
    }
}
