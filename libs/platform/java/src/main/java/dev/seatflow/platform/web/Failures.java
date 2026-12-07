package dev.seatflow.platform.web;

import org.slf4j.Logger;

/**
 * Logs an exception by type and stack only. Messages are left out because they can be built from
 * request or event data (tokens, PII).
 */
public final class Failures {

    private static final int MAX_FRAMES = 30;
    private static final int MAX_CAUSES = 5;

    private Failures() {}

    public static void log(Logger log, Throwable error) {
        log.atError()
                .addKeyValue("exceptionType", error.getClass().getName())
                .addKeyValue("stack", stack(error))
                .log("request failed");
    }

    public static String stack(Throwable error) {
        StringBuilder out = new StringBuilder();
        Throwable current = error;
        for (int cause = 0; current != null && cause < MAX_CAUSES; cause++, current = current.getCause()) {
            out.append(cause == 0 ? "" : "caused by ").append(current.getClass().getName()).append('\n');
            StackTraceElement[] frames = current.getStackTrace();
            for (int i = 0; i < Math.min(frames.length, MAX_FRAMES); i++) {
                out.append("  at ").append(frames[i]).append('\n');
            }
        }
        return out.toString();
    }
}
