package dev.seatflow.payment.webhook;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.seatflow.payment.testsupport.Webhooks;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** RFC 0002 9.7 / W1: the contract vector, the replay window, rotation and every malformed header. */
class WebhookSignatureTest {

    private static String secret;
    private static String second;
    private static long t;
    private static byte[] body;
    private static String v1;
    private static String secondV1;

    @BeforeAll
    static void fixture() throws Exception {
        JsonNode f = new ObjectMapper().readTree(Files.readString(
                Path.of("../../tests/contracts/provider/webhook-signature.json")));
        secret = f.get("secret").asText();
        second = f.get("secondSecret").asText();
        t = f.get("t").asLong();
        body = f.get("body").asText().getBytes(UTF_8);
        v1 = f.get("v1").asText();
        secondV1 = f.get("secondV1").asText();
    }

    private static Instant at(long epoch) {
        return Instant.ofEpochSecond(epoch);
    }

    private static String header(String... sigs) {
        StringBuilder h = new StringBuilder("t=" + t);
        for (String sig : sigs) {
            h.append(",v1=").append(sig);
        }
        return h.toString();
    }

    @Test
    void theContractVectorVerifiesInsideTheWindowOnly() {
        SignatureVerifier verifier = new SignatureVerifier(List.of(secret));
        assertThat(verifier.verify(header(v1), body, at(t))).isTrue();
        assertThat(verifier.verify(header(v1), body, at(t + 300))).isTrue();
        assertThat(verifier.verify(header(v1), body, at(t + 301))).isFalse();
        assertThat(verifier.verify(header(v1), body, at(t - 300))).isTrue();
        assertThat(verifier.verify(header(v1), body, at(t - 301))).isFalse();
    }

    @Test
    void aFlippedBodyByteOrAnotherSecretOrAFlippedSignatureFails() {
        SignatureVerifier verifier = new SignatureVerifier(List.of(secret));
        byte[] flipped = body.clone();
        flipped[10] ^= 1;
        assertThat(verifier.verify(header(v1), flipped, at(t))).isFalse();
        assertThat(new SignatureVerifier(List.of("whsec_unknown")).verify(header(v1), body, at(t))).isFalse();
        String bad = (v1.charAt(0) == '0' ? "1" : "0") + v1.substring(1);
        assertThat(verifier.verify(header(bad), body, at(t))).isFalse();
        // the timestamp is signed: moving it invalidates the signature
        assertThat(verifier.verify("t=" + (t + 1) + ",v1=" + v1, body, at(t + 1))).isFalse();
    }

    @Test
    void eitherOfTwoSecretsVerifies() {
        assertThat(new SignatureVerifier(List.of(secret, second)).verify(header(v1), body, at(t))).isTrue();
        assertThat(new SignatureVerifier(List.of(secret, second)).verify(header(secondV1), body, at(t))).isTrue();
        assertThat(new SignatureVerifier(List.of(second)).verify(header(secondV1), body, at(t))).isTrue();
        assertThat(new SignatureVerifier(List.of(second)).verify(header(v1), body, at(t))).isFalse();
        // the provider signs with both during rotation: any one v1 that matches is enough, in either order
        assertThat(new SignatureVerifier(List.of(second)).verify(header(v1, secondV1), body, at(t))).isTrue();
        assertThat(new SignatureVerifier(List.of(secret)).verify(header(secondV1, v1), body, at(t))).isTrue();
    }

    @Test
    void theCsvFormKeepsBothSecretsAndDropsEmptyEntries() {
        SignatureVerifier verifier = SignatureVerifier.fromCsv(" " + secret + " , ," + second);
        assertThat(verifier.verify(header(v1), body, at(t))).isTrue();
        assertThat(verifier.verify(header(secondV1), body, at(t))).isTrue();
        assertThat(SignatureVerifier.fromCsv("").configured()).isFalse();
        assertThat(SignatureVerifier.fromCsv(null).configured()).isFalse();
    }

    @Test
    void malformedHeadersAreFalse() {
        SignatureVerifier verifier = new SignatureVerifier(List.of(secret));
        for (String header : new String[] {"", "t=abc,v1=00", "t=" + t, "v1=" + v1, "garbage", "t=" + t + ",v1",
                "t=" + t + ",v1=zz", "t=" + t + ",v1=" + v1.substring(1), "t=" + t + ",t=" + t + ",v1=" + v1,
                "t=" + Long.MIN_VALUE + ",v1=" + v1, "t=" + Long.MAX_VALUE + ",v1=" + v1, "t=,v1=" + v1}) {
            assertThat(verifier.verify(header, body, at(t))).as(header).isFalse();
        }
        assertThat(verifier.verify(null, body, at(t))).isFalse();
    }

    @Test
    void withoutAnySecretNothingVerifies() {
        assertThat(new SignatureVerifier(List.of()).verify(header(v1), body, at(t))).isFalse();
        assertThat(new SignatureVerifier(List.of(" ", "")).verify(header(v1), body, at(t))).isFalse();
    }

    @Test
    void theIndependentSignerAgreesWithTheContractVectorAndTheVerifier() {
        assertThat(Webhooks.sign(secret, t, body)).isEqualTo(header(v1));
        assertThat(SignatureVerifier.sign(secret, t, body)).isEqualTo(header(v1));
    }

    @Test
    void theVerifierNeverPrintsASecret() {
        assertThat(new SignatureVerifier(List.of(secret)).toString()).doesNotContain(secret);
    }
}
