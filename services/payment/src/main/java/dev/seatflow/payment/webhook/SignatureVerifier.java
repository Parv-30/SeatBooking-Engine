package dev.seatflow.payment.webhook;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Checks {@code X-Ledger-Signature: t=<unix>,v1=<hex HMAC-SHA256(secret, t + "." + rawBody)>} (RFC 0002 9.7).
 * Two {@code v1} values are sent while the provider rotates its secret, and this side may hold two secrets: the
 * request is authentic when any signature equals the HMAC under any secret. Comparison is constant time and
 * never exits early; a timestamp more than five minutes from {@code now} is rejected (replay window). The
 * secrets are never logged and never part of {@link #toString()}.
 */
public final class SignatureVerifier {

    static final long TOLERANCE_SECONDS = 300;
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private final List<byte[]> secrets;

    public SignatureVerifier(List<String> secrets) {
        List<byte[]> keys = new ArrayList<>();
        for (String secret : secrets) {
            if (secret != null && !secret.isBlank()) {
                keys.add(secret.trim().getBytes(UTF_8));
            }
        }
        this.secrets = List.copyOf(keys);
    }

    /** A comma separated list (rotation): empty entries are dropped. */
    public static SignatureVerifier fromCsv(String csv) {
        return new SignatureVerifier(csv == null ? List.of() : List.of(csv.split(",")));
    }

    /** False for every request when no secret is configured: the endpoint fails closed. */
    public boolean configured() {
        return !secrets.isEmpty();
    }

    /** True only for a fresh, correctly signed body. {@code rawBody} is the exact bytes received. */
    public boolean verify(String header, byte[] rawBody, Instant now) {
        if (header == null || rawBody == null) {
            return false;
        }
        Long t = null;
        boolean seenT = false;
        List<byte[]> sigs = new ArrayList<>();
        for (String part : header.split(",", -1)) {
            String[] kv = part.trim().split("=", 2);
            if (kv.length != 2) {
                return false;
            }
            if (kv[0].equals("t")) {
                if (seenT) {
                    return false;                              // two timestamps: ambiguous, refuse
                }
                seenT = true;
                t = parseLongOrNull(kv[1]);
            } else if (kv[0].equals("v1")) {
                byte[] sig = hexOrNull(kv[1]);
                if (sig != null) {
                    sigs.add(sig);
                }
            }
        }
        if (t == null || sigs.isEmpty()) {
            return false;
        }
        long now0 = now.getEpochSecond();
        if (t < now0 - TOLERANCE_SECONDS || t > now0 + TOLERANCE_SECONDS) {
            return false;
        }
        boolean ok = false;
        byte[] prefix = (t + ".").getBytes(UTF_8);
        for (byte[] secret : secrets) {
            byte[] expected = hmacSha256(secret, prefix, rawBody);
            for (byte[] sig : sigs) {
                ok |= MessageDigest.isEqual(expected, sig);    // no early exit
            }
        }
        return ok;
    }

    /** The header a provider would send: used by tests and tools to sign. */
    public static String sign(String secret, long t, byte[] rawBody) {
        byte[] mac = hmacSha256(secret.getBytes(UTF_8), (t + ".").getBytes(UTF_8), rawBody);
        return "t=" + t + ",v1=" + hex(mac);
    }

    private static byte[] hmacSha256(byte[] secret, byte[] prefix, byte[] body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            mac.update(prefix);
            return mac.doFinal(body);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HMAC-SHA256 is not available", e);
        }
    }

    private static Long parseLongOrNull(String text) {
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static byte[] hexOrNull(String text) {
        if (text.isEmpty() || text.length() % 2 != 0) {
            return null;
        }
        byte[] out = new byte[text.length() / 2];
        for (int i = 0; i < out.length; i++) {
            int hi = Character.digit(text.charAt(2 * i), 16);
            int lo = Character.digit(text.charAt(2 * i + 1), 16);
            if (hi < 0 || lo < 0) {
                return null;
            }
            out[i] = (byte) (hi * 16 + lo);
        }
        return out;
    }

    private static String hex(byte[] bytes) {
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            out[2 * i] = HEX[(bytes[i] >> 4) & 0xf];
            out[2 * i + 1] = HEX[bytes[i] & 0xf];
        }
        return new String(out);
    }

    @Override
    public String toString() {
        return "SignatureVerifier[secrets=" + secrets.size() + "]";
    }
}
