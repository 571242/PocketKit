package cn.xianhua.pocketkit.stamp;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.zip.CRC32;

/**
 * Pure Java 17 core for offline PDF security, watermark layout math, PDF marked-content layer
 * filtering, PNG tEXt metadata chunk codec, and SHA-256 verification.
 *
 * <p>Deliberately imports zero Android runtime classes so every algorithm is deterministically
 * testable on host JDK 17 (JUnit 4 and standalone self-test).
 */
public final class PdfSecurityCore {

    public static final String TAG_STAMP = "PocketKitStamp";
    public static final String TAG_WATERMARK = "PocketKitWatermark";
    public static final String PDF_META_KEY = "PocketKitMeta";
    public static final String PNG_TEXT_KEY = "PocketKit-StampMeta";

    public static final int POS_CENTER = 0;
    public static final int POS_BOTTOM_RIGHT = 1;
    public static final int POS_BOTTOM_LEFT = 2;
    public static final int POS_TOP_RIGHT = 3;
    public static final int POS_TOP_LEFT = 4;

    private static final byte[] PNG_SIG = {
            (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
    };

    private PdfSecurityCore() { }

    // ------------------------------------------------------------ Page range parsing

    /**
     * Parses a 1-based page range specification (e.g. "", "1,3,5-8") into sorted, unique 0-based
     * page indices in {@code [0, totalPages - 1]}. Blank input selects all pages.
     */
    public static List<Integer> parsePageRanges(String spec, int totalPages) {
        if (totalPages <= 0) {
            throw new IllegalArgumentException("PDF 页数无效（必须大于 0）");
        }
        String trimmed = spec == null ? "" : spec.trim();
        if (trimmed.isEmpty()) {
            List<Integer> all = new ArrayList<>(totalPages);
            for (int i = 0; i < totalPages; i++) all.add(i);
            return all;
        }
        // Accept Chinese comma / pause mark as separators for convenience on mobile keyboards.
        String normalized = trimmed.replace('，', ',').replace('、', ',').replace('～', '-').replace('~', '-');
        String[] parts = normalized.split(",");
        TreeSet<Integer> pages = new TreeSet<>();
        for (String raw : parts) {
            String token = raw.trim();
            if (token.isEmpty()) {
                throw new IllegalArgumentException("页码范围包含空项，请按「1,3,5-8」格式填写");
            }
            int dash = token.indexOf('-');
            if (dash >= 0) {
                if (token.indexOf('-', dash + 1) >= 0) {
                    throw new IllegalArgumentException("无效的页码范围：" + token);
                }
                int start = parsePositiveInt(token.substring(0, dash).trim(), token);
                int end = parsePositiveInt(token.substring(dash + 1).trim(), token);
                if (start > end) {
                    throw new IllegalArgumentException("页码范围起始页大于结束页：" + token);
                }
                if (end > totalPages) {
                    throw new IllegalArgumentException("页码超出总页数（共 " + totalPages + " 页）：" + token);
                }
                for (int p = start; p <= end; p++) {
                    pages.add(p - 1);
                }
            } else {
                int p = parsePositiveInt(token, token);
                if (p > totalPages) {
                    throw new IllegalArgumentException("页码超出总页数（共 " + totalPages + " 页）：" + p);
                }
                pages.add(p - 1);
            }
        }
        if (pages.isEmpty()) {
            throw new IllegalArgumentException("未解析到有效页码");
        }
        return new ArrayList<>(pages);
    }

    private static int parsePositiveInt(String s, String context) {
        if (s.isEmpty()) {
            throw new IllegalArgumentException("无效的页码：" + context);
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') {
                throw new IllegalArgumentException("页码必须为正整数：" + context);
            }
        }
        try {
            int val = Integer.parseInt(s);
            if (val <= 0) {
                throw new IllegalArgumentException("页码必须从 1 开始：" + context);
            }
            return val;
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("页码过大：" + context);
        }
    }

    // ------------------------------------------------------------ Password & encryption policy

    public static final class EncryptOptions {
        public final String userPassword;
        public final String ownerPassword;
        public final boolean allowPrint;
        public final boolean allowCopy;
        public final boolean allowModify;
        public final int keyLengthBits;

        public EncryptOptions(String userPassword, String ownerPassword,
                              boolean allowPrint, boolean allowCopy, boolean allowModify,
                              int keyLengthBits) {
            this.userPassword = userPassword;
            this.ownerPassword = ownerPassword;
            this.allowPrint = allowPrint;
            this.allowCopy = allowCopy;
            this.allowModify = allowModify;
            this.keyLengthBits = keyLengthBits;
        }
    }

    public static EncryptOptions validateEncryptOptions(String userPassword, String ownerPassword,
                                                        boolean allowPrint, boolean allowCopy,
                                                        boolean allowModify, int keyLengthBits) {
        if (userPassword == null || userPassword.isEmpty()) {
            throw new IllegalArgumentException("请输入打开密码（用户密码不能为空）");
        }
        if (userPassword.length() > 128) {
            throw new IllegalArgumentException("打开密码长度不能超过 128 个字符");
        }
        String resolvedOwner = (ownerPassword == null || ownerPassword.isEmpty()) ? userPassword : ownerPassword;
        if (resolvedOwner.length() > 128) {
            throw new IllegalArgumentException("所有者密码长度不能超过 128 个字符");
        }
        if (keyLengthBits != 128 && keyLengthBits != 256) {
            throw new IllegalArgumentException("加密强度仅支持 AES-128 或 AES-256");
        }
        return new EncryptOptions(userPassword, resolvedOwner, allowPrint, allowCopy, allowModify, keyLengthBits);
    }

    // ------------------------------------------------------------ Watermark spec & layout math

    public static final class WatermarkSpec {
        public final String text;
        public final boolean tiled;
        public final int position;
        public final float opacity;
        public final int colorArgb;
        public final boolean whiteWithOutline;
        public final float fontScale;
        public final float angleDeg;
        public final String pageRangeSpec;

        public WatermarkSpec(String text, boolean tiled, int position, float opacity,
                             int colorArgb, boolean whiteWithOutline, float fontScale,
                             float angleDeg, String pageRangeSpec) {
            this.text = text == null ? "" : text.trim();
            this.tiled = tiled;
            this.position = Math.max(POS_CENTER, Math.min(POS_TOP_LEFT, position));
            this.opacity = Math.max(0.05f, Math.min(1.0f, opacity));
            this.colorArgb = colorArgb;
            this.whiteWithOutline = whiteWithOutline;
            this.fontScale = Math.max(0.015f, Math.min(0.16f, fontScale));
            this.angleDeg = angleDeg;
            this.pageRangeSpec = pageRangeSpec == null ? "" : pageRangeSpec.trim();
        }

        public boolean isActive() {
            return !text.isEmpty();
        }
    }

    public static final class TextAnchor {
        public final float x;
        public final float y;

        public TextAnchor(float x, float y) {
            this.x = x;
            this.y = y;
        }
    }

    /** Computes text size in pixels/points proportional to canvas width, clamped to readable floor. */
    public static float computeWatermarkFontSize(float canvasWidth, WatermarkSpec spec) {
        return Math.max(12f, canvasWidth * spec.fontScale);
    }

    /** Computes a single watermark anchor (left-X, baseline-Y) given measured text metrics. */
    public static TextAnchor computeSingleAnchor(float canvasW, float canvasH,
                                                 float textWidth, float ascent, float descent,
                                                 int position) {
        float textHeight = Math.max(1f, descent - ascent);
        float pad = Math.max(8f, canvasW * 0.025f);
        switch (position) {
            case POS_BOTTOM_RIGHT:
                return new TextAnchor(canvasW - textWidth - pad, canvasH - pad - descent);
            case POS_BOTTOM_LEFT:
                return new TextAnchor(pad, canvasH - pad - descent);
            case POS_TOP_RIGHT:
                return new TextAnchor(canvasW - textWidth - pad, pad - ascent);
            case POS_TOP_LEFT:
                return new TextAnchor(pad, pad - ascent);
            case POS_CENTER:
            default:
                return new TextAnchor((canvasW - textWidth) * 0.5f,
                        (canvasH - textHeight) * 0.5f - ascent);
        }
    }

    /** Computes tiled grid anchor positions covering the rotated canvas bounding box. */
    public static List<TextAnchor> computeTiledAnchors(float canvasW, float canvasH,
                                                       float textWidth, float textHeight) {
        float pad = Math.max(12f, canvasW * 0.03f);
        float stepX = Math.max(24f, textWidth + pad * 2.5f);
        float stepY = Math.max(24f, textHeight + pad * 3.0f);
        float diag = (float) Math.hypot(canvasW, canvasH);
        float minX = canvasW * 0.5f - diag;
        float maxX = canvasW * 0.5f + diag;
        float minY = canvasH * 0.5f - diag;
        float maxY = canvasH * 0.5f + diag;

        List<TextAnchor> anchors = new ArrayList<>();
        int row = 0;
        for (float y = minY; y <= maxY; y += stepY) {
            float stagger = (row % 2 == 1) ? stepX * 0.5f : 0f;
            for (float x = minX - stagger; x <= maxX; x += stepX) {
                anchors.add(new TextAnchor(x, y));
                if (anchors.size() >= 4000) return anchors;
            }
            row++;
        }
        return anchors;
    }

    // ------------------------------------------------------------ PDF Marked-Content Token Filter

    public static final class StreamToken {
        public final boolean isOperator;
        public final String operatorName;
        public final String cosName;
        public final Object raw;

        public StreamToken(boolean isOperator, String operatorName, String cosName, Object raw) {
            this.isOperator = isOperator;
            this.operatorName = operatorName;
            this.cosName = cosName;
            this.raw = raw;
        }
    }

    public static final class FilterResult {
        public final List<Object> keptRawTokens;
        public final int removedBlocks;

        public FilterResult(List<Object> keptRawTokens, int removedBlocks) {
            this.keptRawTokens = keptRawTokens;
            this.removedBlocks = removedBlocks;
        }
    }

    /**
     * Filters out PDF marked-content sequences ({@code /Tag BMC ... EMC} and
     * {@code /Tag props BDC ... EMC}) whose tag is in {@code targetTags}, tracking nested
     * {@code BMC}/{@code BDC} depth so inner {@code EMC} tokens never terminate stripping early.
     */
    public static FilterResult stripMarkedContent(List<StreamToken> tokens, Set<String> targetTags) {
        if (tokens == null || tokens.isEmpty() || targetTags == null || targetTags.isEmpty()) {
            List<Object> all = new ArrayList<>();
            if (tokens != null) {
                for (StreamToken t : tokens) all.add(t.raw);
            }
            return new FilterResult(all, 0);
        }
        List<Object> out = new ArrayList<>(tokens.size());
        int skipDepth = 0;
        int removed = 0;

        for (int i = 0; i < tokens.size(); i++) {
            StreamToken tok = tokens.get(i);
            if (skipDepth > 0) {
                if (tok.isOperator) {
                    if ("BMC".equals(tok.operatorName) || "BDC".equals(tok.operatorName)) {
                        skipDepth++;
                    } else if ("EMC".equals(tok.operatorName)) {
                        skipDepth--;
                    }
                }
                continue;
            }
            if (tok.isOperator && "BMC".equals(tok.operatorName)) {
                // Preceding token in output is the tag COSName.
                int lastIdx = out.size() - 1;
                if (lastIdx >= 0 && i >= 1) {
                    StreamToken tagTok = tokens.get(i - 1);
                    if (tagTok != null && tagTok.cosName != null && targetTags.contains(tagTok.cosName)) {
                        out.remove(lastIdx);
                        skipDepth = 1;
                        removed++;
                        continue;
                    }
                }
            } else if (tok.isOperator && "BDC".equals(tok.operatorName)) {
                // Preceding two tokens in output are: [tag COSName, properties].
                if (out.size() >= 2 && i >= 2) {
                    StreamToken tagTok = tokens.get(i - 2);
                    if (tagTok != null && tagTok.cosName != null && targetTags.contains(tagTok.cosName)) {
                        out.remove(out.size() - 1);
                        out.remove(out.size() - 1);
                        skipDepth = 1;
                        removed++;
                        continue;
                    }
                }
            }
            out.add(tok.raw);
        }
        return new FilterResult(out, removed);
    }

    /** Counts marked-content blocks by tag name (BMC/BDC) in a parsed token sequence. */
    public static Map<String, Integer> countMarkedContentTags(List<StreamToken> tokens) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        if (tokens == null) return counts;
        for (int i = 0; i < tokens.size(); i++) {
            StreamToken tok = tokens.get(i);
            if (!tok.isOperator) continue;
            String tag = null;
            if ("BMC".equals(tok.operatorName) && i >= 1) {
                tag = tokens.get(i - 1).cosName;
            } else if ("BDC".equals(tok.operatorName) && i >= 2) {
                tag = tokens.get(i - 2).cosName;
            }
            if (tag != null) {
                counts.put(tag, counts.getOrDefault(tag, 0) + 1);
            }
        }
        return counts;
    }

    // ------------------------------------------------------------ PNG tEXt Chunk Codec (Pure Java)

    /**
     * Injects a standard PNG {@code tEXt} chunk (ASCII-safe keyword + NUL + ASCII-escaped value)
     * immediately before the {@code IEND} chunk. Replaces any existing chunk with the same keyword.
     */
    public static byte[] injectPngTextChunk(byte[] pngBytes, String keyword, String asciiValue) throws IOException {
        validatePngSignature(pngBytes);
        validatePngKeyword(keyword);
        byte[] stripped = stripPngTextChunk(pngBytes, keyword);
        int iendOffset = findChunkOffset(stripped, "IEND");
        if (iendOffset < 0) {
            throw new IOException("PNG 缺少 IEND 块");
        }
        byte[] keyBytes = keyword.getBytes(StandardCharsets.ISO_8859_1);
        byte[] valBytes = (asciiValue == null ? "" : asciiValue).getBytes(StandardCharsets.ISO_8859_1);
        byte[] data = new byte[keyBytes.length + 1 + valBytes.length];
        System.arraycopy(keyBytes, 0, data, 0, keyBytes.length);
        data[keyBytes.length] = 0;
        System.arraycopy(valBytes, 0, data, keyBytes.length + 1, valBytes.length);

        ByteArrayOutputStream out = new ByteArrayOutputStream(stripped.length + data.length + 12);
        out.write(stripped, 0, iendOffset);
        writePngChunk(out, "tEXt", data);
        out.write(stripped, iendOffset, stripped.length - iendOffset);
        return out.toByteArray();
    }

    /** Reads the value of a PNG {@code tEXt} chunk matching {@code keyword}, or {@code null} if absent. */
    public static String readPngTextChunk(byte[] pngBytes, String keyword) throws IOException {
        validatePngSignature(pngBytes);
        int pos = 8;
        while (pos + 12 <= pngBytes.length) {
            int len = readIntBE(pngBytes, pos);
            if (len < 0 || pos + 12L + len > pngBytes.length) {
                throw new IOException("PNG 块长度损坏");
            }
            String type = new String(pngBytes, pos + 4, 4, StandardCharsets.ISO_8859_1);
            if ("tEXt".equals(type)) {
                int dataStart = pos + 8;
                int nul = -1;
                for (int i = 0; i < len; i++) {
                    if (pngBytes[dataStart + i] == 0) {
                        nul = i;
                        break;
                    }
                }
                if (nul > 0) {
                    String k = new String(pngBytes, dataStart, nul, StandardCharsets.ISO_8859_1);
                    if (keyword.equals(k)) {
                        return new String(pngBytes, dataStart + nul + 1, len - nul - 1, StandardCharsets.ISO_8859_1);
                    }
                }
            }
            pos += 12 + len;
            if ("IEND".equals(type)) break;
        }
        return null;
    }

    /** Removes all PNG {@code tEXt} chunks with the given {@code keyword}, returning a valid PNG. */
    public static byte[] stripPngTextChunk(byte[] pngBytes, String keyword) throws IOException {
        validatePngSignature(pngBytes);
        ByteArrayOutputStream out = new ByteArrayOutputStream(pngBytes.length);
        out.write(pngBytes, 0, 8);
        int pos = 8;
        while (pos + 12 <= pngBytes.length) {
            int len = readIntBE(pngBytes, pos);
            if (len < 0 || pos + 12L + len > pngBytes.length) {
                throw new IOException("PNG 块长度损坏");
            }
            String type = new String(pngBytes, pos + 4, 4, StandardCharsets.ISO_8859_1);
            boolean skip = false;
            if ("tEXt".equals(type)) {
                int dataStart = pos + 8;
                int nul = -1;
                for (int i = 0; i < len; i++) {
                    if (pngBytes[dataStart + i] == 0) {
                        nul = i;
                        break;
                    }
                }
                if (nul > 0) {
                    String k = new String(pngBytes, dataStart, nul, StandardCharsets.ISO_8859_1);
                    if (keyword.equals(k)) {
                        skip = true;
                    }
                }
            }
            if (!skip) {
                out.write(pngBytes, pos, 12 + len);
            }
            pos += 12 + len;
            if ("IEND".equals(type)) break;
        }
        return out.toByteArray();
    }

    public static boolean isPng(byte[] bytes) {
        if (bytes == null || bytes.length < 8) return false;
        for (int i = 0; i < 8; i++) {
            if (bytes[i] != PNG_SIG[i]) return false;
        }
        return true;
    }

    private static void validatePngSignature(byte[] pngBytes) throws IOException {
        if (!isPng(pngBytes)) {
            throw new IOException("不是有效的 PNG 文件");
        }
    }

    private static void validatePngKeyword(String keyword) {
        if (keyword == null || keyword.isEmpty() || keyword.length() > 79) {
            throw new IllegalArgumentException("PNG tEXt 关键字长度需在 1..79 之间");
        }
        for (int i = 0; i < keyword.length(); i++) {
            char c = keyword.charAt(i);
            if (c < 0x20 || c > 0x7E) {
                throw new IllegalArgumentException("PNG tEXt 关键字仅支持可打印 ASCII");
            }
        }
    }

    private static int findChunkOffset(byte[] pngBytes, String targetType) throws IOException {
        int pos = 8;
        while (pos + 12 <= pngBytes.length) {
            int len = readIntBE(pngBytes, pos);
            if (len < 0 || pos + 12L + len > pngBytes.length) {
                throw new IOException("PNG 块长度损坏");
            }
            String type = new String(pngBytes, pos + 4, 4, StandardCharsets.ISO_8859_1);
            if (targetType.equals(type)) return pos;
            pos += 12 + len;
        }
        return -1;
    }

    private static void writePngChunk(ByteArrayOutputStream out, String type, byte[] data) {
        byte[] typeBytes = type.getBytes(StandardCharsets.ISO_8859_1);
        writeIntBE(out, data.length);
        out.write(typeBytes, 0, 4);
        out.write(data, 0, data.length);
        CRC32 crc = new CRC32();
        crc.update(typeBytes);
        crc.update(data);
        writeIntBE(out, (int) crc.getValue());
    }

    private static int readIntBE(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24)
                | ((b[off + 1] & 0xFF) << 16)
                | ((b[off + 2] & 0xFF) << 8)
                | (b[off + 3] & 0xFF);
    }

    private static void writeIntBE(ByteArrayOutputStream out, int v) {
        out.write((v >>> 24) & 0xFF);
        out.write((v >>> 16) & 0xFF);
        out.write((v >>> 8) & 0xFF);
        out.write(v & 0xFF);
    }

    // ------------------------------------------------------------ Metadata & SHA-256 verification

    public static final class StampMeta {
        public final int version;
        public final long timestampMs;
        public final List<String> stampLabels;
        public final String watermarkText;
        public final int stampCount;
        public final int watermarkPageCount;
        public final String payloadSha256;

        public StampMeta(int version, long timestampMs, List<String> stampLabels,
                         String watermarkText, int stampCount, int watermarkPageCount,
                         String payloadSha256) {
            this.version = version;
            this.timestampMs = timestampMs;
            this.stampLabels = stampLabels == null ? Collections.emptyList() : Collections.unmodifiableList(new ArrayList<>(stampLabels));
            this.watermarkText = watermarkText == null ? "" : watermarkText;
            this.stampCount = stampCount;
            this.watermarkPageCount = watermarkPageCount;
            this.payloadSha256 = payloadSha256 == null ? "" : payloadSha256;
        }

        /** Encodes as ASCII-safe JSON (non-ASCII Unicode-escaped) suitable for both PDF info & PNG tEXt. */
        public String toAsciiJson() {
            StringBuilder sb = new StringBuilder();
            sb.append("{\"v\":").append(version);
            sb.append(",\"ts\":").append(timestampMs);
            sb.append(",\"sc\":").append(stampCount);
            sb.append(",\"wc\":").append(watermarkPageCount);
            sb.append(",\"wm\":\"").append(escapeAsciiJson(watermarkText)).append('"');
            sb.append(",\"sha\":\"").append(escapeAsciiJson(payloadSha256)).append('"');
            sb.append(",\"labels\":[");
            for (int i = 0; i < stampLabels.size(); i++) {
                if (i > 0) sb.append(',');
                sb.append('"').append(escapeAsciiJson(stampLabels.get(i))).append('"');
            }
            sb.append("]}");
            return sb.toString();
        }

        public static StampMeta fromAsciiJson(String json) {
            if (json == null || json.trim().isEmpty()) return null;
            String s = json.trim();
            if (!s.startsWith("{") || !s.endsWith("}")) return null;
            int v = (int) extractLong(s, "\"v\":", 1);
            long ts = extractLong(s, "\"ts\":", 0);
            int sc = (int) extractLong(s, "\"sc\":", 0);
            int wc = (int) extractLong(s, "\"wc\":", 0);
            String wm = extractString(s, "\"wm\":\"");
            String sha = extractString(s, "\"sha\":\"");
            List<String> labels = extractStringArray(s, "\"labels\":[");
            return new StampMeta(v, ts, labels, wm, sc, wc, sha);
        }
    }

    public static String sha256Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return toHex(md.digest(data));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    public static String sha256Hex(File file) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[16384];
            try (FileInputStream in = new FileInputStream(file)) {
                int n;
                while ((n = in.read(buf)) > 0) {
                    md.update(buf, 0, n);
                }
            }
            return toHex(md.digest());
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static String toHex(byte[] hash) {
        char[] digits = "0123456789abcdef".toCharArray();
        char[] out = new char[hash.length * 2];
        for (int i = 0; i < hash.length; i++) {
            int b = hash[i] & 0xFF;
            out[i * 2] = digits[b >>> 4];
            out[i * 2 + 1] = digits[b & 0x0F];
        }
        return new String(out);
    }

    static String escapeAsciiJson(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"') sb.append("\\\"");
            else if (c == '\\') sb.append("\\\\");
            else if (c == '\n') sb.append("\\n");
            else if (c == '\r') sb.append("\\r");
            else if (c == '\t') sb.append("\\t");
            else if (c < 0x20 || c > 0x7E) {
                sb.append(String.format(Locale.US, "\\u%04x", (int) c));
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String unescapeJson(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < s.length()) {
                char next = s.charAt(++i);
                switch (next) {
                    case '"': sb.append('"'); break;
                    case '\\': sb.append('\\'); break;
                    case 'n': sb.append('\n'); break;
                    case 'r': sb.append('\r'); break;
                    case 't': sb.append('\t'); break;
                    case 'u':
                        if (i + 4 < s.length()) {
                            String hex = s.substring(i + 1, i + 5);
                            try {
                                sb.append((char) Integer.parseInt(hex, 16));
                                i += 4;
                            } catch (NumberFormatException ex) {
                                sb.append("\\u");
                            }
                        }
                        break;
                    default: sb.append(next); break;
                }
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static long extractLong(String json, String key, long fallback) {
        int idx = json.indexOf(key);
        if (idx < 0) return fallback;
        int start = idx + key.length();
        int end = start;
        while (end < json.length()) {
            char c = json.charAt(end);
            if ((c >= '0' && c <= '9') || (end == start && c == '-')) end++;
            else break;
        }
        try {
            return Long.parseLong(json.substring(start, end));
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }

    private static String extractString(String json, String key) {
        int idx = json.indexOf(key);
        if (idx < 0) return "";
        int i = idx + key.length();
        StringBuilder raw = new StringBuilder();
        while (i < json.length()) {
            char c = json.charAt(i);
            if (c == '\\' && i + 1 < json.length()) {
                raw.append(c).append(json.charAt(i + 1));
                i += 2;
            } else if (c == '"') {
                break;
            } else {
                raw.append(c);
                i++;
            }
        }
        return unescapeJson(raw.toString());
    }

    private static List<String> extractStringArray(String json, String key) {
        int idx = json.indexOf(key);
        if (idx < 0) return Collections.emptyList();
        int i = idx + key.length();
        List<String> out = new ArrayList<>();
        while (i < json.length()) {
            char c = json.charAt(i);
            if (c == ']') break;
            if (c == '"') {
                i++;
                StringBuilder raw = new StringBuilder();
                while (i < json.length()) {
                    char ch = json.charAt(i);
                    if (ch == '\\' && i + 1 < json.length()) {
                        raw.append(ch).append(json.charAt(i + 1));
                        i += 2;
                    } else if (ch == '"') {
                        i++;
                        break;
                    } else {
                        raw.append(ch);
                        i++;
                    }
                }
                out.add(unescapeJson(raw.toString()));
            } else {
                i++;
            }
        }
        return out;
    }

    /** Formats a short human-readable SHA-256 fingerprint. */
    public static String shortSha256(String sha256) {
        if (sha256 == null || sha256.length() < 16) return sha256 == null ? "" : sha256;
        return sha256.substring(0, 12) + "…" + sha256.substring(sha256.length() - 8);
    }

    public static Set<String> tagSet(String... tags) {
        return new java.util.HashSet<>(Arrays.asList(tags));
    }
}
