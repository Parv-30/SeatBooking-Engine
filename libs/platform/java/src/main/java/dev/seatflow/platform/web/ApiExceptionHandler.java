package dev.seatflow.platform.web;

import dev.seatflow.platform.admin.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

/** Turns every error of a controller into {@code {code, message}}. A service's own advice wins. */
@RestControllerAdvice
@Order(Ordered.LOWEST_PRECEDENCE)
public class ApiExceptionHandler extends ResponseEntityExceptionHandler {

    private static final Logger LOG = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @Override
    protected ResponseEntity<Object> handleExceptionInternal(
            Exception ex, Object body, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        if (status.is5xxServerError()) {
            Failures.log(LOG, ex);
        }
        return new ResponseEntity<>(ErrorBody.of(status), headers, status);
    }

    @ExceptionHandler(AccessDeniedException.class)
    ResponseEntity<ErrorBody> forbidden(AccessDeniedException e) {
        return respond(HttpStatus.FORBIDDEN);
    }

    @ExceptionHandler(AuthenticationException.class)
    ResponseEntity<ErrorBody> unauthorized(AuthenticationException e) {
        return respond(HttpStatus.UNAUTHORIZED);
    }

    @ExceptionHandler(ApiException.class)
    ResponseEntity<ErrorBody> api(ApiException e) {
        HttpStatus status = HttpStatus.resolve(e.status());
        if (status == null || status.is5xxServerError()) {
            Failures.log(LOG, e);
        }
        // The code is a constant; the message is the status text, never exception text.
        String message = status == null ? "request failed" : status.getReasonPhrase();
        return ResponseEntity.status(e.status()).body(new ErrorBody(e.code(), message));
    }

    /**
     * A lost optimistic-lock race is a conflict, not a database that is away, although Spring counts it as transient:
     * it is answered like any unexpected error. A service that means 409 by it says so in its own advice, which wins.
     */
    @ExceptionHandler(OptimisticLockingFailureException.class)
    ResponseEntity<ErrorBody> optimisticLock(OptimisticLockingFailureException e) {
        return unexpected(e);
    }

    /**
     * The database is away or cannot take the work right now (no connection, lost connection, timeout, lock): 503,
     * so the caller (also the payment provider with its webhook) knows to come back.
     */
    @ExceptionHandler({CannotCreateTransactionException.class, DataAccessResourceFailureException.class,
            TransientDataAccessException.class, RecoverableDataAccessException.class, TransactionSystemException.class})
    ResponseEntity<ErrorBody> databaseUnavailable(Exception e) {
        Failures.log(LOG, e);
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(new ErrorBody("DB_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE.getReasonPhrase()));
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<ErrorBody> unexpected(Exception e) {
        ResponseStatus declared = AnnotatedElementUtils.findMergedAnnotation(e.getClass(), ResponseStatus.class);
        if (declared != null) {
            return respond(declared.code());
        }
        Failures.log(LOG, e);
        return respond(HttpStatus.INTERNAL_SERVER_ERROR);
    }

    private static ResponseEntity<ErrorBody> respond(HttpStatus status) {
        return ResponseEntity.status(status).body(ErrorBody.of(status));
    }
}
