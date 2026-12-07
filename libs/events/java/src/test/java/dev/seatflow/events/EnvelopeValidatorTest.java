package dev.seatflow.events;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

class EnvelopeValidatorTest {

    private static List<Path> fixtures(String dir) throws Exception {
        URL url = EnvelopeValidatorTest.class.getResource("/fixtures/" + dir);
        assertNotNull(url, "fixtures/" + dir + " must be on the test classpath");
        try (Stream<Path> files = Files.list(Path.of(url.toURI()))) {
            return files.filter(p -> p.toString().endsWith(".json")).sorted().toList();
        }
    }

    @Test
    void validFixturesPass() throws Exception {
        List<Path> files = fixtures("valid");
        assertFalse(files.isEmpty(), "a vacuous pass is not allowed");
        for (Path file : files) {
            List<String> errors = EnvelopeValidator.validate(Files.readString(file));
            assertEquals(List.of(), errors, file.getFileName().toString());
        }
    }

    @Test
    void invalidFixturesAreRejected() throws Exception {
        List<Path> files = fixtures("invalid");
        assertFalse(files.isEmpty(), "a vacuous pass is not allowed");
        for (Path file : files) {
            List<String> errors = EnvelopeValidator.validate(Files.readString(file));
            assertFalse(errors.isEmpty(), file.getFileName() + " should have been rejected");
        }
    }

    @Test
    void malformedJsonIsReportedNotThrown() {
        List<String> errors = EnvelopeValidator.validate("{not json");
        assertFalse(errors.isEmpty());
    }

    /** Go (RE2) rejects these; Java's {@code $} would accept a final line terminator. */
    @Test
    void aTrailingNewlineInAPatternedFieldIsRejected() throws Exception {
        String valid = Files.readString(fixtures("valid").stream()
                .filter(p -> p.getFileName().toString().equals("seat-held.json"))
                .findFirst().orElseThrow());
        ObjectMapper mapper = new ObjectMapper();
        for (String field : List.of("eventId", "type", "occurredAt")) {
            ObjectNode tree = (ObjectNode) mapper.readTree(valid);
            tree.put(field, tree.get(field).asText() + "\n");
            assertFalse(EnvelopeValidator.validate(tree.toString()).isEmpty(), field);
        }
    }

    @Test
    void parseExposesFields() throws Exception {
        Path file = fixtures("valid").stream()
                .filter(p -> p.getFileName().toString().equals("seat-held.json"))
                .findFirst().orElseThrow();
        Envelope env = EnvelopeValidator.parse(Files.readString(file));
        assertEquals("SeatHeld", env.type());
        assertEquals(1, env.version());
        assertEquals("seat-service", env.producer());
        assertEquals("show-1001", env.aggregateId());
        assertEquals(41L, env.aggregateSeq());
        assertEquals("user-77", env.actor().id());
        assertEquals("customer", env.actor().role());
        assertEquals("req-9a2b", env.causationId());
        assertEquals(Instant.parse("2026-12-06T10:15:30.123Z"), env.occurredAt());
        assertTrue(env.payload().isObject());
    }

    @Test
    void parseRejectsInvalidEnvelope() throws Exception {
        Path file = fixtures("invalid").stream()
                .filter(p -> p.getFileName().toString().equals("bad-actor-role.json"))
                .findFirst().orElseThrow();
        InvalidEnvelopeException ex = assertThrows(
                InvalidEnvelopeException.class, () -> EnvelopeValidator.parse(Files.readString(file)));
        assertFalse(ex.errors().isEmpty());
    }
}
