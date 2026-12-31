package cn.xianhua.pocketkit.vault;

import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Lockable in-memory session for an unlocked {@code PKV1} vault.
 *
 * <p>Holds an owned copy of the master password {@code char[]} (master password only; no
 * recovery keys or secondary key-wrapping layers) and zeroizes it immediately when
 * {@link #lock()} or {@link #close()} is called.
 *
 * <p>All mutations ({@link #mutate(DocumentMutator)}, {@link #save(VaultDocument)},
 * {@link #upsertEntry(VaultEntry)}, {@link #deleteEntry(String, long)},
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
    private VaultDocument currentDocument;
    private boolean locked;

    private VaultSession(VaultStore store, char[] masterPassword, VaultDocument document) {
        this.store = Objects.requireNonNull(store, "store");
        this.masterPasswordCopy = Arrays.copyOf(masterPassword, masterPassword.length);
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
        VaultDocument created = store.create(initialDocument, masterPassword);
        return new VaultSession(store, masterPassword, created);
    }

    /**
     * Unlocks an existing vault using {@code masterPassword} and returns an unlocked session.
     * The caller may wipe its own {@code masterPassword} array immediately after this call returns.
     */
    public static VaultSession unlock(VaultStore store, char[] masterPassword) throws VaultException {
        Objects.requireNonNull(store, "store");
        validatePassword(masterPassword);
        VaultDocument unlocked = store.unlock(masterPassword);
        return new VaultSession(store, masterPassword, unlocked);
    }

    public VaultStore getStore() {
        return store;
    }

    public synchronized boolean isLocked() {
        return locked;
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
            updatedDoc = store.save(next, masterPasswordCopy);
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
            savedDoc = store.save(updated, masterPasswordCopy);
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

    public VaultSyncEngine.SyncResult sync(VaultSyncTransport transport) throws VaultException {
        Objects.requireNonNull(transport, "transport");
        VaultSyncEngine.SyncResult result;
        VaultDocument updatedDoc;
        List<DocumentListener> listenersToNotify;
        synchronized (this) {
            ensureUnlocked();
            result = VaultSyncEngine.syncWithLocalDocument(store, currentDocument, transport, masterPasswordCopy);
            updatedDoc = result.getDocument();
            this.currentDocument = updatedDoc;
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
            ensureUnlocked();
            imported = store.importBackupBytes(backupBytes, masterPasswordCopy);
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
            ensureUnlocked();
            imported = store.importBackup(in, masterPasswordCopy);
            this.currentDocument = imported;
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
            ensureUnlocked();
            Pkv1Envelope.inspectHeader(backupBytes);
            byte[] plaintext = null;
            try {
                plaintext = Pkv1Envelope.decrypt(backupBytes, masterPasswordCopy);
                VaultDocument imported = VaultDocument.fromJsonBytes(plaintext);
                VaultDocument target = VaultMerger.merge(currentDocument, imported);
                store.persistAndReturnEnvelope(target, masterPasswordCopy);
                merged = target;
            } finally {
                VaultKeyDerivation.wipe(plaintext);
            }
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
            ensureUnlocked();
            merged = store.importAndMergeBackup(in, masterPasswordCopy);
            this.currentDocument = merged;
            listenersToNotify = new ArrayList<>(documentListeners);
        }
        notifyDocumentListeners(listenersToNotify, merged);
        return merged;
    }

    public synchronized byte[] exportBackupBytes() throws VaultException {
        ensureUnlocked();
        return store.exportBackupBytes(masterPasswordCopy);
    }

    public synchronized void exportBackup(OutputStream out) throws VaultException {
        Objects.requireNonNull(out, "out");
        ensureUnlocked();
        store.exportBackup(masterPasswordCopy, out);
    }

    /**
     * Rotates the vault master password while keeping this session unlocked and updating the
     * held password buffer (zeroizing the previous buffer immediately).
     */
    public VaultDocument changeMasterPassword(char[] newPassword) throws VaultException {
        validatePassword(newPassword);
        VaultDocument updatedDoc;
        List<DocumentListener> listenersToNotify;
        synchronized (this) {
            ensureUnlocked();
            updatedDoc = store.changeMasterPassword(masterPasswordCopy, newPassword);
            char[] nextCopy = Arrays.copyOf(newPassword, newPassword.length);
            VaultKeyDerivation.wipe(masterPasswordCopy);
            this.masterPasswordCopy = nextCopy;
            this.currentDocument = updatedDoc;
            listenersToNotify = new ArrayList<>(documentListeners);
        }
        notifyDocumentListeners(listenersToNotify, updatedDoc);
        return updatedDoc;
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
     * Locks the session, zeroizing the held master password {@code char[]} in memory,
     * clearing the in-memory decrypted document reference, and notifying lock listeners.
     */
    public void lock() {
        List<Runnable> listenersToNotify;
        synchronized (this) {
            if (locked) {
                return;
            }
            VaultKeyDerivation.wipe(masterPasswordCopy);
            masterPasswordCopy = null;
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

    private void ensureUnlocked() throws VaultException {
        if (locked || masterPasswordCopy == null) {
            throw new VaultException(VaultException.ErrorCode.AUTHENTICATION_FAILED, "Vault session is locked");
        }
    }

    private static void validatePassword(char[] masterPassword) throws VaultException {
        if (masterPassword == null || masterPassword.length == 0) {
            throw new VaultException(VaultException.ErrorCode.INVALID_FORMAT, "Master password must not be empty");
        }
    }
}
