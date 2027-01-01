package cn.xianhua.pocketkit.vault;

import org.bouncycastle.crypto.digests.SHA256Digest;
import org.bouncycastle.crypto.generators.Argon2BytesGenerator;
import org.bouncycastle.crypto.generators.HKDFBytesGenerator;
import org.bouncycastle.crypto.params.Argon2Parameters;
import org.bouncycastle.crypto.params.HKDFParameters;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetEncoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Pure-Java key derivation for {@code PKV1} vaults backed by transitive Bouncy Castle 1.72.
 *
 * <p>Master keys are derived with Argon2id (v1.3) from UTF-8 master password bytes and are
 * never used directly as encryption keys; all operational keys are domain-separated 32-byte
 * subkeys derived via HKDF-SHA256.
 */
public final class VaultKeyDerivation {

    public static final int KEY_BYTES = 32;

    /** HKDF info label for the AES-256-GCM payload encryption subkey. */
    public static final byte[] INFO_PAYLOAD_AES_GCM =
            "PKV1-PAYLOAD-AES-256-GCM".getBytes(StandardCharsets.US_ASCII);
    /** HKDF info label for optional header integrity/binding subkey. */
    public static final byte[] INFO_HEADER_BINDING =
            "PKV1-HEADER-BINDING".getBytes(StandardCharsets.US_ASCII);
    /** HKDF info label for optional biometric or local key-wrap subkey. */
    public static final byte[] INFO_KEY_WRAP =
            "PKV1-KEY-WRAP".getBytes(StandardCharsets.US_ASCII);

    private VaultKeyDerivation() {
    }

    /**
     * Derives a 32-byte Argon2id master key from the master password and validated PKV1 header.
     * Caller is responsible for wiping the returned byte array in a {@code finally} block.
     */
    public static byte[] deriveMasterKey(char[] masterPassword, Pkv1Header header) throws VaultException {
        if (header == null) {
            throw new VaultException(VaultException.ErrorCode.INVALID_FORMAT, "Missing PKV1 header");
        }
        Pkv1Header.validateKdfBounds(header.getMemoryKiB(), header.getIterations(), header.getParallelism());
        byte[] passwordBytes = encodePasswordUtf8(masterPassword);
        byte[] salt = header.getSalt();
        try {
            Argon2Parameters params = new Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
                    .withVersion(Argon2Parameters.ARGON2_VERSION_13)
                    .withSalt(salt)
                    .withMemoryAsKB(header.getMemoryKiB())
                    .withIterations(header.getIterations())
                    .withParallelism(header.getParallelism())
                    .build();
            Argon2BytesGenerator generator = new Argon2BytesGenerator();
            generator.init(params);
            byte[] masterKey = new byte[KEY_BYTES];
            generator.generateBytes(passwordBytes, masterKey, 0, masterKey.length);
            return masterKey;
        } finally {
            wipe(passwordBytes);
            wipe(salt);
        }
    }

    /**
     * Derives a 32-byte domain-separated subkey using HKDF-SHA256.
     * Caller is responsible for wiping the returned byte array in a {@code finally} block.
     */
    public static byte[] deriveSubkey(byte[] masterKey, byte[] salt, byte[] info) throws VaultException {
        if (masterKey == null || masterKey.length != KEY_BYTES) {
            throw new VaultException(VaultException.ErrorCode.INVALID_FORMAT, "Invalid master key length");
        }
        if (salt == null || salt.length != Pkv1Header.SALT_BYTES) {
            throw new VaultException(VaultException.ErrorCode.INVALID_FORMAT, "Invalid HKDF salt length");
        }
        if (info == null || info.length == 0) {
            throw new VaultException(VaultException.ErrorCode.INVALID_FORMAT, "HKDF domain label must be non-empty");
        }
        HKDFBytesGenerator hkdf = new HKDFBytesGenerator(new SHA256Digest());
        hkdf.init(new HKDFParameters(masterKey, salt, info));
        byte[] subkey = new byte[KEY_BYTES];
        hkdf.generateBytes(subkey, 0, subkey.length);
        return subkey;
    }

    public static byte[] derivePayloadKey(byte[] masterKey, byte[] salt) throws VaultException {
        return deriveSubkey(masterKey, salt, INFO_PAYLOAD_AES_GCM);
    }

    public static byte[] deriveHeaderBindingKey(byte[] masterKey, byte[] salt) throws VaultException {
        return deriveSubkey(masterKey, salt, INFO_HEADER_BINDING);
    }

    public static byte[] deriveKeyWrapSubkey(byte[] masterKey, byte[] salt) throws VaultException {
        return deriveSubkey(masterKey, salt, INFO_KEY_WRAP);
    }

    static byte[] encodePasswordUtf8(char[] password) throws VaultException {
        if (password == null || password.length == 0) {
            throw new VaultException(VaultException.ErrorCode.INVALID_FORMAT, "Master password must not be empty");
        }
        CharsetEncoder encoder = StandardCharsets.UTF_8.newEncoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        CharBuffer charBuffer = CharBuffer.wrap(password);
        ByteBuffer encoded = null;
        try {
            encoded = encoder.encode(charBuffer);
            byte[] out = new byte[encoded.remaining()];
            encoded.get(out);
            return out;
        } catch (CharacterCodingException ex) {
            throw new VaultException(VaultException.ErrorCode.INVALID_FORMAT, "Master password contains invalid UTF-16 sequence");
        } finally {
            if (encoded != null && encoded.hasArray()) {
                wipe(encoded.array());
            }
        }
    }

    public static void wipe(byte[] buffer) {
        if (buffer != null) {
            Arrays.fill(buffer, (byte) 0);
        }
    }

    public static void wipe(char[] buffer) {
        if (buffer != null) {
            Arrays.fill(buffer, '\0');
        }
    }
}
