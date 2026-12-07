package dev.seatflow.events;

import static java.util.Map.entry;

import com.fasterxml.jackson.databind.JsonNode;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SchemaValidatorsConfig;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;
import com.networknt.schema.regex.RegularExpression;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Validates event payloads against schema/payloads/*.json, the Java mirror of
 * libs/events/payload.go. Thread-safe.
 */
public final class PayloadValidator {

    /** Event type to payload schema file; must list the same entries as payload.go. */
    static final Map<String, String> SCHEMA_FILES = Map.ofEntries(
            entry("ShowUpserted", "catalog.show-upserted.v1.json"),
            entry("ShowCancelled", "catalog.show-cancelled.v1.json"),
            entry("SeatHeld", "seat.seat-held.v1.json"),
            entry("SeatHoldReleased", "seat.seat-hold-released.v1.json"),
            entry("SeatsReserved", "seat.seats-reserved.v1.json"),
            entry("SeatsConfirmed", "seat.seats-confirmed.v1.json"),
            entry("SeatsReleased", "seat.seats-released.v1.json"),
            entry("SeatsExpired", "seat.seats-expired.v1.json"),
            entry("PaymentUnknown", "booking.payment-unknown.v1.json"),
            entry("PaymentResolved", "booking.payment-resolved.v1.json"),
            entry("BookingConfirmed", "booking.booking-confirmed.v1.json"),
            entry("BookingFailed", "booking.booking-failed.v1.json"));

    private static final SchemaValidatorsConfig CONFIG = SchemaValidatorsConfig.builder()
            .regularExpressionFactory(PayloadValidator::endAnchored)
            .build();

    // Compiled at class load: a missing or broken schema file fails at once, not on first use.
    private static final Map<String, JsonSchema> SCHEMAS = SCHEMA_FILES.entrySet().stream()
            .collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, e -> load(e.getValue())));

    private PayloadValidator() {}

    private static JsonSchema load(String file) {
        String resource = "/schema/payloads/" + file;
        try (InputStream in = PayloadValidator.class.getResourceAsStream(resource)) {
            if (in == null) {
                throw new IllegalStateException(resource + " is not on the classpath");
            }
            return JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012).getSchema(in, CONFIG);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Java's {@code $} also matches before a final line terminator, which Go (RE2) and JSON Schema
     * do not allow, so a trailing {@code $} is compiled as {@code \z}.
     */
    private static RegularExpression endAnchored(String regex) {
        boolean anchored = regex.endsWith("$") && !regex.endsWith("\\$");
        Pattern pattern = Pattern.compile(anchored ? regex.substring(0, regex.length() - 1) + "\\z" : regex);
        return value -> pattern.matcher(value).find();
    }

    /**
     * Returns the validation errors; an empty list means the payload is valid for the event type.
     * An unregistered event type or a missing payload is an error.
     */
    public static List<String> validate(String eventType, JsonNode payload) {
        JsonSchema schema = eventType == null ? null : SCHEMAS.get(eventType);
        if (schema == null) {
            return List.of("no payload schema registered for event type " + eventType);
        }
        if (payload == null) {
            return List.of("payload is missing");
        }
        return schema.validate(payload).stream().map(ValidationMessage::getMessage).sorted().toList();
    }
}
