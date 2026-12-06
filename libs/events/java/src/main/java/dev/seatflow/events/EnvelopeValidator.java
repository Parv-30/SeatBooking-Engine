package dev.seatflow.events;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.List;

/** Validates and parses event envelopes against schema/envelope.v1.json. Thread-safe. */
public final class EnvelopeValidator {

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, true)
            .configure(DeserializationFeature.ADJUST_DATES_TO_CONTEXT_TIME_ZONE, false);

    private static final JsonSchema SCHEMA = loadSchema();

    private EnvelopeValidator() {}

    private static JsonSchema loadSchema() {
        JsonSchemaFactory factory = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012);
        try (InputStream in = EnvelopeValidator.class.getResourceAsStream("/schema/envelope.v1.json")) {
            if (in == null) {
                throw new IllegalStateException("schema/envelope.v1.json is not on the classpath");
            }
            return factory.getSchema(in);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Returns the validation errors; an empty list means the document is a valid envelope. */
    public static List<String> validate(String json) {
        JsonNode tree;
        try {
            tree = MAPPER.readTree(json);
        } catch (JsonProcessingException e) {
            return List.of("invalid JSON: " + e.getOriginalMessage());
        }
        if (tree == null) {
            return List.of("invalid JSON: empty document");
        }
        return SCHEMA.validate(tree).stream().map(ValidationMessage::getMessage).sorted().toList();
    }

    /** Validates and decodes; throws {@link InvalidEnvelopeException} when invalid. */
    public static Envelope parse(String json) {
        List<String> errors = validate(json);
        if (!errors.isEmpty()) {
            throw new InvalidEnvelopeException(errors);
        }
        try {
            return MAPPER.readValue(json, Envelope.class);
        } catch (JsonProcessingException e) {
            throw new InvalidEnvelopeException(List.of("decode failed: " + e.getOriginalMessage()));
        }
    }
}
