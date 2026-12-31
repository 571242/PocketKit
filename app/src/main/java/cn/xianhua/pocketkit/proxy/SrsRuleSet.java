package cn.xianhua.pocketkit.proxy;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.zip.InflaterInputStream;

/**
 * 纯 Java sing-box 二进制规则集（{@code .srs}，支持格式版本 1~3 及向后兼容至 5）解析器与匹配器。
 *
 * <p>零 Android / libbox 依赖，可在桌面 JVM 中脱离真机运行 {@code tools/proxy-selftest}。
 * 对应 sing-box {@code common/srs} 与 {@code sing/common/domain} 的精确二进制布局：
 * 3 字节魔数 {@code SRS} + 1 字节版本 + zlib 压缩的无头规则数组（{@code DefaultRule} / {@code LogicalRule}）。
 */
public final class SrsRuleSet {
    /** 单个压缩 .srs 文件体积上限（12 MiB）。 */
    public static final int MAX_COMPRESSED_BYTES = 12 * 1024 * 1024;
    /** 单文件解压后体积上限（32 MiB），防止恶意 zlib 压缩炸弹耗尽内存。 */
    public static final int MAX_DECOMPRESSED_BYTES = 32 * 1024 * 1024;
    /** 单文件条目总数保护上限。 */
    public static final int MAX_ENTRIES = 300_000;
    /** 支持的最高 .srs 规则集二进制版本（重点支持 v1/v2/v3，兼容读取 v4/v5 已知条目）。 */
    public static final int MAX_SUPPORTED_VERSION = 5;
    private static final int MAX_LOGICAL_DEPTH = 100;
    private static final int MAX_RULES = 10_000;

    private static final int RULE_TYPE_DEFAULT = 0;
    private static final int RULE_TYPE_LOGICAL = 1;
    private static final int LOGICAL_AND = 0;
    private static final int LOGICAL_OR = 1;

    private static final int ITEM_QUERY_TYPE = 0;
    private static final int ITEM_NETWORK = 1;
    private static final int ITEM_DOMAIN = 2;
    private static final int ITEM_DOMAIN_KEYWORD = 3;
    private static final int ITEM_DOMAIN_REGEX = 4;
    private static final int ITEM_SOURCE_IP_CIDR = 5;
    private static final int ITEM_IP_CIDR = 6;
    private static final int ITEM_SOURCE_PORT = 7;
    private static final int ITEM_SOURCE_PORT_RANGE = 8;
    private static final int ITEM_PORT = 9;
    private static final int ITEM_PORT_RANGE = 10;
    private static final int ITEM_PROCESS_NAME = 11;
    private static final int ITEM_PROCESS_PATH = 12;
    private static final int ITEM_PACKAGE_NAME = 13;
    private static final int ITEM_WIFI_SSID = 14;
    private static final int ITEM_WIFI_BSSID = 15;
    private static final int ITEM_ADGUARD_DOMAIN = 16;
    private static final int ITEM_PROCESS_PATH_REGEX = 17;
    private static final int ITEM_NETWORK_TYPE = 18;
    private static final int ITEM_NETWORK_IS_EXPENSIVE = 19;
    private static final int ITEM_NETWORK_IS_CONSTRAINED = 20;
    private static final int ITEM_NETWORK_INTERFACE_ADDRESS = 21;
    private static final int ITEM_DEFAULT_INTERFACE_ADDRESS = 22;
    private static final int ITEM_PACKAGE_NAME_REGEX = 23;
    private static final int ITEM_FINAL = 0xFF;

    private static final AtomicLong PARSE_COUNT = new AtomicLong();

    private final int version;
    private final List<HeadlessRule> rules;
    private final int entryCount;
    private final boolean hasDomainRules;
    private final boolean hasIpRules;

    private SrsRuleSet(int version, List<HeadlessRule> rules, int entryCount,
                       boolean hasDomainRules, boolean hasIpRules) {
        this.version = version;
        this.rules = Collections.unmodifiableList(rules);
        this.entryCount = entryCount;
        this.hasDomainRules = hasDomainRules;
        this.hasIpRules = hasIpRules;
    }

    /** 从磁盘文件读取并解析 .srs 规则集。 */
    public static SrsRuleSet parseFile(File file) throws IOException {
        if (file == null || !file.isFile()) {
            throw new IOException("规则集文件不存在");
        }
        long length = file.length();
        if (length < 4 || length > MAX_COMPRESSED_BYTES) {
            throw new IOException("规则集文件体积不合法: " + length);
        }
        return parse(Files.readAllBytes(file.toPath()));
    }

    /** 从内存字节数组解析 .srs 规则集并验证完整结构。 */
    public static SrsRuleSet parse(byte[] data) throws IOException {
        PARSE_COUNT.incrementAndGet();
        if (data == null || data.length < 4) {
            throw new IOException("规则集数据过短");
        }
        if (data.length > MAX_COMPRESSED_BYTES) {
            throw new IOException("规则集体积超过上限");
        }
        if (data[0] != 'S' || data[1] != 'R' || data[2] != 'S') {
            throw new IOException("不是合法的 sing-box .srs 文件");
        }
        int version = data[3] & 0xFF;
        if (version < 1 || version > MAX_SUPPORTED_VERSION) {
            throw new IOException("不支持的 .srs 版本: " + version);
        }

        byte[] decompressed = decompressBounded(data, 4, data.length - 4);
        ByteReader reader = new ByteReader(decompressed);
        long rawRuleCount = reader.readUvarint();
        if (rawRuleCount < 0 || rawRuleCount > MAX_RULES) {
            throw new IOException("规则数超出上限: " + rawRuleCount);
        }
        int ruleCount = (int) rawRuleCount;
        List<HeadlessRule> rules = new ArrayList<>(ruleCount);
        int[] budget = {MAX_ENTRIES};
        int totalEntries = 0;
        boolean domainRules = false;
        boolean ipRules = false;
        for (int i = 0; i < ruleCount; i++) {
            HeadlessRule rule = readRule(reader, 0, budget);
            rules.add(rule);
            totalEntries += rule.entryCount();
            domainRules |= rule.hasDomainConditions();
            ipRules |= rule.hasIpConditions();
        }
        if (reader.remaining() != 0) {
            throw new IOException("规则集尾部存在未解析数据: " + reader.remaining() + " 字节");
        }
        return new SrsRuleSet(version, rules, totalEntries, domainRules, ipRules);
    }

    public int version() {
        return version;
    }

    static long parseInvocationCount() {
        return PARSE_COUNT.get();
    }

    static void resetParseInvocationCount() {
        PARSE_COUNT.set(0L);
    }

    public int ruleCount() {
        return rules.size();
    }

    /** 规则总条目数（与上游清单口径一致：domain/suffix + keyword + regex + adguard + ip_ranges）。 */
    public int entryCount() {
        return entryCount;
    }

    public boolean isEmpty() {
        return rules.isEmpty() || entryCount == 0;
    }

    public boolean containsDomainRules() {
        return hasDomainRules;
    }

    public boolean containsIpRules() {
        return hasIpRules;
    }

    /** 仅评估域名规则（跳过纯 IP 规则，避免未解析 IP 时误判为不命中或受 invert 影响）。 */
    public boolean matchesDomain(String host) {
        if (!hasDomainRules || host == null || host.isEmpty()) return false;
        String normalized = host.toLowerCase(Locale.ROOT);
        for (HeadlessRule rule : rules) {
            if (rule.matchesDomainOnly(normalized)) return true;
        }
        return false;
    }

    /** 仅评估目标 IP 规则（跳过纯域名规则）。 */
    public boolean matchesIp(byte[] ipBytes) {
        if (!hasIpRules || ipBytes == null || (ipBytes.length != 4 && ipBytes.length != 16)) return false;
        for (HeadlessRule rule : rules) {
            if (rule.matchesIpOnly(ipBytes)) return true;
        }
        return false;
    }

    /** 返回域名命中的可读类型标签（"域名规则" / "域名关键字" / "域名正则" / "AdGuard 规则"），未命中返回 null。 */
    public String explainDomainMatch(String host) {
        if (!hasDomainRules || host == null || host.isEmpty()) return null;
        String normalized = host.toLowerCase(Locale.ROOT);
        for (HeadlessRule rule : rules) {
            String reason = rule.explainDomainMatch(normalized);
            if (reason != null) return reason;
        }
        return null;
    }

    /** 返回目标 IP 命中的可读区间（如 "1.1.8.0 - 1.1.8.255" 或 "取反规则"），未命中返回 null。 */
    public String explainIpMatch(byte[] ipBytes) {
        if (!hasIpRules || ipBytes == null || (ipBytes.length != 4 && ipBytes.length != 16)) return null;
        for (HeadlessRule rule : rules) {
            String reason = rule.explainIpMatch(ipBytes);
            if (reason != null) return reason;
        }
        return null;
    }

    // ---------------------------------------------------------------- 解压与读取

    private static byte[] decompressBounded(byte[] data, int offset, int length) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(length * 3, 65536));
        try (InflaterInputStream in = new InflaterInputStream(new ByteArrayInputStream(data, offset, length))) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) != -1) {
                if (out.size() + n > MAX_DECOMPRESSED_BYTES) {
                    throw new IOException("规则集解压体积超过上限");
                }
                out.write(buf, 0, n);
            }
        } catch (IOException error) {
            throw error;
        } catch (Exception error) {
            throw new IOException("规则集 zlib 解压失败", error);
        }
        return out.toByteArray();
    }

    private static HeadlessRule readRule(ByteReader reader, int depth, int[] budget) throws IOException {
        if (depth > MAX_LOGICAL_DEPTH) {
            throw new IOException("逻辑规则嵌套过深");
        }
        int ruleType = reader.readByte();
        if (ruleType == RULE_TYPE_DEFAULT) {
            return readDefaultRule(reader, budget);
        }
        if (ruleType == RULE_TYPE_LOGICAL) {
            return readLogicalRule(reader, depth, budget);
        }
        throw new IOException("未知规则类型: " + ruleType);
    }

    private static DefaultRule readDefaultRule(ByteReader reader, int[] budget) throws IOException {
        SuccinctSet domainMatcher = null;
        SuccinctSet adGuardMatcher = null;
        List<String> keywords = null;
        List<Pattern> regexes = null;
        IpRangeSet ipSet = null;
        boolean hasOtherItems = false;

        while (true) {
            int itemType = reader.readByte();
            switch (itemType) {
                case ITEM_FINAL: {
                    boolean invert = reader.readByte() != 0;
                    return new DefaultRule(domainMatcher, adGuardMatcher, keywords, regexes, ipSet, hasOtherItems, invert);
                }
                case ITEM_DOMAIN:
                    domainMatcher = SuccinctSet.read(reader);
                    spend(budget, domainMatcher.entryCount());
                    break;
                case ITEM_ADGUARD_DOMAIN:
                    adGuardMatcher = SuccinctSet.read(reader);
                    spend(budget, adGuardMatcher.entryCount());
                    break;
                case ITEM_DOMAIN_KEYWORD: {
                    List<String> list = readStringSlice(reader, budget);
                    keywords = new ArrayList<>(list.size());
                    for (String kw : list) {
                        if (!kw.isEmpty()) keywords.add(kw.toLowerCase(Locale.ROOT));
                    }
                    break;
                }
                case ITEM_DOMAIN_REGEX: {
                    List<String> list = readStringSlice(reader, budget);
                    regexes = new ArrayList<>(list.size());
                    for (String rx : list) {
                        try {
                            regexes.add(Pattern.compile(rx));
                        } catch (PatternSyntaxException error) {
                            throw new IOException("规则含无效正则表达式: " + rx, error);
                        }
                    }
                    break;
                }
                case ITEM_IP_CIDR:
                    ipSet = IpRangeSet.read(reader, budget);
                    break;
                case ITEM_SOURCE_IP_CIDR:
                    // 仅消耗字节校验结构合法性（分流模拟器以目标地址为准）
                    IpRangeSet.skip(reader, budget);
                    hasOtherItems = true;
                    break;
                case ITEM_QUERY_TYPE:
                case ITEM_SOURCE_PORT:
                case ITEM_PORT:
                    skipUint16Slice(reader);
                    hasOtherItems = true;
                    break;
                case ITEM_NETWORK:
                case ITEM_SOURCE_PORT_RANGE:
                case ITEM_PORT_RANGE:
                case ITEM_PROCESS_NAME:
                case ITEM_PROCESS_PATH:
                case ITEM_PROCESS_PATH_REGEX:
                case ITEM_PACKAGE_NAME:
                case ITEM_PACKAGE_NAME_REGEX:
                case ITEM_WIFI_SSID:
                case ITEM_WIFI_BSSID:
                    skipStringSlice(reader);
                    hasOtherItems = true;
                    break;
                case ITEM_NETWORK_TYPE:
                    skipByteSlice(reader);
                    hasOtherItems = true;
                    break;
                case ITEM_NETWORK_IS_EXPENSIVE:
                case ITEM_NETWORK_IS_CONSTRAINED:
                    hasOtherItems = true;
                    break;
                case ITEM_NETWORK_INTERFACE_ADDRESS: {
                    long mapSize = reader.readUvarint();
                    for (long i = 0; i < mapSize; i++) {
                        reader.readByte();
                        skipPrefixSlice(reader);
                    }
                    hasOtherItems = true;
                    break;
                }
                case ITEM_DEFAULT_INTERFACE_ADDRESS:
                    skipPrefixSlice(reader);
                    hasOtherItems = true;
                    break;
                default:
                    throw new IOException("未知的规则项类型: " + itemType);
            }
        }
    }

    private static LogicalRule readLogicalRule(ByteReader reader, int depth, int[] budget) throws IOException {
        int mode = reader.readByte();
        if (mode != LOGICAL_AND && mode != LOGICAL_OR) {
            throw new IOException("未知逻辑模式: " + mode);
        }
        long count = reader.readUvarint();
        if (count < 0 || count > MAX_RULES) {
            throw new IOException("逻辑子规则数异常: " + count);
        }
        List<HeadlessRule> subRules = new ArrayList<>((int) count);
        for (long i = 0; i < count; i++) {
            subRules.add(readRule(reader, depth + 1, budget));
        }
        boolean invert = reader.readByte() != 0;
        return new LogicalRule(mode == LOGICAL_AND, subRules, invert);
    }

    private static List<String> readStringSlice(ByteReader reader, int[] budget) throws IOException {
        long rawCount = reader.readUvarint();
        if (rawCount < 0 || rawCount > MAX_ENTRIES) {
            throw new IOException("字符串条目数量超出上限");
        }
        int count = (int) rawCount;
        spend(budget, count);
        List<String> list = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            long len = reader.readUvarint();
            if (len < 0 || len > 65536) {
                throw new IOException("字符串长度异常: " + len);
            }
            byte[] bytes = reader.readBytes((int) len);
            list.add(new String(bytes, StandardCharsets.UTF_8));
        }
        return list;
    }

    private static void skipStringSlice(ByteReader reader) throws IOException {
        long count = reader.readUvarint();
        if (count < 0 || count > MAX_ENTRIES) throw new IOException("跳过列表长度异常");
        for (long i = 0; i < count; i++) {
            long len = reader.readUvarint();
            if (len < 0 || len > 65536) throw new IOException("跳过字符串长度异常");
            reader.skip((int) len);
        }
    }

    private static void skipUint16Slice(ByteReader reader) throws IOException {
        long count = reader.readUvarint();
        if (count < 0 || count > MAX_ENTRIES) throw new IOException("uint16 切片长度异常");
        reader.skipChecked(count * 2L);
    }

    private static void skipByteSlice(ByteReader reader) throws IOException {
        long count = reader.readUvarint();
        if (count < 0 || count > MAX_ENTRIES) throw new IOException("byte 切片长度异常");
        reader.skipChecked(count);
    }

    private static void skipPrefixSlice(ByteReader reader) throws IOException {
        long count = reader.readUvarint();
        if (count < 0 || count > MAX_ENTRIES) throw new IOException("前缀切片长度异常");
        for (long i = 0; i < count; i++) {
            long addrLen = reader.readUvarint();
            if (addrLen != 4 && addrLen != 16) throw new IOException("前缀 IP 长度异常: " + addrLen);
            reader.skip((int) addrLen);
            reader.readUvarint(); // prefix bits
        }
    }

    private static void spend(int[] budget, int count) throws IOException {
        budget[0] -= count;
        if (budget[0] < 0) {
            throw new IOException("规则总条目数超过 " + MAX_ENTRIES + " 上限");
        }
    }

    // ---------------------------------------------------------------- 规则节点模型

    private interface HeadlessRule {
        int entryCount();
        boolean hasDomainConditions();
        boolean hasIpConditions();
        boolean matchesDomainOnly(String host);
        boolean matchesIpOnly(byte[] ip);
        String explainDomainMatch(String host);
        String explainIpMatch(byte[] ip);
    }

    private static final class DefaultRule implements HeadlessRule {
        final SuccinctSet domainMatcher;
        final SuccinctSet adGuardMatcher;
        final List<String> keywords;
        final List<Pattern> regexes;
        final IpRangeSet ipSet;
        final boolean hasOtherItems;
        final boolean invert;

        DefaultRule(SuccinctSet domainMatcher, SuccinctSet adGuardMatcher,
                    List<String> keywords, List<Pattern> regexes,
                    IpRangeSet ipSet, boolean hasOtherItems, boolean invert) {
            this.domainMatcher = domainMatcher;
            this.adGuardMatcher = adGuardMatcher;
            this.keywords = keywords;
            this.regexes = regexes;
            this.ipSet = ipSet;
            this.hasOtherItems = hasOtherItems;
            this.invert = invert;
        }

        @Override
        public int entryCount() {
            int n = 0;
            if (domainMatcher != null) n += domainMatcher.entryCount();
            if (adGuardMatcher != null) n += adGuardMatcher.entryCount();
            if (keywords != null) n += keywords.size();
            if (regexes != null) n += regexes.size();
            if (ipSet != null) n += ipSet.rangeCount();
            return n;
        }

        @Override
        public boolean hasDomainConditions() {
            return domainMatcher != null || adGuardMatcher != null
                    || (keywords != null && !keywords.isEmpty())
                    || (regexes != null && !regexes.isEmpty());
        }

        @Override
        public boolean hasIpConditions() {
            return ipSet != null && ipSet.rangeCount() > 0;
        }

        @Override
        public boolean matchesDomainOnly(String host) {
            return explainDomainMatch(host) != null;
        }

        @Override
        public String explainDomainMatch(String host) {
            if (!hasDomainConditions() || hasIpConditions() || hasOtherItems) return null;
            String hit = null;
            if (domainMatcher != null && domainMatcher.matchDomain(host)) {
                hit = "域名/后缀规则";
            } else if (adGuardMatcher != null && adGuardMatcher.matchAdGuard(host)) {
                hit = "AdGuard 域名规则";
            } else if (keywords != null) {
                for (String kw : keywords) {
                    if (host.contains(kw)) {
                        hit = "域名关键字 " + kw;
                        break;
                    }
                }
            }
            if (hit == null && regexes != null) {
                for (Pattern p : regexes) {
                    if (p.matcher(host).find()) {
                        hit = "域名正则 " + p.pattern();
                        break;
                    }
                }
            }
            if (!invert) return hit;
            return hit == null ? "域名取反规则（invert）" : null;
        }

        @Override
        public boolean matchesIpOnly(byte[] ip) {
            return explainIpMatch(ip) != null;
        }

        @Override
        public String explainIpMatch(byte[] ip) {
            if (!hasIpConditions() || hasDomainConditions() || hasOtherItems) return null;
            String hit = ipSet.findRange(ip);
            if (!invert) return hit;
            return hit == null ? "IP 取反规则（invert）" : null;
        }
    }

    private static final class LogicalRule implements HeadlessRule {
        final boolean andMode;
        final List<HeadlessRule> subRules;
        final boolean invert;

        LogicalRule(boolean andMode, List<HeadlessRule> subRules, boolean invert) {
            this.andMode = andMode;
            this.subRules = subRules;
            this.invert = invert;
        }

        @Override
        public int entryCount() {
            int n = 0;
            for (HeadlessRule r : subRules) n += r.entryCount();
            return n;
        }

        @Override
        public boolean hasDomainConditions() {
            for (HeadlessRule r : subRules) if (r.hasDomainConditions()) return true;
            return false;
        }

        @Override
        public boolean hasIpConditions() {
            for (HeadlessRule r : subRules) if (r.hasIpConditions()) return true;
            return false;
        }

        @Override
        public boolean matchesDomainOnly(String host) {
            if (!hasDomainConditions() || subRules.isEmpty()) return false;
            boolean result = andMode;
            for (HeadlessRule sub : subRules) {
                if (!sub.hasDomainConditions() || sub.hasIpConditions()) {
                    if (andMode) return false;
                    continue;
                }
                boolean m = sub.matchesDomainOnly(host);
                if (andMode && !m) { result = false; break; }
                if (!andMode && m) { result = true; break; }
            }
            return invert ? !result : result;
        }

        @Override
        public boolean matchesIpOnly(byte[] ip) {
            if (!hasIpConditions() || subRules.isEmpty()) return false;
            boolean result = andMode;
            for (HeadlessRule sub : subRules) {
                if (!sub.hasIpConditions() || sub.hasDomainConditions()) {
                    if (andMode) return false;
                    continue;
                }
                boolean m = sub.matchesIpOnly(ip);
                if (andMode && !m) { result = false; break; }
                if (!andMode && m) { result = true; break; }
            }
            return invert ? !result : result;
        }

        @Override
        public String explainDomainMatch(String host) {
            return matchesDomainOnly(host) ? (invert ? "逻辑取反域名规则" : "逻辑组合域名规则") : null;
        }

        @Override
        public String explainIpMatch(byte[] ip) {
            return matchesIpOnly(ip) ? (invert ? "逻辑取反 IP 规则" : "逻辑组合 IP 规则") : null;
        }
    }

    // ---------------------------------------------------------------- succinctSet LOUDS Trie

    /**
     * 对应 {@code github.com/sagernet/sing/common/domain} 的紧凑 LOUDS 前缀树索引。
     * 无需展开为数以十万计的 String 对象即可完成精确域名、纯子域（\r）与含根后缀（\n）匹配。
     */
    private static final class SuccinctSet {
        private static final int PREFIX_LABEL = '\r';
        private static final int ROOT_LABEL = '\n';
        private static final int ADGUARD_ANY = '*';
        private static final int ADGUARD_SUFFIX = '\b';
        private static final int MAX_ADGUARD_DEPTH = 100;

        private final long[] leaves;
        private final long[] labelBitmap;
        private final byte[] labels;
        private final int[] ranks;
        private final int[] selects;
        private final int entries;

        private SuccinctSet(long[] leaves, long[] labelBitmap, byte[] labels) {
            this.leaves = leaves;
            this.labelBitmap = labelBitmap;
            this.labels = labels;

            this.ranks = new int[labelBitmap.length + 1];
            int totalOnes = 0;
            for (int i = 0; i < labelBitmap.length; i++) {
                this.ranks[i] = totalOnes;
                totalOnes += Long.bitCount(labelBitmap[i]);
            }
            this.ranks[labelBitmap.length] = totalOnes;

            this.selects = new int[(totalOnes + 31) >> 5];
            int ith = -1;
            int totalBits = labelBitmap.length << 6;
            for (int i = 0; i < totalBits; i++) {
                if (((labelBitmap[i >>> 6] >>> (i & 63)) & 1L) != 0) {
                    ith++;
                    if ((ith & 31) == 0) {
                        this.selects[ith >>> 5] = i;
                    }
                }
            }

            int leafCount = 0;
            for (long w : leaves) {
                leafCount += Long.bitCount(w);
            }
            this.entries = leafCount;
        }

        static SuccinctSet read(ByteReader reader) throws IOException {
            reader.readByte(); // succinctSet version byte
            long[] leaves = reader.readUint64Slice();
            long[] labelBitmap = reader.readUint64Slice();
            byte[] labels = reader.readByteSlice();

            int onesCount = 0;
            int lastOneIndex = -1;
            for (int wi = 0; wi < labelBitmap.length; wi++) {
                long word = labelBitmap[wi];
                onesCount += Long.bitCount(word);
                if (word != 0) {
                    lastOneIndex = (wi << 6) | (63 - Long.numberOfLeadingZeros(word));
                }
            }
            int zerosCount = lastOneIndex + 1 - onesCount;
            if (onesCount != zerosCount + 1 || labels.length != zerosCount) {
                throw new IOException("域名 succinctSet 结构损坏");
            }
            int leavesWordCount = (onesCount + 63) >> 6;
            if (leaves.length < leavesWordCount) {
                leaves = Arrays.copyOf(leaves, leavesWordCount);
            }
            return new SuccinctSet(leaves, labelBitmap, labels);
        }

        int entryCount() {
            return entries;
        }

        /** 原地检索普通 domain / domain_suffix 集合。 */
        boolean matchDomain(String domain) {
            byte[] key = reverseUtf8Bytes(domain);
            int nodeId = 0;
            int bmIdx = 0;
            for (int i = 0; i < key.length; i++) {
                int currentChar = key[i] & 0xFF;
                for (; ; bmIdx++) {
                    if (getBit(labelBitmap, bmIdx) != 0) {
                        return false;
                    }
                    int nextLabel = labels[bmIdx - nodeId] & 0xFF;
                    if (nextLabel == PREFIX_LABEL) {
                        return true;
                    }
                    if (nextLabel == ROOT_LABEL) {
                        int nextNodeId = countZeros(bmIdx + 1);
                        if (currentChar == '.' && getBit(leaves, nextNodeId) != 0) {
                            return true;
                        }
                    }
                    if (nextLabel == currentChar) {
                        break;
                    }
                }
                nodeId = countZeros(bmIdx + 1);
                bmIdx = selectIthOne(nodeId - 1) + 1;
            }
            if (getBit(leaves, nodeId) != 0) {
                return true;
            }
            for (; ; bmIdx++) {
                if (getBit(labelBitmap, bmIdx) != 0) {
                    return false;
                }
                int nextLabel = labels[bmIdx - nodeId] & 0xFF;
                if (nextLabel == PREFIX_LABEL || nextLabel == ROOT_LABEL) {
                    return true;
                }
            }
        }

        /** 兼容检索 AdGuard 域名规则集合（itemType=16）。 */
        boolean matchAdGuard(String domain) {
            byte[] rev = reverseUtf8Bytes(domain);
            if (matchAdGuardAt(rev, 0, rev.length, 0, 0, 0)) {
                return true;
            }
            int start = 0;
            while (start <= rev.length) {
                byte[] withSuffix = new byte[1 + (rev.length - start)];
                withSuffix[0] = (byte) ADGUARD_SUFFIX;
                System.arraycopy(rev, start, withSuffix, 1, rev.length - start);
                if (matchAdGuardAt(withSuffix, 0, withSuffix.length, 0, 0, 0)) {
                    return true;
                }
                int dot = -1;
                for (int i = start; i < rev.length; i++) {
                    if (rev[i] == '.') { dot = i; break; }
                }
                if (dot < 0) return false;
                start = dot + 1;
            }
            return false;
        }

        private boolean matchAdGuardAt(byte[] key, int off, int end, int nodeId, int bmIdx, int depth) {
            if (depth > MAX_ADGUARD_DEPTH) return false;
            for (int i = off; i < end; i++) {
                int currentChar = key[i] & 0xFF;
                for (; ; bmIdx++) {
                    if (getBit(labelBitmap, bmIdx) != 0) return false;
                    int nextLabel = labels[bmIdx - nodeId] & 0xFF;
                    if (nextLabel == PREFIX_LABEL) return true;
                    if (nextLabel == ROOT_LABEL) {
                        int nextNodeId = countZeros(bmIdx + 1);
                        if (currentChar == '.' && getBit(leaves, nextNodeId) != 0) return true;
                    }
                    if (nextLabel == currentChar) break;
                    if (nextLabel == ADGUARD_ANY || nextLabel == ADGUARD_SUFFIX) {
                        int nextNodeId = countZeros(bmIdx + 1);
                        int nextBmIdx = selectIthOne(nextNodeId - 1) + 1;
                        for (int j = i; j <= end; j++) {
                            if (matchAdGuardAt(key, j, end, nextNodeId, nextBmIdx, depth + 1)) {
                                return true;
                            }
                        }
                    }
                }
                nodeId = countZeros(bmIdx + 1);
                bmIdx = selectIthOne(nodeId - 1) + 1;
            }
            if (getBit(leaves, nodeId) != 0) return true;
            for (; ; bmIdx++) {
                if (getBit(labelBitmap, bmIdx) != 0) return false;
                int nextLabel = labels[bmIdx - nodeId] & 0xFF;
                if (nextLabel == PREFIX_LABEL || nextLabel == ROOT_LABEL || nextLabel == ADGUARD_SUFFIX) {
                    return true;
                }
                if (nextLabel == ADGUARD_ANY) {
                    int nextNodeId = countZeros(bmIdx + 1);
                    int nextBmIdx = selectIthOne(nextNodeId - 1) + 1;
                    return matchAdGuardAt(key, end, end, nextNodeId, nextBmIdx, depth + 1);
                }
            }
        }

        private int countZeros(int idx) {
            int wi = idx >>> 6;
            int j = idx & 63;
            long mask = j == 0 ? 0L : (-1L >>> (64 - j));
            int c1 = ranks[wi] + Long.bitCount(labelBitmap[wi] & mask);
            return idx - c1;
        }

        private int selectIthOne(int i) {
            int wi = selects[i >>> 5] >>> 6;
            while (ranks[wi + 1] <= i) wi++;
            long word = labelBitmap[wi];
            int rem = i - ranks[wi];
            for (int r = 0; r < rem; r++) {
                word &= (word - 1L);
            }
            return (wi << 6) + Long.numberOfTrailingZeros(word);
        }

        private static long getBit(long[] bm, int i) {
            int wi = i >>> 6;
            if (wi >= bm.length) return 0L;
            return bm[wi] & (1L << (i & 63));
        }

        /** 按 UTF-8 字符边界反转字符串为字节数组（等价于 sing/common/domain.reverseDomain）。 */
        private static byte[] reverseUtf8Bytes(String s) {
            byte[] raw = s.getBytes(StandardCharsets.UTF_8);
            byte[] out = new byte[raw.length];
            int i = 0;
            while (i < raw.length) {
                int b = raw[i] & 0xFF;
                int charLen;
                if (b < 0x80) charLen = 1;
                else if ((b & 0xE0) == 0xC0) charLen = 2;
                else if ((b & 0xF0) == 0xE0) charLen = 3;
                else charLen = 4;
                if (i + charLen > raw.length) charLen = raw.length - i;
                int dst = raw.length - i - charLen;
                System.arraycopy(raw, i, out, dst, charLen);
                i += charLen;
            }
            return out;
        }
    }

    // ---------------------------------------------------------------- 有序 IP 区间二分索引

    /**
     * 对应 {@code go4.org/netipx.IPSet} 序列化格式的紧凑有序闭合 IP 区间索引。
     * IPv4 使用无符号 {@code int[]}、IPv6 使用扁平 {@code byte[]}，均在 $O(\log N)$ 内完成零分配查询。
     */
    private static final class IpRangeSet {
        private final int[] v4From;
        private final int[] v4To;
        private final byte[] v6From;
        private final byte[] v6To;
        private final int v6Count;

        private IpRangeSet(int[] v4From, int[] v4To, byte[] v6From, byte[] v6To, int v6Count) {
            this.v4From = v4From;
            this.v4To = v4To;
            this.v6From = v6From;
            this.v6To = v6To;
            this.v6Count = v6Count;
        }

        int rangeCount() {
            return v4From.length + v6Count;
        }

        static void skip(ByteReader reader, int[] budget) throws IOException {
            int ver = reader.readByte();
            if (ver != 1) throw new IOException("不支持的 IPSet 版本: " + ver);
            long rawCount = reader.readLongBE();
            if (rawCount < 0 || rawCount > MAX_ENTRIES) throw new IOException("IP 区间数异常: " + rawCount);
            spend(budget, (int) rawCount);
            for (long i = 0; i < rawCount; i++) {
                int fl = readAddrLen(reader);
                reader.skip(fl);
                int tl = readAddrLen(reader);
                reader.skip(tl);
            }
        }

        static IpRangeSet read(ByteReader reader, int[] budget) throws IOException {
            int ver = reader.readByte();
            if (ver != 1) throw new IOException("不支持的 IPSet 版本: " + ver);
            long rawCount = reader.readLongBE();
            if (rawCount < 0 || rawCount > MAX_ENTRIES) throw new IOException("IP 区间数异常: " + rawCount);
            int count = (int) rawCount;
            spend(budget, count);

            int[] tmpV4From = new int[Math.min(count, 4096)];
            int[] tmpV4To = new int[Math.min(count, 4096)];
            int v4Size = 0;
            byte[] tmpV6From = new byte[Math.min(count, 1024) * 16];
            byte[] tmpV6To = new byte[Math.min(count, 1024) * 16];
            int v6Size = 0;

            for (int i = 0; i < count; i++) {
                int fl = readAddrLen(reader);
                byte[] from = reader.readBytes(fl);
                int tl = readAddrLen(reader);
                byte[] to = reader.readBytes(tl);
                if (fl != tl) throw new IOException("IP 区间起止地址协议族不一致");
                if (fl == 4) {
                    if (v4Size == tmpV4From.length) {
                        tmpV4From = Arrays.copyOf(tmpV4From, tmpV4From.length * 2);
                        tmpV4To = Arrays.copyOf(tmpV4To, tmpV4To.length * 2);
                    }
                    int f = ipv4Int(from);
                    int t = ipv4Int(to);
                    if (Integer.compareUnsigned(f, t) > 0) throw new IOException("IPv4 区间起始大于结束");
                    tmpV4From[v4Size] = f;
                    tmpV4To[v4Size] = t;
                    v4Size++;
                } else {
                    if (v6Size * 16 >= tmpV6From.length) {
                        tmpV6From = Arrays.copyOf(tmpV6From, Math.max(16, tmpV6From.length * 2));
                        tmpV6To = Arrays.copyOf(tmpV6To, Math.max(16, tmpV6To.length * 2));
                    }
                    if (compareV6(from, 0, to, 0) > 0) throw new IOException("IPv6 区间起始大于结束");
                    System.arraycopy(from, 0, tmpV6From, v6Size * 16, 16);
                    System.arraycopy(to, 0, tmpV6To, v6Size * 16, 16);
                    v6Size++;
                }
            }
            return new IpRangeSet(
                    Arrays.copyOf(tmpV4From, v4Size),
                    Arrays.copyOf(tmpV4To, v4Size),
                    Arrays.copyOf(tmpV6From, v6Size * 16),
                    Arrays.copyOf(tmpV6To, v6Size * 16),
                    v6Size);
        }

        String findRange(byte[] ip) {
            if (ip.length == 4) {
                int target = ipv4Int(ip);
                int lo = 0, hi = v4From.length - 1;
                while (lo <= hi) {
                    int mid = (lo + hi) >>> 1;
                    int cmpFrom = Integer.compareUnsigned(target, v4From[mid]);
                    if (cmpFrom < 0) {
                        hi = mid - 1;
                    } else if (Integer.compareUnsigned(target, v4To[mid]) > 0) {
                        lo = mid + 1;
                    } else {
                        return formatV4Range(v4From[mid], v4To[mid]);
                    }
                }
                return null;
            }
            if (ip.length == 16) {
                // 检查 IPv4-mapped IPv6 (::ffff:a.b.c.d) 以便兼容双栈对照
                if (isV4Mapped(ip)) {
                    byte[] v4 = new byte[]{ip[12], ip[13], ip[14], ip[15]};
                    String mapped = findRange(v4);
                    if (mapped != null) return mapped;
                }
                int lo = 0, hi = v6Count - 1;
                while (lo <= hi) {
                    int mid = (lo + hi) >>> 1;
                    int off = mid * 16;
                    if (compareV6(ip, 0, v6From, off) < 0) {
                        hi = mid - 1;
                    } else if (compareV6(ip, 0, v6To, off) > 0) {
                        lo = mid + 1;
                    } else {
                        return formatV6Range(v6From, v6To, off);
                    }
                }
            }
            return null;
        }

        private static int readAddrLen(ByteReader reader) throws IOException {
            long len = reader.readUvarint();
            if (len != 4 && len != 16) throw new IOException("IP 地址字节长度非法: " + len);
            return (int) len;
        }

        private static int ipv4Int(byte[] b) {
            return ((b[0] & 0xFF) << 24) | ((b[1] & 0xFF) << 16) | ((b[2] & 0xFF) << 8) | (b[3] & 0xFF);
        }

        private static boolean isV4Mapped(byte[] b) {
            for (int i = 0; i < 10; i++) if (b[i] != 0) return false;
            return (b[10] & 0xFF) == 0xFF && (b[11] & 0xFF) == 0xFF;
        }

        private static int compareV6(byte[] a, int aOff, byte[] b, int bOff) {
            for (int i = 0; i < 16; i++) {
                int diff = (a[aOff + i] & 0xFF) - (b[bOff + i] & 0xFF);
                if (diff != 0) return diff;
            }
            return 0;
        }

        private static String formatV4(int v) {
            return ((v >>> 24) & 0xFF) + "." + ((v >>> 16) & 0xFF) + "."
                    + ((v >>> 8) & 0xFF) + "." + (v & 0xFF);
        }

        private static String formatV4Range(int from, int to) {
            String f = formatV4(from);
            if (from == to) return f + "/32";
            int diff = from ^ to;
            if (diff != 0 && Integer.bitCount(diff + 1) == 1 && (from & diff) == 0) {
                int prefix = Integer.numberOfLeadingZeros(diff);
                return f + "/" + prefix;
            }
            return f + " ~ " + formatV4(to);
        }

        private static String formatV6Range(byte[] fromArr, byte[] toArr, int off) {
            String f = formatV6Short(fromArr, off);
            if (compareV6(fromArr, off, toArr, off) == 0) return f + "/128";
            return f + " ~ " + formatV6Short(toArr, off);
        }

        private static String formatV6Short(byte[] arr, int off) {
            StringBuilder sb = new StringBuilder();
            for (int g = 0; g < 8; g++) {
                if (g > 0) sb.append(':');
                int word = ((arr[off + g * 2] & 0xFF) << 8) | (arr[off + g * 2 + 1] & 0xFF);
                sb.append(Integer.toHexString(word));
            }
            return sb.toString();
        }
    }

    // ---------------------------------------------------------------- 有界字节阅读器

    private static final class ByteReader {
        private final byte[] buf;
        private int pos;

        ByteReader(byte[] buf) {
            this.buf = buf;
        }

        int remaining() {
            return buf.length - pos;
        }

        int readByte() throws IOException {
            if (pos >= buf.length) throw new EOFException("规则集意外结束");
            return buf[pos++] & 0xFF;
        }

        long readUvarint() throws IOException {
            long x = 0L;
            int s = 0;
            for (int i = 0; i < 10; i++) {
                int b = readByte();
                if (b < 0x80) {
                    if (i == 9 && b > 1) throw new IOException("uvarint 溢出");
                    return x | ((long) b << s);
                }
                x |= (long) (b & 0x7F) << s;
                s += 7;
            }
            throw new IOException("uvarint 超过 64 位");
        }

        long readLongBE() throws IOException {
            if (pos + 8 > buf.length) throw new EOFException("读取 64 位整数意外结束");
            long v = 0L;
            for (int i = 0; i < 8; i++) {
                v = (v << 8) | (buf[pos++] & 0xFFL);
            }
            return v;
        }

        byte[] readBytes(int n) throws IOException {
            if (n < 0 || pos + n > buf.length) throw new EOFException("读取字节段越界");
            byte[] out = Arrays.copyOfRange(buf, pos, pos + n);
            pos += n;
            return out;
        }

        long[] readUint64Slice() throws IOException {
            long rawCount = readUvarint();
            if (rawCount < 0 || rawCount > (buf.length - pos) / 8L) {
                throw new IOException("uint64 切片长度越界: " + rawCount);
            }
            int count = (int) rawCount;
            long[] out = new long[count];
            for (int i = 0; i < count; i++) {
                out[i] = readLongBE();
            }
            return out;
        }

        byte[] readByteSlice() throws IOException {
            long rawLen = readUvarint();
            if (rawLen < 0 || rawLen > buf.length - pos) {
                throw new IOException("byte 切片长度越界: " + rawLen);
            }
            return readBytes((int) rawLen);
        }

        void skip(int n) throws IOException {
            if (n < 0 || pos + n > buf.length) throw new EOFException("跳过字节越界");
            pos += n;
        }

        void skipChecked(long n) throws IOException {
            if (n < 0 || n > buf.length - pos) throw new EOFException("跳过长字节段越界");
            pos += (int) n;
        }
    }
}
