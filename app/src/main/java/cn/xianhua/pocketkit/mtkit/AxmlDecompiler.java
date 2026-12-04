package cn.xianhua.pocketkit.mtkit;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 纯 Java 零外部依赖的 Android 二进制 XML（AXML Chunk 格式）反编译器。
 * 支持解析 APK 内的 AndroidManifest.xml 以及 res/xml、res/layout 等所有编译态二进制 XML，
 * 完整支持 UTF-8 / UTF-16LE 双格式字符串池、0x0180 系统属性资源映射表（防混淆空属性名）、
 * 命名空间作用域栈与全类型 Res_value（引用、颜色、尺寸、分数、浮点数、布尔、十进制与十六进制）还原。
 */
public final class AxmlDecompiler {
    private static final int RES_STRING_POOL_TYPE = 0x0001;
    private static final int RES_XML_TYPE = 0x0003;
    private static final int RES_XML_START_NAMESPACE_TYPE = 0x0100;
    private static final int RES_XML_END_NAMESPACE_TYPE = 0x0101;
    private static final int RES_XML_START_ELEMENT_TYPE = 0x0102;
    private static final int RES_XML_END_ELEMENT_TYPE = 0x0103;
    private static final int RES_XML_CDATA_TYPE = 0x0104;
    private static final int RES_XML_RESOURCE_MAP_TYPE = 0x0180;

    private static final int UTF8_FLAG = 1 << 8;

    // Res_value 数据类型常量
    private static final int TYPE_NULL = 0x00;
    private static final int TYPE_REFERENCE = 0x01;
    private static final int TYPE_ATTRIBUTE = 0x02;
    private static final int TYPE_STRING = 0x03;
    private static final int TYPE_FLOAT = 0x04;
    private static final int TYPE_DIMENSION = 0x05;
    private static final int TYPE_FRACTION = 0x06;
    private static final int TYPE_DYNAMIC_REFERENCE = 0x07;
    private static final int TYPE_DYNAMIC_ATTRIBUTE = 0x08;
    private static final int TYPE_INT_DEC = 0x10;
    private static final int TYPE_INT_HEX = 0x11;
    private static final int TYPE_INT_BOOLEAN = 0x12;
    private static final int TYPE_INT_COLOR_ARGB8 = 0x1c;
    private static final int TYPE_INT_COLOR_RGB8 = 0x1d;
    private static final int TYPE_INT_COLOR_ARGB4 = 0x1e;
    private static final int TYPE_INT_COLOR_RGB4 = 0x1f;

    private static final String[] DIMENSION_UNITS = {"px", "dp", "sp", "pt", "in", "mm"};
    private static final String[] FRACTION_UNITS = {"%", "%p"};
    private static final float[] RADIX_MULTS = {
            1.0f / (1 << 0),
            1.0f / (1 << 7),
            1.0f / (1 << 15),
            1.0f / (1 << 23)
    };

    private static volatile Map<Integer, String> cachedAttrNames;

    private AxmlDecompiler() {}

    /**
     * 快速嗅探头部字节是否属于 Android 二进制 XML（AXML）格式。
     */
    public static boolean isBinaryXml(byte[] header) {
        if (header == null || header.length < 8) return false;
        int type = (header[0] & 0xFF) | ((header[1] & 0xFF) << 8);
        int headerSize = (header[2] & 0xFF) | ((header[3] & 0xFF) << 8);
        long totalSize = (header[4] & 0xFFL)
                | ((header[5] & 0xFFL) << 8)
                | ((header[6] & 0xFFL) << 16)
                | ((header[7] & 0xFFL) << 24);
        return type == RES_XML_TYPE && headerSize >= 8 && headerSize <= 64 && totalSize >= headerSize;
    }

    /**
     * 将二进制 AXML 字节数组反编译为带缩进的可读 UTF-8 XML 文本。
     */
    public static String decompile(byte[] bytes) throws IOException {
        if (!isBinaryXml(bytes)) {
            throw new IOException("不是有效的 Android 二进制 XML (AXML) 数据");
        }
        ByteBuffer buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        int rootType = u16(buf, 0);
        int rootHeaderSize = u16(buf, 2);
        int fileSize = buf.getInt(4);
        if (rootType != RES_XML_TYPE || rootHeaderSize < 8) {
            throw new IOException("AXML 文件头校验未通过");
        }
        int limit = (fileSize > 0 && fileSize <= bytes.length) ? fileSize : bytes.length;

        String[] strings = new String[0];
        int[] resourceIds = new int[0];
        Deque<NsRecord> nsStack = new ArrayDeque<>();
        List<NsRecord> pendingNs = new ArrayList<>();

        StringBuilder xml = new StringBuilder(Math.max(1024, bytes.length / 2));
        xml.append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n");

        int depth = 0;
        boolean openTagPendingClose = false;
        boolean currentElementHasChild = false;
        Deque<Boolean> parentHadChildStack = new ArrayDeque<>();

        int pos = rootHeaderSize;
        int chunkGuard = 0;
        while (pos + 8 <= limit) {
            if (++chunkGuard > 500_000) {
                throw new IOException("AXML 块数量超过安全阈值，终止反编译");
            }
            int chunkType = u16(buf, pos);
            int headerSize = u16(buf, pos + 2);
            int chunkSize = buf.getInt(pos + 4);
            if (headerSize < 8 || chunkSize < headerSize || pos + chunkSize > limit) {
                break;
            }

            switch (chunkType) {
                case RES_STRING_POOL_TYPE:
                    strings = parseStringPool(bytes, buf, pos, headerSize, chunkSize);
                    break;

                case RES_XML_RESOURCE_MAP_TYPE:
                    resourceIds = parseResourceMap(buf, pos, headerSize, chunkSize);
                    break;

                case RES_XML_START_NAMESPACE_TYPE:
                    if (chunkSize >= 24) {
                        String prefix = getString(strings, buf.getInt(pos + 16));
                        String uri = getString(strings, buf.getInt(pos + 20));
                        if (uri != null && !uri.isEmpty()) {
                            NsRecord ns = new NsRecord(prefix == null ? "" : prefix, uri);
                            nsStack.push(ns);
                            pendingNs.add(ns);
                        }
                    }
                    break;

                case RES_XML_END_NAMESPACE_TYPE:
                    if (chunkSize >= 24) {
                        String uri = getString(strings, buf.getInt(pos + 20));
                        removeNamespace(nsStack, uri);
                    } else if (!nsStack.isEmpty()) {
                        nsStack.pop();
                    }
                    break;

                case RES_XML_START_ELEMENT_TYPE:
                    if (chunkSize < 36) break;
                    if (openTagPendingClose) {
                        xml.append(">\n");
                        openTagPendingClose = false;
                    }
                    parentHadChildStack.push(currentElementHasChild);
                    currentElementHasChild = false;

                    int elemNsIdx = buf.getInt(pos + 16);
                    int elemNameIdx = buf.getInt(pos + 20);
                    int attrStart = u16(buf, pos + 24);
                    int attrSize = u16(buf, pos + 26);
                    int attrCount = u16(buf, pos + 28);
                    if (attrSize < 20) attrSize = 20;

                    String elemPrefix = lookupPrefix(nsStack, getString(strings, elemNsIdx));
                    String rawElemName = getString(strings, elemNameIdx);
                    String elemName = (rawElemName == null || rawElemName.isEmpty()) ? "unknown" : rawElemName;
                    String qElemName = (elemPrefix.isEmpty()) ? elemName : (elemPrefix + ":" + elemName);

                    appendIndent(xml, depth);
                    xml.append('<').append(qElemName);

                    // 输出当前作用域新声明的 xmlns 属性
                    for (NsRecord ns : pendingNs) {
                        if (ns.prefix.isEmpty()) {
                            xml.append("\n");
                            appendIndent(xml, depth + 1);
                            xml.append("xmlns=\"").append(escapeXmlAttr(ns.uri)).append('"');
                        } else {
                            xml.append("\n");
                            appendIndent(xml, depth + 1);
                            xml.append("xmlns:").append(ns.prefix)
                                    .append("=\"").append(escapeXmlAttr(ns.uri)).append('"');
                        }
                    }
                    pendingNs.clear();

                    int attrBase = pos + 16 + attrStart;
                    boolean multiLineAttrs = attrCount > 2;
                    for (int i = 0; i < attrCount; i++) {
                        int aPos = attrBase + i * attrSize;
                        if (aPos + 20 > pos + chunkSize) break;
                        int aNsIdx = buf.getInt(aPos);
                        int aNameIdx = buf.getInt(aPos + 4);
                        int aRawValIdx = buf.getInt(aPos + 8);
                        int aDataType = buf.get(aPos + 15) & 0xFF;
                        int aData = buf.getInt(aPos + 16);

                        String attrName = resolveAttrName(strings, resourceIds, aNameIdx);
                        String attrNsUri = getString(strings, aNsIdx);
                        String attrPrefix = lookupPrefix(nsStack, attrNsUri);
                        if (attrPrefix.isEmpty() && aNameIdx >= 0 && aNameIdx < resourceIds.length
                                && (resourceIds[aNameIdx] >>> 24) == 0x01
                                && !attrName.contains(":")) {
                            // 若混淆移除了属性命名空间索引，但资源 ID 属于 0x0101xxxx 系统空间，自动补回 android 前缀
                            String androidPrefix = lookupPrefix(nsStack, "http://schemas.android.com/apk/res/android");
                            if (!androidPrefix.isEmpty()) {
                                attrPrefix = androidPrefix;
                            }
                        }
                        String qAttrName = attrPrefix.isEmpty() ? attrName : (attrPrefix + ":" + attrName);
                        String formattedVal = formatValue(strings, aRawValIdx, aDataType, aData);

                        if (multiLineAttrs) {
                            xml.append('\n');
                            appendIndent(xml, depth + 1);
                        } else {
                            xml.append(' ');
                        }
                        xml.append(qAttrName).append("=\"").append(escapeXmlAttr(formattedVal)).append('"');
                    }

                    openTagPendingClose = true;
                    depth++;
                    break;

                case RES_XML_END_ELEMENT_TYPE:
                    if (chunkSize < 24) break;
                    depth = Math.max(0, depth - 1);
                    int endNsIdx = buf.getInt(pos + 16);
                    int endNameIdx = buf.getInt(pos + 20);
                    String endPrefix = lookupPrefix(nsStack, getString(strings, endNsIdx));
                    String rawEndName = getString(strings, endNameIdx);
                    String endName = (rawEndName == null || rawEndName.isEmpty()) ? "unknown" : rawEndName;
                    String qEndName = endPrefix.isEmpty() ? endName : (endPrefix + ":" + endName);

                    if (openTagPendingClose && !currentElementHasChild) {
                        xml.append(" />\n");
                        openTagPendingClose = false;
                    } else {
                        if (openTagPendingClose) {
                            xml.append(">\n");
                            openTagPendingClose = false;
                        }
                        appendIndent(xml, depth);
                        xml.append("</").append(qEndName).append(">\n");
                    }
                    if (!parentHadChildStack.isEmpty()) {
                        parentHadChildStack.pop();
                    }
                    currentElementHasChild = true;
                    break;

                case RES_XML_CDATA_TYPE:
                    if (chunkSize >= 20) {
                        if (openTagPendingClose) {
                            xml.append(">\n");
                            openTagPendingClose = false;
                        }
                        String text = getString(strings, buf.getInt(pos + 16));
                        if (text != null && !text.isEmpty()) {
                            appendIndent(xml, depth);
                            xml.append(escapeXmlText(text)).append('\n');
                            currentElementHasChild = true;
                        }
                    }
                    break;

                default:
                    break;
            }
            pos += chunkSize;
        }

        if (openTagPendingClose) {
            xml.append(">\n");
        }
        return xml.toString();
    }

    private static String[] parseStringPool(byte[] raw, ByteBuffer buf, int chunkPos, int headerSize, int chunkSize)
            throws IOException {
        if (chunkSize < 28) return new String[0];
        int stringCount = buf.getInt(chunkPos + 8);
        int flags = buf.getInt(chunkPos + 16);
        int stringsStart = buf.getInt(chunkPos + 20);
        if (stringCount <= 0) return new String[0];
        if (stringCount > 2_000_000) {
            throw new IOException("AXML 字符串池条目数异常（" + stringCount + "）");
        }
        boolean utf8 = (flags & UTF8_FLAG) != 0;
        int offsetsBase = chunkPos + headerSize;
        int poolDataStart = chunkPos + stringsStart;
        int chunkEnd = chunkPos + chunkSize;

        String[] pool = new String[stringCount];
        for (int i = 0; i < stringCount; i++) {
            int offsetPos = offsetsBase + i * 4;
            if (offsetPos + 4 > chunkEnd) {
                pool[i] = "";
                continue;
            }
            int relOffset = buf.getInt(offsetPos);
            int strPos = poolDataStart + relOffset;
            if (relOffset < 0 || strPos < poolDataStart || strPos >= chunkEnd) {
                pool[i] = "";
                continue;
            }
            pool[i] = utf8
                    ? decodeUtf8Entry(raw, strPos, chunkEnd)
                    : decodeUtf16Entry(raw, buf, strPos, chunkEnd);
        }
        return pool;
    }

    private static String decodeUtf8Entry(byte[] raw, int pos, int limit) {
        if (pos >= limit) return "";
        // 第一段变长整数：UTF-16 字符数（跳过即可）
        int b0 = raw[pos++] & 0xFF;
        if ((b0 & 0x80) != 0) {
            if (pos >= limit) return "";
            pos++;
        }
        if (pos >= limit) return "";
        // 第二段变长整数：UTF-8 实际字节长度
        int len = raw[pos++] & 0xFF;
        if ((len & 0x80) != 0) {
            if (pos >= limit) return "";
            len = ((len & 0x7F) << 8) | (raw[pos++] & 0xFF);
        }
        int safeLen = Math.max(0, Math.min(len, limit - pos));
        return new String(raw, pos, safeLen, StandardCharsets.UTF_8);
    }

    private static String decodeUtf16Entry(byte[] raw, ByteBuffer buf, int pos, int limit) {
        if (pos + 2 > limit) return "";
        int charLen = u16(buf, pos);
        pos += 2;
        if ((charLen & 0x8000) != 0) {
            if (pos + 2 > limit) return "";
            charLen = ((charLen & 0x7FFF) << 16) | u16(buf, pos);
            pos += 2;
        }
        long byteLen = (long) charLen * 2L;
        int safeByteLen = (int) Math.max(0L, Math.min(byteLen, (long) (limit - pos)));
        safeByteLen &= ~1; // 保证偶数字节对齐
        return new String(raw, pos, safeByteLen, StandardCharsets.UTF_16LE);
    }

    private static int[] parseResourceMap(ByteBuffer buf, int chunkPos, int headerSize, int chunkSize) {
        int count = (chunkSize - headerSize) / 4;
        if (count <= 0 || count > 100_000) return new int[0];
        int[] ids = new int[count];
        int base = chunkPos + headerSize;
        for (int i = 0; i < count; i++) {
            ids[i] = buf.getInt(base + i * 4);
        }
        return ids;
    }

    private static String resolveAttrName(String[] strings, int[] resourceIds, int nameIdx) {
        String name = getString(strings, nameIdx);
        if (name != null && !name.isEmpty()) {
            return name;
        }
        if (nameIdx >= 0 && nameIdx < resourceIds.length) {
            int resId = resourceIds[nameIdx];
            String mapped = systemAttrMap().get(resId);
            if (mapped != null) {
                return mapped;
            }
            return String.format(Locale.ROOT, "attr_0x%08x", resId);
        }
        return "attr_" + nameIdx;
    }

    private static String formatValue(String[] strings, int rawValIdx, int dataType, int data) {
        if (dataType == TYPE_STRING) {
            String s = getString(strings, data);
            if (s != null) return s;
            String raw = getString(strings, rawValIdx);
            return raw != null ? raw : "";
        }
        switch (dataType) {
            case TYPE_NULL:
                return data == 0 ? "" : "@null";
            case TYPE_REFERENCE:
            case TYPE_DYNAMIC_REFERENCE:
                return data == 0 ? "@null" : String.format(Locale.ROOT, "@0x%08x", data);
            case TYPE_ATTRIBUTE:
            case TYPE_DYNAMIC_ATTRIBUTE:
                return String.format(Locale.ROOT, "?0x%08x", data);
            case TYPE_FLOAT:
                return trimFloat(Float.intBitsToFloat(data));
            case TYPE_DIMENSION:
                return formatComplex(data, false);
            case TYPE_FRACTION:
                return formatComplex(data, true);
            case TYPE_INT_DEC:
                return Integer.toString(data);
            case TYPE_INT_HEX:
                return String.format(Locale.ROOT, "0x%x", data);
            case TYPE_INT_BOOLEAN:
                return data != 0 ? "true" : "false";
            case TYPE_INT_COLOR_ARGB8:
                return String.format(Locale.ROOT, "#%08x", data);
            case TYPE_INT_COLOR_RGB8:
                return String.format(Locale.ROOT, "#%06x", data & 0x00FFFFFF);
            case TYPE_INT_COLOR_ARGB4:
                return String.format(Locale.ROOT, "#%04x", data & 0xFFFF);
            case TYPE_INT_COLOR_RGB4:
                return String.format(Locale.ROOT, "#%03x", data & 0x0FFF);
            default:
                String raw = getString(strings, rawValIdx);
                if (raw != null && !raw.isEmpty()) return raw;
                return String.format(Locale.ROOT, "0x%x", data);
        }
    }

    private static String formatComplex(int data, boolean fraction) {
        int unitIdx = data & 0x0F;
        int radixIdx = (data >> 4) & 0x03;
        int mantissa = data >> 8;
        float value = mantissa * RADIX_MULTS[radixIdx];
        if (fraction) {
            String unit = unitIdx < FRACTION_UNITS.length ? FRACTION_UNITS[unitIdx] : "%";
            return trimFloat(value * 100.0f) + unit;
        }
        String unit = unitIdx < DIMENSION_UNITS.length ? DIMENSION_UNITS[unitIdx] : "px";
        return trimFloat(value) + unit;
    }

    private static String trimFloat(float v) {
        if (v == (long) v) {
            return Long.toString((long) v);
        }
        return Float.toString(v);
    }

    private static String getString(String[] pool, int index) {
        if (pool == null || index < 0 || index >= pool.length) return null;
        return pool[index];
    }

    private static String lookupPrefix(Deque<NsRecord> nsStack, String uri) {
        if (uri == null || uri.isEmpty()) return "";
        for (NsRecord rec : nsStack) {
            if (uri.equals(rec.uri)) {
                return rec.prefix;
            }
        }
        return "";
    }

    private static void removeNamespace(Deque<NsRecord> nsStack, String uri) {
        if (nsStack.isEmpty()) return;
        if (uri == null) {
            nsStack.pop();
            return;
        }
        for (var it = nsStack.iterator(); it.hasNext(); ) {
            if (uri.equals(it.next().uri)) {
                it.remove();
                return;
            }
        }
        nsStack.pop();
    }

    private static void appendIndent(StringBuilder sb, int depth) {
        for (int i = 0; i < depth; i++) {
            sb.append("    ");
        }
    }

    private static String escapeXmlAttr(String s) {
        if (s == null || s.isEmpty()) return "";
        StringBuilder out = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '&': out.append("&amp;"); break;
                case '<': out.append("&lt;"); break;
                case '>': out.append("&gt;"); break;
                case '"': out.append("&quot;"); break;
                case '\n': out.append("&#10;"); break;
                case '\r': out.append("&#13;"); break;
                case '\t': out.append("&#9;"); break;
                default:
                    if (c >= 0x20 || c == 0x09) out.append(c);
                    break;
            }
        }
        return out.toString();
    }

    private static String escapeXmlText(String s) {
        if (s == null || s.isEmpty()) return "";
        StringBuilder out = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '&': out.append("&amp;"); break;
                case '<': out.append("&lt;"); break;
                case '>': out.append("&gt;"); break;
                default:
                    if (c >= 0x20 || c == '\n' || c == '\r' || c == '\t') out.append(c);
                    break;
            }
        }
        return out.toString();
    }

    private static int u16(ByteBuffer buf, int offset) {
        return buf.getShort(offset) & 0xFFFF;
    }

    /**
     * 懒加载系统 android.R.attr 资源 ID 映射表：
     * 优先内置核心 Manifest / Layout 高频属性（确保纯主机 JVM 环境也 100% 可用），
     * 在 Android 运行时再通过反射补充 android.R.attr 全部系统属性定义。
     */
    private static Map<Integer, String> systemAttrMap() {
        Map<Integer, String> local = cachedAttrNames;
        if (local != null) return local;
        Map<Integer, String> map = new HashMap<>(512);
        // 内置高频系统属性静态表（即使无 Android 运行时也能完整反编译混淆过的 Manifest）
        map.put(0x01010000, "theme");
        map.put(0x01010001, "label");
        map.put(0x01010002, "icon");
        map.put(0x01010003, "name");
        map.put(0x01010006, "permission");
        map.put(0x01010007, "readPermission");
        map.put(0x01010008, "writePermission");
        map.put(0x01010009, "protectionLevel");
        map.put(0x0101000a, "permissionGroup");
        map.put(0x0101000b, "sharedUserId");
        map.put(0x0101000c, "hasCode");
        map.put(0x0101000d, "persistent");
        map.put(0x0101000e, "enabled");
        map.put(0x0101000f, "debuggable");
        map.put(0x01010010, "exported");
        map.put(0x01010011, "process");
        map.put(0x01010012, "taskAffinity");
        map.put(0x01010013, "multiprocess");
        map.put(0x01010018, "authorities");
        map.put(0x01010019, "syncable");
        map.put(0x0101001a, "initOrder");
        map.put(0x0101001b, "grantUriPermissions");
        map.put(0x0101001c, "priority");
        map.put(0x0101001d, "launchMode");
        map.put(0x0101001e, "screenOrientation");
        map.put(0x0101001f, "configChanges");
        map.put(0x01010020, "description");
        map.put(0x01010022, "targetPackage");
        map.put(0x01010024, "value");
        map.put(0x01010025, "resource");
        map.put(0x01010026, "mimeType");
        map.put(0x01010027, "scheme");
        map.put(0x01010028, "host");
        map.put(0x01010029, "port");
        map.put(0x0101002a, "path");
        map.put(0x0101002b, "pathPrefix");
        map.put(0x0101002c, "pathPattern");
        map.put(0x010100d0, "id");
        map.put(0x010100f4, "layout_width");
        map.put(0x010100f5, "layout_height");
        map.put(0x01010202, "targetActivity");
        map.put(0x0101020c, "minSdkVersion");
        map.put(0x0101021b, "versionCode");
        map.put(0x0101021c, "versionName");
        map.put(0x0101022b, "windowSoftInputMode");
        map.put(0x01010270, "targetSdkVersion");
        map.put(0x01010271, "maxSdkVersion");
        map.put(0x01010280, "allowBackup");
        map.put(0x01010281, "killAfterRestore");
        map.put(0x0101028e, "required");
        map.put(0x010102b7, "installLocation");
        map.put(0x010102d3, "hardwareAccelerated");
        map.put(0x0101035a, "largeHeap");
        map.put(0x010103af, "supportsRtl");
        map.put(0x010104e0, "extractNativeLibs");
        map.put(0x010104ec, "usesCleartextTraffic");
        map.put(0x0101052c, "roundIcon");
        map.put(0x01010572, "compileSdkVersion");
        map.put(0x01010573, "compileSdkVersionCodename");
        map.put(0x01010599, "foregroundServiceType");
        map.put(0x01010603, "requestLegacyExternalStorage");

        try {
            Class<?> rAttr = Class.forName("android.R$attr");
            for (Field f : rAttr.getFields()) {
                if (f.getType() == int.class) {
                    int id = f.getInt(null);
                    if (id != 0) {
                        map.putIfAbsent(id, f.getName());
                    }
                }
            }
        } catch (Throwable ignored) {
            // 主机单测环境可能无完整 android.R$attr，已由上方核心静态表兜底
        }
        cachedAttrNames = map;
        return map;
    }

    private static final class NsRecord {
        final String prefix;
        final String uri;

        NsRecord(String prefix, String uri) {
            this.prefix = prefix;
            this.uri = uri;
        }
    }
}
