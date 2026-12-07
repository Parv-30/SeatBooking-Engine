package dev.seatflow.platform.web;

import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

/** New correlation and trace ids, and W3C traceparent parsing. */
public final class Ids {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Pattern TRACEPARENT = Pattern.compile(
            "([0-9a-fA-F]{2})-([0-9a-fA-F]{32})-([0-9a-fA-F]{16})-[0-9a-fA-F]{2}(-.*)?");
    private static final Pattern ZEROES = Pattern.compile("0+");

    private Ids() {}

    public static String correlationId() {
        return UUID.randomUUID().toString();
    }

    /** 32 lower-case hex characters. */
    public static String traceId() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    /** The trace id of a valid traceparent header, otherwise null. */
    static String fromTraceparent(String header) {
        if (header == null) {
            return null;
        }
        var match = TRACEPARENT.matcher(header);
        if (!match.matches()
                || match.group(1).equals("ff")
                || ZEROES.matcher(match.group(2)).matches()
                || ZEROES.matcher(match.group(3)).matches()) {
            return null;
        }
        return match.group(2).toLowerCase(Locale.ROOT);
    }
}
