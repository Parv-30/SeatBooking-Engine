package com.ledger.gatewaysimulator.api.error;

import com.ledger.gatewaysimulator.api.DepositNotFoundException;
import com.ledger.gatewaysimulator.ledger.LedgerRejectedException;
import com.ledger.gatewaysimulator.ledger.LedgerServiceUnavailableException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.net.URI;
import java.util.stream.Collectors;

/**
 * Maps every known failure to an RFC 7807 problem body. Each body also carries an {@code error}
 * property holding the message, for compatibility with clients of the old {@code {"error": ...}}
 * shape.
 */
@RestControllerAdvice
public class ApiExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(DepositNotFoundException.class)
    public ResponseEntity<ProblemDetail> handleDepositNotFound(DepositNotFoundException e) {
        return problem(HttpStatus.NOT_FOUND, "Deposit not found", e.getMessage());
    }

    @ExceptionHandler(WithdrawalNotYetSubmittedException.class)
    public ResponseEntity<ProblemDetail> handleWithdrawalNotYetSubmitted(WithdrawalNotYetSubmittedException e) {
        return problem(HttpStatus.CONFLICT, "Withdrawal not yet submitted", e.getMessage());
    }

    @ExceptionHandler(WithdrawalNotFoundException.class)
    public ResponseEntity<ProblemDetail> handleWithdrawalNotFound(WithdrawalNotFoundException e) {
        return problem(HttpStatus.NOT_FOUND, "Withdrawal not found", e.getMessage());
    }

    @ExceptionHandler(WithdrawalStateConflictException.class)
    public ResponseEntity<ProblemDetail> handleWithdrawalStateConflict(WithdrawalStateConflictException e) {
        return problem(HttpStatus.CONFLICT, "Withdrawal already resolved", e.getMessage());
    }

    @ExceptionHandler(InvalidWithdrawalOutcomeException.class)
    public ResponseEntity<ProblemDetail> handleInvalidOutcome(InvalidWithdrawalOutcomeException e) {
        return problem(HttpStatus.BAD_REQUEST, "Invalid withdrawal outcome", e.getMessage());
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ProblemDetail> handleValidation(MethodArgumentNotValidException e) {
        String detail = e.getBindingResult().getFieldErrors().stream()
                .map(fe -> fe.getField() + ": " + fe.getDefaultMessage())
                .sorted()
                .collect(Collectors.joining("; "));
        return problem(HttpStatus.BAD_REQUEST, "Invalid request", detail);
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ProblemDetail> handleUnreadable(HttpMessageNotReadableException e) {
        return problem(HttpStatus.BAD_REQUEST, "Malformed request body", "Request body is missing or not valid JSON");
    }

    /** M24: the ledger definitively refused a posting this service needed to make. */
    @ExceptionHandler(LedgerRejectedException.class)
    public ResponseEntity<ProblemDetail> handleLedgerRejected(LedgerRejectedException e) {
        log.error("Ledger Service rejected a request: {}", e.getMessage());
        ResponseEntity<ProblemDetail> response = problem(HttpStatus.BAD_GATEWAY, "Ledger Service rejected the request",
                e.getMessage());
        response.getBody().setProperty("ledgerStatus", e.getStatusCode());
        return response;
    }

    /** M24 / H14: the ledger was unreachable or failed transiently; the caller should retry. */
    @ExceptionHandler(LedgerServiceUnavailableException.class)
    public ResponseEntity<ProblemDetail> handleLedgerUnavailable(LedgerServiceUnavailableException e) {
        log.warn("Ledger Service unavailable: {}", e.getMessage());
        ProblemDetail body = problemBody(HttpStatus.SERVICE_UNAVAILABLE, "Ledger Service unavailable",
                e.getMessage());
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header(HttpHeaders.RETRY_AFTER, "5")
                .body(body);
    }

    private static ResponseEntity<ProblemDetail> problem(HttpStatus status, String title, String detail) {
        return ResponseEntity.status(status).body(problemBody(status, title, detail));
    }

    private static ProblemDetail problemBody(HttpStatus status, String title, String detail) {
        ProblemDetail body = ProblemDetail.forStatusAndDetail(status, detail);
        // Spring 7 leaves "type" out unless it is set; clients have always received it.
        body.setType(URI.create("about:blank"));
        body.setTitle(title);
        body.setProperty("error", detail);
        return body;
    }
}
