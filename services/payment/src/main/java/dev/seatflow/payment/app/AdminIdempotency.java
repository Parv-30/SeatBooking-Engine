package dev.seatflow.payment.app;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.seatflow.payment.store.AdminRequestStore;
import dev.seatflow.platform.admin.ApiException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Idempotency of the mutating admin endpoints (project-rules.md invariant 6, RFC 0002 6.8). The same admin and key with the
 * same request replays the stored status and body and does nothing; the same key with another request is
 * {@code 409 IDEMPOTENCY_CONFLICT}. The {@code admin_request} row commits in the same transaction as the work, so a
 * crash leaves both or neither; a failed attempt stores nothing and may be repeated with the same key.
 * Call it outside any transaction: it opens its own.
 */
@Component
public class AdminIdempotency {

    /** What an endpoint answers: the HTTP status and the JSON body, which is also what is stored and replayed. */
    public record Response(int status, JsonNode body) {
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    private final AdminRequestStore store;
    private final TransactionTemplate tx;

    public AdminIdempotency(AdminRequestStore store, PlatformTransactionManager transactions) {
        this.store = store;
        this.tx = new TransactionTemplate(transactions);
    }

    public Response run(String adminId, String key, String requestHash, Supplier<Response> work) {
        return tx.execute(status -> {
            store.lock(adminId, key);
            var stored = store.find(adminId, key);
            if (stored.isPresent()) {
                if (!stored.get().requestHash().equals(requestHash)) {
                    throw new ApiException(409, "IDEMPOTENCY_CONFLICT");
                }
                return new Response(stored.get().responseStatus(), read(stored.get().responseJson()));
            }
            Response response = work.get();
            store.insert(adminId, key, requestHash, response.status(), response.body().toString());
            return response;
        });
    }

    /** SHA-256 of the parts, hex: what makes two requests "the same" (the fields that matter, never the key). */
    public static String hash(String... parts) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String part : parts) {
                digest.update((part == null ? "\u0000" : part).getBytes(StandardCharsets.UTF_8));
                digest.update((byte) '\n');
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static JsonNode read(String json) {
        try {
            return JSON.readTree(json);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("stored admin response is not JSON", e);
        }
    }
}
