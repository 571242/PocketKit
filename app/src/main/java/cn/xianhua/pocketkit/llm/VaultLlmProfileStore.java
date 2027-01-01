package cn.xianhua.pocketkit.llm;

import android.content.Context;

import cn.xianhua.pocketkit.vault.VaultDocument;
import cn.xianhua.pocketkit.vault.VaultEntry;
import cn.xianhua.pocketkit.vault.VaultException;
import cn.xianhua.pocketkit.vault.VaultSession;
import cn.xianhua.pocketkit.vault.VaultSessionManager;
import cn.xianhua.pocketkit.vault.VaultStore;

import java.io.File;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;

/**
 * Vault-backed store for {@link LlmProfile} records persisted exclusively inside PocketKit's
 * {@code PKV1} encrypted vault via {@link VaultSessionManager}, {@link VaultSession}, and
 * {@link VaultStore}.
 *
 * <p>On Android, {@link #forContext(Context)} attaches to the process-wide
 * {@link VaultSessionManager} targeting {@code Context.getNoBackupFilesDir()/vault/vault.pkv1}.
 * All profile writes serialize through the authoritative {@link VaultSession} using Argon2id and
 * AES-256-GCM with a fresh 32-byte salt and 12-byte nonce per save. When the underlying session
 * is locked or closed, all decrypted {@link LlmProfile} instances cached or issued by this store
 * are immediately zeroized and cleared from memory.
 */
public final class VaultLlmProfileStore implements AutoCloseable {

    private final VaultSessionManager sessionManager;
    private final VaultSession directSession;
    private final Runnable directLockListener;
    private final VaultSession.DocumentListener directDocumentListener;
    private final VaultSessionManager.SessionListener managerListener;
    private final List<WeakReference<LlmProfile>> trackedProfiles = new ArrayList<>();
    private VaultDocument cachedDocument;
    private List<LlmProfile> cachedAllProfiles = Collections.emptyList();

    private VaultLlmProfileStore(VaultSession session) {
        this.sessionManager = null;
        this.directSession = Objects.requireNonNull(session, "session");
        this.managerListener = null;
        this.directLockListener = this::clearDecryptedProfiles;
        this.directDocumentListener = this::onExternalDocumentUpdated;
        this.directSession.addLockListener(this.directLockListener);
        this.directSession.addDocumentListener(this.directDocumentListener);
    }

    private VaultLlmProfileStore(VaultSessionManager sessionManager) {
        this.sessionManager = Objects.requireNonNull(sessionManager, "sessionManager");
        this.directSession = null;
        this.directLockListener = null;
        this.directDocumentListener = null;
        this.managerListener = new VaultSessionManager.SessionListener() {
            @Override
            public void onDocumentUpdated(VaultDocument document) {
                onExternalDocumentUpdated(document);
            }

            @Override
            public void onVaultLocked(VaultSessionManager.LockReason reason) {
                clearDecryptedProfiles();
            }
        };
        this.sessionManager.addListener(this.managerListener);
    }

    /**
     * Opens the canonical default local {@code PKV1} vault store under
     * {@code context.getNoBackupFilesDir()/vault/vault.pkv1}.
     */
    public static VaultStore defaultStoreForContext(Context context) {
        return VaultStore.forContext(context);
    }

    /**
     * Opens a canonical host-JVM atomic {@code PKV1} vault store inside {@code directory}.
     */
    public static VaultStore forDirectory(File directory) {
        return VaultStore.forDirectory(directory);
    }

    /**
     * Attaches an LLM profile store view to the process-wide {@link VaultSessionManager} for
     * {@code context}. Call {@link #detach()} or {@link #close()} when the owning screen stops
     * to unregister listeners without locking the shared vault session.
     */
    public static VaultLlmProfileStore forContext(Context context) {
        return open(VaultSessionManager.forContext(context));
    }

    /**
     * Attaches an LLM profile store view to a shared {@link VaultSessionManager}.
     */
    public static VaultLlmProfileStore open(VaultSessionManager sessionManager) {
        return new VaultLlmProfileStore(sessionManager);
    }

    /**
     * Attaches an LLM profile store view to an already-unlocked {@link VaultSession}.
     */
    public static VaultLlmProfileStore open(VaultSession session) {
        return new VaultLlmProfileStore(session);
    }

    /**
     * Unlocks an existing {@code PKV1} vault with {@code masterPassword} and returns a
     * vault-backed LLM profile store.
     */
    public static VaultLlmProfileStore unlock(VaultStore store, char[] masterPassword) throws VaultException {
        return new VaultLlmProfileStore(VaultSession.unlock(store, masterPassword));
    }

    /**
     * Creates a new empty {@code PKV1} vault with {@code masterPassword} and returns an
     * unlocked LLM profile store.
     */
    public static VaultLlmProfileStore createAndUnlock(VaultStore store, char[] masterPassword) throws VaultException {
        return new VaultLlmProfileStore(VaultSession.createAndUnlock(store, VaultDocument.createEmpty(), masterPassword));
    }

    public boolean isLocked() {
        if (sessionManager != null) {
            return !sessionManager.isUnlocked();
        }
        return directSession.isLocked();
    }

    /**
     * Lists all active (non-deleted) LLM profiles in the unlocked vault.
     */
    public synchronized List<LlmProfile> listProfiles() throws VaultException {
        List<LlmProfile> all = loadAllProfilesLocked();
        List<LlmProfile> active = new ArrayList<>();
        for (LlmProfile profile : all) {
            if (!profile.isDeleted()) {
                active.add(profile);
            }
        }
        return Collections.unmodifiableList(active);
    }

    /**
     * Lists all LLM profiles in the unlocked vault, including deleted tombstones.
     */
    public synchronized List<LlmProfile> listAllProfilesIncludingDeleted() throws VaultException {
        return loadAllProfilesLocked();
    }

    /**
     * Finds an active (non-deleted) LLM profile by {@code profileId}, or returns {@code null}.
     */
    public synchronized LlmProfile findProfileById(String profileId) throws VaultException {
        if (profileId == null || profileId.isEmpty()) {
            // Still enforce lock check so locked sessions fail closed consistently.
            requireDocument();
            return null;
        }
        for (LlmProfile profile : loadAllProfilesLocked()) {
            if (!profile.isDeleted() && profileId.equals(profile.getId())) {
                return profile;
            }
        }
        return null;
    }

    /**
     * Persists a new or updated {@link LlmProfile} atomically through {@link VaultSession#mutate}.
     */
    public synchronized LlmProfile saveProfile(LlmProfile profile) throws VaultException {
        if (profile == null) {
            throw new VaultException(VaultException.ErrorCode.INVALID_FORMAT, "LLM profile must not be null");
        }
        final VaultEntry[] savedEntryHolder = new VaultEntry[1];
        VaultDocument savedDoc = mutateSession(current -> {
            VaultEntry existing = findVaultEntryById(current, profile.getId());
            LlmProfile normalized = profile;
            if (existing != null) {
                if (!LlmProfileMapper.isLlmProfileEntry(existing)) {
                    throw new VaultException(
                            VaultException.ErrorCode.INVALID_FORMAT,
                            "Entry ID belongs to a non-LLM vault entry");
                }
                if (profile.getRevision() <= existing.getRevision()) {
                    long nextUpdatedAt = profile.getUpdatedAtEpochMs() > existing.getUpdatedAtEpochMs()
                            ? profile.getUpdatedAtEpochMs()
                            : Math.max(System.currentTimeMillis(), existing.getUpdatedAtEpochMs() + 1L);
                    normalized = profile.toBuilder()
                            .createdAtEpochMs(existing.getCreatedAtEpochMs())
                            .updatedAtEpochMs(nextUpdatedAt)
                            .revision(existing.getRevision() + 1L)
                            .build();
                }
            }
            VaultEntry entry = LlmProfileMapper.toVaultEntry(normalized);
            savedEntryHolder[0] = entry;
            return current.withUpsertedEntry(entry);
        });
        refreshCacheLocked(savedDoc);

        VaultEntry entry = savedEntryHolder[0];
        for (LlmProfile saved : cachedAllProfiles) {
            if (saved.getId().equals(entry.getId())) {
                return saved;
            }
        }
        LlmProfile mapped = LlmProfileMapper.fromVaultEntry(entry);
        trackProfileLocked(mapped);
        return mapped;
    }

    /**
     * Soft-deletes (tombstones) an LLM profile atomically through {@link VaultSession#mutate}.
     * Non-LLM vault entries are never modified.
     */
    public synchronized void deleteProfile(String profileId, long deletedAtEpochMs) throws VaultException {
        Objects.requireNonNull(profileId, "profileId");
        VaultDocument savedDoc = mutateSession(current -> {
            VaultEntry existing = findVaultEntryById(current, profileId);
            if (existing == null) {
                return current;
            }
            if (!LlmProfileMapper.isLlmProfileEntry(existing)) {
                throw new VaultException(
                        VaultException.ErrorCode.INVALID_FORMAT,
                        "Entry ID belongs to a non-LLM vault entry");
            }
            return current.withDeletedEntry(profileId, deletedAtEpochMs);
        });
        refreshCacheLocked(savedDoc);
    }

    /**
     * Unregisters listeners from the underlying {@link VaultSessionManager} or {@link VaultSession}
     * and clears cached decrypted profiles without locking a shared {@link VaultSessionManager}.
     */
    public void detach() {
        if (sessionManager != null) {
            sessionManager.removeListener(managerListener);
        } else if (directSession != null) {
            directSession.removeLockListener(directLockListener);
            directSession.removeDocumentListener(directDocumentListener);
        }
        clearDecryptedProfiles();
    }

    /**
     * Locks the underlying {@link VaultSessionManager} or {@link VaultSession}, zeroizing both the
     * master password buffer and all decrypted {@link LlmProfile} secrets tracked by this store.
     */
    public void lock() {
        if (sessionManager != null) {
            sessionManager.lock();
        } else {
            directSession.lock();
        }
    }

    @Override
    public void close() {
        if (sessionManager != null) {
            detach();
        } else {
            lock();
        }
    }

    private VaultDocument requireDocument() throws VaultException {
        if (sessionManager != null) {
            return sessionManager.getDocument();
        }
        return directSession.getDocument();
    }

    private VaultDocument mutateSession(VaultSession.DocumentMutator mutator) throws VaultException {
        if (sessionManager != null) {
            return sessionManager.mutate(mutator);
        }
        return directSession.mutate(mutator);
    }

    private List<LlmProfile> loadAllProfilesLocked() throws VaultException {
        VaultDocument doc = requireDocument();
        if (doc != cachedDocument) {
            refreshCacheLocked(doc);
        }
        return cachedAllProfiles;
    }

    private synchronized void onExternalDocumentUpdated(VaultDocument doc) {
        if (doc == null) {
            return;
        }
        if (cachedDocument != null && doc.getRevision() < cachedDocument.getRevision()) {
            return;
        }
        try {
            refreshCacheLocked(doc);
        } catch (VaultException ignored) {
            // Invalidate cache so next explicit read surfaces any VaultException cleanly.
            cachedDocument = null;
        }
    }

    private void refreshCacheLocked(VaultDocument doc) throws VaultException {
        List<LlmProfile> extracted = LlmProfileMapper.extractProfiles(doc, true);
        for (LlmProfile profile : extracted) {
            trackProfileLocked(profile);
        }
        this.cachedDocument = doc;
        this.cachedAllProfiles = extracted;
    }

    private void trackProfileLocked(LlmProfile profile) {
        Iterator<WeakReference<LlmProfile>> it = trackedProfiles.iterator();
        while (it.hasNext()) {
            if (it.next().get() == null) {
                it.remove();
            }
        }
        trackedProfiles.add(new WeakReference<>(profile));
    }

    private synchronized void clearDecryptedProfiles() {
        for (LlmProfile profile : cachedAllProfiles) {
            profile.wipeSecret();
        }
        for (WeakReference<LlmProfile> ref : trackedProfiles) {
            LlmProfile profile = ref.get();
            if (profile != null) {
                profile.wipeSecret();
            }
        }
        trackedProfiles.clear();
        cachedAllProfiles = Collections.emptyList();
        cachedDocument = null;
    }

    private static VaultEntry findVaultEntryById(VaultDocument doc, String id) {
        for (VaultEntry entry : doc.getEntries()) {
            if (entry.getId().equals(id)) {
                return entry;
            }
        }
        return null;
    }

    @Override
    public synchronized String toString() {
        return "VaultLlmProfileStore{locked=" + isLocked()
                + ", cachedProfiles=" + cachedAllProfiles.size()
                + ", redacted=true}";
    }
}
