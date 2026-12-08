package com.ledger.ledgerservice.merchant;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.LinkedHashMap;
import java.util.Map;

@RestControllerAdvice
@ConditionalOnProperty(name = "ledger.merchant.enabled", havingValue = "true")
public class ProviderErrorHandler {

    @ExceptionHandler(ProviderError.class)
    public ResponseEntity<Map<String, Object>> handle(ProviderError error) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", error.code());
        body.put("message", error.getMessage());
        error.extra().forEach(body::putIfAbsent);
        return ResponseEntity.status(error.status()).contentType(MediaType.APPLICATION_JSON).body(body);
    }
}
