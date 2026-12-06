package com.ledger.ledgerservice.service;

import com.ledger.ledgerservice.domain.Account;
import com.ledger.ledgerservice.domain.AccountStatus;
import com.ledger.ledgerservice.repository.AccountRepository;
import com.ledger.ledgerservice.repository.EntryRepository;
import com.ledger.ledgerservice.repository.TransactionRepository;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** {@code WELCOME_DEPOSIT_MINOR=0}: onboarding opens the account and posts no welcome deposit. */
class OnboardingServiceDisabledDepositTest {

    @Test
    void aZeroWelcomeDepositOpensTheAccountWithoutPostingAnything() {
        AccountService accountService = mock(AccountService.class);
        TransactionService transactionService = mock(TransactionService.class);
        AccountRepository accountRepository = mock(AccountRepository.class);
        TransactionRepository transactionRepository = mock(TransactionRepository.class);
        EntryRepository entryRepository = mock(EntryRepository.class);
        PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
        when(transactionManager.getTransaction(any())).thenReturn(mock(TransactionStatus.class));

        Account clearing = new Account(UUID.randomUUID(), "external-clearing-USD", null, "USD", 0L, AccountStatus.ACTIVE, null, null);
        Account owned = new Account(UUID.randomUUID(), "dora-usd", null, "USD", 0L, AccountStatus.ACTIVE, UUID.randomUUID(), "dora");
        when(accountRepository.findByAccountRef("external-clearing-USD")).thenReturn(Optional.of(clearing));
        when(transactionRepository.findByIdempotencyKey(any())).thenReturn(Optional.empty());
        when(accountRepository.findByOwnerUsernameOrderByAccountRefAsc("dora")).thenReturn(List.of(owned));
        when(entryRepository.existsByAccountId(owned.getId())).thenReturn(false);

        OnboardingService service = new OnboardingService(accountService, transactionService, accountRepository,
                transactionRepository, entryRepository, mock(JdbcTemplate.class), transactionManager, 0L);
        service.onboard("dora", "USD");

        verifyNoInteractions(transactionService);
        verify(accountService).getAccount("dora-usd");
    }
}
