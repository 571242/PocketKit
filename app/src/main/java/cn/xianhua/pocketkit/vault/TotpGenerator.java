package cn.xianhua.pocketkit.vault;

import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.util.Arrays;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Pure-Java 17 offline RFC 6238 TOTP code generator and RFC 4648 Base32 decoder.
 *
 * <p>Decoded secret key bytes are zeroized immediately after computing the HMAC digest.
 */
public final class TotpGenerator {

    private static final int[] DIGITS_POWER = {
            1, 10, 100, 1_000, 10_000, 100_000, 1_000_000, 10_000_000, 100_000_000
    };

    private TotpGenerator() {
    }

    /**
     * Generates a zero-padded TOTP code for the given {@link TotpConfig} and UNIX epoch seconds.
     */
    public static String generateCode(TotpConfig config, long epochSeconds) throws VaultException {
        if (config == null) {
            throw new VaultException(VaultException.ErrorCode.INVALID_FORMAT, "TOTP configuration must not be null");
        }
        long counter = Math.floorDiv(epochSeconds, config.getPeriod());
        byte[] keyBytes = decodeBase32(config.getSecret());
        byte[] counterBytes = ByteBuffer.allocate(8).putLong(counter).array();
        byte[] hash = null;
        try {
            Mac mac = Mac.getInstance(config.getAlgorithm().getJcaName());
            mac.init(new SecretKeySpec(keyBytes, config.getAlgorithm().getJcaName()));
            hash = mac.doFinal(counterBytes);

            int offset = hash[hash.length - 1] & 0x0F;
            int binary = ((hash[offset] & 0x7F) << 24)
                    | ((hash[offset + 1] & 0xFF) << 16)
                    | ((hash[offset + 2] & 0xFF) << 8)
                    | (hash[offset + 3] & 0xFF);
            int digits = config.getDigits();
            int otp = binary % DIGITS_POWER[digits];
            String raw = Integer.toString(otp);
            if (raw.length() >= digits) {
                return raw;
            }
            StringBuilder padded = new StringBuilder(digits);
            for (int i = raw.length(); i < digits; i++) {
                padded.append('0');
            }
            padded.append(raw);
            return padded.toString();
        } catch (GeneralSecurityException ex) {
            throw new VaultException(VaultException.ErrorCode.IO_ERROR, "TOTP HMAC generation failed");
        } finally {
            VaultKeyDerivation.wipe(keyBytes);
            VaultKeyDerivation.wipe(counterBytes);
            VaultKeyDerivation.wipe(hash);
        }
    }

    /**
     * Returns the number of whole seconds remaining in the current TOTP time step.
     */
    public static int remainingSeconds(TotpConfig config, long epochSeconds) {
        int period = config.getPeriod();
        long mod = Math.floorMod(epochSeconds, period);
        return (int) (period - mod);
    }

    /**
     * Decodes an RFC 4648 Base32 string (case-insensitive, ignoring spaces/hyphens and optional '=' padding).
     * Caller is responsible for wiping the returned byte array in a {@code finally} block.
     */
    public static byte[] decodeBase32(String base32) throws VaultException {
        if (base32 == null) {
            throw new VaultException(VaultException.ErrorCode.INVALID_FORMAT, "Base32 input must not be null");
        }
        int maxLen = (base32.length() * 5) / 8 + 1;
        byte[] out = new byte[maxLen];
        int outPos = 0;
        int buffer = 0;
        int bitsLeft = 0;
        boolean seenPadding = false;

        try {
            for (int i = 0; i < base32.length(); i++) {
                char ch = base32.charAt(i);
                if (ch == ' ' || ch == '\t' || ch == '\r' || ch == '\n' || ch == '-') {
                    continue;
                }
                if (ch == '=') {
                    seenPadding = true;
                    continue;
                }
                if (seenPadding) {
                    throw new VaultException(VaultException.ErrorCode.INVALID_FORMAT, "Invalid Base32 padding");
                }
                int val;
                if (ch >= 'A' && ch <= 'Z') {
                    val = ch - 'A';
                } else if (ch >= 'a' && ch <= 'z') {
                    val = ch - 'a';
                } else if (ch >= '2' && ch <= '7') {
                    val = 26 + (ch - '2');
                } else {
                    throw new VaultException(VaultException.ErrorCode.INVALID_FORMAT, "Invalid Base32 character");
                }
                buffer = (buffer << 5) | val;
                bitsLeft += 5;
                if (bitsLeft >= 8) {
                    bitsLeft -= 8;
                    out[outPos++] = (byte) ((buffer >> bitsLeft) & 0xFF);
                }
            }
            if (outPos == 0) {
                throw new VaultException(VaultException.ErrorCode.INVALID_FORMAT, "Empty Base32 secret");
            }
            byte[] result = Arrays.copyOf(out, outPos);
            return result;
        } finally {
            VaultKeyDerivation.wipe(out);
        }
    }
}
