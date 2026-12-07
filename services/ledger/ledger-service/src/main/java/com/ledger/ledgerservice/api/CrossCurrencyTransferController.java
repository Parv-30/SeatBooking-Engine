package com.ledger.ledgerservice.api;

import com.ledger.ledgerservice.fx.CreateCrossCurrencyTransferRequest;
import com.ledger.ledgerservice.fx.CrossCurrencyTransferService;
import com.ledger.ledgerservice.fx.PendingFxTransferResponse;
import com.ledger.ledgerservice.fx.PendingFxTransferStatus;
import com.ledger.ledgerservice.security.AccessForbiddenException;
import com.ledger.ledgerservice.security.AccountAccessGuard;
import com.ledger.ledgerservice.security.CallerContext;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
@ConditionalOnProperty(name = "fx.enabled", havingValue = "true", matchIfMissing = true)
public class CrossCurrencyTransferController {

    private final CrossCurrencyTransferService crossCurrencyTransferService;
    private final AccountAccessGuard accessGuard;

    public CrossCurrencyTransferController(CrossCurrencyTransferService crossCurrencyTransferService,
                                           AccountAccessGuard accessGuard) {
        this.crossCurrencyTransferService = crossCurrencyTransferService;
        this.accessGuard = accessGuard;
    }

    /**
     * An ordinary USER (see {@link CallerContext}) must own {@code sourceAccountRef} (403
     * otherwise); a missing source ref is left to the service's own 400 validation. ADMIN and
     * internal callers are not ownership-restricted.
     */
    @PostMapping("/transfers/cross-currency")
    public ResponseEntity<PendingFxTransferResponse> transfer(
            @RequestBody CreateCrossCurrencyTransferRequest request, CallerContext caller) {
        if (caller.isRestrictedUser() && request.sourceAccountRef() != null && !request.sourceAccountRef().isBlank()
                && !accessGuard.canAccessAccount(caller, request.sourceAccountRef())) {
            throw new AccessForbiddenException(TransactionController.NOT_YOUR_ACCOUNT_MESSAGE);
        }
        PendingFxTransferResponse response = crossCurrencyTransferService.transfer(request);
        return ResponseEntity.status(httpStatusFor(response.status())).body(response);
    }

    /**
     * <ul>
     *   <li>{@code COMPLETED} -> 200: money reached the destination.</li>
     *   <li>{@code COMPENSATED} / {@code FAILED} -> 422: the request was well-formed but the money
     *       movement could not be carried out (FAILED: nothing moved; COMPENSATED: the source
     *       debit was reversed), matching how InsufficientFunds / AccountNotActive are reported.</li>
     *   <li>any in-progress status ({@code PENDING}, {@code LEG1_POSTED}, {@code LEG2_POSTED},
     *       {@code COMPENSATING}) -> 202 (M12): e.g. a replay of a key whose saga is still running,
     *       or a saga the recovery sweep must finish. Retrying the same key later returns the
     *       final state.</li>
     * </ul>
     * The body always carries the full PendingFxTransferResponse, including errorMessage.
     */
    static HttpStatus httpStatusFor(String status) {
        return switch (PendingFxTransferStatus.valueOf(status)) {
            case COMPLETED -> HttpStatus.OK;
            case COMPENSATED, FAILED -> HttpStatus.UNPROCESSABLE_CONTENT;
            case PENDING, LEG1_POSTED, LEG2_POSTED, COMPENSATING -> HttpStatus.ACCEPTED;
        };
    }
}
