package dev.seatflow.booking.testsupport;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Base64;

/** Throwaway Ed25519 key rings in the format of TICKET_KEYS_JSON_B64, for tests only. */
public final class TicketKeys {

    private static final ObjectMapper JSON = new ObjectMapper();

    private TicketKeys() {
    }

    public static KeyPair pair() {
        try {
            return KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** A ring entry; {@code withPrivate=false} makes a retired verification-only key. */
    public static ObjectNode entry(KeyPair pair, boolean withPrivate) {
        ObjectNode node = JSON.createObjectNode();
        if (withPrivate) {
            node.put("private", Base64.getEncoder().encodeToString(pair.getPrivate().getEncoded()));
        }
        node.put("public", Base64.getEncoder().encodeToString(pair.getPublic().getEncoded()));
        return node;
    }

    public static String ring(String active, ObjectNode keys) {
        ObjectNode root = JSON.createObjectNode().put("active", active);
        root.set("keys", keys);
        return b64(root.toString());
    }

    public static String b64(String json) {
        return Base64.getEncoder().encodeToString(json.getBytes(StandardCharsets.UTF_8));
    }

    /** A fresh one-key ring ({@code k1} active). */
    public static String singleKeyRing() {
        ObjectNode keys = JSON.createObjectNode();
        keys.set("k1", entry(pair(), true));
        return ring("k1", keys);
    }
}
