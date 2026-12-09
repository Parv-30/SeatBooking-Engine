package dev.seatflow.platform.admin;

/**
 * A business failure with the HTTP status and the machine-readable code the client sees
 * ({@code {code, message}}). The code is a constant such as {@code SLAB_CLOSED}, never input.
 */
public class ApiException extends RuntimeException {

    private final int status;
    private final String code;

    private static final java.util.regex.Pattern CODE = java.util.regex.Pattern.compile("[A-Za-z0-9_.:-]{1,128}");

    public ApiException(int status, String code) {
        super(validCode(code));
        if (status < 400 || status > 599) {
            throw new IllegalArgumentException("ApiException: status must be 400-599");
        }
        this.status = status;
        this.code = code;
    }

    private static String validCode(String code) {
        if (code == null || !CODE.matcher(code).matches()) {
            throw new IllegalArgumentException("ApiException: code must match [A-Za-z0-9_.:-]{1,128}");
        }
        return code;
    }

    public int status() {
        return status;
    }

    public String code() {
        return code;
    }
}
