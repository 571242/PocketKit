package cn.xianhua.pocketkit.mtkit;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

/**
 * 文本编码智能识别、手动重解码与保留换行符的无损编码写出引擎。
 * 支持 UTF-8、UTF-8 (BOM)、GBK/GB18030、UTF-16LE、UTF-16BE 及 ISO-8859-1。
 */
public final class CharsetCodec {
    private CharsetCodec() {}

    /** 支持的字符集枚举 */
    public enum Encoding {
        UTF_8("UTF-8", StandardCharsets.UTF_8, new byte[0]),
        UTF_8_BOM("UTF-8 (BOM)", StandardCharsets.UTF_8, new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF}),
        GB18030("GBK / GB18030", gbCharset(), new byte[0]),
        UTF_16LE("UTF-16LE", StandardCharsets.UTF_16LE, new byte[]{(byte) 0xFF, (byte) 0xFE}),
        UTF_16BE("UTF-16BE", StandardCharsets.UTF_16BE, new byte[]{(byte) 0xFE, (byte) 0xFF}),
        ISO_8859_1("ISO-8859-1", StandardCharsets.ISO_8859_1, new byte[0]);

        public final String label;
        public final Charset charset;
        final byte[] bom;

        Encoding(String label, Charset charset, byte[] bom) {
            this.label = label;
            this.charset = charset;
            this.bom = bom;
        }

        private static Charset gbCharset() {
            try {
                return Charset.forName("GB18030");
            } catch (Exception fallback) {
                return Charset.forName("GBK");
            }
        }
    }

    /** 换行符类型 */
    public enum LineEnding {
        LF("LF (\\n)", "\n"),
        CRLF("CRLF (\\r\\n)", "\r\n");

        public final String label;
        public final String sequence;

        LineEnding(String label, String sequence) {
            this.label = label;
            this.sequence = sequence;
        }
    }

    /** 解码结果封装 */
    public static final class DecodedText {
        public final String text;
        public final Encoding encoding;
        public final LineEnding lineEnding;
        public final boolean likelyBinary;

        DecodedText(String text, Encoding encoding, LineEnding lineEnding, boolean likelyBinary) {
            this.text = text;
            this.encoding = encoding;
            this.lineEnding = lineEnding;
            this.likelyBinary = likelyBinary;
        }
    }

    /** 自动嗅探字节编码并归一化为内部 \n 换行文本 */
    public static DecodedText detectAndDecode(byte[] raw) {
        if (raw == null || raw.length == 0) {
            return new DecodedText("", Encoding.UTF_8, LineEnding.LF, false);
        }

        // 1. BOM 精确匹配
        if (raw.length >= 3 && (raw[0] & 0xFF) == 0xEF && (raw[1] & 0xFF) == 0xBB && (raw[2] & 0xFF) == 0xBF) {
            String s = tryStrict(raw, 3, StandardCharsets.UTF_8);
            if (s != null) {
                return finish(s, Encoding.UTF_8_BOM, false);
            }
        }
        if (raw.length >= 2 && (raw[0] & 0xFF) == 0xFF && (raw[1] & 0xFF) == 0xFE) {
            String s = tryStrict(raw, 2, StandardCharsets.UTF_16LE);
            if (s != null) {
                return finish(s, Encoding.UTF_16LE, false);
            }
        }
        if (raw.length >= 2 && (raw[0] & 0xFF) == 0xFE && (raw[1] & 0xFF) == 0xFF) {
            String s = tryStrict(raw, 2, StandardCharsets.UTF_16BE);
            if (s != null) {
                return finish(s, Encoding.UTF_16BE, false);
            }
        }

        // 2. 无 BOM UTF-16 奇偶零字节启发式嗅探
        if (raw.length >= 8 && (raw.length & 1) == 0) {
            int samplePairs = Math.min(raw.length / 2, 512);
            int evenZero = 0;
            int oddZero = 0;
            for (int i = 0; i < samplePairs; i++) {
                if (raw[i * 2] == 0) evenZero++;
                if (raw[i * 2 + 1] == 0) oddZero++;
            }
            if (oddZero > samplePairs / 2 && evenZero == 0) {
                String s = tryStrict(raw, 0, StandardCharsets.UTF_16LE);
                if (s != null) return finish(s, Encoding.UTF_16LE, false);
            }
            if (evenZero > samplePairs / 2 && oddZero == 0) {
                String s = tryStrict(raw, 0, StandardCharsets.UTF_16BE);
                if (s != null) return finish(s, Encoding.UTF_16BE, false);
            }
        }

        // 3. 检验不可见二进制控制字符占比（排除 UTF-16 后若含大量 \0 大概率是二进制文件）
        boolean binarySuspect = isLikelyBinary(raw);
        if (!binarySuspect) {
            // 4. 严格 UTF-8 校验
            String utf8 = tryStrict(raw, 0, StandardCharsets.UTF_8);
            if (utf8 != null) {
                return finish(utf8, Encoding.UTF_8, false);
            }

            // 5. 严格 GB18030 / GBK 校验
            String gb = tryStrict(raw, 0, Encoding.GB18030.charset);
            if (gb != null) {
                return finish(gb, Encoding.GB18030, false);
            }
        }

        // 6. 兜底容错解码，并标记二进制风险
        String lossy = new String(raw, StandardCharsets.UTF_8);
        return finish(lossy, Encoding.UTF_8, binarySuspect);
    }

    /** 按用户手动指定的编码强制重解码原字节 */
    public static DecodedText decodeWith(byte[] raw, Encoding encoding) {
        if (raw == null || raw.length == 0) {
            return new DecodedText("", encoding, LineEnding.LF, false);
        }
        int offset = 0;
        if (encoding.bom.length > 0 && raw.length >= encoding.bom.length) {
            boolean match = true;
            for (int i = 0; i < encoding.bom.length; i++) {
                if (raw[i] != encoding.bom[i]) {
                    match = false;
                    break;
                }
            }
            if (match) offset = encoding.bom.length;
        }
        String decoded;
        try {
            decoded = encoding.charset.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPLACE)
                    .onUnmappableCharacter(CodingErrorAction.REPLACE)
                    .decode(ByteBuffer.wrap(raw, offset, raw.length - offset))
                    .toString();
        } catch (CharacterCodingException ignored) {
            decoded = new String(raw, offset, raw.length - offset, encoding.charset);
        }
        return finish(decoded, encoding, false);
    }

    /** 将编辑器内部 \n 换行文本按指定编码与换行风格序列化为字节数组 */
    public static byte[] encode(String text, Encoding encoding, LineEnding ending) {
        String safe = text == null ? "" : text;
        String normalized = safe.replace("\r\n", "\n").replace('\r', '\n');
        if (ending == LineEnding.CRLF) {
            normalized = normalized.replace("\n", "\r\n");
        }
        byte[] body = normalized.getBytes(encoding.charset);
        if (encoding.bom.length == 0) {
            return body;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(encoding.bom.length + body.length);
        out.write(encoding.bom, 0, encoding.bom.length);
        out.write(body, 0, body.length);
        return out.toByteArray();
    }

    private static DecodedText finish(String rawDecoded, Encoding enc, boolean binary) {
        int crlf = 0;
        int bareLf = 0;
        for (int i = 0; i < rawDecoded.length(); i++) {
            char c = rawDecoded.charAt(i);
            if (c == '\n') {
                if (i > 0 && rawDecoded.charAt(i - 1) == '\r') crlf++;
                else bareLf++;
            }
        }
        LineEnding ending = (crlf > bareLf && crlf > 0) ? LineEnding.CRLF : LineEnding.LF;
        String normalized = rawDecoded.replace("\r\n", "\n").replace('\r', '\n');
        return new DecodedText(normalized, enc, ending, binary);
    }

    private static String tryStrict(byte[] raw, int offset, Charset cs) {
        try {
            return cs.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(raw, offset, raw.length - offset))
                    .toString();
        } catch (CharacterCodingException ex) {
            return null;
        }
    }

    private static boolean isLikelyBinary(byte[] raw) {
        int checkLen = Math.min(raw.length, 4096);
        int nulCount = 0;
        int controlCount = 0;
        for (int i = 0; i < checkLen; i++) {
            int b = raw[i] & 0xFF;
            if (b == 0) {
                nulCount++;
            } else if (b < 0x09 || (b > 0x0D && b < 0x20 && b != 0x1B)) {
                controlCount++;
            }
        }
        return nulCount >= 2 || (controlCount * 10 > checkLen);
    }
}
