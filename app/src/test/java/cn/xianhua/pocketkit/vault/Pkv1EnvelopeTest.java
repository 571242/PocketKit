package cn.xianhua.pocketkit.vault;

import org.junit.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class Pkv1EnvelopeTest {

    // OWASP floor parameters for fast multi-case tests while exercising real Argon2id bounds.
    private static final int FAST_MEM_KIB = Pkv1Header.MIN_MEMORY_KIB; // 19 MiB
    private static final int FAST_ITERS = Pkv1Header.MIN_ITERATIONS;   // 2
    private static final int FAST_LANES = Pkv1Header.MIN_PARALLELISM;  // 1

    @Test
    public void defaultArgon2idRoundTripCompressedAndUncompressed() throws Exception {
        char[] password = "Correct-Horse-Battery-Staple-密码🔑".toCharArray();
        byte[] salt = Pkv1Envelope.generateSalt();
        byte[] payload = "{\"title\":\"测试账号\",\"secret\":\"S3cr3t!🔐\"}".getBytes(StandardCharsets.UTF_8);

        byte[] compressedEnvelope = Pkv1Envelope.encrypt(payload, password, salt, true);
        Pkv1Header header = Pkv1Envelope.inspectHeader(compressedEnvelope);
        assertEquals(Pkv1Header.FORMAT_VERSION, header.getVersion());
        assertEquals(Pkv1Header.CIPHER_AES_256_GCM, header.getCipherId());
        assertEquals(Pkv1Header.KDF_ARGON2ID, header.getKdfId());
        assertEquals(Pkv1Header.DEFAULT_MEMORY_KIB, header.getMemoryKiB());
        assertEquals(Pkv1Header.DEFAULT_ITERATIONS, header.getIterations());
        assertEquals(Pkv1Header.DEFAULT_PARALLELISM, header.getParallelism());
        assertTrue(header.isCompressed());
        assertArrayEquals(salt, header.getSalt());

        byte[] decrypted = Pkv1Envelope.decrypt(compressedEnvelope, password);
        assertArrayEquals(payload, decrypted);

        byte[] uncompressedEnvelope = Pkv1Envelope.encrypt(payload, password, salt, false);
        assertFalse(Pkv1Envelope.inspectHeader(uncompressedEnvelope).isCompressed());
        assertArrayEquals(payload, Pkv1Envelope.decrypt(uncompressedEnvelope, password));
    }

    @Test
    public void wrongMasterPasswordFailsCleanlyWithoutLeakingSecrets() throws Exception {
        String secretPassword = "SuperSecretMasterPassword#9912";
        String secretPayload = "TOP_SECRET_CREDENTIAL_VALUE_XYZ";
        byte[] salt = Pkv1Envelope.generateSalt();
        byte[] envelope = Pkv1Envelope.encrypt(
                secretPayload.getBytes(StandardCharsets.UTF_8),
                secretPassword.toCharArray(),
                salt,
                true,
                FAST_MEM_KIB,
                FAST_ITERS,
                FAST_LANES);

        String wrongPassword = "WrongPasswordAttempt#0001";
        try {
            Pkv1Envelope.decrypt(envelope, wrongPassword.toCharArray());
            fail("Expected VaultException for wrong password");
        } catch (VaultException ex) {
            assertEquals(VaultException.ErrorCode.AUTHENTICATION_FAILED, ex.getErrorCode());
            assertNoSecretInMessage(ex, secretPassword, wrongPassword, secretPayload);
        }
    }

    @Test
    public void singleBitFlipInHeaderAadFailsCleanly() throws Exception {
        char[] password = "header-aad-test-password".toCharArray();
        byte[] salt = Pkv1Envelope.generateSalt();
        byte[] payload = "authenticated-header-payload".getBytes(StandardCharsets.UTF_8);
        byte[] envelope = Pkv1Envelope.encrypt(
                payload, password, salt, false, FAST_MEM_KIB, FAST_ITERS, FAST_LANES);

        // Test bit flips across distinct regions of the 64-byte header:
        // 0: magic, 4: version, 5: cipher, 6: flags (0x00 -> 0x01 still valid header -> must fail AAD),
        // 7: kdf, 11: memoryKiB LSB (19456 -> 19457 valid -> must fail AAD),
        // 15: iterations LSB (2 -> 3 valid -> must fail AAD),
        // 25: salt byte, 55: nonce byte.
        int[] offsets = {0, 4, 5, 6, 7, 11, 15, 25, 55};
        for (int offset : offsets) {
            byte[] tampered = Arrays.copyOf(envelope, envelope.length);
            tampered[offset] ^= 0x01;
            try {
                Pkv1Envelope.decrypt(tampered, password);
                fail("Expected decryption failure for header bit flip at offset " + offset);
            } catch (VaultException ex) {
                assertNoSecretInMessage(ex, new String(password), "authenticated-header-payload");
                if (offset == 6 || offset == 11 || offset == 15 || offset == 25 || offset == 55) {
                    assertEquals(
                            "Expected AUTHENTICATION_FAILED for valid-bounds header flip at offset " + offset,
                            VaultException.ErrorCode.AUTHENTICATION_FAILED,
                            ex.getErrorCode());
                }
            }
        }
    }

    @Test
    public void singleBitFlipInCiphertextOrTagFailsCleanly() throws Exception {
        char[] password = "ciphertext-integrity-password".toCharArray();
        byte[] salt = Pkv1Envelope.generateSalt();
        byte[] payload = "ciphertext-integrity-payload-12345".getBytes(StandardCharsets.UTF_8);
        byte[] envelope = Pkv1Envelope.encrypt(
                payload, password, salt, false, FAST_MEM_KIB, FAST_ITERS, FAST_LANES);

        // Flip 1 bit in ciphertext body
        byte[] tamperedCiphertext = Arrays.copyOf(envelope, envelope.length);
        tamperedCiphertext[Pkv1Header.HEADER_BYTES] ^= 0x01;
        try {
            Pkv1Envelope.decrypt(tamperedCiphertext, password);
            fail("Expected AUTHENTICATION_FAILED for ciphertext bit flip");
        } catch (VaultException ex) {
            assertEquals(VaultException.ErrorCode.AUTHENTICATION_FAILED, ex.getErrorCode());
        }

        // Flip 1 bit in trailing 16-byte GCM tag
        byte[] tamperedTag = Arrays.copyOf(envelope, envelope.length);
        tamperedTag[tamperedTag.length - 1] ^= 0x01;
        try {
            Pkv1Envelope.decrypt(tamperedTag, password);
            fail("Expected AUTHENTICATION_FAILED for GCM tag bit flip");
        } catch (VaultException ex) {
            assertEquals(VaultException.ErrorCode.AUTHENTICATION_FAILED, ex.getErrorCode());
        }
    }

    @Test
    public void truncatedFilesFailCleanly() throws Exception {
        char[] password = "truncation-password".toCharArray();
        byte[] salt = Pkv1Envelope.generateSalt();
        byte[] payload = "some-payload-bytes".getBytes(StandardCharsets.UTF_8);
        byte[] envelope = Pkv1Envelope.encrypt(
                payload, password, salt, false, FAST_MEM_KIB, FAST_ITERS, FAST_LANES);

        int[] truncatedLengths = {0, 4, 32, Pkv1Header.HEADER_BYTES, Pkv1Envelope.MIN_ENVELOPE_BYTES - 1, envelope.length - 1};
        for (int len : truncatedLengths) {
            byte[] truncated = Arrays.copyOf(envelope, len);
            try {
                Pkv1Envelope.decrypt(truncated, password);
                fail("Expected failure for truncated length " + len);
            } catch (VaultException ex) {
                if (len < Pkv1Envelope.MIN_ENVELOPE_BYTES) {
                    assertEquals(VaultException.ErrorCode.INVALID_FORMAT, ex.getErrorCode());
                } else {
                    assertEquals(VaultException.ErrorCode.AUTHENTICATION_FAILED, ex.getErrorCode());
                }
            }
        }
    }

    @Test
    public void reservedChaCha20CipherRejectedCleanly() throws Exception {
        byte[] fake = buildRawEnvelope(
                Pkv1Header.FORMAT_VERSION,
                Pkv1Header.CIPHER_CHACHA20_POLY1305,
                Pkv1Header.FLAG_NONE,
                Pkv1Header.KDF_ARGON2ID,
                FAST_MEM_KIB,
                FAST_ITERS,
                FAST_LANES);
        try {
            Pkv1Envelope.decrypt(fake, "pass".toCharArray());
            fail("Expected UNSUPPORTED_CIPHER for reserved ChaCha20-Poly1305");
        } catch (VaultException ex) {
            assertEquals(VaultException.ErrorCode.UNSUPPORTED_CIPHER, ex.getErrorCode());
        }
    }

    @Test
    public void outOfRangeArgon2idParametersFailFastBeforeMemoryAllocation() {
        int[][] badParamSets = {
                {Pkv1Header.MIN_MEMORY_KIB - 1, FAST_ITERS, FAST_LANES},      // below OWASP floor
                {Pkv1Header.MAX_MEMORY_KIB + 1, FAST_ITERS, FAST_LANES},      // above mobile ceiling
                {Integer.MAX_VALUE, FAST_ITERS, FAST_LANES},                  // 2 TiB DoS attempt
                {-1024, FAST_ITERS, FAST_LANES},                              // negative / uint32 overflow
                {FAST_MEM_KIB, Pkv1Header.MIN_ITERATIONS - 1, FAST_LANES},    // iterations too low
                {FAST_MEM_KIB, Pkv1Header.MAX_ITERATIONS + 1, FAST_LANES},    // iterations DoS
                {FAST_MEM_KIB, FAST_ITERS, 0},                                // parallelism too low
                {FAST_MEM_KIB, FAST_ITERS, Pkv1Header.MAX_PARALLELISM + 1},   // parallelism too high
        };

        long startNanos = System.nanoTime();
        for (int[] params : badParamSets) {
            byte[] crafted = buildRawEnvelope(
                    Pkv1Header.FORMAT_VERSION,
                    Pkv1Header.CIPHER_AES_256_GCM,
                    Pkv1Header.FLAG_NONE,
                    Pkv1Header.KDF_ARGON2ID,
                    params[0],
                    params[1],
                    params[2]);
            try {
                Pkv1Envelope.decrypt(crafted, "password".toCharArray());
                fail("Expected KDF_PARAMS_OUT_OF_BOUNDS for " + Arrays.toString(params));
            } catch (VaultException ex) {
                assertEquals(VaultException.ErrorCode.KDF_PARAMS_OUT_OF_BOUNDS, ex.getErrorCode());
            }
        }
        long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
        assertTrue("Bounds checks must fail fast without running Argon2id (took " + elapsedMs + "ms)", elapsedMs < 500L);
    }

    @Test
    public void consecutiveEncryptionsProduceDistinctNoncesAndCiphertexts() throws Exception {
        char[] password = "nonce-uniqueness-password".toCharArray();
        byte[] salt = Pkv1Envelope.generateSalt();
        byte[] payload = "identical-plaintext-payload".getBytes(StandardCharsets.UTF_8);

        byte[] first = Pkv1Envelope.encrypt(payload, password, salt, true, FAST_MEM_KIB, FAST_ITERS, FAST_LANES);
        byte[] second = Pkv1Envelope.encrypt(payload, password, salt, true, FAST_MEM_KIB, FAST_ITERS, FAST_LANES);

        byte[] nonce1 = Pkv1Envelope.inspectHeader(first).getNonce();
        byte[] nonce2 = Pkv1Envelope.inspectHeader(second).getNonce();
        assertEquals(Pkv1Header.NONCE_BYTES, nonce1.length);
        assertEquals(Pkv1Header.NONCE_BYTES, nonce2.length);
        assertFalse("Consecutive saves must generate distinct 12-byte nonces", Arrays.equals(nonce1, nonce2));
        assertFalse("Consecutive saves must produce distinct ciphertexts", Arrays.equals(first, second));
    }

    @Test
    public void hkdfDerivesDistinctDomainSeparatedSubkeys() throws Exception {
        byte[] salt = Pkv1Envelope.generateSalt();
        byte[] nonce = Pkv1Envelope.generateNonce();
        Pkv1Header header = new Pkv1Header(
                Pkv1Header.FORMAT_VERSION,
                Pkv1Header.CIPHER_AES_256_GCM,
                Pkv1Header.FLAG_NONE,
                Pkv1Header.KDF_ARGON2ID,
                FAST_MEM_KIB,
                FAST_ITERS,
                FAST_LANES,
                salt,
                nonce);
        byte[] masterKey = VaultKeyDerivation.deriveMasterKey("hkdf-test-password".toCharArray(), header);
        byte[] payloadKey = VaultKeyDerivation.derivePayloadKey(masterKey, salt);
        byte[] headerKey = VaultKeyDerivation.deriveHeaderBindingKey(masterKey, salt);
        byte[] wrapKey = VaultKeyDerivation.deriveKeyWrapSubkey(masterKey, salt);

        assertEquals(32, masterKey.length);
        assertEquals(32, payloadKey.length);
        assertEquals(32, headerKey.length);
        assertEquals(32, wrapKey.length);

        assertFalse(Arrays.equals(masterKey, payloadKey));
        assertFalse(Arrays.equals(masterKey, headerKey));
        assertFalse(Arrays.equals(masterKey, wrapKey));
        assertFalse(Arrays.equals(payloadKey, headerKey));
        assertFalse(Arrays.equals(payloadKey, wrapKey));
        assertFalse(Arrays.equals(headerKey, wrapKey));

        // Deterministic for identical inputs
        assertArrayEquals(payloadKey, VaultKeyDerivation.derivePayloadKey(masterKey, salt));
        assertNotEquals(0, payloadKey[0] | payloadKey[1] | payloadKey[2] | payloadKey[3]);
    }

    private static byte[] buildRawEnvelope(
            byte version,
            byte cipherId,
            byte flags,
            byte kdfId,
            int memoryKiB,
            int iterations,
            int parallelism) {
        ByteBuffer buf = ByteBuffer.allocate(Pkv1Envelope.MIN_ENVELOPE_BYTES + 16).order(ByteOrder.BIG_ENDIAN);
        buf.put(Pkv1Header.MAGIC);
        buf.put(version);
        buf.put(cipherId);
        buf.put(flags);
        buf.put(kdfId);
        buf.putInt(memoryKiB);
        buf.putInt(iterations);
        buf.putInt(parallelism);
        buf.put(new byte[Pkv1Header.SALT_BYTES]);
        buf.put(new byte[Pkv1Header.NONCE_BYTES]);
        buf.put(new byte[Pkv1Envelope.GCM_TAG_BYTES + 16]);
        return buf.array();
    }

    private static void assertNoSecretInMessage(Throwable ex, String... secrets) {
        String msg = ex.getMessage() == null ? "" : ex.getMessage();
        for (String secret : secrets) {
            assertFalse("Exception message must never leak secrets", msg.contains(secret));
        }
    }
}
