package com.ledger.gatewaysimulator.card;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** The card routes answer {@code {code, message}}, like tokenization. */
@RestControllerAdvice(assignableTypes = {ChargeController.class, OperationController.class})
class CardErrorHandler {

    @ExceptionHandler(CardApiException.class)
    ResponseEntity<TokenController.ErrorBody> refused(CardApiException e) {
        return ResponseEntity.status(e.status())
                .contentType(MediaType.APPLICATION_JSON)
                .body(new TokenController.ErrorBody(e.code(), e.getMessage()));
    }
}
