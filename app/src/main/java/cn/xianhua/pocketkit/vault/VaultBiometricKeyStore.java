package cn.xianhua.pocketkit.vault;

import android.content.Context;
import android.os.Build;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyPermanentlyInvalidatedException;
import android.security.keystore.KeyProperties;

import androidx.annotation.RequiresApi;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.GeneralSecurityException;
import java.security.InvalidKeyException;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Objects;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Manages the hardware-backed {@code AndroidKeyStore} AES-256-GCM key and wrapped vault master key
 * blob used by platform {@link android.hardware.biometrics.BiometricPrompt}.
 *
 * <p>Security properties:
 * <ul>
 *   <li>KeyStore key is AES-256-GCM with {@code setUserAuthenticationRequired(true)} and
 *       {@code setInvalidatedByBiometricEnrollment(true)}.</li>
 *   <li>Wrapped blob is stored atomically under {@code noBackupFilesDir/vault/biometric_wrap.bin}
 *       (never in {@code SharedPreferences} or backup-eligible locations).</li>
 *   <li>Each wrapped blob is cryptographically bound via AES-GCM AAD to {@code SHA-256(vaultSalt)}.
 *       Rotating the master password/salt or enrolling new biometrics automatically invalidates
 *       the wrapped blob and forces fallback to master-password unlock.</li>
 * </ul>
 */
public final class VaultBiometricKeyStore {

    public static final String KEY_ALIAS = "cn.xianhua.pocketkit.vault.biometric_kek_v1";
    public static final String DEFAULT_WRAP_FILE_NAME = "biometric_wrap.bin";

    private static final byte[] BLOB_MAGIC = {'P', 'K', 'B', 'W'};
    private static final byte BLOB_VERSION = 1;
    private static final int SALT_HASH_BYTES = 32;
    private static final int GCM_IV_BYTES = 12;
    private static final int GCM_TAG_BITS = 128;
    private static final int MIN_BLOB_BYTES = 4 + 1 + SALT_HASH_BYTES + 1 + GCM_IV_BYTES + (GCM_TAG_BITS / 8);
    private static final String AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding";
    private static final String ANDROID_KEYSTORE = "AndroidKeyStore";

    public enum PrepareStatus {
        READY,
        NOT_ENROLLED,
        KEY_INVALIDATED,
        SALT_MISMATCH,
        ERROR
    }

    public static final class PrepareResult {
        public final PrepareStatus status;
        public final Cipher cipher;
        final WrappedBlob blob;

        private PrepareResult(PrepareStatus status, Cipher cipher, WrappedBlob blob) {
            this.status = status;
            this.cipher = cipher;
            this.blob = blob;
        }

        static PrepareResult ready(Cipher cipher, WrappedBlob blob) {
            return new PrepareResult(PrepareStatus.READY, cipher, blob);
        }

        static PrepareResult failed(PrepareStatus status) {
            return new PrepareResult(status, null, null);
        }
    }

    public interface KeyProvider {
        SecretKey getOrCreateKey(String alias) throws GeneralSecurityException, IOException;

        SecretKey loadExistingKey(String alias) throws GeneralSecurityException, IOException;

        void deleteKey(String alias);

        boolean isKeyInvalidatedException(Throwable error);
    }

    static final class WrappedBlob {
        final byte[] saltHash;
        final byte[] iv;
        final byte[] ciphertext;

        WrappedBlob(byte[] saltHash, byte[] iv, byte[] ciphertext) {
            this.saltHash = saltHash;
            this.iv = iv;
            this.ciphertext = ciphertext;
        }

        byte[] serialize() {
            ByteBuffer buf = ByteBuffer.allocate(
                    BLOB_MAGIC.length + 1 + SALT_HASH_BYTES + 1 + iv.length + ciphertext.length)
                    .order(ByteOrder.BIG_ENDIAN);
            buf.put(BLOB_MAGIC);
            buf.put(BLOB_VERSION);
            buf.put(saltHash);
            buf.put((byte) iv.length);
            buf.put(iv);
            buf.put(ciphertext);
            return buf.array();
        }

        static WrappedBlob parse(byte[] raw) throws VaultException {
            if (raw == null || raw.length < MIN_BLOB_BYTES) {
                throw new VaultException(VaultException.ErrorCode.INVALID_FORMAT, "Invalid biometric key blob");
            }
            for (int i = 0; i < BLOB_MAGIC.length; i++) {
                if (raw[i] != BLOB_MAGIC[i]) {
                    throw new VaultException(VaultException.ErrorCode.INVALID_FORMAT, "Invalid biometric blob magic");
                }
            }
            ByteBuffer buf = ByteBuffer.wrap(raw, BLOB_MAGIC.length, raw.length - BLOB_MAGIC.length)
                    .order(ByteOrder.BIG_ENDIAN);
            byte version = buf.get();
            if (version != BLOB_VERSION) {
                throw new VaultException(VaultException.ErrorCode.UNSUPPORTED_VERSION, "Unsupported biometric blob version");
            }
            byte[] saltHash = new byte[SALT_HASH_BYTES];
            buf.get(saltHash);
            int ivLen = buf.get() & 0xFF;
            if (ivLen != GCM_IV_BYTES || buf.remaining() < (GCM_TAG_BITS / 8) + 1) {
                throw new VaultException(VaultException.ErrorCode.INVALID_FORMAT, "Invalid biometric blob IV length");
            }
            byte[] iv = new byte[ivLen];
            buf.get(iv);
            byte[] ciphertext = new byte[buf.remaining()];
            buf.get(ciphertext);
            return new WrappedBlob(saltHash, iv, ciphertext);
        }
    }

    private final VaultFileBackend storage;
    private final KeyProvider keyProvider;
    private final String keyAlias;

    public static VaultBiometricKeyStore forContext(Context context) {
        Objects.requireNonNull(context, "context");
        File dir = new File(context.getApplicationContext().getNoBackupFilesDir(), VaultStore.DEFAULT_DIRECTORY_NAME);
        File file = new File(dir, DEFAULT_WRAP_FILE_NAME);
        return new VaultBiometricKeyStore(
                VaultFileBackend.androidAtomic(file),
                new AndroidKeyStoreProvider(),
                KEY_ALIAS);
    }

    VaultBiometricKeyStore(VaultFileBackend storage, KeyProvider keyProvider, String keyAlias) {
        this.storage = Objects.requireNonNull(storage, "storage");
        this.keyProvider = Objects.requireNonNull(keyProvider, "keyProvider");
        this.keyAlias = Objects.requireNonNull(keyAlias, "keyAlias");
    }

    public boolean isBiometricEnrolledForVault() {
        return storage.exists();
    }

    /**
     * Deletes the wrapped key blob and removes the KeyStore key alias.
     */
    public void clearEnrollment() {
        try {
            storage.delete();
        } catch (IOException ignored) {
            // Best-effort cleanup without leaking secrets.
        }
        keyProvider.deleteKey(keyAlias);
    }

    /**
     * Prepares an AES-256-GCM encryption {@link Cipher} bound to the biometric KeyStore key.
     * Pass the returned cipher to {@code BiometricPrompt.CryptoObject}; after user authentication,
     * call {@link #finishWrap(Cipher, byte[], byte[])}.
     */
    public Cipher prepareWrapCipher() throws VaultException {
        try {
            // Recreate a fresh key when enabling biometric unlock so previous invalidations are cleared.
            keyProvider.deleteKey(keyAlias);
            SecretKey secretKey = keyProvider.getOrCreateKey(keyAlias);
            Cipher cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, secretKey);
            return cipher;
        } catch (GeneralSecurityException | IOException ex) {
            throw new VaultException(VaultException.ErrorCode.IO_ERROR, "Failed to initialize biometric wrap cipher");
        }
    }

    /**
     * Wraps {@code masterKey} using the biometrically-authenticated encryption {@code cipher}
     * and persists the wrapped blob atomically, bound to {@code vaultSalt}.
     */
    public void finishWrap(Cipher authenticatedCipher, byte[] masterKey, byte[] vaultSalt) throws VaultException {
        Objects.requireNonNull(authenticatedCipher, "authenticatedCipher");
        if (masterKey == null || masterKey.length != VaultKeyDerivation.KEY_BYTES) {
            throw new VaultException(VaultException.ErrorCode.INVALID_FORMAT, "Invalid master key length");
        }
        if (vaultSalt == null || vaultSalt.length != Pkv1Header.SALT_BYTES) {
            throw new VaultException(VaultException.ErrorCode.INVALID_FORMAT, "Invalid vault salt length");
        }
        byte[] saltHash = sha256(vaultSalt);
        try {
            authenticatedCipher.updateAAD(saltHash);
            byte[] ciphertext = authenticatedCipher.doFinal(masterKey);
            byte[] iv = authenticatedCipher.getIV();
            if (iv == null || iv.length != GCM_IV_BYTES) {
                throw new VaultException(VaultException.ErrorCode.IO_ERROR, "Unexpected biometric cipher IV length");
            }
            WrappedBlob blob = new WrappedBlob(saltHash, iv, ciphertext);
            storage.write(blob.serialize());
        } catch (VaultException ex) {
            throw ex;
        } catch (GeneralSecurityException | IOException ex) {
            clearEnrollment();
            throw new VaultException(VaultException.ErrorCode.IO_ERROR, "Failed to wrap vault key for biometrics");
        } finally {
            VaultKeyDerivation.wipe(saltHash);
        }
    }

    /**
     * Prepares an AES-256-GCM decryption {@link Cipher} to unwrap the stored vault master key.
     * Automatically clears stale enrollment if the vault salt changed or biometrics were re-enrolled.
     */
    public PrepareResult prepareUnwrapCipher(byte[] currentVaultSalt) {
        if (!storage.exists()) {
            return PrepareResult.failed(PrepareStatus.NOT_ENROLLED);
        }
        if (currentVaultSalt == null || currentVaultSalt.length != Pkv1Header.SALT_BYTES) {
            return PrepareResult.failed(PrepareStatus.ERROR);
        }
        byte[] expectedSaltHash = sha256(currentVaultSalt);
        try {
            WrappedBlob blob = WrappedBlob.parse(storage.read());
            if (!MessageDigest.isEqual(expectedSaltHash, blob.saltHash)) {
                clearEnrollment();
                return PrepareResult.failed(PrepareStatus.SALT_MISMATCH);
            }
            SecretKey key = keyProvider.loadExistingKey(keyAlias);
            if (key == null) {
                clearEnrollment();
                return PrepareResult.failed(PrepareStatus.KEY_INVALIDATED);
            }
            Cipher cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(GCM_TAG_BITS, blob.iv));
            return PrepareResult.ready(cipher, blob);
        } catch (Throwable ex) {
            if (keyProvider.isKeyInvalidatedException(ex)) {
                clearEnrollment();
                return PrepareResult.failed(PrepareStatus.KEY_INVALIDATED);
            }
            clearEnrollment();
            return PrepareResult.failed(PrepareStatus.ERROR);
        } finally {
            VaultKeyDerivation.wipe(expectedSaltHash);
        }
    }

    /**
     * Unwraps the 32-byte vault master key using the biometrically-authenticated decryption cipher.
     * Caller MUST wipe the returned array with {@link VaultKeyDerivation#wipe(byte[])} in a {@code finally} block.
     */
    public byte[] finishUnwrap(Cipher authenticatedCipher, PrepareResult prepared) throws VaultException {
        Objects.requireNonNull(authenticatedCipher, "authenticatedCipher");
        if (prepared == null || prepared.status != PrepareStatus.READY || prepared.blob == null) {
            throw new VaultException(VaultException.ErrorCode.INVALID_FORMAT, "Biometric unwrap state is not ready");
        }
        byte[] unwrapped = null;
        try {
            authenticatedCipher.updateAAD(prepared.blob.saltHash);
            unwrapped = authenticatedCipher.doFinal(prepared.blob.ciphertext);
            if (unwrapped.length != VaultKeyDerivation.KEY_BYTES) {
                throw new VaultException(VaultException.ErrorCode.AUTHENTICATION_FAILED, "Unwrapped vault key has invalid length");
            }
            byte[] out = unwrapped;
            unwrapped = null;
            return out;
        } catch (VaultException ex) {
            throw ex;
        } catch (GeneralSecurityException ex) {
            clearEnrollment();
            throw new VaultException(VaultException.ErrorCode.AUTHENTICATION_FAILED, "Biometric key unwrap failed");
        } finally {
            VaultKeyDerivation.wipe(unwrapped);
        }
    }

    private static byte[] sha256(byte[] input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return md.digest(input);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static final class AndroidKeyStoreProvider implements KeyProvider {
        @Override
        public SecretKey getOrCreateKey(String alias) throws GeneralSecurityException, IOException {
            SecretKey existing = loadExistingKey(alias);
            if (existing != null) {
                return existing;
            }
            KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE);
            KeyGenParameterSpec.Builder spec = new KeyGenParameterSpec.Builder(
                    alias,
                    KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                    .setKeySize(256)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setUserAuthenticationRequired(true)
                    .setInvalidatedByBiometricEnrollment(true);
            if (Build.VERSION.SDK_INT >= 30) {
                Api30KeySpec.requirePerUseBiometricStrong(spec);
            }
            generator.init(spec.build());
            return generator.generateKey();
        }

        @Override
        public SecretKey loadExistingKey(String alias) throws GeneralSecurityException, IOException {
            KeyStore ks = KeyStore.getInstance(ANDROID_KEYSTORE);
            ks.load(null);
            if (!ks.containsAlias(alias)) {
                return null;
            }
            KeyStore.Entry entry = ks.getEntry(alias, null);
            if (entry instanceof KeyStore.SecretKeyEntry) {
                return ((KeyStore.SecretKeyEntry) entry).getSecretKey();
            }
            return null;
        }

        @Override
        public void deleteKey(String alias) {
            try {
                KeyStore ks = KeyStore.getInstance(ANDROID_KEYSTORE);
                ks.load(null);
                if (ks.containsAlias(alias)) {
                    ks.deleteEntry(alias);
                }
            } catch (Exception ignored) {
                // Best-effort cleanup.
            }
        }

        @Override
        public boolean isKeyInvalidatedException(Throwable error) {
            Throwable cur = error;
            while (cur != null) {
                if (cur instanceof KeyPermanentlyInvalidatedException) {
                    return true;
                }
                if (cur instanceof InvalidKeyException
                        && cur.getClass().getSimpleName().contains("KeyPermanentlyInvalidated")) {
                    return true;
                }
                cur = cur.getCause();
            }
            return false;
        }
    }

    @RequiresApi(30)
    private static final class Api30KeySpec {
        static void requirePerUseBiometricStrong(KeyGenParameterSpec.Builder builder) {
            builder.setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG);
        }
    }
}
