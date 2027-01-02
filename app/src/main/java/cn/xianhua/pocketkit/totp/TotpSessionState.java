package cn.xianhua.pocketkit.totp;

import cn.xianhua.pocketkit.vault.TotpConfig;
import cn.xianhua.pocketkit.vault.VaultAuthenticatorItem;
import cn.xianhua.pocketkit.vault.VaultDocument;
import cn.xianhua.pocketkit.vault.totp.Base32Codec;
import cn.xianhua.pocketkit.vault.totp.TotpAlgorithm;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * Holds the unlocked TOTP session's sensitive in-memory state (master key, master password,
 * decrypted TOTP secret buffers) and enforces background grace-period lockouts.
 *
 * <p>All sensitive arrays are zeroed in place via {@link Arrays#fill} on {@link #lock()},
 * immediate background lock, or timeout expiration.
 */
public final class TotpSessionState {

    /**
     * Wipeable in-memory session holder wrapping a canonical {@link VaultAuthenticatorItem}
     * and its decoded {@code byte[]} secret buffer.
     */
    public static final class SessionAuthenticatorItem {
        private final VaultAuthenticatorItem item;
        private final byte[] secretBytes;
        private final TotpAlgorithm algorithm;
        private boolean wiped;

        private SessionAuthenticatorItem(
                VaultAuthenticatorItem item,
                byte[] secretBytes,
                TotpAlgorithm algorithm) {
            this.item = Objects.requireNonNull(item, "item");
            this.secretBytes = Objects.requireNonNull(secretBytes, "secretBytes");
            this.algorithm = Objects.requireNonNull(algorithm, "algorithm");
            this.wiped = false;
        }

        public static SessionAuthenticatorItem from(VaultAuthenticatorItem item) {
            Objects.requireNonNull(item, "item");
            TotpConfig config = item.getTotp();
            byte[] decoded = Base32Codec.decode(config.getSecret());
            return new SessionAuthenticatorItem(item, decoded, config.getAlgorithm().toTotpAlgorithm());
        }

        public VaultAuthenticatorItem getItem() {
            return item;
        }

        public String getEntryId() {
            return item.getEntryId();
        }

        public boolean isStandaloneTotp() {
            return item.isStandaloneTotp();
        }

        public String getIssuer() {
            return item.getIssuer();
        }

        public String getAccount() {
            return item.getAccount();
        }

        public String getCategory() {
            return item.getCategory();
        }

        public String getDisplayLabel() {
            String issuer = item.getIssuer().trim();
            String account = item.getAccount().trim();
            if (!issuer.isEmpty() && !account.isEmpty()) {
                return issuer + " (" + account + ")";
            }
            if (!issuer.isEmpty()) {
                return issuer;
            }
            if (!account.isEmpty()) {
                return account;
            }
            return "TOTP";
        }

        public int getDigits() {
            return item.getTotp().getDigits();
        }

        public int getPeriodSeconds() {
            return item.getTotp().getPeriod();
        }

        public boolean isWiped() {
            return wiped;
        }

        public String generateCode(long epochSeconds) {
            if (wiped) {
                throw new IllegalStateException("TOTP secret has been wiped");
            }
            return cn.xianhua.pocketkit.vault.totp.TotpGenerator.generateCode(
                    secretBytes,
                    epochSeconds,
                    algorithm,
                    item.getTotp().getDigits(),
                    item.getTotp().getPeriod());
        }

        public void wipe() {
            Arrays.fill(secretBytes, (byte) 0);
            wiped = true;
        }

        /** Package-private accessor for unit tests verifying {@link Arrays#fill} zeroization. */
        byte[] secretBufferForTest() {
            return secretBytes;
        }

        @Override
        public String toString() {
            return "SessionAuthenticatorItem{entryId='" + item.getEntryId()
                    + "', standalone=" + item.isStandaloneTotp()
                    + ", wiped=" + wiped + ", redacted=true}";
        }
    }

    public static final long GRACE_IMMEDIATE_MS = 0L;
    public static final long GRACE_15_SECONDS_MS = 15_000L;
    public static final long GRACE_30_SECONDS_MS = 30_000L;
    public static final long GRACE_60_SECONDS_MS = 60_000L;
    public static final long DEFAULT_GRACE_PERIOD_MS = GRACE_30_SECONDS_MS;

    private byte[] masterKey;
    private char[] masterPassword;
    private VaultDocument vaultDocument;
    private final List<SessionAuthenticatorItem> authenticatorItems = new ArrayList<>();
    private final List<TotpAccount> accounts = new ArrayList<>();
    private long gracePeriodMs = DEFAULT_GRACE_PERIOD_MS;
    private long backgroundedAtElapsedMs = -1L;
    private boolean unlocked;

    public boolean isUnlocked() {
        return unlocked;
    }

    public long getGracePeriodMs() {
        return gracePeriodMs;
    }

    public void setGracePeriodMs(long gracePeriodMs) {
        this.gracePeriodMs = Math.max(0L, gracePeriodMs);
    }

    public long getBackgroundedAtElapsedMs() {
        return backgroundedAtElapsedMs;
    }

    public VaultDocument getVaultDocument() {
        return vaultDocument;
    }

    public List<SessionAuthenticatorItem> getAuthenticatorItems() {
        return Collections.unmodifiableList(authenticatorItems);
    }

    public List<TotpAccount> getAccounts() {
        return Collections.unmodifiableList(accounts);
    }

    /**
     * Builds wipeable {@link SessionAuthenticatorItem} holders directly from
     * {@link VaultDocument#listAuthenticatorItems()}.
     */
    public static List<SessionAuthenticatorItem> extractAuthenticatorItems(VaultDocument document) {
        List<SessionAuthenticatorItem> result = new ArrayList<>();
        if (document == null) {
            return result;
        }
        for (VaultAuthenticatorItem item : document.listAuthenticatorItems()) {
            try {
                result.add(SessionAuthenticatorItem.from(item));
            } catch (IllegalArgumentException ignored) {
                // Skip malformed TOTP entries without blocking valid ones.
            }
        }
        return result;
    }

    /**
     * Transitions the session to unlocked state directly from {@link VaultDocument#listAuthenticatorItems()},
     * taking ownership of {@code masterPassword}. Any prior session buffers are wiped first.
     */
    public void unlockFromDocument(char[] masterPassword, VaultDocument document) {
        List<SessionAuthenticatorItem> items = extractAuthenticatorItems(document);
        try {
            unlockAuthenticatorItems(masterPassword, document, items);
        } catch (RuntimeException ex) {
            wipeAuthenticatorItems(items);
            throw ex;
        }
    }

    /**
     * Transitions the session to unlocked state, taking ownership of {@code masterPassword}
     * and {@code decryptedItems}. Any prior session buffers are wiped first.
     */
    public void unlockAuthenticatorItems(
            char[] masterPassword,
            VaultDocument document,
            List<SessionAuthenticatorItem> decryptedItems) {
        lock();
        if (masterPassword == null || masterPassword.length == 0) {
            wipeAuthenticatorItems(decryptedItems);
            throw new IllegalArgumentException("Master password must not be empty");
        }
        this.masterKey = null;
        this.masterPassword = masterPassword;
        this.vaultDocument = document;
        if (decryptedItems != null) {
            this.authenticatorItems.addAll(decryptedItems);
        }
        this.backgroundedAtElapsedMs = -1L;
        this.unlocked = true;
    }

    /**
     * Updates the in-memory vault document and wipeable authenticator item list after a
     * mutation while unlocked, wiping the previous secret buffers.
     */
    public void replaceAuthenticatorItems(
            VaultDocument updatedDocument,
            List<SessionAuthenticatorItem> updatedItems) {
        if (!unlocked) {
            wipeAuthenticatorItems(updatedItems);
            throw new IllegalStateException("Cannot update authenticator items while vault is locked");
        }
        wipeAuthenticatorItems(this.authenticatorItems);
        this.authenticatorItems.clear();
        this.vaultDocument = updatedDocument;
        if (updatedItems != null) {
            this.authenticatorItems.addAll(updatedItems);
        }
    }

    /**
     * Transitions the session to unlocked state without retaining a redundant derived master key,
     * taking ownership of {@code masterPassword} and {@code decryptedAccounts}. Any prior session
     * buffers are wiped first.
     */
    public void unlock(
            char[] masterPassword,
            VaultDocument document,
            List<TotpAccount> decryptedAccounts) {
        lock();
        if (masterPassword == null || masterPassword.length == 0) {
            throw new IllegalArgumentException("Master password must not be empty");
        }
        this.masterKey = null;
        this.masterPassword = masterPassword;
        this.vaultDocument = document;
        if (decryptedAccounts != null) {
            this.accounts.addAll(decryptedAccounts);
        }
        this.backgroundedAtElapsedMs = -1L;
        this.unlocked = true;
    }

    /**
     * Transitions the session to unlocked state, taking ownership of {@code masterKey},
     * {@code masterPassword}, and {@code decryptedAccounts}. Any prior session buffers
     * are wiped first.
     */
    public void unlock(
            byte[] masterKey,
            char[] masterPassword,
            VaultDocument document,
            List<TotpAccount> decryptedAccounts) {
        lock();
        if (masterKey == null || masterKey.length == 0) {
            throw new IllegalArgumentException("Master key must not be empty");
        }
        if (masterPassword == null || masterPassword.length == 0) {
            Arrays.fill(masterKey, (byte) 0);
            throw new IllegalArgumentException("Master password must not be empty");
        }
        this.masterKey = masterKey;
        this.masterPassword = masterPassword;
        this.vaultDocument = document;
        if (decryptedAccounts != null) {
            this.accounts.addAll(decryptedAccounts);
        }
        this.backgroundedAtElapsedMs = -1L;
        this.unlocked = true;
    }

    /**
     * Updates the in-memory vault document and decrypted TOTP account list after an
     * add/delete mutation while unlocked, wiping the previous account secret buffers.
     */
    public void replaceAccounts(VaultDocument updatedDocument, List<TotpAccount> updatedAccounts) {
        if (!unlocked) {
            wipeAccounts(updatedAccounts);
            throw new IllegalStateException("Cannot update accounts while vault is locked");
        }
        wipeAccounts(this.accounts);
        this.accounts.clear();
        this.vaultDocument = updatedDocument;
        if (updatedAccounts != null) {
            this.accounts.addAll(updatedAccounts);
        }
    }

    /**
     * Returns a defensive copy of the in-memory master password for saving vault changes.
     * Caller MUST wipe the returned array via {@link Arrays#fill(char[], char)} in a {@code finally} block.
     */
    public char[] copyMasterPassword() {
        if (!unlocked || masterPassword == null) {
            return null;
        }
        return Arrays.copyOf(masterPassword, masterPassword.length);
    }

    /**
     * Called from {@code Activity.onStop()}.
     *
     * <p>If the configured grace period is {@code 0}, immediately wipes all secrets and locks.
     * Otherwise records the monotonic background timestamp so the timeout runnable and
     * {@link #checkTimeoutOnForeground(long)} can enforce the grace period.
     *
     * @return {@code true} if the session was locked immediately.
     */
    public boolean onBackgrounded(long elapsedRealtimeMs) {
        if (!unlocked) {
            backgroundedAtElapsedMs = -1L;
            return false;
        }
        if (gracePeriodMs <= 0L) {
            lock();
            return true;
        }
        backgroundedAtElapsedMs = elapsedRealtimeMs;
        return false;
    }

    /**
     * Called from {@code Activity.onStart()} / {@code onResume()} to verify whether the
     * background grace period expired while stopped (including across device deep sleep).
     *
     * @return {@code true} if the session timed out and was locked.
     */
    public boolean checkTimeoutOnForeground(long elapsedRealtimeMs) {
        if (!unlocked) {
            backgroundedAtElapsedMs = -1L;
            return false;
        }
        if (backgroundedAtElapsedMs < 0L) {
            return false;
        }
        long elapsed = elapsedRealtimeMs - backgroundedAtElapsedMs;
        if (elapsed < 0L || elapsed >= gracePeriodMs) {
            lock();
            return true;
        }
        backgroundedAtElapsedMs = -1L;
        return false;
    }

    /**
     * Immediately zeroes the master key, master password, and every decrypted TOTP secret
     * buffer via {@link Arrays#fill}, and clears all unlocked state.
     */
    public void lock() {
        if (masterKey != null) {
            Arrays.fill(masterKey, (byte) 0);
            masterKey = null;
        }
        if (masterPassword != null) {
            Arrays.fill(masterPassword, '\0');
            masterPassword = null;
        }
        wipeAuthenticatorItems(authenticatorItems);
        authenticatorItems.clear();
        wipeAccounts(accounts);
        accounts.clear();
        vaultDocument = null;
        backgroundedAtElapsedMs = -1L;
        unlocked = false;
    }

    public static void wipeAuthenticatorItems(List<SessionAuthenticatorItem> list) {
        if (list == null) {
            return;
        }
        for (SessionAuthenticatorItem item : list) {
            if (item != null) {
                item.wipe();
            }
        }
    }

    public static void wipeAccounts(List<TotpAccount> list) {
        if (list == null) {
            return;
        }
        for (TotpAccount account : list) {
            if (account != null) {
                account.wipe();
            }
        }
    }
}
