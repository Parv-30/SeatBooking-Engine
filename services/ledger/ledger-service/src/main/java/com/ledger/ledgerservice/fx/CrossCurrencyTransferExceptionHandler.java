package com.ledger.ledgerservice.fx;

import com.ledger.ledgerservice.api.CrossCurrencyTransferController;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.Map;

/**
 * Exception-to-HTTP mappings for the cross-currency endpoint only. Scoped to
 * {@link CrossCurrencyTransferController} and ordered ahead of the shared
 * {@code ApiExceptionHandler}, so it never changes behaviour of other endpoints; exceptions not
 * handled here (AccountNotFound -> 404, etc.) still fall through to the shared handler.
 */
@RestControllerAdvice(assignableTypes = CrossCurrencyTransferController.class)
@Order(Ordered.HIGHEST_PRECEDENCE)
public class CrossCurrencyTransferExceptionHandler {

    @ExceptionHandler(InvalidCrossCurrencyTransferException.class)
    public ResponseEntity<Map<String, String>> handleInvalid(InvalidCrossCurrencyTransferException e) {
        return error(HttpStatus.BAD_REQUEST, e);
    }

    @ExceptionHandler({UnprocessableFxTransferException.class, FxRateNotAvailableException.class})
    public ResponseEntity<Map<String, String>> handleUnprocessable(RuntimeException e) {
        return error(HttpStatus.UNPROCESSABLE_CONTENT, e);
    }

    @ExceptionHandler(FxIdempotencyConflictException.class)
    public ResponseEntity<Map<String, String>> handleConflict(FxIdempotencyConflictException e) {
        return error(HttpStatus.CONFLICT, e);
    }

    @ExceptionHandler(FxServiceUnavailableException.class)
    public ResponseEntity<Map<String, String>> handleFxUnavailable(FxServiceUnavailableException e) {
        return error(HttpStatus.SERVICE_UNAVAILABLE, e);
    }

    private static ResponseEntity<Map<String, String>> error(HttpStatus status, RuntimeException e) {
        return ResponseEntity.status(status).body(Map.of("error", String.valueOf(e.getMessage())));
    }
}
