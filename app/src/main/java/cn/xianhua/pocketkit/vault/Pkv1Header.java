package cn.xianhua.pocketkit.vault;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * Immutable 64-byte binary header for the versioned {@code PKV1} vault envelope.
 *
 * <p>Fixed big-endian layout (total {@value #HEADER_BYTES} bytes, passed verbatim as AES-256-GCM AAD):
 * <pre>
 * Offset  Size  Field
 * 0       4     Magic ASCII bytes: 'P', 'K', 'V', '1'
 * 4       1     Format version (1)
 * 5       1     Cipher ID (1 = AES-256-GCM, 2 = ChaCha20-Poly1305 reserved)
 * 6       1     Flags (bit 0 = GZip-compressed UTF-8 JSON; bits 1..7 reserved, must be 0)
 * 7       1     KDF ID (1 = Argon2id)
 * 8       4     Argon2id memory cost in KiB (big-endian int32; default 65536 = 64 MiB)
 * 12      4     Argon2id iterations (big-endian int32; default 3)
 * 16      4     Argon2id parallelism / lanes (big-endian int32; default 1)
 * 20      32    Cryptographically random salt
 * 52      12    Cryptographically random AEAD nonce
 * </pre>
 */
public final class Pkv1Header {

    public static final byte[] MAGIC = {'P', 'K', 'V', '1'};
    public static final byte FORMAT_VERSION = 1;

    public static final byte CIPHER_AES_256_GCM = 1;
    /** Reserved for future format evolution; rejected by v1 AES-256-GCM decryption. */
    public static final byte CIPHER_CHACHA20_POLY1305 = 2;

    public static final byte FLAG_NONE = 0x00;
    public static final byte FLAG_GZIP = 0x01;
    private static final int KNOWN_FLAGS_MASK = FLAG_GZIP;

    public static final byte KDF_ARGON2ID = 1;

    public static final int SALT_BYTES = 32;
    public static final int NONCE_BYTES = 12;
    public static final int HEADER_BYTES = 64;

    /** Default Argon2id parameters: 64 MiB, 3 iterations, 1 lane (RFC 9106 / OWASP). */
    public static final int DEFAULT_MEMORY_KIB = 64 * 1024;
    public static final int DEFAULT_ITERATIONS = 3;
    public static final int DEFAULT_PARALLELISM = 1;

    /** Safe mobile KDF DoS bounds enforced before allocating Argon2id memory. */
    public static final int MIN_MEMORY_KIB = 19 * 1024;   // 19 MiB OWASP floor
    public static final int MAX_MEMORY_KIB = 256 * 1024;  // 256 MiB mobile OOM ceiling
    public static final int MIN_ITERATIONS = 2;           // OWASP floor
    public static final int MAX_ITERATIONS = 16;          // Mobile CPU DoS ceiling
    public static final int MIN_PARALLELISM = 1;
    public static final int MAX_PARALLELISM = 4;

    private final byte version;
    private final byte cipherId;
    private final byte flags;
    private final byte kdfId;
    private final int memoryKiB;
    private final int iterations;
    private final int parallelism;
    private final byte[] salt;
    private final byte[] nonce;

    public Pkv1Header(
            byte version,
            byte cipherId,
            byte flags,
            byte kdfId,
            int memoryKiB,
            int iterations,
            int parallelism,
            byte[] salt,
            byte[] nonce) throws VaultException {
        if (salt == null || salt.length != SALT_BYTES) {
            throw new VaultException(VaultException.ErrorCode.INVALID_FORMAT, "Invalid vault salt length");
        }
        if (nonce == null || nonce.length != NONCE_BYTES) {
            throw new VaultException(VaultException.ErrorCode.INVALID_FORMAT, "Invalid vault nonce length");
        }
        validateFields(version, cipherId, flags, kdfId, memoryKiB, iterations, parallelism);
        this.version = version;
        this.cipherId = cipherId;
        this.flags = flags;
        this.kdfId = kdfId;
        this.memoryKiB = memoryKiB;
        this.iterations = iterations;
        this.parallelism = parallelism;
        this.salt = Arrays.copyOf(salt, SALT_BYTES);
        this.nonce = Arrays.copyOf(nonce, NONCE_BYTES);
    }

    public static Pkv1Header createDefault(byte[] salt, byte[] nonce, boolean compressed) throws VaultException {
        return new Pkv1Header(
                FORMAT_VERSION,
                CIPHER_AES_256_GCM,
                compressed ? FLAG_GZIP : FLAG_NONE,
                KDF_ARGON2ID,
                DEFAULT_MEMORY_KIB,
                DEFAULT_ITERATIONS,
                DEFAULT_PARALLELISM,
                salt,
                nonce);
    }

    public static Pkv1Header parse(byte[] data) throws VaultException {
        if (data == null || data.length < HEADER_BYTES) {
            throw new VaultException(VaultException.ErrorCode.INVALID_FORMAT, "Vault data is shorter than PKV1 header");
        }
        for (int i = 0; i < MAGIC.length; i++) {
            if (data[i] != MAGIC[i]) {
                throw new VaultException(VaultException.ErrorCode.INVALID_FORMAT, "Invalid PKV1 magic bytes");
            }
        }
        ByteBuffer buf = ByteBuffer.wrap(data, 4, HEADER_BYTES - 4).order(ByteOrder.BIG_ENDIAN);
        byte version = buf.get();
        byte cipherId = buf.get();
        byte flags = buf.get();
        byte kdfId = buf.get();
        int memoryKiB = buf.getInt();
        int iterations = buf.getInt();
        int parallelism = buf.getInt();
        byte[] salt = new byte[SALT_BYTES];
        buf.get(salt);
        byte[] nonce = new byte[NONCE_BYTES];
        buf.get(nonce);
        return new Pkv1Header(version, cipherId, flags, kdfId, memoryKiB, iterations, parallelism, salt, nonce);
    }

    private static void validateFields(
            byte version,
            byte cipherId,
            byte flags,
            byte kdfId,
            int memoryKiB,
            int iterations,
            int parallelism) throws VaultException {
        if (version != FORMAT_VERSION) {
            throw new VaultException(VaultException.ErrorCode.UNSUPPORTED_VERSION, "Unsupported PKV1 format version");
        }
        if (cipherId != CIPHER_AES_256_GCM) {
            throw new VaultException(VaultException.ErrorCode.UNSUPPORTED_CIPHER, "Unsupported PKV1 cipher identifier");
        }
        if ((flags & ~KNOWN_FLAGS_MASK) != 0) {
            throw new VaultException(VaultException.ErrorCode.INVALID_FORMAT, "Unsupported PKV1 header flags");
        }
        if (kdfId != KDF_ARGON2ID) {
            throw new VaultException(VaultException.ErrorCode.UNSUPPORTED_KDF, "Unsupported PKV1 KDF identifier");
        }
        validateKdfBounds(memoryKiB, iterations, parallelism);
    }

    public static void validateKdfBounds(int memoryKiB, int iterations, int parallelism) throws VaultException {
        if (memoryKiB < MIN_MEMORY_KIB || memoryKiB > MAX_MEMORY_KIB) {
            throw new VaultException(
                    VaultException.ErrorCode.KDF_PARAMS_OUT_OF_BOUNDS,
                    "Argon2id memory parameter out of safe bounds");
        }
        if (iterations < MIN_ITERATIONS || iterations > MAX_ITERATIONS) {
            throw new VaultException(
                    VaultException.ErrorCode.KDF_PARAMS_OUT_OF_BOUNDS,
                    "Argon2id iterations parameter out of safe bounds");
        }
        if (parallelism < MIN_PARALLELISM || parallelism > MAX_PARALLELISM) {
            throw new VaultException(
                    VaultException.ErrorCode.KDF_PARAMS_OUT_OF_BOUNDS,
                    "Argon2id parallelism parameter out of safe bounds");
        }
    }

    /** Serializes the exact 64-byte binary header (also used as AES-256-GCM AAD). */
    public byte[] toBytes() {
        ByteBuffer buf = ByteBuffer.allocate(HEADER_BYTES).order(ByteOrder.BIG_ENDIAN);
        buf.put(MAGIC);
        buf.put(version);
        buf.put(cipherId);
        buf.put(flags);
        buf.put(kdfId);
        buf.putInt(memoryKiB);
        buf.putInt(iterations);
        buf.putInt(parallelism);
        buf.put(salt);
        buf.put(nonce);
        return buf.array();
    }

    public byte getVersion() {
        return version;
    }

    public byte getCipherId() {
        return cipherId;
    }

    public byte getFlags() {
        return flags;
    }

    public boolean isCompressed() {
        return (flags & FLAG_GZIP) != 0;
    }

    public byte getKdfId() {
        return kdfId;
    }

    public int getMemoryKiB() {
        return memoryKiB;
    }

    public int getIterations() {
        return iterations;
    }

    public int getParallelism() {
        return parallelism;
    }

    public byte[] getSalt() {
        return Arrays.copyOf(salt, SALT_BYTES);
    }

    public byte[] getNonce() {
        return Arrays.copyOf(nonce, NONCE_BYTES);
    }
}
