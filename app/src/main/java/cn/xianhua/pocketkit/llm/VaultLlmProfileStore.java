package cn.xianhua.pocketkit.llm;

import android.content.Context;

import cn.xianhua.pocketkit.vault.VaultDocument;
import cn.xianhua.pocketkit.vault.VaultEntry;
import cn.xianhua.pocketkit.vault.VaultException;
import cn.xianhua.pocketkit.vault.VaultSession;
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
 * {@code PKV1} encrypted vault via {@link VaultSession} and {@link VaultStore}.
 *
 * <p>On Android, {@link #defaultStoreForContext(Context)} targets
 * {@code Context.getNoBackupFilesDir()/vault/vault.pkv1}. All profile writes use Argon2id
 * and AES-256-GCM with a fresh 32-byte salt and 12-byte nonce per save. When the underlying
 * {@link VaultSession} is locked or closed, all decrypted {@link LlmProfile} instances cached
 * or issued by this store are immediately zeroized and cleared from memory.
 */
public final class VaultLlmProfileStore implements AutoCloseable {

    private final VaultSession session;
    private final Runnable lockListener;
    private final List<WeakReference<LlmProfile>> trackedProfiles = new ArrayList<>();
    private VaultDocument cachedDocument;
    private List<LlmProfile> cachedAllProfiles = Collections.emptyList();

    private VaultLlmProfileStore(VaultSession session) {
        this.session = Objects.requireNonNull(session, "session");
        this.lockListener = this::clearDecryptedProfiles;
        this.session.addLockListener(this.lockListener);
    }

    /**
     * Opens the default local {@code PKV1} vault store under
     * {@code context.getNoBackupFilesDir()/vault/vault.pkv1}.
     */
    public static VaultStore defaultStoreForContext(Context context) {
        return VaultStore.forContext(context);
    }

    /**
     * Opens a host-JVM atomic {@code PKV1} vault store inside {@code directory}.
     */
    public static VaultStore forDirectory(File directory) {
        return VaultStore.forDirectory(directory);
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
        return session.isLocked();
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
            session.getDocument();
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
     * Persists a new or updated {@link LlmProfile} through {@link VaultSession#upsertEntry(VaultEntry)}.
     */
    public synchronized LlmProfile saveProfile(LlmProfile profile) throws VaultException {
        if (profile == null) {
            throw new VaultException(VaultException.ErrorCode.INVALID_FORMAT, "LLM profile must not be null");
        }
        VaultDocument current = session.getDocument();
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
        VaultDocument savedDoc = session.upsertEntry(entry);
        refreshCacheLocked(savedDoc);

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
     * Soft-deletes (tombstones) an LLM profile via {@link VaultSession#deleteEntry(String, long)}.
     * Non-LLM vault entries are never modified.
     */
    public synchronized void deleteProfile(String profileId, long deletedAtEpochMs) throws VaultException {
        Objects.requireNonNull(profileId, "profileId");
        VaultDocument current = session.getDocument();
        VaultEntry existing = findVaultEntryById(current, profileId);
        if (existing == null) {
            return;
        }
        if (!LlmProfileMapper.isLlmProfileEntry(existing)) {
            throw new VaultException(
                    VaultException.ErrorCode.INVALID_FORMAT,
                    "Entry ID belongs to a non-LLM vault entry");
        }
        VaultDocument savedDoc = session.deleteEntry(profileId, deletedAtEpochMs);
        refreshCacheLocked(savedDoc);
    }

    /**
     * Locks the underlying {@link VaultSession}, zeroizing both the master password buffer
     * and all decrypted {@link LlmProfile} secrets tracked by this store.
     */
    public void lock() {
        session.lock();
    }

    @Override
    public void close() {
        lock();
    }

    private List<LlmProfile> loadAllProfilesLocked() throws VaultException {
        VaultDocument doc = session.getDocument();
        if (doc != cachedDocument) {
            refreshCacheLocked(doc);
        }
        return cachedAllProfiles;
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
        return "VaultLlmProfileStore{locked=" + session.isLocked()
                + ", cachedProfiles=" + cachedAllProfiles.size()
                + ", redacted=true}";
    }
}
