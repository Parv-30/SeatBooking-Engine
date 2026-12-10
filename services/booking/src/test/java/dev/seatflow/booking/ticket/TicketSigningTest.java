package dev.seatflow.booking.ticket;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.seatflow.booking.testsupport.TicketKeys;
import java.security.KeyPair;
import java.util.Base64;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class TicketSigningTest {

    private final KeyPair k1 = TicketKeys.pair();
    private final KeyPair k2 = TicketKeys.pair();

    private static ObjectNode keys() {
        return new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode();
    }

    private TicketSigner signer(String active, boolean k1Private, boolean k2Private) {
        ObjectNode keys = keys();
        keys.set("k1", TicketKeys.entry(k1, k1Private));
        keys.set("k2", TicketKeys.entry(k2, k2Private));
        return new TicketSigner(TicketKeyRing.parse(TicketKeys.ring(active, keys)));
    }

    @Test
    void aKeyRingThatNamesAKeyIdTwiceIsRefused() {
        String entry = TicketKeys.entry(k1, true).toString();
        String other = TicketKeys.entry(k2, true).toString();
        String json = "{\"active\":\"k1\",\"keys\":{\"k1\":" + entry + ",\"k1\":" + other + "}}";
        assertThatThrownBy(() -> TicketKeyRing.parse(Base64.getEncoder().encodeToString(json.getBytes())))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("appears twice")
                .hasNoCause();
    }

    @Test
    void aTicketViewNeverPrintsItsToken() {
        String token = signer("k1", true, false).sign(UUID.randomUUID());
        var view = new TicketController.TicketView(UUID.randomUUID(), "A1", token);
        assertThat(view.toString()).contains("A1").doesNotContain(token).doesNotContain(token.split("\\.")[3]);
        assertThat(java.util.List.of(view).toString()).doesNotContain(token);
    }

    @Test
    void roundTripAndFormat() {
        TicketSigner signer = signer("k1", true, false);
        UUID id = UUID.randomUUID();
        String token = signer.sign(id);
        String[] parts = token.split("\\.");
        assertThat(parts).hasSize(4);
        assertThat(parts[0]).isEqualTo("v1");
        assertThat(parts[1]).isEqualTo(id.toString());
        assertThat(parts[2]).isEqualTo("k1");
        assertThat(Base64.getUrlDecoder().decode(parts[3])).hasSize(64);
        assertThat(signer.verify(token)).contains(id);
    }

    @Test
    void anAlteredTicketIdIsRejected() {
        TicketSigner signer = signer("k1", true, false);
        String[] parts = signer.sign(UUID.randomUUID()).split("\\.");
        parts[1] = UUID.randomUUID().toString();
        assertThat(signer.verify(String.join(".", parts))).isEmpty();
    }

    @Test
    void anAlteredKidIsRejectedEvenWhenTheOtherKeyExists() {
        TicketSigner signer = signer("k1", true, false);
        String[] parts = signer.sign(UUID.randomUUID()).split("\\.");
        parts[2] = "k2"; // a known kid, but not the one that signed
        assertThat(signer.verify(String.join(".", parts))).isEmpty();
    }

    @Test
    void anUnknownKidIsRejected() {
        TicketSigner signer = signer("k1", true, false);
        String[] parts = signer.sign(UUID.randomUUID()).split("\\.");
        parts[2] = "k9";
        assertThat(signer.verify(String.join(".", parts))).isEmpty();
    }

    @Test
    void aTokenFromAnotherKeyUnderTheSameKidIsRejected() {
        TicketSigner mine = signer("k1", true, false);
        ObjectNode other = keys();
        other.set("k1", TicketKeys.entry(TicketKeys.pair(), true));
        TicketSigner foreign = new TicketSigner(TicketKeyRing.parse(TicketKeys.ring("k1", other)));
        assertThat(mine.verify(foreign.sign(UUID.randomUUID()))).isEmpty();
    }

    @Test
    void aFlippedSignatureBitIsRejected() {
        TicketSigner signer = signer("k1", true, false);
        UUID id = UUID.randomUUID();
        String[] parts = signer.sign(id).split("\\.");
        byte[] signature = Base64.getUrlDecoder().decode(parts[3]);
        signature[10] ^= 1;
        parts[3] = Base64.getUrlEncoder().withoutPadding().encodeToString(signature);
        assertThat(signer.verify(String.join(".", parts))).isEmpty();
    }

    @Test
    void anOldPublicKeyStillVerifiesAfterActiveSwitches() {
        UUID id = UUID.randomUUID();
        String oldToken = signer("k1", true, false).sign(id);
        // rotation: k2 is now active and signs; k1 is kept for verification only (no private key)
        TicketSigner rotated = signer("k2", false, true);
        assertThat(rotated.verify(oldToken)).contains(id);
        UUID newId = UUID.randomUUID();
        String fresh = rotated.sign(newId);
        assertThat(fresh.split("\\.")[2]).isEqualTo("k2");
        assertThat(rotated.verify(fresh)).contains(newId);
    }

    @Test
    void aV2PrefixAndOtherMalformedTokensAreRejected() {
        TicketSigner signer = signer("k1", true, false);
        UUID id = UUID.randomUUID();
        String token = signer.sign(id);
        assertThat(signer.verify("v2" + token.substring(2))).isEmpty();
        assertThat(signer.verify(null)).isEmpty();
        assertThat(signer.verify("")).isEmpty();
        assertThat(signer.verify(token + ".extra")).isEmpty();
        assertThat(signer.verify(token + "=")).isEmpty();
        assertThat(signer.verify("x".repeat(5000))).isEmpty();
        // a non-canonical UUID spelling is not the signed text
        String[] parts = token.split("\\.");
        parts[1] = id.toString().toUpperCase();
        assertThat(signer.verify(String.join(".", parts))).isEmpty();
    }

    @Test
    void theRingRefusesAnActiveKeyWithoutAPrivateKeyAndMissingOrBrokenInput() {
        ObjectNode keys = keys();
        keys.set("k1", TicketKeys.entry(k1, false));
        assertThatThrownBy(() -> TicketKeyRing.parse(TicketKeys.ring("k1", keys)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("no private key");
        assertThatThrownBy(() -> TicketKeyRing.parse(null)).hasMessageContaining("TICKET_KEYS_JSON_B64 is not set");
        assertThatThrownBy(() -> TicketKeyRing.parse("  ")).hasMessageContaining("TICKET_KEYS_JSON_B64 is not set");
        assertThatThrownBy(() -> TicketKeyRing.parse("not base64!")).hasMessageContaining("invalid");
        assertThatThrownBy(() -> TicketKeyRing.parse(TicketKeys.b64("{\"active\":\"k1\",\"keys\":{}}")))
                .hasMessageContaining("invalid");
        ObjectNode other = keys();
        other.set("k1", TicketKeys.entry(k1, true));
        assertThatThrownBy(() -> TicketKeyRing.parse(TicketKeys.ring("k2", other)))
                .hasMessageContaining("not in keys");
    }

    @Test
    void aMismatchedKeyPairIsRefusedAndNoKeyMaterialIsInTheMessageOrToString() {
        ObjectNode keys = keys();
        ObjectNode mismatched = TicketKeys.entry(k1, true);
        mismatched.put("public", TicketKeys.entry(k2, false).get("public").asText());
        keys.set("k1", mismatched);
        String ring = TicketKeys.ring("k1", keys);
        assertThatThrownBy(() -> TicketKeyRing.parse(ring)).hasMessageContaining("does not match")
                .satisfies(e -> assertThat(e.getMessage()).doesNotContain(mismatched.get("private").asText()));
        ObjectNode good = keys();
        good.set("k1", TicketKeys.entry(k1, true));
        TicketKeyRing parsed = TicketKeyRing.parse(TicketKeys.ring("k1", good));
        assertThat(parsed.toString()).doesNotContain(Base64.getEncoder().encodeToString(k1.getPrivate().getEncoded()));
        // a key id with a dot would break the token format
        ObjectNode dotted = keys();
        dotted.set("k.1", TicketKeys.entry(k1, true));
        assertThatThrownBy(() -> TicketKeyRing.parse(TicketKeys.ring("k1", dotted))).hasMessageContaining("key id");
    }
}
