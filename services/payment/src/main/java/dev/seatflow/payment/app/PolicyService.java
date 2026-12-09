package dev.seatflow.payment.app;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.seatflow.events.Actor;
import dev.seatflow.payment.store.PolicyStore;
import dev.seatflow.platform.admin.ApiException;
import dev.seatflow.platform.outbox.OutboxWriter;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Reads the active refund policy. Slabs are data (project-rules.md section 4): this service does not interpret them. */
@Service
public class PolicyService {

    public record Slab(long minSeconds, boolean inclusive, int percent) {
    }

    public record Policy(UUID policyId, int version, List<Slab> slabs) {
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final int MAX_SLABS = 32;
    private static final Set<String> SLAB_FIELDS = Set.of("minSeconds", "inclusive", "percent");

    private final PolicyStore store;
    private final OutboxWriter outbox;

    public PolicyService(PolicyStore store, OutboxWriter outbox) {
        this.store = store;
        this.outbox = outbox;
    }

    /**
     * The slabs of an admin request, validated: at least one and at most 32; {@code minSeconds} a whole number
     * of at least 0 and strictly decreasing; {@code inclusive} a boolean; {@code percent} a whole number within
     * 0..100 and non-increasing (a later show refunds no more than an earlier one). Anything else is
     * {@code 400 INVALID_SLABS}.
     */
    public static List<Slab> parseSlabs(JsonNode node) {
        if (node == null || !node.isArray() || node.isEmpty() || node.size() > MAX_SLABS) {
            throw new ApiException(400, "INVALID_SLABS");
        }
        List<Slab> slabs = new ArrayList<>();
        for (JsonNode item : node) {
            if (!item.isObject() || item.size() != SLAB_FIELDS.size()
                    || !SLAB_FIELDS.containsAll(iterable(item.fieldNames()))
                    || !item.path("minSeconds").isIntegralNumber() || !item.path("minSeconds").canConvertToLong()
                    || !item.path("percent").isIntegralNumber() || !item.path("percent").canConvertToInt()
                    || !item.path("inclusive").isBoolean()) {
                throw new ApiException(400, "INVALID_SLABS");
            }
            Slab slab = new Slab(item.path("minSeconds").asLong(), item.path("inclusive").asBoolean(),
                    item.path("percent").asInt());
            if (slab.minSeconds() < 0 || slab.percent() < 0 || slab.percent() > 100) {
                throw new ApiException(400, "INVALID_SLABS");
            }
            if (!slabs.isEmpty()) {
                Slab previous = slabs.get(slabs.size() - 1);
                if (slab.minSeconds() >= previous.minSeconds() || slab.percent() > previous.percent()) {
                    throw new ApiException(400, "INVALID_SLABS");
                }
            }
            slabs.add(slab);
        }
        // Below the last slab nothing is refundable (project-rules.md: under 4 h or started is 0%, as the default policy has
        // it), so a last slab that still pays at the moment the show starts is refused.
        Slab last = slabs.get(slabs.size() - 1);
        if (last.minSeconds() == 0 && last.percent() > 0) {
            throw new ApiException(400, "INVALID_SLABS");
        }
        return slabs;
    }

    private static List<String> iterable(java.util.Iterator<String> names) {
        List<String> out = new ArrayList<>();
        names.forEachRemaining(out::add);
        return out;
    }

    /**
     * A new policy version: the previous one is deactivated and this one becomes the active version, in the caller's
     * transaction, with {@code RefundPolicyPublished}. Versions are never edited. Bookings already made keep the
     * snapshot they were quoted.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public Policy publish(String adminId, List<Slab> slabs) {
        store.lockForPublish();
        UUID id = UUID.randomUUID();
        String json;
        try {
            json = JSON.writeValueAsString(slabs);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("slabs cannot be written", e);
        }
        PolicyStore.PolicyRow row = store.publish(id, json, adminId);
        outbox.add(PaymentEvents.policyPublished(id, row.version(), new Actor(adminId, "admin")),
                PaymentEvents.TOPIC, id.toString());
        return new Policy(id, row.version(), slabs);
    }

    public Policy active() {
        PolicyStore.PolicyRow row = store.active().orElseThrow(() -> new ApiException(503, "NO_ACTIVE_POLICY"));
        try {
            List<Slab> slabs = List.of(JSON.readValue(row.slabsJson(), Slab[].class));
            return new Policy(row.policyId(), row.version(), slabs);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("stored refund policy " + row.policyId() + " is not valid", e);
        }
    }
}
