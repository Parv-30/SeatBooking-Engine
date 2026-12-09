package dev.seatflow.platform.admin;

/**
 * A business failure with the HTTP status and the machine-readable code the client sees
 * ({@code {code, message}}). The code is a constant such as {@code SLAB_CLOSED}, never input.
 */
public class ApiException extends RuntimeException {

    private final int status;
    private final String code;

    public ApiException(int status, String code) {
        super(code);
        this.status = status;
        this.code = code;
    }

    public int status() {
        return status;
    }

    public String code() {
        return code;
    }
}
