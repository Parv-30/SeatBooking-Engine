package com.ledger.ledgerservice.merchant;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Brings the merchant and its API keys in line with the environment, in one transaction, before the
 * web server accepts a request: a new key id is added, an id no longer listed is revoked for good,
 * and a known id with another secret stops the start, as does a list with no active id (nothing is
 * then revoked). Only hashes of API keys are stored. Webhook
 * secrets stay in the environment; their number is only checked here. No message carries a value.
 */
@Component
@ConditionalOnProperty(name = "ledger.merchant.enabled", havingValue = "true")
public class MerchantBootstrap implements SmartInitializingSingleton {

    private static final Logger log = LoggerFactory.getLogger(MerchantBootstrap.class);
    private static final Pattern SECRET_KEY = Pattern.compile("sk_test_([A-Za-z0-9-]+)_[0-9a-fA-F]{64}");

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;
    private final Merchant merchant;
    /** Key id to SHA-256 hex of the whole key, in the listed order. */
    private final Map<String, String> keyHashes;

    public MerchantBootstrap(JdbcTemplate jdbc, PlatformTransactionManager transactionManager,
                             @Value("${ledger.merchant.secret-keys}") String secretKeys,
                             @Value("${ledger.merchant.webhook-secrets}") String webhookSecrets,
                             @Value("${ledger.merchant.webhook-url}") String webhookUrl,
                             @Value("${ledger.api.legacy.enabled:true}") boolean legacyEnabled) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(transactionManager);
        this.keyHashes = hashesById(oneOrTwo(secretKeys, "LEDGER_MERCHANT_SECRET_KEYS"));
        oneOrTwo(webhookSecrets, "LEDGER_WEBHOOK_SECRETS");
        if (webhookUrl.isBlank()) {
            throw new IllegalStateException("LEDGER_WEBHOOK_URL must not be blank");
        }
        this.merchant = new Merchant(Merchant.SEATFLOW_ID, webhookUrl.trim());
        if (legacyEnabled) {
            log.warn("The merchant API is on and the legacy API is also on: anyone who reaches this port can "
                    + "move money without a key. Set LEDGER_API_LEGACY_ENABLED=false");
        }
    }

    @Override
    public void afterSingletonsInstantiated() {
        transaction.executeWithoutResult(status -> apply());
    }

    private void apply() {
        // The upsert locks the merchant row, so replicas starting together take turns.
        jdbc.update("""
                INSERT INTO merchant (merchant_id, webhook_url) VALUES (?, ?)
                ON CONFLICT (merchant_id) DO UPDATE SET webhook_url = EXCLUDED.webhook_url
                """, merchant.merchantId(), merchant.webhookUrl());

        keyHashes.forEach(this::addOrVerify);

        List<String> listed = List.copyOf(keyHashes.keySet());
        String second = listed.size() > 1 ? listed.get(1) : listed.get(0);
        // Throwing rolls everything back, so the key still in use is not revoked.
        Integer active = jdbc.queryForObject("""
                SELECT COUNT(*) FROM merchant_api_key
                WHERE merchant_id = ? AND status = 'ACTIVE' AND key_id IN (?, ?)
                """, Integer.class, merchant.merchantId(), listed.get(0), second);
        if (active == null || active == 0) {
            throw new IllegalStateException(
                    "LEDGER_MERCHANT_SECRET_KEYS: no listed key id is active; add a key with a new id");
        }
        int revoked = jdbc.update("""
                UPDATE merchant_api_key SET status = 'REVOKED'
                WHERE merchant_id = ? AND status = 'ACTIVE' AND key_id NOT IN (?, ?)
                """, merchant.merchantId(), listed.get(0), second);
        if (revoked > 0) {
            log.info("Revoked {} merchant API key(s) that are no longer listed", revoked);
        }
    }

    private void addOrVerify(String keyId, String hash) {
        jdbc.update("""
                INSERT INTO merchant_api_key (key_id, merchant_id, secret_sha256, status)
                VALUES (?, ?, ?, 'ACTIVE') ON CONFLICT (key_id) DO NOTHING
                """, keyId, merchant.merchantId(), hash);
        jdbc.query("SELECT secret_sha256, status FROM merchant_api_key WHERE key_id = ?", rs -> {
            if (!rs.getString(1).equals(hash)) {
                throw new IllegalStateException("key id " + keyId + " has a different secret");
            }
            if (rs.getString(2).equals("REVOKED")) {
                log.warn("Listed merchant API key id {} was revoked earlier and stays revoked", keyId);
            }
        }, keyId);
    }

    /** The one or two values of a comma separated setting. The error names the variable, never a value. */
    public static List<String> oneOrTwo(String commaList, String variable) {
        List<String> values = Arrays.stream(commaList.split(",")).map(String::trim)
                .filter(value -> !value.isEmpty()).toList();
        if (values.isEmpty() || values.size() > 2) {
            throw new IllegalStateException(variable + " must list one or two values");
        }
        return values;
    }

    private static Map<String, String> hashesById(List<String> keys) {
        Map<String, String> hashes = new LinkedHashMap<>();
        for (String key : keys) {
            Matcher matcher = SECRET_KEY.matcher(key);
            if (!matcher.matches()) {
                throw new IllegalStateException(
                        "LEDGER_MERCHANT_SECRET_KEYS entries must be sk_test_<keyId>_<64 hex>");
            }
            if (hashes.put(matcher.group(1), HexFormat.of().formatHex(ApiKeyFilter.sha256(key))) != null) {
                throw new IllegalStateException("LEDGER_MERCHANT_SECRET_KEYS lists a key id twice");
            }
        }
        return hashes;
    }
}
