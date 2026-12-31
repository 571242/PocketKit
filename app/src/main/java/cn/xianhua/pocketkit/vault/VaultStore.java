package cn.xianhua.pocketkit.vault;

import android.content.Context;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Objects;

/**
 * Local zero-knowledge vault store and encrypted backup coordinator.
 *
 * <p>On Android, local vault files are stored atomically under
 * {@code context.getNoBackupFilesDir()/vault/vault.pkv1} via {@link android.util.AtomicFile}.
 * Master passwords and decrypted vault payloads are never written to disk or logged.
 */
public final class VaultStore {

    public static final String DEFAULT_DIRECTORY_NAME = "vault";
    public static final String DEFAULT_FILE_NAME = "vault.pkv1";

    private final VaultFileBackend backend;
    private final boolean compressPayload;
    private final int memoryKiB;
    private final int iterations;
    private final int parallelism;

    /**
     * Opens the default local vault store under {@code context.getNoBackupFilesDir()}.
     */
    public static VaultStore forContext(Context context) {
        return forContext(context, DEFAULT_FILE_NAME);
    }

    /**
     * Opens a named local vault store under {@code context.getNoBackupFilesDir()}.
     */
    public static VaultStore forContext(Context context, String fileName) {
        Objects.requireNonNull(context, "context");
        String safeName = validateFileName(fileName);
        File dir = new File(context.getApplicationContext().getNoBackupFilesDir(), DEFAULT_DIRECTORY_NAME);
        File file = new File(dir, safeName);
        return new VaultStore(
                VaultFileBackend.androidAtomic(file),
                true,
                Pkv1Header.DEFAULT_MEMORY_KIB,
                Pkv1Header.DEFAULT_ITERATIONS,
                Pkv1Header.DEFAULT_PARALLELISM);
    }

    /**
     * Opens a pure-Java atomic vault store inside {@code directory} (for host JVM tests or tools).
     */
    public static VaultStore forDirectory(File directory) {
        return forDirectory(directory, DEFAULT_FILE_NAME);
    }

    public static VaultStore forDirectory(File directory, String fileName) {
        Objects.requireNonNull(directory, "directory");
        String safeName = validateFileName(fileName);
        return new VaultStore(
                VaultFileBackend.jvmAtomic(new File(directory, safeName)),
                true,
                Pkv1Header.DEFAULT_MEMORY_KIB,
                Pkv1Header.DEFAULT_ITERATIONS,
                Pkv1Header.DEFAULT_PARALLELISM);
    }

    VaultStore(
            VaultFileBackend backend,
            boolean compressPayload,
            int memoryKiB,
            int iterations,
            int parallelism) {
        this.backend = Objects.requireNonNull(backend, "backend");
        this.compressPayload = compressPayload;
        this.memoryKiB = memoryKiB;
        this.iterations = iterations;
        this.parallelism = parallelism;
    }

    public boolean exists() {
        return backend.exists();
    }

    public File getVaultFile() {
        return backend.targetFile();
    }

    /**
     * Creates a new encrypted vault with a fresh 32-byte salt and fresh 12-byte nonce,
     * persisting it atomically.
     */
    public synchronized VaultDocument create(VaultDocument document, char[] masterPassword) throws VaultException {
        Objects.requireNonNull(document, "document");
        VaultDocument normalized = document.withRevision(Math.max(1L, document.getRevision()), System.currentTimeMillis());
        byte[] salt = Pkv1Envelope.generateSalt();
        try {
            persistEncrypted(normalized, masterPassword, salt);
            return normalized;
        } finally {
            VaultKeyDerivation.wipe(salt);
        }
    }

    /**
     * Result of an authenticated vault unlock or creation carrying the decrypted document
     * and the derived 32-byte master key. Callers must wipe {@link #masterKey} when done
     * or transfer ownership to {@link VaultSessionGuard}.
     */
    public static final class UnlockedVault {
        public final VaultDocument document;
        public final byte[] masterKey;

        UnlockedVault(VaultDocument document, byte[] masterKey) {
            this.document = document;
            this.masterKey = masterKey;
        }

        public void wipeKey() {
            VaultKeyDerivation.wipe(masterKey);
        }

        @Override
        public String toString() {
            return "UnlockedVault{document=" + document + ", keyRedacted=true}";
        }
    }

    /**
     * Creates a new encrypted vault and returns both the normalized document and the derived
     * 32-byte master key so a session guard can hold it in memory without retaining the password.
     */
    public synchronized UnlockedVault createWithKey(VaultDocument document, char[] masterPassword) throws VaultException {
        Objects.requireNonNull(document, "document");
        VaultDocument normalized = document.withRevision(Math.max(1L, document.getRevision()), System.currentTimeMillis());
        byte[] salt = Pkv1Envelope.generateSalt();
        byte[] nonce = Pkv1Envelope.generateNonce();
        byte[] masterKey = null;
        try {
            Pkv1Header header = new Pkv1Header(
                    Pkv1Header.FORMAT_VERSION,
                    Pkv1Header.CIPHER_AES_256_GCM,
                    compressPayload ? Pkv1Header.FLAG_GZIP : Pkv1Header.FLAG_NONE,
                    Pkv1Header.KDF_ARGON2ID,
                    memoryKiB,
                    iterations,
                    parallelism,
                    salt,
                    nonce);
            masterKey = VaultKeyDerivation.deriveMasterKey(masterPassword, header);
            persistEncryptedWithMasterKey(normalized, masterKey, salt);
            byte[] keyOut = masterKey;
            masterKey = null;
            return new UnlockedVault(normalized, keyOut);
        } finally {
            VaultKeyDerivation.wipe(salt);
            VaultKeyDerivation.wipe(nonce);
            VaultKeyDerivation.wipe(masterKey);
        }
    }

    /**
     * Unlocks and decrypts the local vault using only the master password.
     *
     * <p>If any legacy {@code category="totp"} custom-field entries are present, they are
     * normalized to canonical {@link VaultEntry.Type#TOTP} entries and persisted atomically
     * before returning. Canonical-only vaults perform zero disk writes and keep their revision.
     */
    public synchronized VaultDocument unlock(char[] masterPassword) throws VaultException {
        UnlockedVault unlocked = unlockWithKey(masterPassword);
        try {
            return unlocked.document;
        } finally {
            unlocked.wipeKey();
        }
    }

    /**
     * Unlocks the local vault with the master password and returns the decrypted document
     * together with the derived 32-byte master key (caller must wipe on lock).
     *
     * <p>If any legacy {@code category="totp"} custom-field entries are present, they are
     * normalized to canonical {@link VaultEntry.Type#TOTP} entries and persisted atomically
     * before returning. Canonical-only vaults perform zero disk writes and keep their revision.
     */
    public synchronized UnlockedVault unlockWithKey(char[] masterPassword) throws VaultException {
        byte[] raw = readLocalEnvelope();
        Pkv1Header header = Pkv1Envelope.inspectHeader(raw);
        byte[] masterKey = null;
        byte[] plaintext = null;
        try {
            masterKey = VaultKeyDerivation.deriveMasterKey(masterPassword, header);
            VaultDocument doc;
            try {
                plaintext = Pkv1Envelope.decryptWithMasterKey(raw, masterKey);
                doc = VaultDocument.fromJsonBytes(plaintext);
            } finally {
                VaultKeyDerivation.wipe(plaintext);
                plaintext = null;
            }
            VaultDocument normalized = doc.normalizeLegacyTotpEntries();
            if (normalized != doc) {
                doc = saveWithMasterKey(normalized, masterKey);
            }
            byte[] keyOut = masterKey;
            masterKey = null;
            return new UnlockedVault(doc, keyOut);
        } finally {
            VaultKeyDerivation.wipe(plaintext);
            VaultKeyDerivation.wipe(masterKey);
        }
    }

    /**
     * Unlocks and decrypts the local vault using a previously derived (or biometrically unwrapped)
     * 32-byte master key.
     *
     * <p>If any legacy {@code category="totp"} custom-field entries are present, they are
     * normalized to canonical {@link VaultEntry.Type#TOTP} entries and persisted atomically
     * before returning. Canonical-only vaults perform zero disk writes and keep their revision.
     */
    public synchronized VaultDocument unlockWithMasterKey(byte[] masterKey) throws VaultException {
        byte[] raw = readLocalEnvelope();
        byte[] plaintext = null;
        VaultDocument document;
        try {
            plaintext = Pkv1Envelope.decryptWithMasterKey(raw, masterKey);
            document = VaultDocument.fromJsonBytes(plaintext);
        } finally {
            VaultKeyDerivation.wipe(plaintext);
        }
        VaultDocument normalized = document.normalizeLegacyTotpEntries();
        if (normalized != document) {
            return saveWithMasterKey(normalized, masterKey);
        }
        return document;
    }

    /**
     * Saves an updated vault document atomically using an already-derived 32-byte master key,
     * preserving the existing vault salt and rotating the 12-byte GCM nonce.
     */
    public synchronized VaultDocument saveWithMasterKey(VaultDocument document, byte[] masterKey) throws VaultException {
        Objects.requireNonNull(document, "document");
        if (masterKey == null || masterKey.length != VaultKeyDerivation.KEY_BYTES) {
            throw new VaultException(VaultException.ErrorCode.INVALID_FORMAT, "Invalid master key length");
        }
        byte[] salt = null;
        long baseRevision = document.getRevision();
        try {
            if (!backend.exists()) {
                throw new VaultException(VaultException.ErrorCode.VAULT_NOT_FOUND, "Local vault file does not exist");
            }
            byte[] existingRaw = readLocalEnvelope();
            Pkv1Header existingHeader = Pkv1Envelope.inspectHeader(existingRaw);
            salt = existingHeader.getSalt();
            VaultDocument nextDoc = document.withRevision(baseRevision + 1L, System.currentTimeMillis());
            persistEncryptedWithMasterKey(nextDoc, masterKey, salt);
            return nextDoc;
        } finally {
            VaultKeyDerivation.wipe(salt);
        }
    }

    /**
     * Saves an updated vault document atomically with a monotonic revision increment,
     * a fresh per-save 32-byte random salt, and a fresh 12-byte nonce.
     */
    public synchronized VaultDocument save(VaultDocument document, char[] masterPassword) throws VaultException {
        Objects.requireNonNull(document, "document");
        byte[] salt = Pkv1Envelope.generateSalt();
        long baseRevision = document.getRevision();
        try {
            VaultDocument nextDoc = document.withRevision(baseRevision + 1L, System.currentTimeMillis());
            persistEncrypted(nextDoc, masterPassword, salt);
            return nextDoc;
        } finally {
            VaultKeyDerivation.wipe(salt);
        }
    }

    /**
     * Persists a pre-merged vault document atomically with a fresh 32-byte salt and
     * fresh 12-byte nonce without altering its revision, returning the encrypted {@code PKV1} bytes.
     */
    synchronized byte[] persistAndReturnEnvelope(VaultDocument document, char[] masterPassword) throws VaultException {
        Objects.requireNonNull(document, "document");
        byte[] salt = Pkv1Envelope.generateSalt();
        byte[] jsonBytes = null;
        try {
            jsonBytes = document.toJsonBytes();
            byte[] envelope = Pkv1Envelope.encrypt(
                    jsonBytes,
                    masterPassword,
                    salt,
                    compressPayload,
                    memoryKiB,
                    iterations,
                    parallelism);
            backend.write(envelope);
            return envelope;
        } catch (VaultException ex) {
            throw ex;
        } catch (IOException ex) {
            throw new VaultException(VaultException.ErrorCode.IO_ERROR, "Failed to persist vault atomically");
        } finally {
            VaultKeyDerivation.wipe(salt);
            VaultKeyDerivation.wipe(jsonBytes);
        }
    }

    /**
     * Reads raw encrypted {@code PKV1} envelope bytes from the local store without decrypting,
     * or returns {@code null} if the local vault does not exist yet.
     */
    public synchronized byte[] readEncryptedBytesOrNull() throws VaultException {
        if (!backend.exists()) {
            return null;
        }
        return readLocalEnvelope();
    }

    /**
     * Changes the master password by verifying the current password, incrementing revision,
     * generating a fresh 32-byte salt and fresh 12-byte nonce, and writing atomically.
     */
    public synchronized VaultDocument changeMasterPassword(
            char[] currentPassword,
            char[] newPassword) throws VaultException {
        VaultDocument current = unlock(currentPassword);
        VaultDocument updated = current.withRevision(current.getRevision() + 1L, System.currentTimeMillis());
        byte[] freshSalt = Pkv1Envelope.generateSalt();
        try {
            persistEncrypted(updated, newPassword, freshSalt);
            return updated;
        } finally {
            VaultKeyDerivation.wipe(freshSalt);
        }
    }

    /**
     * Exports a self-contained, re-keyed encrypted {@code PKV1} backup with a fresh 32-byte salt
     * and fresh 12-byte nonce. Never writes plaintext to disk.
     */
    public synchronized byte[] exportBackupBytes(char[] masterPassword) throws VaultException {
        VaultDocument current = unlock(masterPassword);
        byte[] freshSalt = Pkv1Envelope.generateSalt();
        byte[] jsonBytes = null;
        try {
            jsonBytes = current.toJsonBytes();
            return Pkv1Envelope.encrypt(
                    jsonBytes,
                    masterPassword,
                    freshSalt,
                    compressPayload,
                    memoryKiB,
                    iterations,
                    parallelism);
        } finally {
            VaultKeyDerivation.wipe(freshSalt);
            VaultKeyDerivation.wipe(jsonBytes);
        }
    }

    /**
     * Writes an encrypted {@code PKV1} backup to the given output stream.
     */
    public synchronized void exportBackup(char[] masterPassword, OutputStream out) throws VaultException {
        Objects.requireNonNull(out, "out");
        byte[] encrypted = exportBackupBytes(masterPassword);
        try {
            out.write(encrypted);
            out.flush();
        } catch (IOException ex) {
            throw new VaultException(VaultException.ErrorCode.IO_ERROR, "Failed to write encrypted backup stream");
        }
    }

    /**
     * Atomically writes an encrypted {@code PKV1} backup to {@code destination}.
     */
    public synchronized void exportBackup(char[] masterPassword, File destination) throws VaultException {
        Objects.requireNonNull(destination, "destination");
        byte[] encrypted = exportBackupBytes(masterPassword);
        try {
            VaultFileBackend.jvmAtomic(destination).write(encrypted);
        } catch (IOException ex) {
            throw new VaultException(VaultException.ErrorCode.IO_ERROR, "Failed to write encrypted backup file");
        }
    }

    /**
     * Validates, authenticates, and imports an encrypted {@code PKV1} backup into this store.
     *
     * <p>Header bounds are validated before KDF memory allocation. If authentication or payload
     * parsing fails, the existing local vault is left untouched.
     */
    public synchronized VaultDocument importBackupBytes(
            byte[] backupBytes,
            char[] masterPassword) throws VaultException {
        // Validate header & KDF DoS bounds BEFORE allocating KDF memory.
        Pkv1Envelope.inspectHeader(backupBytes);
        byte[] plaintext = null;
        byte[] freshSalt = null;
        try {
            plaintext = Pkv1Envelope.decrypt(backupBytes, masterPassword);
            VaultDocument imported = VaultDocument.fromJsonBytes(plaintext);
            freshSalt = Pkv1Envelope.generateSalt();
            persistEncrypted(imported, masterPassword, freshSalt);
            return imported;
        } finally {
            VaultKeyDerivation.wipe(plaintext);
            VaultKeyDerivation.wipe(freshSalt);
        }
    }

    public synchronized VaultDocument importBackup(
            InputStream in,
            char[] masterPassword) throws VaultException {
        Objects.requireNonNull(in, "in");
        byte[] backupBytes = readBoundedStream(in, Pkv1Envelope.MAX_ENVELOPE_BYTES);
        return importBackupBytes(backupBytes, masterPassword);
    }

    /**
     * Validates, decrypts, and deterministically merges an encrypted {@code PKV1} backup
     * into the local vault (or imports directly if no local vault exists yet).
     */
    public synchronized VaultDocument importAndMergeBackupBytes(
            byte[] backupBytes,
            char[] masterPassword) throws VaultException {
        Pkv1Envelope.inspectHeader(backupBytes);
        byte[] plaintext = null;
        byte[] freshSalt = null;
        try {
            plaintext = Pkv1Envelope.decrypt(backupBytes, masterPassword);
            VaultDocument imported = VaultDocument.fromJsonBytes(plaintext);
            VaultDocument target;
            if (backend.exists()) {
                VaultDocument local = unlock(masterPassword);
                target = VaultMerger.merge(local, imported);
            } else {
                target = imported;
            }
            freshSalt = Pkv1Envelope.generateSalt();
            persistEncrypted(target, masterPassword, freshSalt);
            return target;
        } finally {
            VaultKeyDerivation.wipe(plaintext);
            VaultKeyDerivation.wipe(freshSalt);
        }
    }

    public synchronized VaultDocument importAndMergeBackup(
            InputStream in,
            char[] masterPassword) throws VaultException {
        Objects.requireNonNull(in, "in");
        byte[] backupBytes = readBoundedStream(in, Pkv1Envelope.MAX_ENVELOPE_BYTES);
        return importAndMergeBackupBytes(backupBytes, masterPassword);
    }

    public synchronized VaultDocument importBackup(
            File source,
            char[] masterPassword) throws VaultException {
        Objects.requireNonNull(source, "source");
        if (!source.isFile()) {
            throw new VaultException(VaultException.ErrorCode.VAULT_NOT_FOUND, "Backup file does not exist");
        }
        if (source.length() > Pkv1Envelope.MAX_ENVELOPE_BYTES) {
            throw new VaultException(VaultException.ErrorCode.INVALID_FORMAT, "Backup file exceeds maximum allowed size");
        }
        try (InputStream in = new FileInputStream(source)) {
            return importBackup(in, masterPassword);
        } catch (VaultException ex) {
            throw ex;
        } catch (IOException ex) {
            throw new VaultException(VaultException.ErrorCode.IO_ERROR, "Failed to read backup file");
        }
    }

    /**
     * Reads and inspects the local vault header without running Argon2id.
     */
    public synchronized Pkv1Header inspectLocalHeader() throws VaultException {
        return Pkv1Envelope.inspectHeader(readLocalEnvelope());
    }

    public synchronized void delete() throws VaultException {
        try {
            backend.delete();
        } catch (IOException ex) {
            throw new VaultException(VaultException.ErrorCode.IO_ERROR, "Failed to delete vault file");
        }
    }

    private void persistEncrypted(VaultDocument doc, char[] masterPassword, byte[] salt) throws VaultException {
        byte[] jsonBytes = null;
        try {
            jsonBytes = doc.toJsonBytes();
            byte[] envelope = Pkv1Envelope.encrypt(
                    jsonBytes,
                    masterPassword,
                    salt,
                    compressPayload,
                    memoryKiB,
                    iterations,
                    parallelism);
            backend.write(envelope);
        } catch (VaultException ex) {
            throw ex;
        } catch (IOException ex) {
            throw new VaultException(VaultException.ErrorCode.IO_ERROR, "Failed to persist vault atomically");
        } finally {
            VaultKeyDerivation.wipe(jsonBytes);
        }
    }

    private void persistEncryptedWithMasterKey(VaultDocument doc, byte[] masterKey, byte[] salt) throws VaultException {
        byte[] jsonBytes = null;
        try {
            jsonBytes = doc.toJsonBytes();
            byte[] envelope = Pkv1Envelope.encryptWithMasterKey(
                    jsonBytes,
                    masterKey,
                    salt,
                    compressPayload,
                    memoryKiB,
                    iterations,
                    parallelism);
            backend.write(envelope);
        } catch (VaultException ex) {
            throw ex;
        } catch (IOException ex) {
            throw new VaultException(VaultException.ErrorCode.IO_ERROR, "Failed to persist vault atomically");
        } finally {
            VaultKeyDerivation.wipe(jsonBytes);
        }
    }

    private byte[] readLocalEnvelope() throws VaultException {
        if (!backend.exists()) {
            throw new VaultException(VaultException.ErrorCode.VAULT_NOT_FOUND, "Local vault file does not exist");
        }
        try {
            byte[] data = backend.read();
            if (data.length > Pkv1Envelope.MAX_ENVELOPE_BYTES) {
                throw new VaultException(VaultException.ErrorCode.INVALID_FORMAT, "Local vault file exceeds size limit");
            }
            return data;
        } catch (VaultException ex) {
            throw ex;
        } catch (IOException ex) {
            throw new VaultException(VaultException.ErrorCode.IO_ERROR, "Failed to read local vault file");
        }
    }

    private static byte[] readBoundedStream(InputStream in, int maxBytes) throws VaultException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int total = 0;
        try {
            int read;
            while ((read = in.read(buf)) != -1) {
                total += read;
                if (total > maxBytes) {
                    throw new VaultException(
                            VaultException.ErrorCode.INVALID_FORMAT,
                            "Backup stream exceeds maximum allowed size");
                }
                out.write(buf, 0, read);
            }
            return out.toByteArray();
        } catch (VaultException ex) {
            throw ex;
        } catch (IOException ex) {
            throw new VaultException(VaultException.ErrorCode.IO_ERROR, "Failed to read backup stream");
        }
    }

    private static String validateFileName(String fileName) {
        if (fileName == null || fileName.isEmpty()
                || fileName.contains("/") || fileName.contains("\\") || fileName.contains("..")) {
            throw new IllegalArgumentException("Invalid vault file name");
        }
        return fileName;
    }
}
