package com.ledger.ledgerservice.api;

import com.ledger.ledgerservice.api.dto.EntryResponse;
import com.ledger.ledgerservice.api.dto.TransactionDetailResponse;
import com.ledger.ledgerservice.api.dto.TransactionSummaryResponse;
import com.ledger.ledgerservice.security.AccountAccessGuard;
import com.ledger.ledgerservice.security.CallerContext;
import com.ledger.ledgerservice.service.AccountNotFoundException;
import com.ledger.ledgerservice.service.InvalidRequestException;
import com.ledger.ledgerservice.service.TransactionNotFoundException;
import com.ledger.ledgerservice.service.TransactionService;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Transaction reads, scoped by {@link CallerContext}: an ordinary USER must name one of their
 * own accounts when listing, and can only fetch a transaction that touches one of their
 * accounts (404 otherwise, like a missing one). Reversal is unchanged: the API gateway restricts
 * it to admins.
 */
@RestController
public class TransactionQueryController {

    private final TransactionService transactionService;
    private final AccountAccessGuard accessGuard;

    public TransactionQueryController(TransactionService transactionService, AccountAccessGuard accessGuard) {
        this.transactionService = transactionService;
        this.accessGuard = accessGuard;
    }

    @GetMapping("/transactions")
    public ResponseEntity<List<TransactionSummaryResponse>> list(
            @RequestParam(value = "accountRef", required = false) String accountRef,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "since", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant since,
            @RequestParam(value = "until", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant until,
            CallerContext caller) {
        if (caller.isRestrictedUser()) {
            if (accountRef == null || accountRef.isBlank()) {
                throw new InvalidRequestException("accountRef is required");
            }
            if (!accessGuard.canAccessAccount(caller, accountRef)) {
                throw new AccountNotFoundException(accountRef);
            }
        }
        return ResponseEntity.ok(transactionService.listTransactions(accountRef, status, since, until));
    }

    @GetMapping("/transactions/{id}")
    public ResponseEntity<TransactionDetailResponse> get(@PathVariable("id") UUID id, CallerContext caller) {
        TransactionDetailResponse detail = transactionService.getTransaction(id);
        if (caller.isRestrictedUser() && detail.entries().stream()
                .map(EntryResponse::accountRef)
                .noneMatch(ref -> accessGuard.canAccessAccount(caller, ref))) {
            throw new TransactionNotFoundException(id);
        }
        return ResponseEntity.ok(detail);
    }

    @PostMapping("/transactions/{id}/reverse")
    public ResponseEntity<TransactionSummaryResponse> reverse(@PathVariable("id") UUID id) {
        return ResponseEntity.status(HttpStatus.CREATED).body(transactionService.reverseTransaction(id));
    }
}
