package com.ledger.ledgerservice.api.error;

import com.ledger.ledgerservice.service.AccountNotActiveException;
import com.ledger.ledgerservice.service.AccountNotFoundException;
import com.ledger.ledgerservice.service.AccountRefAlreadyExistsException;
import com.ledger.ledgerservice.service.AlreadyOnboardedException;
import com.ledger.ledgerservice.holds.HoldsServiceUnavailableException;
import com.ledger.ledgerservice.service.IdempotencyConflictException;
import com.ledger.ledgerservice.service.InsufficientFundsException;
import com.ledger.ledgerservice.service.CannotReverseAReversalException;
import com.ledger.ledgerservice.service.ReservedAccountRefException;
import com.ledger.ledgerservice.service.ReversalBlockedException;
import com.ledger.ledgerservice.service.TransactionAlreadyReversedException;
import com.ledger.ledgerservice.service.TransactionNotFoundException;
import com.ledger.ledgerservice.service.CurrencyMismatchException;
import com.ledger.ledgerservice.service.InternalCallerRequiredException;
import com.ledger.ledgerservice.service.InvalidRequestException;
import com.ledger.ledgerservice.security.AccessForbiddenException;
import com.ledger.ledgerservice.security.InvalidTokenException;
import com.ledger.ledgerservice.security.TokenVerificationUnavailableException;
import com.ledger.ledgerservice.service.WalletNotFoundException;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.Map;

@RestControllerAdvice
public class ApiExceptionHandler {

    @ExceptionHandler(AccountNotFoundException.class)
    public ResponseEntity<Map<String, String>> handleNotFound(AccountNotFoundException e) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
    }

    @ExceptionHandler(TransactionNotFoundException.class)
    public ResponseEntity<Map<String, String>> handleTransactionNotFound(TransactionNotFoundException e) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
    }

    @ExceptionHandler(WalletNotFoundException.class)
    public ResponseEntity<Map<String, String>> handleWalletNotFound(WalletNotFoundException e) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
    }

    @ExceptionHandler(InvalidTokenException.class)
    public ResponseEntity<Map<String, String>> handleInvalidToken(InvalidTokenException e) {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                .header(HttpHeaders.WWW_AUTHENTICATE, "Bearer error=\"invalid_token\"")
                .body(Map.of("error", e.getMessage()));
    }

    @ExceptionHandler(TokenVerificationUnavailableException.class)
    public ResponseEntity<Map<String, String>> handleTokenVerificationUnavailable(TokenVerificationUnavailableException e) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("error", e.getMessage()));
    }

    @ExceptionHandler(AccessForbiddenException.class)
    public ResponseEntity<Map<String, String>> handleAccessForbidden(AccessForbiddenException e) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("error", e.getMessage()));
    }

    @ExceptionHandler(InsufficientFundsException.class)
    public ResponseEntity<Map<String, String>> handleInsufficientFunds(InsufficientFundsException e) {
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_CONTENT).body(Map.of("error", e.getMessage()));
    }

    @ExceptionHandler(IdempotencyConflictException.class)
    public ResponseEntity<Map<String, String>> handleConflict(IdempotencyConflictException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", e.getMessage()));
    }

    @ExceptionHandler(AccountNotActiveException.class)
    public ResponseEntity<Map<String, String>> handleAccountNotActive(AccountNotActiveException e) {
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_CONTENT).body(Map.of("error", e.getMessage()));
    }

    @ExceptionHandler(AccountRefAlreadyExistsException.class)
    public ResponseEntity<Map<String, String>> handleAccountRefAlreadyExists(AccountRefAlreadyExistsException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", e.getMessage()));
    }

    @ExceptionHandler(AlreadyOnboardedException.class)
    public ResponseEntity<Map<String, String>> handleAlreadyOnboarded(AlreadyOnboardedException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", e.getMessage()));
    }

    @ExceptionHandler(ReservedAccountRefException.class)
    public ResponseEntity<Map<String, String>> handleReservedAccountRef(ReservedAccountRefException e) {
        // 400, not 409: nothing already exists to conflict with -- the request itself is disallowed.
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(Map.of("error", e.getMessage()));
    }

    @ExceptionHandler(HoldsServiceUnavailableException.class)
    public ResponseEntity<Map<String, String>> handleHoldsServiceUnavailable(HoldsServiceUnavailableException e) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("error", e.getMessage()));
    }

    @ExceptionHandler(TransactionAlreadyReversedException.class)
    public ResponseEntity<Map<String, String>> handleTransactionAlreadyReversed(TransactionAlreadyReversedException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", e.getMessage()));
    }

    @ExceptionHandler(CannotReverseAReversalException.class)
    public ResponseEntity<Map<String, String>> handleCannotReverseAReversal(CannotReverseAReversalException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", e.getMessage()));
    }

    @ExceptionHandler(ReversalBlockedException.class)
    public ResponseEntity<Map<String, String>> handleReversalBlocked(ReversalBlockedException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", e.getMessage()));
    }

    @ExceptionHandler(CurrencyMismatchException.class)
    public ResponseEntity<Map<String, String>> handleCurrencyMismatch(CurrencyMismatchException e) {
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_CONTENT).body(Map.of("error", e.getMessage()));
    }

    @ExceptionHandler(InternalCallerRequiredException.class)
    public ResponseEntity<Map<String, String>> handleInternalCallerRequired(InternalCallerRequiredException e) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("error", e.getMessage()));
    }

    @ExceptionHandler(InvalidRequestException.class)
    public ResponseEntity<Map<String, String>> handleInvalidRequest(InvalidRequestException e) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(Map.of("error", e.getMessage()));
    }

    /** Bean Validation failure on a {@code @Valid @RequestBody}: 400 listing the offending fields. */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Map<String, String>> handleValidation(MethodArgumentNotValidException e) {
        String detail = e.getBindingResult().getFieldErrors().stream()
                .map(fe -> fe.getField() + " " + fe.getDefaultMessage())
                .sorted()
                .collect(java.util.stream.Collectors.joining("; "));
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(Map.of("error", detail.isEmpty() ? "Invalid request" : "Invalid request: " + detail));
    }

    /**
     * Account balance arithmetic uses Math.addExact/subtractExact (see Account), so a posting
     * that would overflow a {@code long} balance fails instead of silently wrapping around.
     */
    @ExceptionHandler(ArithmeticException.class)
    public ResponseEntity<Map<String, String>> handleArithmeticOverflow(ArithmeticException e) {
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_CONTENT)
                .body(Map.of("error", "Amount would overflow an account balance"));
    }
}
