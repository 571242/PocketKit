package cn.xianhua.pocketkit.vault;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.LongSupplier;

/**
 * In-memory unlocked vault session with automatic timeout locking, master-password wiping,
 * and atomic Secure-Note staging & incremental credential extraction operations.
 *
 * <p>Master passwords and decrypted {@link VaultDocument} instances are held strictly in memory
 * and wiped immediately when {@link #lock()} is invoked or auto-lock timeout elapses.
 */
public final class VaultSession {

    public static final long DEFAULT_AUTO_LOCK_MS = 3 * 60 * 1000L;

    public interface LockListener {
        void onVaultLocked();
    }

    private final VaultStore store;
    private final long autoLockTimeoutMs;
    private final LongSupplier clockMs;
    private final List<LockListener> lockListeners = new CopyOnWriteArrayList<>();

    private char[] masterPassword;
    private VaultDocument currentDocument;
    private long lastActivityEpochMs;

    public VaultSession(VaultStore store) {
        this(store, DEFAULT_AUTO_LOCK_MS, System::currentTimeMillis);
    }

    public VaultSession(VaultStore store, long autoLockTimeoutMs, LongSupplier clockMs) {
        this.store = Objects.requireNonNull(store, "store");
        this.autoLockTimeoutMs = Math.max(1_000L, autoLockTimeoutMs);
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
    }

    public void addLockListener(LockListener listener) {
        if (listener != null) {
            lockListeners.add(listener);
        }
    }

    public void removeLockListener(LockListener listener) {
        lockListeners.remove(listener);
    }

    public boolean vaultExists() {
        return store.exists();
    }

    public synchronized boolean isUnlocked() {
        if (checkAutoLockExpiredLocked()) {
            return false;
        }
        return currentDocument != null && masterPassword != null;
    }

    public synchronized void touchActivity() {
        if (currentDocument != null && masterPassword != null) {
            if (!checkAutoLockExpiredLocked()) {
                lastActivityEpochMs = clockMs.getAsLong();
            }
        }
    }

    /**
     * Checks whether the inactivity auto-lock timeout has elapsed and locks if so.
     *
     * @return {@code true} if the session is locked (either already locked or just auto-locked).
     */
    public synchronized boolean checkAutoLock() {
        return checkAutoLockExpiredLocked() || currentDocument == null || masterPassword == null;
    }

    public synchronized VaultDocument createVault(char[] password) throws VaultException {
        validatePassword(password);
        char[] copy = Arrays.copyOf(password, password.length);
        try {
            VaultDocument empty = VaultDocument.createEmpty();
            VaultDocument created = store.create(empty, copy);
            wipePasswordLocked();
            this.masterPassword = copy;
            this.currentDocument = created;
            this.lastActivityEpochMs = clockMs.getAsLong();
            return created;
        } catch (VaultException ex) {
            Arrays.fill(copy, '\0');
            throw ex;
        }
    }

    public synchronized VaultDocument unlock(char[] password) throws VaultException {
        validatePassword(password);
        char[] copy = Arrays.copyOf(password, password.length);
        try {
            VaultDocument unlocked = store.unlock(copy);
            wipePasswordLocked();
            this.masterPassword = copy;
            this.currentDocument = unlocked;
            this.lastActivityEpochMs = clockMs.getAsLong();
            return unlocked;
        } catch (VaultException ex) {
            Arrays.fill(copy, '\0');
            throw ex;
        }
    }

    public synchronized VaultDocument getDocument() throws VaultException {
        requireUnlockedLocked();
        return currentDocument;
    }

    /**
     * Persists a confirmed Secure Note into the encrypted vault.
     */
    public synchronized VaultDocument stageSecureNote(
            String title,
            String category,
            String decodedText,
            String sourceFormat) throws VaultException {
        requireUnlockedLocked();
        VaultEntry note = VaultDocumentImporter.buildSecureNoteEntry(title, category, decodedText, sourceFormat);
        VaultDocument updated = currentDocument.withAddedEntry(note);
        VaultDocument saved = store.save(updated, masterPassword);
        this.currentDocument = saved;
        this.lastActivityEpochMs = clockMs.getAsLong();
        return saved;
    }

    /**
     * Atomically writes a user-confirmed structured credential entry and optionally marks or
     * removes the extracted lines in the source Secure Note in a single encrypted PKV1 save.
     */
    public synchronized VaultDocument confirmExtractCredential(
            String sourceNoteId,
            Set<Integer> selectedLineIndices,
            VaultEntry confirmedCredential,
            SecureNoteLineEditor.PostExtractAction postAction) throws VaultException {
        requireUnlockedLocked();
        Objects.requireNonNull(confirmedCredential, "confirmedCredential");
        if (confirmedCredential.getType() != VaultEntry.Type.CREDENTIAL) {
            throw new IllegalArgumentException("Extracted entry must be of type CREDENTIAL");
        }

        VaultDocument nextDoc = currentDocument.withAddedEntry(confirmedCredential);

        if (sourceNoteId != null
                && !sourceNoteId.isEmpty()
                && postAction != null
                && postAction != SecureNoteLineEditor.PostExtractAction.KEEP_UNCHANGED
                && selectedLineIndices != null
                && !selectedLineIndices.isEmpty()) {
            VaultEntry sourceNote = nextDoc.findEntryById(sourceNoteId);
            if (sourceNote != null && sourceNote.getType() == VaultEntry.Type.SECURE_NOTE) {
                String updatedNotes = SecureNoteLineEditor.applyPostExtractAction(
                        sourceNote.getNotes(), selectedLineIndices, postAction);
                if (!updatedNotes.equals(sourceNote.getNotes())) {
                    VaultEntry updatedSource = sourceNote.toBuilder()
                            .notes(updatedNotes)
                            .updatedAtEpochMs(clockMs.getAsLong())
                            .revision(sourceNote.getRevision() + 1L)
                            .build();
                    nextDoc = nextDoc.withUpdatedEntry(updatedSource);
                }
            }
        }

        VaultDocument saved = store.save(nextDoc, masterPassword);
        this.currentDocument = saved;
        this.lastActivityEpochMs = clockMs.getAsLong();
        return saved;
    }

    public synchronized VaultDocument saveEntry(VaultEntry entry) throws VaultException {
        requireUnlockedLocked();
        Objects.requireNonNull(entry, "entry");
        VaultDocument nextDoc = currentDocument.withUpdatedEntry(entry);
        VaultDocument saved = store.save(nextDoc, masterPassword);
        this.currentDocument = saved;
        this.lastActivityEpochMs = clockMs.getAsLong();
        return saved;
    }

    public synchronized VaultDocument deleteEntry(String entryId) throws VaultException {
        requireUnlockedLocked();
        VaultDocument nextDoc = currentDocument.withRemovedEntry(entryId);
        VaultDocument saved = store.save(nextDoc, masterPassword);
        this.currentDocument = saved;
        this.lastActivityEpochMs = clockMs.getAsLong();
        return saved;
    }

    /**
     * Immediately locks the vault, wipes the in-memory master password copy, clears the
     * decrypted {@link VaultDocument}, and notifies all registered {@link LockListener}s.
     */
    public void lock() {
        boolean wasUnlocked;
        synchronized (this) {
            wasUnlocked = currentDocument != null || masterPassword != null;
            wipePasswordLocked();
            currentDocument = null;
            lastActivityEpochMs = 0L;
        }
        if (wasUnlocked) {
            notifyLocked();
        }
    }

    private boolean checkAutoLockExpiredLocked() {
        if (currentDocument == null || masterPassword == null) {
            return false;
        }
        long elapsed = clockMs.getAsLong() - lastActivityEpochMs;
        if (elapsed >= autoLockTimeoutMs) {
            wipePasswordLocked();
            currentDocument = null;
            lastActivityEpochMs = 0L;
            notifyLocked();
            return true;
        }
        return false;
    }

    private void requireUnlockedLocked() throws VaultException {
        if (checkAutoLockExpiredLocked() || currentDocument == null || masterPassword == null) {
            throw new VaultException(VaultException.ErrorCode.AUTHENTICATION_FAILED, "Vault is locked");
        }
        lastActivityEpochMs = clockMs.getAsLong();
    }

    private void wipePasswordLocked() {
        if (masterPassword != null) {
            Arrays.fill(masterPassword, '\0');
            masterPassword = null;
        }
    }

    private void notifyLocked() {
        for (LockListener listener : lockListeners) {
            try {
                listener.onVaultLocked();
            } catch (RuntimeException ignored) {
                // Listener failures must never prevent locking or buffer cleanup.
            }
        }
    }

    private static void validatePassword(char[] password) throws VaultException {
        if (password == null || password.length == 0) {
            throw new VaultException(VaultException.ErrorCode.AUTHENTICATION_FAILED, "Master password must not be empty");
        }
    }
}
