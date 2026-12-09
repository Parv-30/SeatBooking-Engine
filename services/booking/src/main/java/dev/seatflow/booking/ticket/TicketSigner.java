package dev.seatflow.booking.ticket;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.Signature;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Signs and verifies ticket QR tokens {@code v1.<ticketId>.<kid>.<base64url signature>}: Ed25519 over
 * {@code "seatflow-ticket-v1|" + ticketId + "|" + kid}. The kid is part of the signed text, so it cannot be swapped.
 * Tokens are computed on demand and never stored, logged or put in an event.
 */
@Component
public class TicketSigner {

    static final String VERSION = "v1";
    private static final String DOMAIN = "seatflow-ticket-v1|";
    private static final int SIGNATURE_BYTES = 64;
    private static final int MAX_TOKEN = 256;
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER = Base64.getUrlDecoder();

    private final TicketKeyRing ring;

    public TicketSigner(TicketKeyRing ring) {
        this.ring = ring;
    }

    public String sign(UUID ticketId) {
        String kid = ring.activeKid();
        try {
            Signature signer = Signature.getInstance("Ed25519");
            signer.initSign(ring.activePrivateKey());
            signer.update(message(ticketId, kid));
            return VERSION + "." + ticketId + "." + kid + "." + ENCODER.encodeToString(signer.sign());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("ticket signing failed", e);
        }
    }

    /** The ticket id of a token this ring signed (with the active key or a retired one), or empty for anything else. */
    public Optional<UUID> verify(String token) {
        if (token == null || token.length() > MAX_TOKEN) {
            return Optional.empty();
        }
        String[] parts = token.split("\\.", -1);
        if (parts.length != 4 || !VERSION.equals(parts[0]) || !TicketKeyRing.KID.matcher(parts[2]).matches()) {
            return Optional.empty();
        }
        try {
            UUID ticketId = UUID.fromString(parts[1]);
            if (!ticketId.toString().equals(parts[1])) {
                return Optional.empty(); // UUID.fromString accepts non-canonical forms; the signed text must match exactly
            }
            byte[] signature = DECODER.decode(parts[3]);
            if (signature.length != SIGNATURE_BYTES || !ENCODER.encodeToString(signature).equals(parts[3])) {
                return Optional.empty();
            }
            var key = ring.publicKey(parts[2]);
            if (key.isEmpty()) {
                return Optional.empty();
            }
            Signature verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(key.get());
            verifier.update(message(ticketId, parts[2]));
            return verifier.verify(signature) ? Optional.of(ticketId) : Optional.empty();
        } catch (IllegalArgumentException | GeneralSecurityException e) {
            return Optional.empty();
        }
    }

    private static byte[] message(UUID ticketId, String kid) {
        return (DOMAIN + ticketId + "|" + kid).getBytes(StandardCharsets.UTF_8);
    }
}
