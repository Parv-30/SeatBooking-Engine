package dev.seatflow.booking.ticket;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParseException;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * The ticket signing keys: one {@code active} key that signs, plus any number of retired keys that still verify
 * (RFC 0002 section 8). Read from base64 of
 * {@code {"active":"k1","keys":{"k1":{"private":"<b64 PKCS8>","public":"<b64 X.509>"}}}}; a retired key may omit
 * {@code private}. Key material is never part of an error message or {@link #toString()}.
 */
public final class TicketKeyRing {

    /** A kid is a token segment: no dot, bounded, so it cannot break the token format. */
    static final Pattern KID = Pattern.compile("[A-Za-z0-9_-]{1,32}");
    private static final int MAX_KEYS = 32;
    private static final int MAX_INPUT = 64 * 1024;
    /** Strict: a repeated field would silently replace a key (the last one wins), so it is refused. */
    private static final ObjectMapper JSON = new ObjectMapper(
            JsonFactory.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build());

    private final String activeKid;
    private final PrivateKey activeKey;
    private final Map<String, PublicKey> publicKeys;

    private TicketKeyRing(String activeKid, PrivateKey activeKey, Map<String, PublicKey> publicKeys) {
        this.activeKid = activeKid;
        this.activeKey = activeKey;
        this.publicKeys = Map.copyOf(publicKeys);
    }

    /** Parses and validates the ring; any problem is an {@link IllegalStateException} that names the setting, never a key. */
    public static TicketKeyRing parse(String b64) {
        if (b64 == null || b64.isBlank()) {
            throw new IllegalStateException("TICKET_KEYS_JSON_B64 is not set: run `make env` (tools/devkeys -ticket) "
                    + "or set the ticket signing key ring");
        }
        if (b64.length() > MAX_INPUT) {
            throw invalid("too large");
        }
        try {
            JsonNode root = JSON.readTree(Base64.getDecoder().decode(b64.strip()));
            String active = text(root, "active");
            JsonNode keys = root.get("keys");
            if (keys == null || !keys.isObject() || keys.isEmpty() || keys.size() > MAX_KEYS) {
                throw invalid("keys must hold between 1 and " + MAX_KEYS + " entries");
            }
            Map<String, PublicKey> publics = new HashMap<>();
            PrivateKey activeKey = null;
            KeyFactory factory = KeyFactory.getInstance("Ed25519");
            Iterator<Map.Entry<String, JsonNode>> it = keys.fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> entry = it.next();
                String kid = entry.getKey();
                if (!KID.matcher(kid).matches()) {
                    throw invalid("a key id must match " + KID.pattern());
                }
                PublicKey pub = factory.generatePublic(new X509EncodedKeySpec(decode(entry.getValue(), "public", kid)));
                publics.put(kid, pub);
                JsonNode priv = entry.getValue().get("private");
                if (priv != null && !priv.isNull()) {
                    PrivateKey key = factory.generatePrivate(new PKCS8EncodedKeySpec(decode(entry.getValue(), "private", kid)));
                    requirePair(key, pub, kid);
                    if (kid.equals(active)) {
                        activeKey = key;
                    }
                }
            }
            if (!publics.containsKey(active)) {
                throw invalid("active key " + active + " is not in keys");
            }
            if (activeKey == null) {
                throw invalid("the active key " + active + " has no private key");
            }
            return new TicketKeyRing(active, activeKey, publics);
        } catch (IllegalStateException e) {
            throw e;
        } catch (JsonParseException e) {
            // not chained and not quoted: the parser's message can quote input
            throw invalid("not JSON, or a key id or field appears twice");
        } catch (Exception e) {
            // the cause is deliberately not chained: its message can quote input
            throw invalid("cannot be read (" + e.getClass().getSimpleName() + ")");
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || !value.isTextual() || !KID.matcher(value.asText()).matches()) {
            throw invalid(field + " must be a key id matching " + KID.pattern());
        }
        return value.asText();
    }

    private static byte[] decode(JsonNode key, String field, String kid) {
        JsonNode value = key.get(field);
        if (value == null || !value.isTextual()) {
            throw invalid("key " + kid + " has no " + field + " key");
        }
        return Base64.getDecoder().decode(value.asText());
    }

    /** A private key that does not match its public key would sign tokens nobody can verify: refuse at startup. */
    private static void requirePair(PrivateKey priv, PublicKey pub, String kid) throws GeneralSecurityException {
        byte[] probe = "seatflow-ticket-keycheck".getBytes(StandardCharsets.UTF_8);
        Signature signer = Signature.getInstance("Ed25519");
        signer.initSign(priv);
        signer.update(probe);
        byte[] signature = signer.sign();
        Signature verifier = Signature.getInstance("Ed25519");
        verifier.initVerify(pub);
        verifier.update(probe);
        if (!verifier.verify(signature)) {
            throw invalid("key " + kid + ": the private key does not match the public key");
        }
    }

    private static IllegalStateException invalid(String why) {
        return new IllegalStateException("TICKET_KEYS_JSON_B64 is invalid: " + why);
    }

    public String activeKid() {
        return activeKid;
    }

    PrivateKey activePrivateKey() {
        return activeKey;
    }

    /** The verification key of {@code kid}, active or retired. */
    Optional<PublicKey> publicKey(String kid) {
        return Optional.ofNullable(publicKeys.get(kid));
    }

    @Override
    public String toString() {
        return "TicketKeyRing[active=" + activeKid + ", keys=" + publicKeys.size() + "]";
    }
}
