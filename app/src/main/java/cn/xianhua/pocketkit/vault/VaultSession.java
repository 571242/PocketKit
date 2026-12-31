package cn.xianhua.pocketkit.vault;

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
 */
public final class VaultSession implements AutoCloseable {

    private final VaultStore store;
    private final List<Runnable> lockListeners = new ArrayList<>();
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

    public synchronized boolean isLocked() {
        return locked;
    }

    public synchronized VaultDocument getDocument() throws VaultException {
        ensureUnlocked();
        return currentDocument;
    }

    public synchronized VaultDocument save(VaultDocument updated) throws VaultException {
        ensureUnlocked();
        this.currentDocument = store.save(updated, masterPasswordCopy);
        return this.currentDocument;
    }

    public synchronized VaultDocument upsertEntry(VaultEntry entry) throws VaultException {
        ensureUnlocked();
        return save(currentDocument.withUpsertedEntry(entry));
    }

    public synchronized VaultDocument deleteEntry(String entryId, long deletedAtEpochMs) throws VaultException {
        ensureUnlocked();
        return save(currentDocument.withDeletedEntry(entryId, deletedAtEpochMs));
    }

    public synchronized VaultSyncEngine.SyncResult sync(VaultSyncTransport transport) throws VaultException {
        ensureUnlocked();
        VaultSyncEngine.SyncResult result = VaultSyncEngine.sync(store, transport, masterPasswordCopy);
        this.currentDocument = result.getDocument();
        return result;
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
            listenersToNotify = new ArrayList<>(lockListeners);
            lockListeners.clear();
        }
        for (Runnable listener : listenersToNotify) {
            notifyListenerSafely(listener);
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
