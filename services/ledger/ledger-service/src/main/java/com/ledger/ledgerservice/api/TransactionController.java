package com.ledger.ledgerservice.api;

import com.ledger.ledgerservice.api.dto.CreateTransactionRequest;
import com.ledger.ledgerservice.api.dto.TransactionResponse;
import com.ledger.ledgerservice.security.AccessForbiddenException;
import com.ledger.ledgerservice.security.AccountAccessGuard;
import com.ledger.ledgerservice.security.CallerContext;
import com.ledger.ledgerservice.service.InternalCallerRequiredException;
import com.ledger.ledgerservice.service.InvalidRequestException;
import com.ledger.ledgerservice.service.OnboardingService;
import com.ledger.ledgerservice.service.TransactionPoster;
import com.ledger.ledgerservice.service.TransactionService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;

/**
 * Public {@code POST /transactions}. Besides Bean Validation of the body, this is where the
 * caller-authorization rules live -- deliberately here and NOT in TransactionService /
 * TransactionPoster, because in-process callers (the FX saga, admin reversals) legitimately
 * post against clearing accounts and use internal idempotency keys:
 *
 * <ul>
 *   <li><b>Clearing accounts</b> ({@link TransactionPoster#isClearingAccount}) may only be
 *       debited (and, for {@code fx-clearing-*}, credited) by platform services -- clients may
 *       credit {@code external-clearing-*}, which is how a withdrawal starts -- identified by a non-blank
 *       {@value #INTERNAL_CALLER_HEADER} header. Clearing accounts skip the funds check, so
 *       without this any authenticated user could debit {@code external-clearing-USD} and mint
 *       money (bug C1). The API gateway strips {@value #INTERNAL_CALLER_HEADER} from every
 *       external request, so only service-to-service calls (e.g. gateway-simulator) carry it.</li>
 *   <li><b>Reserved Idempotency-Key prefixes</b> used by internal postings likewise require the
 *       header, so a client cannot pre-claim a key such as {@code admin-reversal-<id>} and make
 *       the internal posting fail with 409 forever (bug M2). {@code hold-capture-} keys are also
 *       accepted when the request carries {@value #CAPTURE_HOLD_ID_HEADER}, which is how Holds
 *       Service identifies its captures.</li>
 * </ul>
 *
 * <p><b>Account ownership.</b> Without {@value #INTERNAL_CALLER_HEADER}, an ordinary USER
 * (verified bearer token without the {@code admin} role, see {@link CallerContext}) must own
 * {@code debitAccountRef} (its {@code owner_username} equals the token's
 * {@code preferred_username}) or the request is rejected with 403 -- so alice cannot debit bob.
 * A USER's {@value #CAPTURE_HOLD_ID_HEADER} is ignored: it opens neither another account, nor the
 * reserved capture keys, nor the held funds. ADMIN may debit any non-clearing account; a request
 * with no Authorization header at all is a trusted internal call and keeps the rules above only.
 */
@RestController
@RequestMapping("/transactions")
public class TransactionController {

    static final String INTERNAL_CALLER_HEADER = "X-Internal-Caller";
    static final String CAPTURE_HOLD_ID_HEADER = "X-Capture-Hold-Id";

    private static final String HOLD_CAPTURE_KEY_PREFIX = "hold-capture-";
    private static final String EXTERNAL_CLEARING_PREFIX = "external-clearing-";

    /**
     * Idempotency-Key prefixes used by internal postings: admin reversals (this service), FX saga
     * legs/compensation (this service, {@code fx-leg1-}/{@code fx-leg2-}/{@code fx-compensate-}),
     * Gateway Simulator ({@code external-deposit-}, {@code external-withdrawal-reversal-}) and
     * Holds Service captures ({@code hold-capture-}) and first-login welcome deposits
     * ({@code welcome-}, OnboardingService).
     */
    private static final List<String> RESERVED_IDEMPOTENCY_KEY_PREFIXES = List.of(
            TransactionService.ADMIN_REVERSAL_KEY_PREFIX, "fx-", "external-", HOLD_CAPTURE_KEY_PREFIX,
            OnboardingService.WELCOME_KEY_PREFIX);

    /** Matches transactions.idempotency_key VARCHAR(255). */
    private static final int MAX_IDEMPOTENCY_KEY_LENGTH = 255;

    static final String NOT_YOUR_ACCOUNT_MESSAGE = "You can only move money out of your own accounts";

    private final TransactionService transactionService;
    private final AccountAccessGuard accessGuard;

    public TransactionController(TransactionService transactionService, AccountAccessGuard accessGuard) {
        this.transactionService = transactionService;
        this.accessGuard = accessGuard;
    }

    @PostMapping
    public ResponseEntity<TransactionResponse> create(
            @Valid @RequestBody CreateTransactionRequest request,
            @RequestHeader("Idempotency-Key") String idempotencyKey,
            @RequestHeader(value = INTERNAL_CALLER_HEADER, required = false) String internalCaller,
            @RequestHeader(value = CAPTURE_HOLD_ID_HEADER, required = false) UUID captureHoldId,
            CallerContext caller) {

        if (idempotencyKey.isBlank() || idempotencyKey.length() > MAX_IDEMPOTENCY_KEY_LENGTH) {
            throw new InvalidRequestException(
                    "Idempotency-Key must be 1-" + MAX_IDEMPOTENCY_KEY_LENGTH + " characters");
        }
        if (request.debitAccountRef().equals(request.creditAccountRef())) {
            throw new InvalidRequestException("debitAccountRef and creditAccountRef must differ");
        }

        boolean isInternalCaller = internalCaller != null && !internalCaller.isBlank();
        UUID holdBeingCaptured = !isInternalCaller && caller.isRestrictedUser() ? null : captureHoldId;
        if (!isInternalCaller) {
            // Debiting a clearing account mints money (it skips the funds check), so that is
            // internal-only. Crediting external-clearing-* is the customer-initiated withdrawal
            // flow (debit own account -> credit the external rail, funds check applies to the
            // customer), so clients may do that. fx-clearing-* stays internal on both sides: only
            // the FX saga nets through it.
            boolean debitsClearing = TransactionPoster.isClearingAccount(request.debitAccountRef());
            boolean creditsClearing = TransactionPoster.isClearingAccount(request.creditAccountRef());
            boolean creditIsExternalRail = request.creditAccountRef().startsWith(EXTERNAL_CLEARING_PREFIX);
            if (debitsClearing || (creditsClearing && !creditIsExternalRail)) {
                throw new InternalCallerRequiredException(
                        "Clearing accounts can only be used by internal platform callers");
            }
            boolean holdCaptureKey = idempotencyKey.startsWith(HOLD_CAPTURE_KEY_PREFIX) && holdBeingCaptured != null;
            if (!holdCaptureKey && RESERVED_IDEMPOTENCY_KEY_PREFIXES.stream().anyMatch(idempotencyKey::startsWith)) {
                throw new InternalCallerRequiredException(
                        "Idempotency-Key uses a prefix reserved for internal platform callers");
            }
            if (caller.isRestrictedUser() && !accessGuard.canAccessAccount(caller, request.debitAccountRef())) {
                throw new AccessForbiddenException(NOT_YOUR_ACCOUNT_MESSAGE);
            }
        }

        TransactionResponse response = transactionService.postTransaction(request, idempotencyKey, holdBeingCaptured);

        HttpStatus status = response.replay() ? HttpStatus.OK : HttpStatus.CREATED;
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(status);
        if (response.replay()) {
            builder.header("X-Idempotent-Replay", "true");
        }
        return builder.body(response);
    }
}
