package dev.seatflow.platform.outbox;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Card and contact-PII keys that no event may carry (project-rules.md invariant 11), matched at any depth,
 * ignoring case, {@code _} and {@code -}. The payload schemas forbid some of them too, as a backstop.
 */
final class SensitiveKeys {

    private static final Set<String> DENIED =
            Set.of("cardnumber", "pan", "cvv", "cvc", "cardtoken", "contactemail", "contactname");

    private SensitiveKeys() {}

    /** The first denied key, as written. */
    static Optional<String> find(JsonNode node) {
        if (node.isObject()) {
            for (Map.Entry<String, JsonNode> field : node.properties()) {
                String normalised = field.getKey().replace("_", "").replace("-", "").toLowerCase(Locale.ROOT);
                if (DENIED.contains(normalised)) {
                    return Optional.of(field.getKey());
                }
                Optional<String> nested = find(field.getValue());
                if (nested.isPresent()) {
                    return nested;
                }
            }
        } else if (node.isArray()) {
            for (JsonNode element : node) {
                Optional<String> nested = find(element);
                if (nested.isPresent()) {
                    return nested;
                }
            }
        }
        return Optional.empty();
    }
}
