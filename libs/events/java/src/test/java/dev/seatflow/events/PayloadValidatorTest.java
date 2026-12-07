package dev.seatflow.events;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

class PayloadValidatorTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final List<String> BOOKING_TYPES =
            List.of("BookingConfirmed", "BookingFailed", "PaymentResolved", "PaymentUnknown");

    private static List<Path> fixtures(String dir) throws Exception {
        URL url = PayloadValidatorTest.class.getResource("/fixtures/payloads/" + dir);
        assertNotNull(url, "fixtures/payloads/" + dir + " must be on the test classpath");
        try (Stream<Path> files = Files.list(Path.of(url.toURI()))) {
            return files.filter(p -> p.toString().endsWith(".json")).sorted().toList();
        }
    }

    /** Payload fixtures are named {@code <EventType>.<case>.json}. */
    private static List<String> validate(Path file) throws Exception {
        String name = file.getFileName().toString();
        return PayloadValidator.validate(
                name.substring(0, name.indexOf('.')), MAPPER.readTree(Files.readString(file)));
    }

    private static JsonNode json(String text) throws Exception {
        return MAPPER.readTree(text);
    }

    @Test
    void validFixturesPass() throws Exception {
        List<Path> files = fixtures("valid");
        assertFalse(files.isEmpty(), "a vacuous pass is not allowed");
        for (Path file : files) {
            assertEquals(List.of(), validate(file), file.getFileName().toString());
        }
    }

    @Test
    void invalidFixturesAreRejected() throws Exception {
        List<Path> files = fixtures("invalid");
        assertFalse(files.isEmpty(), "a vacuous pass is not allowed");
        for (Path file : files) {
            assertFalse(validate(file).isEmpty(), file.getFileName() + " should have been rejected");
        }
    }

    @Test
    void unregisteredTypeIsAnError() throws Exception {
        assertFalse(PayloadValidator.validate("Nope", json("{}")).isEmpty());
        assertFalse(PayloadValidator.validate(null, json("{}")).isEmpty());
    }

    @Test
    void missingPayloadIsAnError() {
        assertFalse(PayloadValidator.validate("BookingConfirmed", null).isEmpty());
    }

    @Test
    void bookingPayloadsAreOpenExceptCardFields() throws Exception {
        for (String type : BOOKING_TYPES) {
            assertEquals(List.of(), PayloadValidator.validate(type, json("{\"bookingId\":\"bk-1\",\"note\":\"x\"}")), type);
            for (String field : List.of("cardNumber", "pan", "cvv", "cvc")) {
                List<String> errors = PayloadValidator.validate(
                        type, json("{\"bookingId\":\"bk-1\",\"" + field + "\":\"4111111111111111\"}"));
                assertFalse(errors.isEmpty(), type + " accepted " + field);
                // Errors end up in logs and must never repeat the rejected value (invariant 11).
                assertFalse(String.join(" ", errors).contains("4111111111111111"), errors.toString());
            }
        }
    }

    /** Every type but the four opened ones refuses card data and PII by name (invariant 11). */
    @Test
    void newContractsRefuseCardDataAndPii() throws Exception {
        List<String> types = PayloadValidator.SCHEMA_FILES.entrySet().stream()
                .filter(e -> e.getValue().matches("(booking|payment|admin)\\..*"))
                .map(Map.Entry::getKey)
                .filter(type -> !BOOKING_TYPES.contains(type))
                .sorted()
                .toList();
        assertEquals(26, types.size(), types.toString());
        Path valid = Path.of(PayloadValidatorTest.class.getResource("/fixtures/payloads/valid").toURI());
        for (String type : types) {
            String fixture = Files.readString(valid.resolve(type + ".json"));
            assertEquals(List.of(), PayloadValidator.validate(type, json(fixture)), type);
            for (String field : List.of("cardNumber", "pan", "cvv", "cvc", "cardToken", "email", "name",
                    "contactEmail", "contactName", "token")) {
                ObjectNode payload = (ObjectNode) json(fixture);
                payload.put(field, "4111111111111111");
                List<String> errors = PayloadValidator.validate(type, payload);
                assertFalse(errors.isEmpty(), type + " accepted " + field);
                assertFalse(String.join(" ", errors).contains("4111111111111111"), errors.toString());
            }
        }
    }

    /** Go uses RE2, where {@code $} does not match before a trailing newline; Java must agree. */
    @Test
    void trailingNewlineInAnIdIsRejectedLikeInGo() throws Exception {
        assertFalse(PayloadValidator.validate("BookingConfirmed", json("{\"bookingId\":\"bk-1\\n\"}")).isEmpty());
    }

    @Test
    void registryMatchesTheGoRegistry() throws Exception {
        // Surefire runs in the module directory (libs/events/java).
        String go = Files.readString(Path.of("..", "payload.go"));
        Matcher block = Pattern.compile("payloadSchemaFiles = map\\[string]string\\{(.*?)\\n\\}", Pattern.DOTALL)
                .matcher(go);
        assertEquals(true, block.find(), "payloadSchemaFiles not found in payload.go");
        Map<String, String> goRegistry = new TreeMap<>();
        Matcher entry = Pattern.compile("\"([^\"]+)\":\\s*\"([^\"]+)\"").matcher(block.group(1));
        while (entry.find()) {
            goRegistry.put(entry.group(1), entry.group(2));
        }
        assertFalse(goRegistry.isEmpty(), "a vacuous pass is not allowed");
        assertEquals(goRegistry, new TreeMap<>(PayloadValidator.SCHEMA_FILES));
    }
}
