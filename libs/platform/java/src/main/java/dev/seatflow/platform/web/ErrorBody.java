package dev.seatflow.platform.web;

import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;

/** The error body of every SeatFlow service. */
public record ErrorBody(String code, String message) {

    /** The default body for a status: its name as code, never exception text. */
    static ErrorBody of(HttpStatusCode status) {
        HttpStatus known = HttpStatus.resolve(status.value());
        if (known == null) {
            return new ErrorBody("ERROR", "request failed");
        }
        if (known == HttpStatus.INTERNAL_SERVER_ERROR) {
            return new ErrorBody("INTERNAL", "internal error");
        }
        return new ErrorBody(known.name(), known.getReasonPhrase());
    }

    /** Writes the body from a filter. {@code code} and {@code message} must be constants. */
    public static void write(HttpServletResponse response, int status, String code, String message)
            throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        byte[] body = ("{\"code\":\"" + code + "\",\"message\":\"" + message + "\"}")
                .getBytes(StandardCharsets.UTF_8);
        response.setContentLength(body.length);
        response.getOutputStream().write(body);
    }
}
