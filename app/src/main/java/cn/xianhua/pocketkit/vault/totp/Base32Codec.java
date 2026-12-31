package cn.xianhua.pocketkit.vault.totp;

import java.util.Arrays;

/**
 * Pure-Java RFC 4648 Base32 decoder and encoder with strict validation and secret-wiping helpers.
 *
 * <p>Decoding accepts uppercase and lowercase {@code A-Z} and {@code 2-7}, ignores whitespace and
 * hyphens ({@code -}), handles optional {@code =} padding, and rejects empty input, invalid
 * characters, invalid lengths, malformed padding, and non-zero trailing bits without echoing the
 * secret in exception messages.
 */
public final class Base32Codec {

    private static final char[] ENCODE_TABLE = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567".toCharArray();
    private static final byte[] DECODE_TABLE = new byte[128];

    static {
        Arrays.fill(DECODE_TABLE, (byte) -1);
        for (int i = 0; i < 26; i++) {
            DECODE_TABLE['A' + i] = (byte) i;
            DECODE_TABLE['a' + i] = (byte) i;
        }
        for (int i = 0; i < 6; i++) {
            DECODE_TABLE['2' + i] = (byte) (26 + i);
        }
    }

    private Base32Codec() {
    }

    /**
     * Decodes an RFC 4648 Base32 string into raw secret bytes.
     *
     * <p>Caller is responsible for wiping the returned byte array via {@link #wipe(byte[])} when
     * no longer needed.
     *
     * @throws IllegalArgumentException if the input is null, empty, or not valid RFC 4648 Base32
     */
    public static byte[] decode(String base32) {
        if (base32 == null) {
            throw new IllegalArgumentException("Base32 secret must not be null");
        }
        char[] chars = base32.toCharArray();
        try {
            return decode(chars);
        } finally {
            wipe(chars);
        }
    }

    /**
     * Decodes an RFC 4648 Base32 character array into raw secret bytes.
     *
     * @throws IllegalArgumentException if the input is null, empty, or not valid RFC 4648 Base32
     */
    public static byte[] decode(char[] base32) {
        if (base32 == null) {
            throw new IllegalArgumentException("Base32 secret must not be null");
        }

        int dataLen = 0;
        int padLen = 0;
        boolean seenPadding = false;

        for (char c : base32) {
            if (Character.isWhitespace(c) || c == '-') {
                continue;
            }
            if (c == '=') {
                seenPadding = true;
                padLen++;
                continue;
            }
            if (seenPadding) {
                throw new IllegalArgumentException("Unexpected character after Base32 padding");
            }
            if (c >= DECODE_TABLE.length || DECODE_TABLE[c] < 0) {
                throw new IllegalArgumentException("Invalid Base32 character");
            }
            dataLen++;
        }

        if (dataLen == 0) {
            throw new IllegalArgumentException("Base32 secret must not be empty");
        }

        int remainder = dataLen % 8;
        if (remainder == 1 || remainder == 3 || remainder == 6) {
            throw new IllegalArgumentException("Invalid Base32 length");
        }

        if (padLen > 0) {
            int expectedPad = remainder == 0 ? 0 : (8 - remainder);
            if (padLen != expectedPad) {
                throw new IllegalArgumentException("Invalid Base32 padding length");
            }
        }

        int outputLen = (int) (((long) dataLen * 5L) / 8L);
        byte[] output = new byte[outputLen];
        int outPos = 0;
        int bitBuffer = 0;
        int bitCount = 0;

        try {
            for (char c : base32) {
                if (Character.isWhitespace(c) || c == '-' || c == '=') {
                    continue;
                }
                int val = DECODE_TABLE[c];
                bitBuffer = (bitBuffer << 5) | val;
                bitCount += 5;
                if (bitCount >= 8) {
                    bitCount -= 8;
                    output[outPos++] = (byte) ((bitBuffer >>> bitCount) & 0xFF);
                    bitBuffer &= (1 << bitCount) - 1;
                }
            }

            if (bitCount > 0 && bitBuffer != 0) {
                throw new IllegalArgumentException("Base32 secret has non-zero trailing bits");
            }

            return output;
        } catch (RuntimeException ex) {
            wipe(output);
            throw ex;
        }
    }

    /**
     * Encodes raw bytes to standard uppercase RFC 4648 Base32 with optional {@code =} padding.
     *
     * @throws IllegalArgumentException if {@code data} is null or empty
     */
    public static String encode(byte[] data, boolean pad) {
        if (data == null || data.length == 0) {
            throw new IllegalArgumentException("Input bytes must not be empty");
        }
        int unpaddedLen = (int) (((long) data.length * 8L + 4L) / 5L);
        int totalLen = pad ? ((unpaddedLen + 7) / 8) * 8 : unpaddedLen;
        char[] out = new char[totalLen];
        int outPos = 0;
        int bitBuffer = 0;
        int bitCount = 0;

        try {
            for (byte b : data) {
                bitBuffer = (bitBuffer << 8) | (b & 0xFF);
                bitCount += 8;
                while (bitCount >= 5) {
                    bitCount -= 5;
                    out[outPos++] = ENCODE_TABLE[(bitBuffer >>> bitCount) & 0x1F];
                }
            }
            if (bitCount > 0) {
                out[outPos++] = ENCODE_TABLE[(bitBuffer << (5 - bitCount)) & 0x1F];
            }
            while (outPos < totalLen) {
                out[outPos++] = '=';
            }
            return new String(out);
        } finally {
            wipe(out);
        }
    }

    /**
     * Overwrites all bytes in {@code buffer} with zero. Safe to call with {@code null}.
     */
    public static void wipe(byte[] buffer) {
        if (buffer != null) {
            Arrays.fill(buffer, (byte) 0);
        }
    }

    /**
     * Overwrites all characters in {@code buffer} with NUL. Safe to call with {@code null}.
     */
    public static void wipe(char[] buffer) {
        if (buffer != null) {
            Arrays.fill(buffer, '\0');
        }
    }
}
