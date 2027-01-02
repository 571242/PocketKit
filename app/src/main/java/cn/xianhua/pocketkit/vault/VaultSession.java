package cn.xianhua.pocketkit.vault;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Lockable in-memory session for an unlocked {@code PKV1} vault.
 *
 * <p>Holds an owned copy of the derived 32-byte master key (and, when unlocked with the master
 * password, an owned copy of the master password {@code char[]}) and zeroizes both buffers
 * immediately when {@link #lock()} or {@link #close()} is called.
 *
 * <p>All mutations ({@link #mutate(DocumentMutator)}, {@link #save(VaultDocument)},
 * {@link #upsertEntry(VaultEntry)}, {@link #deleteEntry(String, long)},
 * {@link #stageSecureNote(String, String, String, String)},
 * {@link #confirmExtractCredential(String, Set, VaultEntry, SecureNoteLineEditor.PostExtractAction)},
 * {@link #sync(VaultSyncTransport)}, and backup imports) serialize on this session and
 * broadcast updated {@link VaultDocument} snapshots to registered {@link DocumentListener}s.
 */
public final class VaultSession implements AutoCloseable {

    /** Listener notified whenever the authoritative {@link VaultDocument} changes. */
    public interface DocumentListener {
        void onDocumentUpdated(VaultDocument document);
    }

    /** Atomic transformation applied to the authoritative {@link VaultDocument} under the session lock. */
    public interface DocumentMutator {
        VaultDocument apply(VaultDocument current) throws VaultException;
    }

    private final VaultStore store;
    private final List<Runnable> lockListeners = new ArrayList<>();
    private final List<DocumentListener> documentListeners = new ArrayList<>();
    private char[] masterPasswordCopy;
    private byte[] masterKeyCopy;
    private VaultDocument currentDocument;
    private boolean locked;

    private VaultSession(
            VaultStore store,
            char[] masterPassword,
            byte[] masterKey,
            VaultDocument document) {
        this.store = Objects.requireNonNull(store, "store");
        this.masterPasswordCopy = masterPassword != null
                ? Arrays.copyOf(masterPassword, masterPassword.length)
                : null;
        this.masterKeyCopy = Arrays.copyOf(masterKey, masterKey.length);
        this.currentDocument = Objects.requireNonNull(document, "document");
        this.locked = false;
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
        validatePassword(masterPassword);
        VaultStore.UnlockedVault created = store.createWithKey(initialDocument, masterPassword);
        try {
            return new VaultSession(store, masterPassword, created.masterKey, created.document);
        } finally {
            created.wipeKey();
        }
    }

    /**
     * Unlocks an existing vault using {@code masterPassword} and returns an unlocked session.
     * The caller may wipe its own {@code masterPassword} array immediately after this call returns.
     */
    public static VaultSession unlock(VaultStore store, char[] masterPassword) throws VaultException {
        Objects.requireNonNull(store, "store");
        validatePassword(masterPassword);
        VaultStore.UnlockedVault unlocked = store.unlockWithKey(masterPassword);
        try {
            return new VaultSession(store, masterPassword, unlocked.masterKey, unlocked.document);
        } finally {
            unlocked.wipeKey();
        }
    }

    /**
     * Unlocks an existing vault using a biometrically unwrapped 32-byte master key.
     * The caller may wipe its own {@code masterKey} array immediately after this call returns.
     */
    public static VaultSession unlockWithMasterKey(VaultStore store, byte[] masterKey) throws VaultException {
        Objects.requireNonNull(store, "store");
        validateMasterKey(masterKey);
        VaultDocument unlocked = store.unlockWithMasterKey(masterKey);
        return new VaultSession(store, null, masterKey, unlocked);
    }

    public VaultStore getStore() {
        return store;
    }

    public synchronized boolean isLocked() {
        return locked;
    }

    public synchronized boolean hasMasterPassword() {
        return !locked && masterPasswordCopy != null;
    }

    /**
     * Returns a freshly copied 32-byte master key for biometric enrollment.
     * The caller is responsible for wiping the returned array after use.
     */
    public synchronized byte[] copyMasterKey() throws VaultException {
        ensureUnlocked();
        return Arrays.copyOf(masterKeyCopy, masterKeyCopy.length);
    }

    /**
     * Returns a freshly copied master password buffer for password-gated sync or rollback
     * operations. The caller is responsible for wiping the returned array immediately after use.
     */
    public synchronized char[] copyMasterPassword() throws VaultException {
        ensureMasterPasswordAvailable();
        return Arrays.copyOf(masterPasswordCopy, masterPasswordCopy.length);
    }

    /**
     * Reloads the authoritative {@link VaultDocument} and derived 32-byte master key from
     * {@link VaultStore} after an external coordinator operation (such as pull, conflict merge,
     * or rollback) updates the encrypted vault file on disk, then broadcasts the updated document
     * to all registered listeners.
     */
    public VaultDocument reloadFromStore() throws VaultException {
        VaultDocument refreshedDoc;
        List<DocumentListener> listenersToNotify;
        synchronized (this) {
            ensureMasterPasswordAvailable();
            VaultStore.UnlockedVault unlocked = store.unlockWithKey(masterPasswordCopy);
            try {
                VaultKeyDerivation.wipe(masterKeyCopy);
                this.masterKeyCopy = Arrays.copyOf(unlocked.masterKey, unlocked.masterKey.length);
                this.currentDocument = unlocked.document;
                refreshedDoc = unlocked.document;
                listenersToNotify = new ArrayList<>(documentListeners);
            } finally {
                unlocked.wipeKey();
            }
        }
        notifyDocumentListeners(listenersToNotify, refreshedDoc);
        return refreshedDoc;
    }

    public synchronized VaultDocument getDocument() throws VaultException {
        ensureUnlocked();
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
            ensureUnlocked();
            VaultDocument next = mutator.apply(currentDocument);
            if (next == null || next == currentDocument) {
                return currentDocument;
            }
            updatedDoc = persistDocumentLocked(next);
            this.currentDocument = updatedDoc;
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
            ensureUnlocked();
            savedDoc = persistDocumentLocked(updated);
            this.currentDocument = savedDoc;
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
                                .updatedAtEpochMs(System.currentTimeMillis())
                                .revision(sourceNote.getRevision() + 1L)
                                .build();
                        nextDoc = nextDoc.withUpdatedEntry(updatedSource);
                    }
                }
            }

            return nextDoc;
        });
    }

    public VaultSyncEngine.SyncResult sync(VaultSyncTransport transport) throws VaultException {
        Objects.requireNonNull(transport, "transport");
        VaultSyncEngine.SyncResult result;
        VaultDocument updatedDoc;
        List<DocumentListener> listenersToNotify;
        synchronized (this) {
            ensureMasterPasswordAvailable();
            result = VaultSyncEngine.syncWithLocalDocument(
                    store, currentDocument, transport, masterPasswordCopy, masterKeyCopy);
            updatedDoc = result.getDocument();
            this.currentDocument = updatedDoc;
            listenersToNotify = new ArrayList<>(documentListeners);
        }
        notifyDocumentListeners(listenersToNotify, updatedDoc);
        return result;
    }

    /**
     * Validates, decrypts, and replaces the local vault with an encrypted {@code PKV1} backup
     * using this session's master password, preserving the local salt and updating the
     * authoritative in-memory document.
     */
    public VaultDocument importBackupBytes(byte[] backupBytes) throws VaultException {
        VaultDocument imported;
        List<DocumentListener> listenersToNotify;
        synchronized (this) {
            ensureMasterPasswordAvailable();
            imported = importBackupBytesLocked(backupBytes);
            this.currentDocument = imported;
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
            ensureMasterPasswordAvailable();
            byte[] backupBytes = VaultStore.readBoundedStream(in, Pkv1Envelope.MAX_ENVELOPE_BYTES);
            imported = importBackupBytesLocked(backupBytes);
            this.currentDocument = imported;
            listenersToNotify = new ArrayList<>(documentListeners);
        }
        notifyDocumentListeners(listenersToNotify, imported);
        return imported;
    }

    /**
     * Validates, decrypts, and deterministically merges an encrypted {@code PKV1} backup into
     * this session's authoritative document, persisting atomically while preserving the local
     * salt and notifying listeners.
     */
    public VaultDocument importAndMergeBackupBytes(byte[] backupBytes) throws VaultException {
        VaultDocument merged;
        List<DocumentListener> listenersToNotify;
        synchronized (this) {
            ensureMasterPasswordAvailable();
            merged = importAndMergeBackupBytesLocked(backupBytes);
            this.currentDocument = merged;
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
            ensureMasterPasswordAvailable();
            byte[] backupBytes = VaultStore.readBoundedStream(in, Pkv1Envelope.MAX_ENVELOPE_BYTES);
            merged = importAndMergeBackupBytesLocked(backupBytes);
            this.currentDocument = merged;
            listenersToNotify = new ArrayList<>(documentListeners);
        }
        notifyDocumentListeners(listenersToNotify, merged);
        return merged;
    }

    private VaultDocument importBackupBytesLocked(byte[] backupBytes) throws VaultException {
        Pkv1Envelope.inspectHeader(backupBytes);
        byte[] plaintext = null;
        try {
            plaintext = Pkv1Envelope.decrypt(backupBytes, masterPasswordCopy);
            VaultDocument imported = VaultDocument.fromJsonBytes(plaintext);
            store.persistAndReturnEnvelopeWithMasterKey(imported, masterKeyCopy);
            return imported;
        } finally {
            VaultKeyDerivation.wipe(plaintext);
        }
    }

    private VaultDocument importAndMergeBackupBytesLocked(byte[] backupBytes) throws VaultException {
        Pkv1Envelope.inspectHeader(backupBytes);
        byte[] plaintext = null;
        try {
            plaintext = Pkv1Envelope.decrypt(backupBytes, masterPasswordCopy);
            VaultDocument imported = VaultDocument.fromJsonBytes(plaintext);
            VaultDocument target = VaultMerger.merge(currentDocument, imported);
            store.persistAndReturnEnvelopeWithMasterKey(target, masterKeyCopy);
            return target;
        } finally {
            VaultKeyDerivation.wipe(plaintext);
        }
    }

    public synchronized byte[] exportBackupBytes() throws VaultException {
        ensureUnlocked();
        if (masterPasswordCopy != null) {
            return store.exportBackupBytes(masterPasswordCopy);
        }
        byte[] raw = store.readEncryptedBytesOrNull();
        if (raw == null) {
            throw new VaultException(VaultException.ErrorCode.VAULT_NOT_FOUND, "Local vault file does not exist");
        }
        return raw;
    }

    public synchronized void exportBackup(OutputStream out) throws VaultException {
        Objects.requireNonNull(out, "out");
        ensureUnlocked();
        if (masterPasswordCopy != null) {
            store.exportBackup(masterPasswordCopy, out);
            return;
        }
        byte[] raw = exportBackupBytes();
        try {
            out.write(raw);
            out.flush();
        } catch (IOException ex) {
            throw new VaultException(VaultException.ErrorCode.IO_ERROR, "Failed to write encrypted backup");
        }
    }

    /**
     * Rotates the vault master password while keeping this session unlocked and updating the
     * held password and master key buffers (zeroizing the previous buffers immediately).
     */
    public VaultDocument changeMasterPassword(char[] newPassword) throws VaultException {
        validatePassword(newPassword);
        VaultDocument updatedDoc;
        List<DocumentListener> listenersToNotify;
        synchronized (this) {
            ensureMasterPasswordAvailable();
            updatedDoc = store.changeMasterPassword(masterPasswordCopy, newPassword);
            char[] nextCopy = Arrays.copyOf(newPassword, newPassword.length);
            VaultKeyDerivation.wipe(masterPasswordCopy);
            this.masterPasswordCopy = nextCopy;
            this.currentDocument = updatedDoc;
            refreshMasterKeyFromDiskLocked();
            listenersToNotify = new ArrayList<>(documentListeners);
        }
        notifyDocumentListeners(listenersToNotify, updatedDoc);
        return updatedDoc;
    }

    /**
     * Rotates the vault master password using an explicit {@code currentPassword}, allowing
     * rotation even when the session was unlocked via biometrics.
     */
    public VaultDocument changeMasterPassword(char[] currentPassword, char[] newPassword) throws VaultException {
        validatePassword(currentPassword);
        validatePassword(newPassword);
        VaultDocument updatedDoc;
        List<DocumentListener> listenersToNotify;
        synchronized (this) {
            ensureUnlocked();
            updatedDoc = store.changeMasterPassword(currentPassword, newPassword);
            char[] nextCopy = Arrays.copyOf(newPassword, newPassword.length);
            VaultKeyDerivation.wipe(masterPasswordCopy);
            this.masterPasswordCopy = nextCopy;
            this.currentDocument = updatedDoc;
            refreshMasterKeyFromDiskLocked();
            listenersToNotify = new ArrayList<>(documentListeners);
        }
        notifyDocumentListeners(listenersToNotify, updatedDoc);
        return updatedDoc;
    }

    /**
     * Attaches and verifies the master password on an active session that was unlocked via
     * biometrics, enabling password-dependent operations (sync, backup import).
     */
    public synchronized void attachMasterPassword(char[] masterPassword) throws VaultException {
        ensureUnlocked();
        validatePassword(masterPassword);
        if (masterPasswordCopy != null) {
            if (!matchesPassword(masterPassword)) {
                throw new VaultException(
                        VaultException.ErrorCode.AUTHENTICATION_FAILED,
                        "Master password verification failed");
            }
            return;
        }
        VaultStore.UnlockedVault verified = store.unlockWithKey(masterPassword);
        try {
            VaultKeyDerivation.wipe(masterKeyCopy);
            this.masterKeyCopy = Arrays.copyOf(verified.masterKey, verified.masterKey.length);
            this.masterPasswordCopy = Arrays.copyOf(masterPassword, masterPassword.length);
        } finally {
            verified.wipeKey();
        }
    }

    /**
     * Registers a listener notified whenever this session's authoritative {@link VaultDocument}
     * is updated.
     */
    public synchronized void addDocumentListener(DocumentListener listener) {
        Objects.requireNonNull(listener, "listener");
        if (!locked && !documentListeners.contains(listener)) {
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
     * Registers a callback invoked when {@link #lock()} or {@link #close()} runs.
     * If the session is already locked, {@code listener} is invoked immediately.
     */
    public void addLockListener(Runnable listener) {
        Objects.requireNonNull(listener, "listener");
        boolean alreadyLocked;
        synchronized (this) {
            alreadyLocked = locked;
            if (!alreadyLocked && !lockListeners.contains(listener)) {
                lockListeners.add(listener);
            }
        }
        if (alreadyLocked) {
            notifyListenerSafely(listener);
        }
    }

    /**
     * Unregisters a previously added lock listener.
     */
    public synchronized void removeLockListener(Runnable listener) {
        if (listener != null) {
            lockListeners.remove(listener);
        }
    }

    /**
     * Locks the session, zeroizing both the held master password {@code char[]} and 32-byte
     * master key {@code byte[]} in memory, clearing the in-memory decrypted document reference,
     * and notifying lock listeners.
     */
    public void lock() {
        List<Runnable> listenersToNotify;
        synchronized (this) {
            if (locked) {
                return;
            }
            VaultKeyDerivation.wipe(masterPasswordCopy);
            masterPasswordCopy = null;
            VaultKeyDerivation.wipe(masterKeyCopy);
            masterKeyCopy = null;
            currentDocument = null;
            locked = true;
            documentListeners.clear();
            listenersToNotify = new ArrayList<>(lockListeners);
            lockListeners.clear();
        }
        for (Runnable listener : listenersToNotify) {
            notifyListenerSafely(listener);
        }
    }

    /**
     * Constant-time verification of {@code candidate} against this unlocked session's password.
     */
    synchronized boolean matchesPassword(char[] candidate) {
        if (locked || masterPasswordCopy == null || candidate == null) {
            return false;
        }
        int diff = masterPasswordCopy.length ^ candidate.length;
        int maxLen = Math.max(masterPasswordCopy.length, candidate.length);
        for (int i = 0; i < maxLen; i++) {
            char a = i < masterPasswordCopy.length ? masterPasswordCopy[i] : 0;
            char b = i < candidate.length ? candidate[i] : 0;
            diff |= (a ^ b);
        }
        return diff == 0;
    }

    private VaultDocument persistDocumentLocked(VaultDocument next) throws VaultException {
        return store.saveWithMasterKey(next, masterKeyCopy);
    }

    private void refreshMasterKeyFromDiskLocked() throws VaultException {
        if (masterPasswordCopy == null) {
            return;
        }
        Pkv1Header header = store.inspectLocalHeader();
        byte[] derived = VaultKeyDerivation.deriveMasterKey(masterPasswordCopy, header);
        VaultKeyDerivation.wipe(masterKeyCopy);
        this.masterKeyCopy = derived;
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
        return masterPasswordCopy;
    }

    /** Package-private for unit test verification of master key zeroization. */
    synchronized byte[] internalMasterKeyBufferForTest() {
        return masterKeyCopy;
    }

    private void ensureUnlocked() throws VaultException {
        if (locked || masterKeyCopy == null) {
            throw new VaultException(VaultException.ErrorCode.AUTHENTICATION_FAILED, "Vault session is locked");
        }
    }

    private void ensureMasterPasswordAvailable() throws VaultException {
        ensureUnlocked();
        if (masterPasswordCopy == null) {
            throw new VaultException(
                    VaultException.ErrorCode.AUTHENTICATION_FAILED,
                    "Master password is required for this operation");
        }
    }

    private static void validatePassword(char[] masterPassword) throws VaultException {
        if (masterPassword == null || masterPassword.length == 0) {
            throw new VaultException(VaultException.ErrorCode.INVALID_FORMAT, "Master password must not be empty");
        }
    }

    private static void validateMasterKey(byte[] masterKey) throws VaultException {
        if (masterKey == null || masterKey.length != VaultKeyDerivation.KEY_BYTES) {
            throw new VaultException(VaultException.ErrorCode.INVALID_FORMAT, "Invalid master key length");
        }
    }
}
