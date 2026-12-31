package cn.xianhua.pocketkit.vault;

import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.LongSupplier;

/**
 * Lockable in-memory session for an unlocked {@code PKV1} vault with automatic timeout locking,
 * master-password zeroization, sync support, and atomic Secure-Note staging & incremental
 * credential extraction operations.
 *
 * <p>Holds an owned copy of the master password {@code char[]} (master password only; no
 * recovery keys or secondary key-wrapping layers) and zeroizes it immediately when
 * {@link #lock()} or {@link #close()} is called or the auto-lock timeout elapses.
 *
 * <p>All mutations ({@link #mutate(DocumentMutator)}, {@link #save(VaultDocument)},
 * {@link #upsertEntry(VaultEntry)}, {@link #deleteEntry(String, long)},
 * {@link #sync(VaultSyncTransport)}, backup imports, and Secure-Note staging/extraction)
 * serialize on this session and broadcast updated {@link VaultDocument} snapshots to registered
 * {@link DocumentListener}s.
 */
public final class VaultSession implements AutoCloseable {

    public static final long DEFAULT_AUTO_LOCK_MS = 3 * 60 * 1000L;

    @FunctionalInterface
    public interface LockListener extends Runnable {
        void onVaultLocked();

        @Override
        default void run() {
            onVaultLocked();
        }
    }

    /** Listener notified whenever the authoritative {@link VaultDocument} changes. */
    public interface DocumentListener {
        void onDocumentUpdated(VaultDocument document);
    }

    /** Atomic transformation applied to the authoritative {@link VaultDocument} under the session lock. */
    public interface DocumentMutator {
        VaultDocument apply(VaultDocument current) throws VaultException;
    }

    private final VaultStore store;
    private final long autoLockTimeoutMs;
    private final LongSupplier clockMs;
    private final List<Runnable> lockListeners = new CopyOnWriteArrayList<>();
    private final List<DocumentListener> documentListeners = new ArrayList<>();

    private char[] masterPassword;
    private VaultDocument currentDocument;
    private long lastActivityEpochMs;
    private boolean hasBeenUnlocked;

    public VaultSession(VaultStore store) {
        this(store, DEFAULT_AUTO_LOCK_MS, System::currentTimeMillis);
    }

    public VaultSession(VaultStore store, long autoLockTimeoutMs, LongSupplier clockMs) {
        this.store = Objects.requireNonNull(store, "store");
        this.autoLockTimeoutMs = Math.max(1_000L, autoLockTimeoutMs);
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
    }

    private VaultSession(VaultStore store, char[] masterPassword, VaultDocument document) {
        this(store, DEFAULT_AUTO_LOCK_MS, System::currentTimeMillis);
        this.masterPassword = Arrays.copyOf(masterPassword, masterPassword.length);
        this.currentDocument = Objects.requireNonNull(document, "document");
        this.lastActivityEpochMs = clockMs.getAsLong();
        this.hasBeenUnlocked = true;
    }

    /**
     * Creates a new vault with {@code masterPassword} and returns an unlocked session.
     * The caller may wipe its own {@code masterPassword} array immediately after this call returns.
     */
    public static VaultSession createAndUnlock(
            VaultStore store,
            VaultDocument initialDocument,
            char[] masterPassword) throws VaultException {
        Objects.requireNonNull(store, "store");
        Objects.requireNonNull(initialDocument, "initialDocument");
        validatePasswordForFactory(masterPassword);
        VaultDocument created = store.create(initialDocument, masterPassword);
        return new VaultSession(store, masterPassword, created);
    }

    /**
     * Unlocks an existing vault using {@code masterPassword} and returns an unlocked session.
     * The caller may wipe its own {@code masterPassword} array immediately after this call returns.
     */
    public static VaultSession unlock(VaultStore store, char[] masterPassword) throws VaultException {
        Objects.requireNonNull(store, "store");
        validatePasswordForFactory(masterPassword);
        VaultDocument unlocked = store.unlock(masterPassword);
        return new VaultSession(store, masterPassword, unlocked);
    }

    public VaultStore getStore() {
        return store;
    }

    /**
     * Registers a listener notified whenever this session's authoritative {@link VaultDocument}
     * is updated.
     */
    public synchronized void addDocumentListener(DocumentListener listener) {
        Objects.requireNonNull(listener, "listener");
        if (isUnlocked() && !documentListeners.contains(listener)) {
            documentListeners.add(listener);
        }
    }

    /**
     * Unregisters a previously added document listener.
     */
    public synchronized void removeDocumentListener(DocumentListener listener) {
        if (listener != null) {
            documentListeners.remove(listener);
        }
    }

    /**
     * Registers a callback invoked when {@link #lock()}, {@link #close()}, or auto-lock runs.
     * If the session was previously unlocked and is already locked, {@code listener} is invoked immediately.
     */
    public void addLockListener(Runnable listener) {
        if (listener == null) {
            return;
        }
        boolean alreadyLockedAfterUnlock;
        synchronized (this) {
            alreadyLockedAfterUnlock = hasBeenUnlocked && (checkAutoLockExpiredLocked() || currentDocument == null || masterPassword == null);
            if (!lockListeners.contains(listener)) {
                lockListeners.add(listener);
            }
        }
        if (alreadyLockedAfterUnlock) {
            notifyListenerSafely(listener);
        }
    }

    /**
     * Unregisters a previously added lock listener.
     */
    public void removeLockListener(Runnable listener) {
        if (listener != null) {
            lockListeners.remove(listener);
        }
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

    public synchronized boolean isLocked() {
        return !isUnlocked();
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
            this.hasBeenUnlocked = true;
            return created;
        } catch (VaultException ex) {
            VaultKeyDerivation.wipe(copy);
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
            this.hasBeenUnlocked = true;
            return unlocked;
        } catch (VaultException ex) {
            VaultKeyDerivation.wipe(copy);
            throw ex;
        }
    }

    public synchronized VaultDocument getDocument() throws VaultException {
        requireUnlockedLocked();
        return currentDocument;
    }

    /**
     * Executes an atomic read-modify-write against the authoritative {@link VaultDocument}.
     * If {@code mutator} returns {@code null} or the exact same {@link VaultDocument} reference,
     * no write is performed.
     */
    public VaultDocument mutate(DocumentMutator mutator) throws VaultException {
        Objects.requireNonNull(mutator, "mutator");
        VaultDocument updatedDoc;
        List<DocumentListener> listenersToNotify;
        synchronized (this) {
            requireUnlockedLocked();
            VaultDocument next = mutator.apply(currentDocument);
            if (next == null || next == currentDocument) {
                return currentDocument;
            }
            updatedDoc = store.save(next, masterPassword);
            this.currentDocument = updatedDoc;
            this.lastActivityEpochMs = clockMs.getAsLong();
            listenersToNotify = new ArrayList<>(documentListeners);
        }
        notifyDocumentListeners(listenersToNotify, updatedDoc);
        return updatedDoc;
    }

    public VaultDocument save(VaultDocument updated) throws VaultException {
        Objects.requireNonNull(updated, "updated");
        VaultDocument savedDoc;
        List<DocumentListener> listenersToNotify;
        synchronized (this) {
            requireUnlockedLocked();
            savedDoc = store.save(updated, masterPassword);
            this.currentDocument = savedDoc;
            this.lastActivityEpochMs = clockMs.getAsLong();
            listenersToNotify = new ArrayList<>(documentListeners);
        }
        notifyDocumentListeners(listenersToNotify, savedDoc);
        return savedDoc;
    }

    public VaultDocument upsertEntry(VaultEntry entry) throws VaultException {
        Objects.requireNonNull(entry, "entry");
        return mutate(current -> current.withUpsertedEntry(entry));
    }

    public VaultDocument deleteEntry(String entryId, long deletedAtEpochMs) throws VaultException {
        Objects.requireNonNull(entryId, "entryId");
        return mutate(current -> current.withDeletedEntry(entryId, deletedAtEpochMs));
    }

    public VaultSyncEngine.SyncResult sync(VaultSyncTransport transport) throws VaultException {
        Objects.requireNonNull(transport, "transport");
        VaultSyncEngine.SyncResult result;
        VaultDocument updatedDoc;
        List<DocumentListener> listenersToNotify;
        synchronized (this) {
            requireUnlockedLocked();
            result = VaultSyncEngine.syncWithLocalDocument(store, currentDocument, transport, masterPassword);
            updatedDoc = result.getDocument();
            this.currentDocument = updatedDoc;
            this.lastActivityEpochMs = clockMs.getAsLong();
            listenersToNotify = new ArrayList<>(documentListeners);
        }
        notifyDocumentListeners(listenersToNotify, updatedDoc);
        return result;
    }

    /**
     * Validates, decrypts, and replaces the local vault with an encrypted {@code PKV1} backup
     * using this session's master password, updating the authoritative in-memory document.
     */
    public VaultDocument importBackupBytes(byte[] backupBytes) throws VaultException {
        VaultDocument imported;
        List<DocumentListener> listenersToNotify;
        synchronized (this) {
            requireUnlockedLocked();
            imported = store.importBackupBytes(backupBytes, masterPassword);
            this.currentDocument = imported;
            this.lastActivityEpochMs = clockMs.getAsLong();
            listenersToNotify = new ArrayList<>(documentListeners);
        }
        notifyDocumentListeners(listenersToNotify, imported);
        return imported;
    }

    public VaultDocument importBackup(InputStream in) throws VaultException {
        Objects.requireNonNull(in, "in");
        VaultDocument imported;
        List<DocumentListener> listenersToNotify;
        synchronized (this) {
            requireUnlockedLocked();
            imported = store.importBackup(in, masterPassword);
            this.currentDocument = imported;
            this.lastActivityEpochMs = clockMs.getAsLong();
            listenersToNotify = new ArrayList<>(documentListeners);
        }
        notifyDocumentListeners(listenersToNotify, imported);
        return imported;
    }

    /**
     * Validates, decrypts, and deterministically merges an encrypted {@code PKV1} backup into
     * this session's authoritative document, persisting atomically and notifying listeners.
     */
    public VaultDocument importAndMergeBackupBytes(byte[] backupBytes) throws VaultException {
        VaultDocument merged;
        List<DocumentListener> listenersToNotify;
        synchronized (this) {
            requireUnlockedLocked();
            Pkv1Envelope.inspectHeader(backupBytes);
            byte[] plaintext = null;
            try {
                plaintext = Pkv1Envelope.decrypt(backupBytes, masterPassword);
                VaultDocument imported = VaultDocument.fromJsonBytes(plaintext);
                VaultDocument target = VaultMerger.merge(currentDocument, imported);
                store.persistAndReturnEnvelope(target, masterPassword);
                merged = target;
            } finally {
                VaultKeyDerivation.wipe(plaintext);
            }
            this.currentDocument = merged;
            this.lastActivityEpochMs = clockMs.getAsLong();
            listenersToNotify = new ArrayList<>(documentListeners);
        }
        notifyDocumentListeners(listenersToNotify, merged);
        return merged;
    }

    public VaultDocument importAndMergeBackup(InputStream in) throws VaultException {
        Objects.requireNonNull(in, "in");
        VaultDocument merged;
        List<DocumentListener> listenersToNotify;
        synchronized (this) {
            requireUnlockedLocked();
            merged = store.importAndMergeBackup(in, masterPassword);
            this.currentDocument = merged;
            this.lastActivityEpochMs = clockMs.getAsLong();
            listenersToNotify = new ArrayList<>(documentListeners);
        }
        notifyDocumentListeners(listenersToNotify, merged);
        return merged;
    }

    public synchronized byte[] exportBackupBytes() throws VaultException {
        requireUnlockedLocked();
        return store.exportBackupBytes(masterPassword);
    }

    public synchronized void exportBackup(OutputStream out) throws VaultException {
        Objects.requireNonNull(out, "out");
        requireUnlockedLocked();
        store.exportBackup(masterPassword, out);
    }

    /**
     * Rotates the vault master password while keeping this session unlocked and updating the
     * held password buffer (zeroizing the previous buffer immediately).
     */
    public VaultDocument changeMasterPassword(char[] newPassword) throws VaultException {
        validatePasswordForFactory(newPassword);
        VaultDocument updatedDoc;
        List<DocumentListener> listenersToNotify;
        synchronized (this) {
            requireUnlockedLocked();
            updatedDoc = store.changeMasterPassword(masterPassword, newPassword);
            char[] nextCopy = Arrays.copyOf(newPassword, newPassword.length);
            VaultKeyDerivation.wipe(masterPassword);
            this.masterPassword = nextCopy;
            this.currentDocument = updatedDoc;
            this.lastActivityEpochMs = clockMs.getAsLong();
            listenersToNotify = new ArrayList<>(documentListeners);
        }
        notifyDocumentListeners(listenersToNotify, updatedDoc);
        return updatedDoc;
    }

    /**
     * Persists a confirmed Secure Note into the encrypted vault.
     */
    public VaultDocument stageSecureNote(
            String title,
            String category,
            String decodedText,
            String sourceFormat) throws VaultException {
        return mutate(current -> {
            VaultEntry note = VaultDocumentImporter.buildSecureNoteEntry(title, category, decodedText, sourceFormat);
            return current.withAddedEntry(note);
        });
    }

    /**
     * Atomically writes a user-confirmed structured credential entry and optionally marks or
     * removes the extracted lines in the source Secure Note in a single encrypted PKV1 save.
     */
    public VaultDocument confirmExtractCredential(
            String sourceNoteId,
            Set<Integer> selectedLineIndices,
            VaultEntry confirmedCredential,
            SecureNoteLineEditor.PostExtractAction postAction) throws VaultException {
        return mutate(current -> {
            Objects.requireNonNull(confirmedCredential, "confirmedCredential");
            if (confirmedCredential.getType() != VaultEntry.Type.CREDENTIAL) {
                throw new IllegalArgumentException("Extracted entry must be of type CREDENTIAL");
            }

            VaultDocument nextDoc = current.withAddedEntry(confirmedCredential);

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

            return nextDoc;
        });
    }

    public VaultDocument saveEntry(VaultEntry entry) throws VaultException {
        Objects.requireNonNull(entry, "entry");
        return mutate(current -> current.withUpdatedEntry(entry));
    }

    public VaultDocument deleteEntry(String entryId) throws VaultException {
        return mutate(current -> current.withRemovedEntry(entryId));
    }

    /**
     * Immediately locks the vault, zeroizes the in-memory master password copy, clears the
     * decrypted {@link VaultDocument}, and notifies all registered lock listeners.
     */
    public void lock() {
        boolean wasUnlocked;
        synchronized (this) {
            wasUnlocked = currentDocument != null || masterPassword != null;
            wipePasswordLocked();
            currentDocument = null;
            lastActivityEpochMs = 0L;
            documentListeners.clear();
        }
        if (wasUnlocked) {
            notifyLocked();
        }
    }

    /**
     * Constant-time verification of {@code candidate} against this unlocked session's password.
     */
    synchronized boolean matchesPassword(char[] candidate) {
        if (!isUnlocked() || masterPassword == null || candidate == null) {
            return false;
        }
        int diff = masterPassword.length ^ candidate.length;
        int maxLen = Math.max(masterPassword.length, candidate.length);
        for (int i = 0; i < maxLen; i++) {
            char a = i < masterPassword.length ? masterPassword[i] : 0;
            char b = i < candidate.length ? candidate[i] : 0;
            diff |= (a ^ b);
        }
        return diff == 0;
    }

    private static void notifyDocumentListeners(List<DocumentListener> listeners, VaultDocument doc) {
        if (listeners == null || listeners.isEmpty() || doc == null) {
            return;
        }
        for (DocumentListener listener : listeners) {
            try {
                listener.onDocumentUpdated(doc);
            } catch (RuntimeException ignored) {
                // Never allow a faulty listener to break persistence or other subscribers.
            }
        }
    }

    private static void notifyListenerSafely(Runnable listener) {
        try {
            listener.run();
        } catch (RuntimeException ignored) {
            // Never allow a faulty listener to prevent lock completion or other listeners from running.
        }
    }

    @Override
    public void close() {
        lock();
    }

    /** Package-private for unit test verification of memory zeroization. */
    synchronized char[] internalPasswordBufferForTest() {
        return masterPassword;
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
            documentListeners.clear();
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
            VaultKeyDerivation.wipe(masterPassword);
            masterPassword = null;
        }
    }

    private void notifyLocked() {
        for (Runnable listener : lockListeners) {
            notifyListenerSafely(listener);
        }
    }

    private static void validatePassword(char[] password) throws VaultException {
        if (password == null || password.length == 0) {
            throw new VaultException(VaultException.ErrorCode.AUTHENTICATION_FAILED, "Master password must not be empty");
        }
    }

    private static void validatePasswordForFactory(char[] masterPassword) throws VaultException {
        if (masterPassword == null || masterPassword.length == 0) {
            throw new VaultException(VaultException.ErrorCode.INVALID_FORMAT, "Master password must not be empty");
        }
    }
}
