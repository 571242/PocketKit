package cn.xianhua.pocketkit.device;

import cn.xianhua.pocketkit.core.MiniJson;
import cn.xianhua.pocketkit.core.ToolException;

import java.io.IOException;
import java.math.BigInteger;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 纯 Java 17 引擎：Wake-on-LAN 魔术包构造/发送、MAC 规范化、设备档案/历史 JSON 序列化，
 * 以及 IPv4/IPv6 CIDR 子网计算与子网拆分。
 *
 * <p>本类严禁导入任何 {@code android.*} 类，确保可在宿主机 JVM 上直接执行 JUnit 4 单元测试。
 */
public final class WolSubnetCore {

    public static final int DEFAULT_WOL_PORT = 9;
    public static final int ALT_WOL_PORT = 7;
    public static final int MAGIC_PACKET_LENGTH = 102;
    public static final String DEFAULT_BROADCAST = "255.255.255.255";
    public static final int MAX_HISTORY_ENTRIES = 20;
    public static final int DEFAULT_SPLIT_LIMIT = 64;

    private static final BigInteger MAX_IPV6_UINT = BigInteger.ONE.shiftLeft(128).subtract(BigInteger.ONE);

    private WolSubnetCore() {
    }

    // ==================== MAC 地址与 Wake-on-LAN ====================

    /**
     * 解析 48 位 MAC 地址并返回 6 字节数组。
     * 支持冒号、连字符、点号、空格或无分隔符格式（如 AA:BB:CC:DD:EE:FF / aa-bb-cc-dd-ee-ff / aabb.ccdd.eeff / AABBCCDDEEFF）。
     */
    public static byte[] parseMacBytes(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            throw new IllegalArgumentException("请输入 MAC 地址，例如 AA:BB:CC:DD:EE:FF 或 AABBCCDDEEFF。");
        }
        String trimmed = raw.trim();
        String hex;
        if (trimmed.indexOf(':') >= 0 || trimmed.indexOf('-') >= 0 || trimmed.indexOf(' ') >= 0) {
            if (trimmed.indexOf('.') >= 0) {
                throw new IllegalArgumentException("MAC 地址分隔符混用，请统一使用冒号、连字符或无分隔符。");
            }
            char sep = trimmed.indexOf(':') >= 0 ? ':' : (trimmed.indexOf('-') >= 0 ? '-' : ' ');
            // 禁止混用多种分隔符
            for (int i = 0; i < trimmed.length(); i++) {
                char c = trimmed.charAt(i);
                if ((c == ':' || c == '-' || c == ' ') && c != sep) {
                    throw new IllegalArgumentException("MAC 地址分隔符混用，请统一使用冒号、连字符或无分隔符。");
                }
            }
            String[] parts = trimmed.split(sep == ' ' ? " " : String.valueOf(sep), -1);
            if (parts.length != 6) {
                throw new IllegalArgumentException("MAC 地址必须包含 6 组十六进制字节（如 AA:BB:CC:DD:EE:FF）。");
            }
            StringBuilder sb = new StringBuilder(12);
            for (String p : parts) {
                if (p.length() != 2 || !isHexDigit(p.charAt(0)) || !isHexDigit(p.charAt(1))) {
                    throw new IllegalArgumentException("MAC 地址字节「" + p + "」无效，每组必须是 2 位十六进制字符（0-9, A-F）。");
                }
                sb.append(p);
            }
            hex = sb.toString();
        } else if (trimmed.indexOf('.') >= 0) {
            String[] parts = trimmed.split("\\.", -1);
            if (parts.length != 3) {
                throw new IllegalArgumentException("点分格式 MAC 地址必须为 3 组 4 位十六进制（如 AABB.CCDD.EEFF）。");
            }
            StringBuilder sb = new StringBuilder(12);
            for (String p : parts) {
                if (p.length() != 4) {
                    throw new IllegalArgumentException("点分格式 MAC 每组必须是 4 位十六进制（如 AABB.CCDD.EEFF）。");
                }
                for (int i = 0; i < 4; i++) {
                    if (!isHexDigit(p.charAt(i))) {
                        throw new IllegalArgumentException("MAC 地址包含非法十六进制字符「" + p.charAt(i) + "」。");
                    }
                }
                sb.append(p);
            }
            hex = sb.toString();
        } else {
            if (trimmed.length() != 12) {
                throw new IllegalArgumentException("无分隔符 MAC 地址必须恰好为 12 位十六进制字符（当前 " + trimmed.length() + " 位）。");
            }
            for (int i = 0; i < 12; i++) {
                if (!isHexDigit(trimmed.charAt(i))) {
                    throw new IllegalArgumentException("MAC 地址包含非法十六进制字符「" + trimmed.charAt(i) + "」。");
                }
            }
            hex = trimmed;
        }

        byte[] out = new byte[6];
        for (int i = 0; i < 6; i++) {
            int hi = Character.digit(hex.charAt(i * 2), 16);
            int lo = Character.digit(hex.charAt(i * 2 + 1), 16);
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }

    /** 将任意合法格式的 MAC 地址规范化为大写冒号分隔格式（AA:BB:CC:DD:EE:FF）。 */
    public static String normalizeMac(String raw) {
        return formatMac(parseMacBytes(raw));
    }

    public static String formatMac(byte[] macBytes) {
        if (macBytes == null || macBytes.length != 6) {
            throw new IllegalArgumentException("MAC 字节数组长度必须为 6。");
        }
        StringBuilder sb = new StringBuilder(17);
        for (int i = 0; i < 6; i++) {
            if (i > 0) sb.append(':');
            sb.append(String.format(Locale.US, "%02X", macBytes[i] & 0xFF));
        }
        return sb.toString();
    }

    /**
     * 构造标准 102 字节 Wake-on-LAN 魔术包：
     * 前 6 字节为 0xFF，随后连续重复 16 次 6 字节目标 MAC 地址。
     */
    public static byte[] buildMagicPacket(String mac) {
        return buildMagicPacket(parseMacBytes(mac));
    }

    public static byte[] buildMagicPacket(byte[] macBytes) {
        if (macBytes == null || macBytes.length != 6) {
            throw new IllegalArgumentException("MAC 字节数组长度必须为 6。");
        }
        byte[] packet = new byte[MAGIC_PACKET_LENGTH];
        Arrays.fill(packet, 0, 6, (byte) 0xFF);
        for (int i = 0; i < 16; i++) {
            System.arraycopy(macBytes, 0, packet, 6 + i * 6, 6);
        }
        return packet;
    }

    /** 校验并解析 UDP 端口（1..65535），留空时返回 fallback。 */
    public static int parsePort(String raw, int fallback) {
        if (raw == null || raw.trim().isEmpty()) {
            return validatePort(fallback);
        }
        String s = raw.trim();
        int port;
        try {
            port = Integer.parseInt(s);
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("端口号「" + s + "」不是有效整数，请输入 1–65535（常用 9 或 7）。");
        }
        return validatePort(port);
    }

    public static int validatePort(int port) {
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("端口号必须在 1–65535 之间（当前 " + port + "）。");
        }
        return port;
    }

    /**
     * 通过标准 UDP DatagramSocket（开启广播）发送 102 字节魔术包。
     */
    public static byte[] sendMagicPacket(String mac, String broadcastHost, int port) throws IOException {
        byte[] packet = buildMagicPacket(mac);
        int validPort = validatePort(port);
        String target = (broadcastHost == null || broadcastHost.trim().isEmpty())
                ? DEFAULT_BROADCAST
                : broadcastHost.trim();
        InetAddress address = InetAddress.getByName(target);
        try (DatagramSocket socket = new DatagramSocket()) {
            socket.setBroadcast(true);
            DatagramPacket datagram = new DatagramPacket(packet, packet.length, address, validPort);
            socket.send(datagram);
        }
        return packet;
    }

    /**
     * 根据 IPv4 地址与前缀长度计算定向子网广播地址。
     * 例如 192.168.10.25 / 24 -> 192.168.10.255。
     */
    public static String calculateBroadcastIpv4(String ipv4, int prefixLength) {
        if (prefixLength < 0 || prefixLength > 32) {
            throw new IllegalArgumentException("IPv4 前缀长度必须在 0–32 之间（当前 " + prefixLength + "）。");
        }
        long ip = parseIpv4ToUint(ipv4);
        long mask = ipv4Mask(prefixLength);
        long broadcast = (ip & mask) | (~mask & 0xFFFFFFFFL);
        return formatIpv4(broadcast);
    }

    /** 从 IPv4/CIDR 字符串提取定向广播地址，解析失败时回退到 255.255.255.255。 */
    public static String suggestBroadcastFromCidr(String ipv4Cidr) {
        if (ipv4Cidr == null || ipv4Cidr.trim().isEmpty()) {
            return DEFAULT_BROADCAST;
        }
        String s = ipv4Cidr.trim();
        int slash = s.indexOf('/');
        try {
            if (slash < 0) {
                // 纯 IPv4 时按最常见的 /24 推导定向广播
                return calculateBroadcastIpv4(s, 24);
            }
            String ip = s.substring(0, slash).trim();
            int prefix = Integer.parseInt(s.substring(slash + 1).trim());
            return calculateBroadcastIpv4(ip, prefix);
        } catch (RuntimeException ex) {
            return DEFAULT_BROADCAST;
        }
    }

    /** 返回魔术包前 18 字节十六进制预览（6 字节 0xFF + 2 组 MAC），便于用户核验。 */
    public static String magicPacketPreviewHex(byte[] packet) {
        if (packet == null || packet.length < 18) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 18; i++) {
            if (i > 0) sb.append(' ');
            sb.append(String.format(Locale.US, "%02X", packet[i] & 0xFF));
        }
        sb.append(" ... (共 ").append(packet.length).append(" 字节)");
        return sb.toString();
    }

    // ==================== IPv4 CIDR 计算 ====================

    public static final class Ipv4CidrResult {
        public final String inputIp;
        public final int prefix;
        public final String cidr;
        public final String network;
        public final String broadcast;
        public final String subnetMask;
        public final String wildcardMask;
        public final String firstHost;
        public final String lastHost;
        public final BigInteger totalAddresses;
        public final BigInteger usableHosts;
        public final String binaryMask;
        public final String scopeNote;
        public final boolean pointToPoint;
        public final boolean singleHost;

        public Ipv4CidrResult(String inputIp, int prefix, String cidr, String network, String broadcast,
                              String subnetMask, String wildcardMask, String firstHost, String lastHost,
                              BigInteger totalAddresses, BigInteger usableHosts, String binaryMask,
                              String scopeNote, boolean pointToPoint, boolean singleHost) {
            this.inputIp = inputIp;
            this.prefix = prefix;
            this.cidr = cidr;
            this.network = network;
            this.broadcast = broadcast;
            this.subnetMask = subnetMask;
            this.wildcardMask = wildcardMask;
            this.firstHost = firstHost;
            this.lastHost = lastHost;
            this.totalAddresses = totalAddresses;
            this.usableHosts = usableHosts;
            this.binaryMask = binaryMask;
            this.scopeNote = scopeNote;
            this.pointToPoint = pointToPoint;
            this.singleHost = singleHost;
        }

        public String formatReport() {
            StringBuilder sb = new StringBuilder();
            sb.append("【IPv4 CIDR 子网计算结果】\n");
            sb.append("输入地址：").append(inputIp).append('/').append(prefix).append('\n');
            sb.append("规范网段：").append(cidr).append('\n');
            sb.append("地址类型：").append(scopeNote).append('\n');
            sb.append("网络地址：").append(network).append('\n');
            if (pointToPoint) {
                sb.append("广播地址：无独立广播（RFC 3021 /31 点对点链路）\n");
            } else if (singleHost) {
                sb.append("广播地址：").append(broadcast).append("（/32 单主机路由）\n");
            } else {
                sb.append("广播地址：").append(broadcast).append('\n');
            }
            sb.append("子网掩码：").append(subnetMask).append('\n');
            sb.append("通配符掩码：").append(wildcardMask).append('\n');
            sb.append("可用主机范围：").append(firstHost).append(" ~ ").append(lastHost).append('\n');
            sb.append("总地址数：").append(formatBigInt(totalAddresses)).append('\n');
            sb.append("可用主机数：").append(formatBigInt(usableHosts)).append('\n');
            sb.append("二进制掩码：").append(binaryMask);
            return sb.toString();
        }
    }

    public static Ipv4CidrResult calculateIpv4(String cidrInput) {
        if (cidrInput == null || cidrInput.trim().isEmpty()) {
            throw new IllegalArgumentException("请输入 IPv4 CIDR，例如 192.168.10.25/24。");
        }
        String s = cidrInput.trim();
        int slash = s.indexOf('/');
        if (slash <= 0 || slash == s.length() - 1 || s.indexOf('/', slash + 1) >= 0) {
            throw new IllegalArgumentException("IPv4 CIDR 格式应为「IP/前缀长度」，例如 192.168.10.25/24。");
        }
        String ipPart = s.substring(0, slash).trim();
        String prefixPart = s.substring(slash + 1).trim();
        int prefix;
        if (prefixPart.indexOf('.') >= 0) {
            prefix = ipv4MaskToPrefix(prefixPart);
        } else {
            try {
                prefix = Integer.parseInt(prefixPart);
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException("IPv4 前缀长度「" + prefixPart + "」不是有效整数（范围 0–32）或子网掩码。");
            }
            if (prefix < 0 || prefix > 32) {
                throw new IllegalArgumentException("IPv4 前缀长度必须在 0–32 之间（当前 /" + prefix + "）。");
            }
        }

        long ip = parseIpv4ToUint(ipPart);
        long mask = ipv4Mask(prefix);
        long wildcard = (~mask) & 0xFFFFFFFFL;
        long network = ip & mask;
        long broadcast = network | wildcard;

        BigInteger total = BigInteger.ONE.shiftLeft(32 - prefix);
        BigInteger usable;
        long firstHost;
        long lastHost;
        boolean p2p = (prefix == 31);
        boolean single = (prefix == 32);

        if (single) {
            usable = BigInteger.ONE;
            firstHost = network;
            lastHost = network;
        } else if (p2p) {
            usable = BigInteger.valueOf(2);
            firstHost = network;
            lastHost = broadcast;
        } else {
            usable = total.subtract(BigInteger.valueOf(2));
            firstHost = network + 1L;
            lastHost = broadcast - 1L;
        }

        return new Ipv4CidrResult(
                formatIpv4(ip),
                prefix,
                formatIpv4(network) + "/" + prefix,
                formatIpv4(network),
                formatIpv4(broadcast),
                formatIpv4(mask),
                formatIpv4(wildcard),
                formatIpv4(firstHost),
                formatIpv4(lastHost),
                total,
                usable,
                formatIpv4Binary(mask),
                classifyIpv4(network),
                p2p,
                single
        );
    }

    // ==================== IPv6 CIDR 计算 ====================

    public static final class Ipv6CidrResult {
        public final String inputCompressed;
        public final String inputExpanded;
        public final int prefix;
        public final String cidrCompressed;
        public final String networkStartCompressed;
        public final String networkStartExpanded;
        public final String networkEndCompressed;
        public final String networkEndExpanded;
        public final String prefixMaskExpanded;
        public final BigInteger totalAddresses;
        public final String scopeNote;

        public Ipv6CidrResult(String inputCompressed, String inputExpanded, int prefix, String cidrCompressed,
                              String networkStartCompressed, String networkStartExpanded,
                              String networkEndCompressed, String networkEndExpanded,
                              String prefixMaskExpanded, BigInteger totalAddresses, String scopeNote) {
            this.inputCompressed = inputCompressed;
            this.inputExpanded = inputExpanded;
            this.prefix = prefix;
            this.cidrCompressed = cidrCompressed;
            this.networkStartCompressed = networkStartCompressed;
            this.networkStartExpanded = networkStartExpanded;
            this.networkEndCompressed = networkEndCompressed;
            this.networkEndExpanded = networkEndExpanded;
            this.prefixMaskExpanded = prefixMaskExpanded;
            this.totalAddresses = totalAddresses;
            this.scopeNote = scopeNote;
        }

        public String formatReport() {
            StringBuilder sb = new StringBuilder();
            sb.append("【IPv6 CIDR 子网计算结果】\n");
            sb.append("输入地址（压缩）：").append(inputCompressed).append('/').append(prefix).append('\n');
            sb.append("输入地址（展开）：").append(inputExpanded).append('\n');
            sb.append("规范网段：").append(cidrCompressed).append('\n');
            sb.append("地址类型：").append(scopeNote).append('\n');
            sb.append("起始地址（压缩）：").append(networkStartCompressed).append('\n');
            sb.append("起始地址（展开）：").append(networkStartExpanded).append('\n');
            sb.append("结束地址（压缩）：").append(networkEndCompressed).append('\n');
            sb.append("结束地址（展开）：").append(networkEndExpanded).append('\n');
            sb.append("前缀掩码：").append(prefixMaskExpanded).append('\n');
            sb.append("地址总数：").append(formatBigInt(totalAddresses));
            if (prefix == 127) {
                sb.append("（RFC 6164 点对点链路）");
            } else if (prefix == 128) {
                sb.append("（单主机地址）");
            }
            return sb.toString();
        }
    }

    public static Ipv6CidrResult calculateIpv6(String cidrInput) {
        if (cidrInput == null || cidrInput.trim().isEmpty()) {
            throw new IllegalArgumentException("请输入 IPv6 CIDR，例如 2001:db8::/64。");
        }
        String s = cidrInput.trim();
        int slash = s.indexOf('/');
        if (slash <= 0 || slash == s.length() - 1 || s.indexOf('/', slash + 1) >= 0) {
            throw new IllegalArgumentException("IPv6 CIDR 格式应为「IPv6/前缀长度」，例如 2001:db8::/64。");
        }
        String ipPart = s.substring(0, slash).trim();
        if (ipPart.startsWith("[") && ipPart.endsWith("]") && ipPart.length() > 2) {
            ipPart = ipPart.substring(1, ipPart.length() - 1).trim();
        }
        String prefixPart = s.substring(slash + 1).trim();
        int prefix;
        try {
            prefix = Integer.parseInt(prefixPart);
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("IPv6 前缀长度「" + prefixPart + "」不是有效整数（范围 0–128）。");
        }
        if (prefix < 0 || prefix > 128) {
            throw new IllegalArgumentException("IPv6 前缀长度必须在 0–128 之间（当前 /" + prefix + "）。");
        }

        BigInteger ip = parseIpv6ToUint(ipPart);
        BigInteger mask = ipv6Mask(prefix);
        BigInteger wildcard = MAX_IPV6_UINT.xor(mask);
        BigInteger start = ip.and(mask);
        BigInteger end = start.or(wildcard);
        BigInteger total = BigInteger.ONE.shiftLeft(128 - prefix);

        String startCompressed = formatIpv6Compressed(start);
        return new Ipv6CidrResult(
                formatIpv6Compressed(ip),
                formatIpv6Expanded(ip),
                prefix,
                startCompressed + "/" + prefix,
                startCompressed,
                formatIpv6Expanded(start),
                formatIpv6Compressed(end),
                formatIpv6Expanded(end),
                formatIpv6Expanded(mask),
                total,
                classifyIpv6(start)
        );
    }

    /** 自动识别 IPv4 或 IPv6 CIDR 并生成可读计算报告。 */
    public static String calculateCidrReport(String input) {
        if (input == null || input.trim().isEmpty()) {
            throw new IllegalArgumentException("请输入 IPv4 或 IPv6 CIDR，例如 192.168.10.25/24 或 2001:db8::/64。");
        }
        String trimmed = input.trim();
        if (trimmed.indexOf(':') >= 0) {
            return calculateIpv6(trimmed).formatReport();
        }
        return calculateIpv4(trimmed).formatReport();
    }

    // ==================== 子网拆分 ====================

    public static final class SubnetSplitResult {
        public final boolean ipv6;
        public final String sourceCidr;
        public final int sourcePrefix;
        public final int targetPrefix;
        public final BigInteger totalSubnets;
        public final BigInteger addressesPerSubnet;
        public final List<String> subnets;
        public final boolean truncated;

        public SubnetSplitResult(boolean ipv6, String sourceCidr, int sourcePrefix, int targetPrefix,
                                 BigInteger totalSubnets, BigInteger addressesPerSubnet,
                                 List<String> subnets, boolean truncated) {
            this.ipv6 = ipv6;
            this.sourceCidr = sourceCidr;
            this.sourcePrefix = sourcePrefix;
            this.targetPrefix = targetPrefix;
            this.totalSubnets = totalSubnets;
            this.addressesPerSubnet = addressesPerSubnet;
            this.subnets = Collections.unmodifiableList(subnets);
            this.truncated = truncated;
        }

        public String formatReport() {
            StringBuilder sb = new StringBuilder();
            sb.append(ipv6 ? "【IPv6 子网拆分结果】\n" : "【IPv4 子网拆分结果】\n");
            sb.append("源网段：").append(sourceCidr).append("  →  目标前缀：/").append(targetPrefix).append('\n');
            sb.append("拆分后子网总数：").append(formatBigInt(totalSubnets)).append('\n');
            sb.append("每个子网地址数：").append(formatBigInt(addressesPerSubnet)).append("\n\n");
            for (int i = 0; i < subnets.size(); i++) {
                sb.append(String.format(Locale.US, "%2d. %s\n", i + 1, subnets.get(i)));
            }
            if (truncated) {
                sb.append("… 仅展示前 ").append(subnets.size()).append(" 个子网（共 ")
                        .append(formatBigInt(totalSubnets)).append(" 个）。");
            }
            return sb.toString().trim();
        }
    }

    /** 解析子网拆分目标前缀（兼容 26 与 /26）。 */
    public static int parseTargetPrefix(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            throw new IllegalArgumentException("请输入拆分目标前缀长度，例如将 /24 拆分为 /26 时填写 26。");
        }
        String s = raw.trim();
        if (s.startsWith("/")) {
            s = s.substring(1).trim();
        }
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("目标前缀「" + raw.trim() + "」不是有效整数。");
        }
    }

    public static SubnetSplitResult splitSubnets(String cidrInput, int targetPrefix, int maxResults) {
        if (cidrInput == null || cidrInput.trim().isEmpty()) {
            throw new IllegalArgumentException("请先输入源 CIDR 网段。");
        }
        int limit = Math.max(1, Math.min(maxResults, 256));
        String trimmed = cidrInput.trim();
        if (trimmed.indexOf(':') >= 0) {
            Ipv6CidrResult base = calculateIpv6(trimmed);
            if (targetPrefix <= base.prefix || targetPrefix > 128) {
                throw new IllegalArgumentException("IPv6 拆分目标前缀必须大于当前 /" + base.prefix + " 且不超过 /128。");
            }
            int diff = targetPrefix - base.prefix;
            BigInteger totalSubnets = BigInteger.ONE.shiftLeft(diff);
            BigInteger step = BigInteger.ONE.shiftLeft(128 - targetPrefix);
            BigInteger start = parseIpv6ToUint(base.networkStartExpanded);
            int count = totalSubnets.min(BigInteger.valueOf(limit)).intValue();
            List<String> list = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                BigInteger net = start.add(step.multiply(BigInteger.valueOf(i)));
                BigInteger end = net.add(step).subtract(BigInteger.ONE);
                list.add(formatIpv6Compressed(net) + "/" + targetPrefix
                        + "  (" + formatIpv6Compressed(net) + " ~ " + formatIpv6Compressed(end) + ")");
            }
            boolean truncated = totalSubnets.compareTo(BigInteger.valueOf(count)) > 0;
            return new SubnetSplitResult(true, base.cidrCompressed, base.prefix, targetPrefix,
                    totalSubnets, step, list, truncated);
        } else {
            Ipv4CidrResult base = calculateIpv4(trimmed);
            if (targetPrefix <= base.prefix || targetPrefix > 32) {
                throw new IllegalArgumentException("IPv4 拆分目标前缀必须大于当前 /" + base.prefix + " 且不超过 /32。");
            }
            int diff = targetPrefix - base.prefix;
            BigInteger totalSubnets = BigInteger.ONE.shiftLeft(diff);
            long step = 1L << (32 - targetPrefix);
            long start = parseIpv4ToUint(base.network);
            int count = totalSubnets.min(BigInteger.valueOf(limit)).intValue();
            List<String> list = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                long net = start + step * i;
                long bcast = net + step - 1L;
                String range;
                if (targetPrefix == 32) {
                    range = formatIpv4(net);
                } else if (targetPrefix == 31) {
                    range = formatIpv4(net) + " ~ " + formatIpv4(bcast);
                } else {
                    range = formatIpv4(net + 1L) + " ~ " + formatIpv4(bcast - 1L);
                }
                list.add(formatIpv4(net) + "/" + targetPrefix + "  (可用 " + range + ")");
            }
            boolean truncated = totalSubnets.compareTo(BigInteger.valueOf(count)) > 0;
            return new SubnetSplitResult(false, base.cidr, base.prefix, targetPrefix,
                    totalSubnets, BigInteger.valueOf(step), list, truncated);
        }
    }

    // ==================== 设备档案与唤醒历史 JSON ====================

    public static final class DeviceProfile {
        public final String name;
        public final String mac;
        public final String ip;
        public final String broadcast;
        public final int port;

        public DeviceProfile(String name, String mac, String ip, String broadcast, int port) {
            this.name = name == null ? "" : name.trim();
            this.mac = normalizeMac(mac);
            this.ip = ip == null ? "" : ip.trim();
            this.broadcast = (broadcast == null || broadcast.trim().isEmpty())
                    ? DEFAULT_BROADCAST : broadcast.trim();
            this.port = validatePort(port);
        }

        public String displayLabel() {
            String title = name.isEmpty() ? mac : name + " (" + mac + ")";
            return title + " :" + port;
        }
    }

    public static final class WakeRecord {
        public final long timestampMs;
        public final String deviceName;
        public final String mac;
        public final String broadcast;
        public final int port;
        public final boolean success;
        public final String note;

        public WakeRecord(long timestampMs, String deviceName, String mac, String broadcast,
                          int port, boolean success, String note) {
            this.timestampMs = timestampMs;
            this.deviceName = deviceName == null ? "" : deviceName;
            this.mac = mac == null ? "" : mac;
            this.broadcast = broadcast == null ? "" : broadcast;
            this.port = port;
            this.success = success;
            this.note = note == null ? "" : note;
        }
    }

    public static String encodeProfilesJson(List<DeviceProfile> profiles) {
        StringBuilder sb = new StringBuilder();
        sb.append('[');
        if (profiles != null) {
            for (int i = 0; i < profiles.size(); i++) {
                DeviceProfile p = profiles.get(i);
                if (i > 0) sb.append(',');
                sb.append("{\"name\":").append(jsonString(p.name))
                        .append(",\"mac\":").append(jsonString(p.mac))
                        .append(",\"ip\":").append(jsonString(p.ip))
                        .append(",\"broadcast\":").append(jsonString(p.broadcast))
                        .append(",\"port\":").append(p.port)
                        .append('}');
            }
        }
        sb.append(']');
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    public static List<DeviceProfile> decodeProfilesJson(String json) {
        List<DeviceProfile> out = new ArrayList<>();
        if (json == null || json.trim().isEmpty()) return out;
        try {
            Object parsed = MiniJson.parse(json);
            if (!(parsed instanceof List<?>)) return out;
            for (Object item : (List<?>) parsed) {
                if (!(item instanceof Map<?, ?>)) continue;
                Map<String, Object> m = (Map<String, Object>) item;
                String name = asString(m.get("name"), "");
                String mac = asString(m.get("mac"), "");
                String ip = asString(m.get("ip"), "");
                String broadcast = asString(m.get("broadcast"), DEFAULT_BROADCAST);
                int port = asInt(m.get("port"), DEFAULT_WOL_PORT);
                try {
                    out.add(new DeviceProfile(name, mac, ip, broadcast, port));
                } catch (IllegalArgumentException ignored) {
                    // 跳过损坏的单条记录，不影响其余有效设备。
                }
            }
        } catch (ToolException ignored) {
            // 存储损坏时安全降级为空列表，不崩溃。
        }
        return out;
    }

    public static List<DeviceProfile> upsertProfile(List<DeviceProfile> existing, DeviceProfile profile) {
        List<DeviceProfile> next = new ArrayList<>();
        if (existing != null) {
            boolean replaced = false;
            for (DeviceProfile p : existing) {
                if (p.mac.equalsIgnoreCase(profile.mac)) {
                    next.add(profile);
                    replaced = true;
                } else {
                    next.add(p);
                }
            }
            if (!replaced) {
                next.add(profile);
            }
        } else {
            next.add(profile);
        }
        return next;
    }

    public static String encodeHistoryJson(List<WakeRecord> records) {
        StringBuilder sb = new StringBuilder();
        sb.append('[');
        if (records != null) {
            int limit = Math.min(records.size(), MAX_HISTORY_ENTRIES);
            for (int i = 0; i < limit; i++) {
                WakeRecord r = records.get(i);
                if (i > 0) sb.append(',');
                sb.append("{\"ts\":").append(r.timestampMs)
                        .append(",\"name\":").append(jsonString(r.deviceName))
                        .append(",\"mac\":").append(jsonString(r.mac))
                        .append(",\"broadcast\":").append(jsonString(r.broadcast))
                        .append(",\"port\":").append(r.port)
                        .append(",\"ok\":").append(r.success)
                        .append(",\"note\":").append(jsonString(r.note))
                        .append('}');
            }
        }
        sb.append(']');
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    public static List<WakeRecord> decodeHistoryJson(String json) {
        List<WakeRecord> out = new ArrayList<>();
        if (json == null || json.trim().isEmpty()) return out;
        try {
            Object parsed = MiniJson.parse(json);
            if (!(parsed instanceof List<?>)) return out;
            for (Object item : (List<?>) parsed) {
                if (!(item instanceof Map<?, ?>)) continue;
                Map<String, Object> m = (Map<String, Object>) item;
                long ts = asLong(m.get("ts"), 0L);
                String name = asString(m.get("name"), "");
                String mac = asString(m.get("mac"), "");
                String broadcast = asString(m.get("broadcast"), DEFAULT_BROADCAST);
                int port = asInt(m.get("port"), DEFAULT_WOL_PORT);
                boolean ok = Boolean.TRUE.equals(m.get("ok"));
                String note = asString(m.get("note"), "");
                out.add(new WakeRecord(ts, name, mac, broadcast, port, ok, note));
                if (out.size() >= MAX_HISTORY_ENTRIES) break;
            }
        } catch (ToolException ignored) {
            // 存储损坏时安全降级为空列表。
        }
        return out;
    }

    public static List<WakeRecord> prependHistory(List<WakeRecord> existing, WakeRecord record) {
        List<WakeRecord> next = new ArrayList<>();
        next.add(record);
        if (existing != null) {
            for (WakeRecord r : existing) {
                if (next.size() >= MAX_HISTORY_ENTRIES) break;
                next.add(r);
            }
        }
        return next;
    }

    // ==================== 内部 IPv4 / IPv6 底层编解码 ====================

    static long parseIpv4ToUint(String ipv4) {
        if (ipv4 == null || ipv4.trim().isEmpty()) {
            throw new IllegalArgumentException("IPv4 地址不能为空。");
        }
        String s = ipv4.trim();
        String[] parts = s.split("\\.", -1);
        if (parts.length != 4) {
            throw new IllegalArgumentException("IPv4 地址「" + s + "」格式无效，必须包含 4 段十进制数字。");
        }
        long result = 0L;
        for (String part : parts) {
            if (part.isEmpty() || part.length() > 3) {
                throw new IllegalArgumentException("IPv4 地址段「" + part + "」无效。");
            }
            for (int i = 0; i < part.length(); i++) {
                char c = part.charAt(i);
                if (c < '0' || c > '9') {
                    throw new IllegalArgumentException("IPv4 地址段「" + part + "」包含非数字字符。");
                }
            }
            int octet = Integer.parseInt(part);
            if (octet < 0 || octet > 255) {
                throw new IllegalArgumentException("IPv4 地址段「" + part + "」超出 0–255 范围。");
            }
            result = (result << 8) | octet;
        }
        return result;
    }

    static long ipv4Mask(int prefix) {
        if (prefix <= 0) return 0L;
        if (prefix >= 32) return 0xFFFFFFFFL;
        return (0xFFFFFFFFL << (32 - prefix)) & 0xFFFFFFFFL;
    }

    static int ipv4MaskToPrefix(String dottedMask) {
        long mask = parseIpv4ToUint(dottedMask);
        if (mask == 0L) return 0;
        long inverted = (~mask) & 0xFFFFFFFFL;
        // 合法连续子网掩码的反码满足 (inverted & (inverted + 1)) == 0
        if ((inverted & (inverted + 1L)) != 0L) {
            throw new IllegalArgumentException("子网掩码「" + dottedMask + "」不是连续的合法掩码。");
        }
        return Long.bitCount(mask);
    }

    static String formatIpv4(long value) {
        return ((value >>> 24) & 0xFF) + "."
                + ((value >>> 16) & 0xFF) + "."
                + ((value >>> 8) & 0xFF) + "."
                + (value & 0xFF);
    }

    static String formatIpv4Binary(long value) {
        StringBuilder sb = new StringBuilder(35);
        for (int octet = 3; octet >= 0; octet--) {
            if (octet < 3) sb.append('.');
            int b = (int) ((value >>> (octet * 8)) & 0xFF);
            for (int bit = 7; bit >= 0; bit--) {
                sb.append(((b >>> bit) & 1) == 1 ? '1' : '0');
            }
        }
        return sb.toString();
    }

    static String classifyIpv4(long ip) {
        int a = (int) ((ip >>> 24) & 0xFF);
        int b = (int) ((ip >>> 16) & 0xFF);
        if (a == 10 || (a == 172 && b >= 16 && b <= 31) || (a == 192 && b == 168)) {
            return "私网地址（RFC 1918 局域网）";
        }
        if (a == 127) return "本机回环地址（Loopback）";
        if (a == 169 && b == 254) return "链路本地地址（Link-Local）";
        if (a == 100 && b >= 64 && b <= 127) return "运营商级 NAT（RFC 6598 CGNAT）";
        if (a >= 224 && a <= 239) return "组播地址（Multicast）";
        if (a == 0) return "当前网络 / 保留段";
        if (a >= 240) return "保留 / 广播地址段";
        return "公网单播地址（Global Unicast）";
    }

    static BigInteger parseIpv6ToUint(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            throw new IllegalArgumentException("IPv6 地址不能为空。");
        }
        String s = raw.trim();
        if (s.indexOf('%') >= 0) {
            throw new IllegalArgumentException("请去掉 IPv6 区域标识符（%...）后再计算。");
        }
        if (s.contains(":::")) {
            throw new IllegalArgumentException("IPv6 地址包含非法的连续三个冒号「:::」。");
        }

        // 支持末尾内嵌 IPv4（如 ::ffff:192.0.2.128）
        int lastColon = s.lastIndexOf(':');
        if (s.indexOf('.') >= 0) {
            if (lastColon < 0) {
                throw new IllegalArgumentException("IPv6 地址格式无效：" + s);
            }
            String ipv4Tail = s.substring(lastColon + 1);
            long v4 = parseIpv4ToUint(ipv4Tail);
            int hi = (int) ((v4 >>> 16) & 0xFFFF);
            int lo = (int) (v4 & 0xFFFF);
            s = s.substring(0, lastColon + 1)
                    + Integer.toHexString(hi) + ":" + Integer.toHexString(lo);
        }

        int doubleColon = s.indexOf("::");
        if (doubleColon >= 0 && s.indexOf("::", doubleColon + 2) >= 0) {
            throw new IllegalArgumentException("IPv6 地址最多只能包含一个「::」零压缩记号。");
        }

        int[] groups = new int[8];
        if (doubleColon >= 0) {
            String left = s.substring(0, doubleColon);
            String right = s.substring(doubleColon + 2);
            String[] leftParts = left.isEmpty() ? new String[0] : left.split(":", -1);
            String[] rightParts = right.isEmpty() ? new String[0] : right.split(":", -1);
            if (leftParts.length + rightParts.length > 7) {
                throw new IllegalArgumentException("IPv6 地址分组超过 8 组：" + raw);
            }
            for (int i = 0; i < leftParts.length; i++) {
                groups[i] = parseHexGroup(leftParts[i]);
            }
            int rightStart = 8 - rightParts.length;
            for (int i = 0; i < rightParts.length; i++) {
                groups[rightStart + i] = parseHexGroup(rightParts[i]);
            }
        } else {
            String[] parts = s.split(":", -1);
            if (parts.length != 8) {
                throw new IllegalArgumentException("不含「::」的 IPv6 地址必须有 8 组十六进制数（当前 " + parts.length + " 组）。");
            }
            for (int i = 0; i < 8; i++) {
                groups[i] = parseHexGroup(parts[i]);
            }
        }

        byte[] bytes = new byte[16];
        for (int i = 0; i < 8; i++) {
            bytes[i * 2] = (byte) ((groups[i] >>> 8) & 0xFF);
            bytes[i * 2 + 1] = (byte) (groups[i] & 0xFF);
        }
        return new BigInteger(1, bytes);
    }

    private static int parseHexGroup(String group) {
        if (group.isEmpty() || group.length() > 4) {
            throw new IllegalArgumentException("IPv6 分组「" + group + "」长度必须为 1–4 位十六进制。");
        }
        for (int i = 0; i < group.length(); i++) {
            if (!isHexDigit(group.charAt(i))) {
                throw new IllegalArgumentException("IPv6 分组「" + group + "」包含非法十六进制字符。");
            }
        }
        return Integer.parseInt(group, 16);
    }

    static BigInteger ipv6Mask(int prefix) {
        if (prefix <= 0) return BigInteger.ZERO;
        if (prefix >= 128) return MAX_IPV6_UINT;
        return MAX_IPV6_UINT.shiftRight(128 - prefix).shiftLeft(128 - prefix).and(MAX_IPV6_UINT);
    }

    static int[] toIpv6Groups(BigInteger value) {
        int[] groups = new int[8];
        for (int i = 7; i >= 0; i--) {
            groups[i] = value.shiftRight((7 - i) * 16).intValue() & 0xFFFF;
        }
        return groups;
    }

    static String formatIpv6Expanded(BigInteger value) {
        int[] groups = toIpv6Groups(value);
        StringBuilder sb = new StringBuilder(39);
        for (int i = 0; i < 8; i++) {
            if (i > 0) sb.append(':');
            sb.append(String.format(Locale.US, "%04x", groups[i]));
        }
        return sb.toString();
    }

    /** 按 RFC 5952 规范压缩 IPv6 地址（压缩最长且长度 >= 2 的全零段）。 */
    static String formatIpv6Compressed(BigInteger value) {
        int[] groups = toIpv6Groups(value);
        int bestStart = -1;
        int bestLen = 0;
        int curStart = -1;
        int curLen = 0;
        for (int i = 0; i < 8; i++) {
            if (groups[i] == 0) {
                if (curStart < 0) curStart = i;
                curLen++;
                if (curLen > bestLen) {
                    bestStart = curStart;
                    bestLen = curLen;
                }
            } else {
                curStart = -1;
                curLen = 0;
            }
        }
        if (bestLen < 2) {
            bestStart = -1;
            bestLen = 0;
        }
        StringBuilder sb = new StringBuilder(39);
        for (int i = 0; i < 8; i++) {
            if (i == bestStart) {
                sb.append("::");
                i += bestLen - 1;
                continue;
            }
            if (i > 0 && i != bestStart + bestLen) {
                sb.append(':');
            }
            sb.append(Integer.toHexString(groups[i]));
        }
        return sb.toString();
    }

    static String classifyIpv6(BigInteger value) {
        if (value.equals(BigInteger.ZERO)) return "未指定地址（::）";
        if (value.equals(BigInteger.ONE)) return "本机回环地址（::1）";
        int firstGroup = value.shiftRight(112).intValue() & 0xFFFF;
        int secondGroup = value.shiftRight(96).intValue() & 0xFFFF;
        if ((firstGroup & 0xFFC0) == 0xFE80) return "链路本地地址（fe80::/10）";
        if ((firstGroup & 0xFE00) == 0xFC00) return "唯一本地地址（fc00::/7 ULA）";
        if ((firstGroup & 0xFF00) == 0xFF00) return "组播地址（ff00::/8）";
        if (firstGroup == 0x2001 && secondGroup == 0x0DB8) return "文档示例地址（2001:db8::/32）";
        if ((firstGroup & 0xE000) == 0x2000) return "全球单播地址（2000::/3 Global Unicast）";
        return "保留或特殊用途 IPv6 段";
    }

    // ==================== 辅助工具 ====================

    static String formatBigInt(BigInteger value) {
        DecimalFormat df = new DecimalFormat("#,###", DecimalFormatSymbols.getInstance(Locale.US));
        return df.format(value);
    }

    private static boolean isHexDigit(char c) {
        return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
    }

    private static String jsonString(String value) {
        String s = value == null ? "" : value;
        StringBuilder sb = new StringBuilder(s.length() + 2);
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format(Locale.US, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        sb.append('"');
        return sb.toString();
    }

    private static String asString(Object v, String fallback) {
        return v instanceof String ? (String) v : fallback;
    }

    private static int asInt(Object v, int fallback) {
        if (v instanceof Number) return ((Number) v).intValue();
        return fallback;
    }

    private static long asLong(Object v, long fallback) {
        if (v instanceof Number) return ((Number) v).longValue();
        return fallback;
    }
}
