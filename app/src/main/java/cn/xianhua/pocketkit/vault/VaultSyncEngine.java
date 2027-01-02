package cn.xianhua.pocketkit.vault;

import java.util.Objects;

/**
 * Zero-knowledge sync coordinator for {@code PKV1} vaults.
 *
 * <p>Sync flow:
 * <ol>
 *   <li>Download remote encrypted {@code PKV1} envelope (if it exists).</li>
 *   <li>Decrypt both local and remote vaults locally with the master password only.</li>
 *   <li>Deterministically merge concurrent edits and {@code deleted} tombstones via {@link VaultMerger}.</li>
 *   <li>Re-encrypt locally (preserving the existing local 32-byte salt when updating an existing
 *       local vault, or generating a fresh salt when initializing a new local vault, always with
 *       a fresh 12-byte nonce), persist atomically, and upload ONLY the encrypted {@code PKV1} bytes.</li>
 *   <li>If the remote changed concurrently ({@link VaultException.ErrorCode#SYNC_CONFLICT}),
 *       re-download, re-merge, and retry up to {@value #MAX_CONFLICT_RETRIES} times.</li>
 * </ol>
 */
public final class VaultSyncEngine {

    public static final int MAX_CONFLICT_RETRIES = 3;

    private VaultSyncEngine() {
    }

    public static final class SyncResult {
        private final VaultDocument document;
        private final String remoteVersionToken;
        private final boolean uploaded;
        private final boolean localUpdated;

        SyncResult(VaultDocument document, String remoteVersionToken, boolean uploaded, boolean localUpdated) {
            this.document = document;
            this.remoteVersionToken = remoteVersionToken;
            this.uploaded = uploaded;
            this.localUpdated = localUpdated;
        }

        public VaultDocument getDocument() {
            return document;
        }

        public String getRemoteVersionToken() {
            return remoteVersionToken;
        }

        public boolean isUploaded() {
            return uploaded;
        }

        public boolean isLocalUpdated() {
            return localUpdated;
        }
    }

    public static SyncResult sync(
            VaultStore localStore,
            VaultSyncTransport transport,
            char[] masterPassword) throws VaultException {
        Objects.requireNonNull(localStore, "localStore");
        Objects.requireNonNull(transport, "transport");
        if (masterPassword == null || masterPassword.length == 0) {
            throw new VaultException(VaultException.ErrorCode.INVALID_FORMAT, "Master password must not be empty");
        }
        if (!localStore.exists()) {
            return syncWithLocalDocument(localStore, null, transport, masterPassword, null);
        }
        VaultStore.UnlockedVault unlocked = localStore.unlockWithKey(masterPassword);
        try {
            return syncWithLocalDocument(
                    localStore, unlocked.document, transport, masterPassword, unlocked.masterKey);
        } finally {
            unlocked.wipeKey();
        }
    }

    static SyncResult syncWithLocalDocument(
            VaultStore localStore,
            VaultDocument initialLocalDoc,
            VaultSyncTransport transport,
            char[] masterPassword) throws VaultException {
        return syncWithLocalDocument(localStore, initialLocalDoc, transport, masterPassword, null);
    }

    static SyncResult syncWithLocalDocument(
            VaultStore localStore,
            VaultDocument initialLocalDoc,
            VaultSyncTransport transport,
            char[] masterPassword,
            byte[] localMasterKey) throws VaultException {
        Objects.requireNonNull(localStore, "localStore");
        Objects.requireNonNull(transport, "transport");
        if (masterPassword == null || masterPassword.length == 0) {
            throw new VaultException(VaultException.ErrorCode.INVALID_FORMAT, "Master password must not be empty");
        }

        VaultDocument localDoc = initialLocalDoc;

        for (int attempt = 0; attempt <= MAX_CONFLICT_RETRIES; attempt++) {
            VaultSyncTransport.RemoteSnapshot remoteSnapshot = transport.download();
            VaultDocument remoteDoc = null;
            if (remoteSnapshot.exists()) {
                byte[] remotePlaintext = null;
                try {
                    remotePlaintext = Pkv1Envelope.decrypt(remoteSnapshot.getEnvelopeBytes(), masterPassword);
                    remoteDoc = VaultDocument.fromJsonBytes(remotePlaintext);
                } finally {
                    VaultKeyDerivation.wipe(remotePlaintext);
                }
            }

            if (localDoc == null && remoteDoc == null) {
                VaultDocument empty = VaultDocument.createEmpty();
                byte[] encrypted = localStore.persistAndReturnEnvelope(empty, masterPassword);
                try {
                    VaultSyncTransport.RemoteSnapshot pushed = transport.upload(encrypted, null);
                    return new SyncResult(empty, pushed.getVersionToken(), true, true);
                } catch (VaultException ex) {
                    if (ex.getErrorCode() == VaultException.ErrorCode.SYNC_CONFLICT && attempt < MAX_CONFLICT_RETRIES) {
                        localDoc = empty;
                        continue;
                    }
                    throw ex;
                }
            }

            VaultDocument merged = VaultMerger.merge(localDoc, remoteDoc);
            boolean needLocalWrite = localDoc == null || !merged.equals(localDoc);
            boolean needRemoteUpload = remoteDoc == null || !merged.equals(remoteDoc);

            if (!needLocalWrite && !needRemoteUpload) {
                return new SyncResult(merged, remoteSnapshot.getVersionToken(), false, false);
            }

            byte[] envelopeToUpload;
            if (needLocalWrite) {
                if (localMasterKey != null && localStore.exists()) {
                    envelopeToUpload = localStore.persistAndReturnEnvelopeWithMasterKey(merged, localMasterKey);
                } else {
                    envelopeToUpload = localStore.persistAndReturnEnvelope(merged, masterPassword);
                }
                localDoc = merged;
            } else {
                envelopeToUpload = localStore.readEncryptedBytesOrNull();
                if (envelopeToUpload == null) {
                    envelopeToUpload = localStore.persistAndReturnEnvelope(merged, masterPassword);
                }
            }

            if (!needRemoteUpload) {
                return new SyncResult(merged, remoteSnapshot.getVersionToken(), false, true);
            }

            try {
                VaultSyncTransport.RemoteSnapshot pushed =
                        transport.upload(envelopeToUpload, remoteSnapshot.getVersionToken());
                return new SyncResult(merged, pushed.getVersionToken(), true, needLocalWrite);
            } catch (VaultException ex) {
                if (ex.getErrorCode() == VaultException.ErrorCode.SYNC_CONFLICT && attempt < MAX_CONFLICT_RETRIES) {
                    continue;
                }
                throw ex;
            }
        }
        throw new VaultException(VaultException.ErrorCode.SYNC_CONFLICT, "Vault sync conflict persisted after retries");
    }
}
