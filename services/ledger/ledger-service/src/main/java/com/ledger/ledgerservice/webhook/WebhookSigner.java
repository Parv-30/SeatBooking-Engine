package com.ledger.ledgerservice.webhook;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.security.GeneralSecurityException;
import java.util.HexFormat;
import java.util.List;

import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * The {@code X-Ledger-Signature} header: {@code t=<unix>,v1=<hex HMAC-SHA256(secret, t.body)>}, with
 * one {@code v1} per secret while a secret is being rotated.
 */
public final class WebhookSigner {

    private WebhookSigner() {
    }

    public static String header(List<byte[]> secrets, long t, byte[] rawBody) {
        StringBuilder header = new StringBuilder("t=").append(t);
        for (byte[] secret : secrets) {
            try {
                Mac mac = Mac.getInstance("HmacSHA256");
                mac.init(new SecretKeySpec(secret, "HmacSHA256"));
                mac.update((t + ".").getBytes(UTF_8));
                mac.update(rawBody);
                header.append(",v1=").append(HexFormat.of().formatHex(mac.doFinal()));
            } catch (GeneralSecurityException e) {
                throw new IllegalStateException("HmacSHA256 is unavailable", e);
            }
        }
        return header.toString();
    }
}
