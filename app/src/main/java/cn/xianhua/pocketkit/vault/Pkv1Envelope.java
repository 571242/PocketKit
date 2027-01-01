package cn.xianhua.pocketkit.vault;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Stateless encrypt/decrypt engine for {@code PKV1} vault envelopes.
 *
 * <p>Binary envelope layout:
 * {@code [64-byte Pkv1Header (AAD)] || [AES-256-GCM ciphertext] || [16-byte GCM auth tag]}.
 */
public final class Pkv1Envelope {

    public static final int GCM_TAG_BITS = 128;
    public static final int GCM_TAG_BYTES = GCM_TAG_BITS / 8;
    public static final int MIN_ENVELOPE_BYTES = Pkv1Header.HEADER_BYTES + GCM_TAG_BYTES;

    /** Maximum decrypted plaintext size (16 MiB) to guard against zip bombs and OOM. */
    public static final int MAX_PLAINTEXT_BYTES = 16 * 1024 * 1024;
    /** Maximum encrypted envelope size on disk / import (16 MiB + 64 KiB overhead). */
    public static final int MAX_ENVELOPE_BYTES = MAX_PLAINTEXT_BYTES + 64 * 1024;

    private static final String AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding";
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private Pkv1Envelope() {
    }

    public static byte[] generateSalt() {
        byte[] salt = new byte[Pkv1Header.SALT_BYTES];
        SECURE_RANDOM.nextBytes(salt);
        return salt;
    }

    public static byte[] generateNonce() {
        byte[] nonce = new byte[Pkv1Header.NONCE_BYTES];
        SECURE_RANDOM.nextBytes(nonce);
        return nonce;
    }

    /**
     * Encrypts plaintext bytes using default Argon2id parameters (64 MiB, 3 iterations, 1 lane),
     * a caller-supplied 32-byte salt, and a freshly generated 12-byte nonce.
     */
    public static byte[] encrypt(
            byte[] plaintext,
            char[] masterPassword,
            byte[] salt,
            boolean compress) throws VaultException {
        return encrypt(
                plaintext,
                masterPassword,
                salt,
                compress,
                Pkv1Header.DEFAULT_MEMORY_KIB,
                Pkv1Header.DEFAULT_ITERATIONS,
                Pkv1Header.DEFAULT_PARALLELISM);
    }

    /**
     * Encrypts plaintext bytes with explicit Argon2id parameters (validated against safe bounds),
     * a caller-supplied 32-byte salt, and a freshly generated 12-byte nonce.
     */
    public static byte[] encrypt(
            byte[] plaintext,
            char[] masterPassword,
            byte[] salt,
            boolean compress,
            int memoryKiB,
            int iterations,
            int parallelism) throws VaultException {
        if (plaintext == null) {
            throw new VaultException(VaultException.ErrorCode.INVALID_FORMAT, "Vault payload must not be null");
        }
        if (plaintext.length > MAX_PLAINTEXT_BYTES) {
            throw new VaultException(VaultException.ErrorCode.INVALID_FORMAT, "Vault payload exceeds size limit");
        }

        byte[] nonce = generateNonce();
        Pkv1Header header = new Pkv1Header(
                Pkv1Header.FORMAT_VERSION,
                Pkv1Header.CIPHER_AES_256_GCM,
                compress ? Pkv1Header.FLAG_GZIP : Pkv1Header.FLAG_NONE,
                Pkv1Header.KDF_ARGON2ID,
                memoryKiB,
                iterations,
                parallelism,
                salt,
                nonce);
        byte[] masterKey = null;
        try {
            masterKey = VaultKeyDerivation.deriveMasterKey(masterPassword, header);
            return encryptWithHeaderAndMasterKey(plaintext, masterKey, header);
        } finally {
            VaultKeyDerivation.wipe(masterKey);
        }
    }

    /**
     * Encrypts plaintext bytes using an already-derived 32-byte Argon2id master key,
     * a caller-supplied 32-byte salt, and a freshly generated 12-byte nonce.
     */
    public static byte[] encryptWithMasterKey(
            byte[] plaintext,
            byte[] masterKey,
            byte[] salt,
            boolean compress,
            int memoryKiB,
            int iterations,
            int parallelism) throws VaultException {
        if (plaintext == null) {
            throw new VaultException(VaultException.ErrorCode.INVALID_FORMAT, "Vault payload must not be null");
        }
        if (plaintext.length > MAX_PLAINTEXT_BYTES) {
            throw new VaultException(VaultException.ErrorCode.INVALID_FORMAT, "Vault payload exceeds size limit");
        }
        if (masterKey == null || masterKey.length != VaultKeyDerivation.KEY_BYTES) {
            throw new VaultException(VaultException.ErrorCode.INVALID_FORMAT, "Invalid master key length");
        }

        byte[] nonce = generateNonce();
        Pkv1Header header = new Pkv1Header(
                Pkv1Header.FORMAT_VERSION,
                Pkv1Header.CIPHER_AES_256_GCM,
                compress ? Pkv1Header.FLAG_GZIP : Pkv1Header.FLAG_NONE,
                Pkv1Header.KDF_ARGON2ID,
                memoryKiB,
                iterations,
                parallelism,
                salt,
                nonce);
        return encryptWithHeaderAndMasterKey(plaintext, masterKey, header);
    }

    private static byte[] encryptWithHeaderAndMasterKey(
            byte[] plaintext,
            byte[] masterKey,
            Pkv1Header header) throws VaultException {
        byte[] headerBytes = header.toBytes();
        byte[] headerSalt = header.getSalt();
        byte[] nonce = header.getNonce();
        byte[] payloadKey = null;
        byte[] bodyToEncrypt = null;
        try {
            payloadKey = VaultKeyDerivation.derivePayloadKey(masterKey, headerSalt);
            bodyToEncrypt = header.isCompressed()
                    ? gzipCompress(plaintext)
                    : Arrays.copyOf(plaintext, plaintext.length);

            Cipher cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION);
            cipher.init(
                    Cipher.ENCRYPT_MODE,
                    new SecretKeySpec(payloadKey, "AES"),
                    new GCMParameterSpec(GCM_TAG_BITS, nonce));
            cipher.updateAAD(headerBytes);
            byte[] ciphertextAndTag = cipher.doFinal(bodyToEncrypt);

            byte[] envelope = new byte[headerBytes.length + ciphertextAndTag.length];
            System.arraycopy(headerBytes, 0, envelope, 0, headerBytes.length);
            System.arraycopy(ciphertextAndTag, 0, envelope, headerBytes.length, ciphertextAndTag.length);
            return envelope;
        } catch (VaultException ex) {
            throw ex;
        } catch (GeneralSecurityException ex) {
            throw new VaultException(VaultException.ErrorCode.IO_ERROR, "Vault encryption failed");
        } finally {
            VaultKeyDerivation.wipe(payloadKey);
            VaultKeyDerivation.wipe(headerSalt);
            VaultKeyDerivation.wipe(nonce);
            VaultKeyDerivation.wipe(bodyToEncrypt);
        }
    }

    /**
     * Validates the PKV1 header without running Argon2id.
     */
    public static Pkv1Header inspectHeader(byte[] pkv1Bytes) throws VaultException {
        if (pkv1Bytes == null || pkv1Bytes.length < MIN_ENVELOPE_BYTES) {
            throw new VaultException(VaultException.ErrorCode.INVALID_FORMAT, "Vault file is truncated or empty");
        }
        if (pkv1Bytes.length > MAX_ENVELOPE_BYTES) {
            throw new VaultException(VaultException.ErrorCode.INVALID_FORMAT, "Vault file exceeds maximum allowed size");
        }
        return Pkv1Header.parse(pkv1Bytes);
    }

    /**
     * Authenticates and decrypts a {@code PKV1} envelope.
     *
     * <p>Header bounds are validated before any Argon2id memory allocation.
     * Caller is responsible for wiping the returned plaintext byte array in a {@code finally} block.
     */
    public static byte[] decrypt(byte[] pkv1Bytes, char[] masterPassword) throws VaultException {
        Pkv1Header header = inspectHeader(pkv1Bytes);
        byte[] masterKey = null;
        try {
            masterKey = VaultKeyDerivation.deriveMasterKey(masterPassword, header);
            return decryptWithHeaderAndMasterKey(pkv1Bytes, header, masterKey);
        } finally {
            VaultKeyDerivation.wipe(masterKey);
        }
    }

    /**
     * Authenticates and decrypts a {@code PKV1} envelope using an already-derived 32-byte master key.
     * Caller is responsible for wiping the returned plaintext byte array in a {@code finally} block.
     */
    public static byte[] decryptWithMasterKey(byte[] pkv1Bytes, byte[] masterKey) throws VaultException {
        if (masterKey == null || masterKey.length != VaultKeyDerivation.KEY_BYTES) {
            throw new VaultException(VaultException.ErrorCode.INVALID_FORMAT, "Invalid master key length");
        }
        Pkv1Header header = inspectHeader(pkv1Bytes);
        return decryptWithHeaderAndMasterKey(pkv1Bytes, header, masterKey);
    }

    private static byte[] decryptWithHeaderAndMasterKey(
            byte[] pkv1Bytes,
            Pkv1Header header,
            byte[] masterKey) throws VaultException {
        byte[] headerBytes = Arrays.copyOfRange(pkv1Bytes, 0, Pkv1Header.HEADER_BYTES);
        byte[] headerSalt = header.getSalt();
        byte[] nonce = header.getNonce();

        byte[] payloadKey = null;
        byte[] decrypted = null;
        try {
            payloadKey = VaultKeyDerivation.derivePayloadKey(masterKey, headerSalt);

            Cipher cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION);
            cipher.init(
                    Cipher.DECRYPT_MODE,
                    new SecretKeySpec(payloadKey, "AES"),
                    new GCMParameterSpec(GCM_TAG_BITS, nonce));
            cipher.updateAAD(headerBytes);
            decrypted = cipher.doFinal(
                    pkv1Bytes,
                    Pkv1Header.HEADER_BYTES,
                    pkv1Bytes.length - Pkv1Header.HEADER_BYTES);

            if (header.isCompressed()) {
                byte[] inflated = gzipDecompressBounded(decrypted);
                VaultKeyDerivation.wipe(decrypted);
                decrypted = null;
                return inflated;
            }
            byte[] result = decrypted;
            decrypted = null;
            return result;
        } catch (VaultException ex) {
            throw ex;
        } catch (GeneralSecurityException ex) {
            throw new VaultException(VaultException.ErrorCode.AUTHENTICATION_FAILED, "Vault authentication failed");
        } finally {
            VaultKeyDerivation.wipe(payloadKey);
            VaultKeyDerivation.wipe(headerSalt);
            VaultKeyDerivation.wipe(nonce);
            VaultKeyDerivation.wipe(decrypted);
        }
    }

    private static byte[] gzipCompress(byte[] input) throws VaultException {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.min(input.length, 4096));
            try (GZIPOutputStream gzip = new GZIPOutputStream(baos)) {
                gzip.write(input);
            }
            return baos.toByteArray();
        } catch (IOException ex) {
            throw new VaultException(VaultException.ErrorCode.IO_ERROR, "Failed to compress vault payload");
        }
    }

    private static byte[] gzipDecompressBounded(byte[] compressed) throws VaultException {
        byte[] buffer = new byte[8192];
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
            int total = 0;
            int read;
            while ((read = gzip.read(buffer)) != -1) {
                total += read;
                if (total > MAX_PLAINTEXT_BYTES) {
                    throw new VaultException(
                            VaultException.ErrorCode.CORRUPT_PAYLOAD,
                            "Decompressed vault payload exceeds size limit");
                }
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        } catch (VaultException ex) {
            throw ex;
        } catch (IOException ex) {
            throw new VaultException(VaultException.ErrorCode.CORRUPT_PAYLOAD, "Vault payload decompression failed");
        } finally {
            VaultKeyDerivation.wipe(buffer);
        }
    }
}
