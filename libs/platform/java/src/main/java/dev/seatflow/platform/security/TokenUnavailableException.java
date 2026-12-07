package dev.seatflow.platform.security;

/** No usable service token right now. The call that needed it can be retried later. */
public class TokenUnavailableException extends RuntimeException {

    TokenUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
