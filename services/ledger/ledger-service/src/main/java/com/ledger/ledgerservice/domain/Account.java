package com.ledger.ledgerservice.domain;

import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "accounts")
public class Account {

    @Id
    private UUID id;

    @Column(name = "account_ref", nullable = false, unique = true)
    private String accountRef;

    @Column(name = "display_name")
    private String displayName;

    @JdbcTypeCode(SqlTypes.CHAR)
    @Column(nullable = false, columnDefinition = "char(3)")
    private String currency;

    @Column(name = "balance_minor", nullable = false)
    private long balanceMinor;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private AccountStatus status;

    @Version
    @Column(nullable = false)
    private long version;

    @Column(name = "account_group_id")
    private UUID accountGroupId;

    /**
     * Keycloak {@code preferred_username} of the owning end user; {@code null} = owned by nobody
     * (clearing/legacy accounts), which only ADMIN or internal callers may see or debit.
     */
    @Column(name = "owner_username", length = 128)
    private String ownerUsername;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected Account() {
        // JPA
    }

    public Account(UUID id, String accountRef, String displayName, String currency,
                   long balanceMinor, AccountStatus status, UUID accountGroupId) {
        this.id = id;
        this.accountRef = accountRef;
        this.displayName = displayName;
        this.currency = currency;
        this.balanceMinor = balanceMinor;
        this.status = status;
        this.accountGroupId = accountGroupId;
    }

    public Account(UUID id, String accountRef, String displayName, String currency,
                   long balanceMinor, AccountStatus status, UUID accountGroupId, String ownerUsername) {
        this(id, accountRef, displayName, currency, balanceMinor, status, accountGroupId);
        this.ownerUsername = ownerUsername;
    }

    public UUID getId() { return id; }
    public String getAccountRef() { return accountRef; }
    public String getDisplayName() { return displayName; }
    public String getCurrency() { return currency; }
    public long getBalanceMinor() { return balanceMinor; }
    public AccountStatus getStatus() { return status; }
    public long getVersion() { return version; }
    public UUID getAccountGroupId() { return accountGroupId; }
    public String getOwnerUsername() { return ownerUsername; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }

    @PrePersist
    void onCreate() {
        Instant now = Instant.now();
        this.createdAt = now;
        this.updatedAt = now;
    }

    @PreUpdate
    void onUpdate() {
        this.updatedAt = Instant.now();
    }

    /**
     * Uses {@link Math#subtractExact}: clearing accounts may run negative without limit, so a
     * silent {@code long} wrap-around here would turn a huge debit into a huge balance. Throws
     * {@link ArithmeticException} (mapped to 422 by ApiExceptionHandler) instead.
     */
    public void debit(long amountMinor) {
        this.balanceMinor = Math.subtractExact(this.balanceMinor, amountMinor);
    }

    /** See {@link #debit(long)}: overflow throws {@link ArithmeticException} rather than wrapping. */
    public void credit(long amountMinor) {
        this.balanceMinor = Math.addExact(this.balanceMinor, amountMinor);
    }
}
