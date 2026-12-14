package dev.seatflow.platform.admin;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.seatflow.events.Actor;
import dev.seatflow.platform.outbox.EventDraft;
import dev.seatflow.platform.outbox.OutboxWriter;
import java.util.regex.Pattern;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Writes {@code AdminActionDenied}, {@code AdminActionFailed} and {@code AdminViewed} to {@code admin.actions} in their
 * own transaction.
 */
final class AdminAudit {

    static final String TOPIC = "admin.actions";
    private static final int MAX = 2048;
    private static final Pattern CODE = Pattern.compile("[A-Za-z0-9_.:-]{1,128}");
    private static final ObjectMapper JSON = new ObjectMapper();

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(AdminAudit.class);

    private final OutboxWriter outbox;
    private final TransactionTemplate transaction;

    AdminAudit(OutboxWriter outbox, PlatformTransactionManager transactions) {
        this.outbox = outbox;
        this.transaction = new TransactionTemplate(transactions);
        // Own transaction: the business one has rolled back, or the request is outside any.
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    void write(String type, Actor actor, String action, String targetId, String resultCode, String reasonCode) {
        ObjectNode payload = JSON.createObjectNode()
                .put("action", cut(action))
                .put("targetId", cut(targetId))
                .put("resultCode", code(resultCode, "ERROR"));
        if (reasonCode != null && !reasonCode.isBlank()) {
            payload.put("reasonCode", code(reasonCode, "INVALID"));
        }
        String target = cut(targetId);
        transaction.executeWithoutResult(status ->
                outbox.add(new EventDraft(type, target, actor, null, payload.toString()), TOPIC, target));
    }

    void viewed(Actor actor, String action, String targetId) {
        String payload = JSON.createObjectNode().put("action", cut(action)).put("targetId", cut(targetId)).toString();
        String target = cut(targetId);
        transaction.executeWithoutResult(status ->
                outbox.add(new EventDraft("AdminViewed", target, actor, null, payload), TOPIC, target));
    }

    private static String cut(String value) {
        return value.length() <= MAX ? value : value.substring(0, MAX);
    }

    private static String code(String value, String fallback) {
        if (value != null && CODE.matcher(value).matches()) {
            return value;
        }
        // The value is not logged: it can come from input.
        LOG.atWarn().log("admin audit: a result or reason code is not a valid code, recorded as {}", fallback);
        return fallback;
    }
}
