package dev.seatflow.payment.app;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.seatflow.payment.store.PolicyStore;
import dev.seatflow.platform.admin.ApiException;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;

/** Reads the active refund policy. Slabs are data (project-rules.md section 4): this service does not interpret them. */
@Service
public class PolicyService {

    public record Slab(long minSeconds, boolean inclusive, int percent) {
    }

    public record Policy(UUID policyId, int version, List<Slab> slabs) {
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    private final PolicyStore store;

    public PolicyService(PolicyStore store) {
        this.store = store;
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
