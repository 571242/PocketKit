package cn.xianhua.pocketkit.device;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.math.BigInteger;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.util.Arrays;
import java.util.List;
import org.junit.Test;

/**
 * Pure JVM JUnit 4 unit tests for {@link WolSubnetCore}.
 */
public final class WolSubnetCoreTest {

    // ==================== MAC parsing & normalization ====================

    @Test
    public void normalizeMacAcceptsCommonFormats() {
        assertEquals("AA:BB:CC:DD:EE:FF", WolSubnetCore.normalizeMac("aa:bb:cc:dd:ee:ff"));
        assertEquals("AA:BB:CC:DD:EE:FF", WolSubnetCore.normalizeMac("AA-BB-CC-DD-EE-FF"));
        assertEquals("AA:BB:CC:DD:EE:FF", WolSubnetCore.normalizeMac("aabb.ccdd.eeff"));
        assertEquals("AA:BB:CC:DD:EE:FF", WolSubnetCore.normalizeMac("aa bb cc dd ee ff"));
        assertEquals("AA:BB:CC:DD:EE:FF", WolSubnetCore.normalizeMac("AABBCCDDEEFF"));
        assertEquals("01:23:45:67:89:AB", WolSubnetCore.normalizeMac("  01-23-45-67-89-ab  "));
    }

    @Test
    public void parseMacRejectsInvalidInputs() {
        String[] invalid = {
                null,
                "",
                "   ",
                "AA:BB:CC:DD:EE",
                "AA:BB:CC:DD:EE:FF:00",
                "AA:BB:CC:DD:EE:GG",
                "AA-BB:CC:DD:EE:FF",
                "AABBCCDDEEF",
                "AABBCCDDEEFF0",
                "AA.BB.CC.DD.EE.FF",
                "AABB.CCDD.EEF",
                "A:BB:CC:DD:EE:FF"
        };
        for (String bad : invalid) {
            try {
                WolSubnetCore.parseMacBytes(bad);
                fail("Expected IllegalArgumentException for invalid MAC: " + bad);
            } catch (IllegalArgumentException expected) {
                assertFalse("Error message should not be empty", expected.getMessage().trim().isEmpty());
            }
        }
    }

    // ==================== 102-byte Magic Packet & UDP ====================

    @Test
    public void buildMagicPacketExact102Bytes() {
        byte[] packet = WolSubnetCore.buildMagicPacket("00-11-22-33-44-55");
        assertEquals(102, packet.length);
        for (int i = 0; i < 6; i++) {
            assertEquals("Header byte " + i + " must be 0xFF", (byte) 0xFF, packet[i]);
        }
        byte[] expectedMac = {0x00, 0x11, 0x22, 0x33, 0x44, 0x55};
        for (int rep = 0; rep < 16; rep++) {
            byte[] slice = Arrays.copyOfRange(packet, 6 + rep * 6, 6 + (rep + 1) * 6);
            assertArrayEquals("MAC repetition " + rep + " mismatch", expectedMac, slice);
        }
        assertTrue(WolSubnetCore.magicPacketPreviewHex(packet).startsWith("FF FF FF FF FF FF 00 11 22 33 44 55"));
    }

    @Test
    public void sendMagicPacketDeliversExactPayloadOverLoopbackUdp() throws Exception {
        try (DatagramSocket receiver = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"))) {
            receiver.setSoTimeout(3000);
            int port = receiver.getLocalPort();

            byte[] sent = WolSubnetCore.sendMagicPacket("DE:AD:BE:EF:01:23", "127.0.0.1", port);
            byte[] buf = new byte[256];
            DatagramPacket incoming = new DatagramPacket(buf, buf.length);
            receiver.receive(incoming);

            assertEquals(102, incoming.getLength());
            assertArrayEquals(sent, Arrays.copyOf(incoming.getData(), incoming.getLength()));
        }
    }

    @Test
    public void parsePortValidatesRangeAndDefault() {
        assertEquals(9, WolSubnetCore.parsePort("", 9));
        assertEquals(7, WolSubnetCore.parsePort("7", 9));
        assertEquals(1, WolSubnetCore.parsePort("1", 9));
        assertEquals(65535, WolSubnetCore.parsePort("65535", 9));
        for (String bad : new String[]{"0", "-1", "65536", "abc"}) {
            try {
                WolSubnetCore.parsePort(bad, 9);
                fail("Expected IllegalArgumentException for port: " + bad);
            } catch (IllegalArgumentException expected) {
                // ok
            }
        }
    }

    // ==================== Broadcast IPv4 ====================

    @Test
    public void calculateBroadcastIpv4HandlesStandardAndEdgePrefixes() {
        assertEquals("192.168.10.255", WolSubnetCore.calculateBroadcastIpv4("192.168.10.25", 24));
        assertEquals("192.168.10.63", WolSubnetCore.calculateBroadcastIpv4("192.168.10.25", 26));
        assertEquals("10.0.255.255", WolSubnetCore.calculateBroadcastIpv4("10.0.12.34", 16));
        assertEquals("192.168.1.1", WolSubnetCore.calculateBroadcastIpv4("192.168.1.0", 31));
        assertEquals("192.168.1.42", WolSubnetCore.calculateBroadcastIpv4("192.168.1.42", 32));
        assertEquals("255.255.255.255", WolSubnetCore.calculateBroadcastIpv4("192.168.1.42", 0));

        assertEquals("192.168.5.255", WolSubnetCore.suggestBroadcastFromCidr("192.168.5.12/24"));
        assertEquals("192.168.5.255", WolSubnetCore.suggestBroadcastFromCidr("192.168.5.12"));
        assertEquals("255.255.255.255", WolSubnetCore.suggestBroadcastFromCidr("invalid"));
    }

    // ==================== IPv4 CIDR ====================

    @Test
    public void calculateIpv4Slash24() {
        WolSubnetCore.Ipv4CidrResult r = WolSubnetCore.calculateIpv4("192.168.10.25/24");
        assertEquals("192.168.10.0/24", r.cidr);
        assertEquals("192.168.10.0", r.network);
        assertEquals("192.168.10.255", r.broadcast);
        assertEquals("255.255.255.0", r.subnetMask);
        assertEquals("0.0.0.255", r.wildcardMask);
        assertEquals("192.168.10.1", r.firstHost);
        assertEquals("192.168.10.254", r.lastHost);
        assertEquals(BigInteger.valueOf(256), r.totalAddresses);
        assertEquals(BigInteger.valueOf(254), r.usableHosts);
        assertFalse(r.pointToPoint);
        assertFalse(r.singleHost);
        assertTrue(r.formatReport().contains("192.168.10.0"));

        // Dotted subnet mask notation
        WolSubnetCore.Ipv4CidrResult dotted = WolSubnetCore.calculateIpv4("192.168.10.25/255.255.255.0");
        assertEquals(24, dotted.prefix);
        assertEquals("192.168.10.0/24", dotted.cidr);
        assertEquals("192.168.10.255", dotted.broadcast);
    }

    @Test
    public void calculateIpv4EdgeCasesSlash0Slash31Slash32() {
        // /0 default route
        WolSubnetCore.Ipv4CidrResult r0 = WolSubnetCore.calculateIpv4("10.20.30.40/0");
        assertEquals("0.0.0.0", r0.network);
        assertEquals("255.255.255.255", r0.broadcast);
        assertEquals("0.0.0.0", r0.subnetMask);
        assertEquals("255.255.255.255", r0.wildcardMask);
        assertEquals("0.0.0.1", r0.firstHost);
        assertEquals("255.255.255.254", r0.lastHost);
        assertEquals(new BigInteger("4294967296"), r0.totalAddresses);
        assertEquals(new BigInteger("4294967294"), r0.usableHosts);

        // /31 RFC 3021 point-to-point
        WolSubnetCore.Ipv4CidrResult r31 = WolSubnetCore.calculateIpv4("172.16.0.11/31");
        assertEquals("172.16.0.10", r31.network);
        assertEquals("172.16.0.11", r31.broadcast);
        assertEquals("255.255.255.254", r31.subnetMask);
        assertEquals("0.0.0.1", r31.wildcardMask);
        assertEquals("172.16.0.10", r31.firstHost);
        assertEquals("172.16.0.11", r31.lastHost);
        assertEquals(BigInteger.valueOf(2), r31.totalAddresses);
        assertEquals(BigInteger.valueOf(2), r31.usableHosts);
        assertTrue(r31.pointToPoint);

        // /32 single host
        WolSubnetCore.Ipv4CidrResult r32 = WolSubnetCore.calculateIpv4("8.8.8.8/32");
        assertEquals("8.8.8.8", r32.network);
        assertEquals("8.8.8.8", r32.broadcast);
        assertEquals("255.255.255.255", r32.subnetMask);
        assertEquals("0.0.0.0", r32.wildcardMask);
        assertEquals("8.8.8.8", r32.firstHost);
        assertEquals("8.8.8.8", r32.lastHost);
        assertEquals(BigInteger.ONE, r32.totalAddresses);
        assertEquals(BigInteger.ONE, r32.usableHosts);
        assertTrue(r32.singleHost);
    }

    @Test
    public void calculateIpv4RejectsMalformedInputs() {
        for (String bad : new String[]{"", "192.168.1.1", "192.168.1.256/24", "192.168.1.1/33", "192.168.1.1/-1", "192.168.1/24", "192.168.1.1/255.0.255.0"}) {
            try {
                WolSubnetCore.calculateIpv4(bad);
                fail("Expected IllegalArgumentException for IPv4 CIDR: " + bad);
            } catch (IllegalArgumentException expected) {
                // ok
            }
        }
    }

    // ==================== IPv6 CIDR ====================

    @Test
    public void calculateIpv6Slash64AndNotation() {
        WolSubnetCore.Ipv6CidrResult r = WolSubnetCore.calculateIpv6("2001:db8:0:1::42/64");
        assertEquals("2001:db8:0:1::42", r.inputCompressed);
        assertEquals("2001:0db8:0000:0001:0000:0000:0000:0042", r.inputExpanded);
        assertEquals("2001:db8:0:1::/64", r.cidrCompressed);
        assertEquals("2001:db8:0:1::", r.networkStartCompressed);
        assertEquals("2001:0db8:0000:0001:0000:0000:0000:0000", r.networkStartExpanded);
        assertEquals("2001:db8:0:1:ffff:ffff:ffff:ffff", r.networkEndCompressed);
        assertEquals("2001:0db8:0000:0001:ffff:ffff:ffff:ffff", r.networkEndExpanded);
        assertEquals(BigInteger.ONE.shiftLeft(64), r.totalAddresses);
        assertTrue(r.formatReport().contains("2001:db8:0:1::/64"));

        // Bracketed IPv6 literal
        WolSubnetCore.Ipv6CidrResult bracketed = WolSubnetCore.calculateIpv6("[2001:db8::1]/64");
        assertEquals("2001:db8::/64", bracketed.cidrCompressed);
    }

    @Test
    public void calculateIpv6EdgeCasesSlash0Slash127Slash128() {
        WolSubnetCore.Ipv6CidrResult r0 = WolSubnetCore.calculateIpv6("::/0");
        assertEquals("::", r0.networkStartCompressed);
        assertEquals("ffff:ffff:ffff:ffff:ffff:ffff:ffff:ffff", r0.networkEndCompressed);
        assertEquals(BigInteger.ONE.shiftLeft(128), r0.totalAddresses);

        WolSubnetCore.Ipv6CidrResult r127 = WolSubnetCore.calculateIpv6("fe80::1/127");
        assertEquals("fe80::", r127.networkStartCompressed);
        assertEquals("fe80::1", r127.networkEndCompressed);
        assertEquals(BigInteger.valueOf(2), r127.totalAddresses);

        WolSubnetCore.Ipv6CidrResult r128 = WolSubnetCore.calculateIpv6("::1/128");
        assertEquals("::1", r128.networkStartCompressed);
        assertEquals("::1", r128.networkEndCompressed);
        assertEquals("0000:0000:0000:0000:0000:0000:0000:0001", r128.networkStartExpanded);
        assertEquals(BigInteger.ONE, r128.totalAddresses);
    }

    @Test
    public void calculateIpv6RejectsInvalidInputs() {
        for (String bad : new String[]{"2001:db8::/129", "2001:db8::/-1", "2001::db8::1/64", "2001:db8:::1/64", "2001:db8::g/64"}) {
            try {
                WolSubnetCore.calculateIpv6(bad);
                fail("Expected IllegalArgumentException for IPv6 CIDR: " + bad);
            } catch (IllegalArgumentException expected) {
                // ok
            }
        }
    }

    // ==================== Subnet Splitting ====================

    @Test
    public void splitSubnetsIpv4AndIpv6() {
        WolSubnetCore.SubnetSplitResult v4 = WolSubnetCore.splitSubnets("192.168.10.25/24", 26, 64);
        assertFalse(v4.ipv6);
        assertEquals(BigInteger.valueOf(4), v4.totalSubnets);
        assertEquals(BigInteger.valueOf(64), v4.addressesPerSubnet);
        assertEquals(4, v4.subnets.size());
        assertFalse(v4.truncated);
        assertTrue(v4.subnets.get(0).startsWith("192.168.10.0/26"));
        assertTrue(v4.subnets.get(3).startsWith("192.168.10.192/26"));

        // Truncation cap check
        WolSubnetCore.SubnetSplitResult capped = WolSubnetCore.splitSubnets("10.0.0.0/16", 24, 10);
        assertEquals(BigInteger.valueOf(256), capped.totalSubnets);
        assertEquals(10, capped.subnets.size());
        assertTrue(capped.truncated);

        // IPv6 split
        WolSubnetCore.SubnetSplitResult v6 = WolSubnetCore.splitSubnets("2001:db8::/64", 66, 64);
        assertTrue(v6.ipv6);
        assertEquals(BigInteger.valueOf(4), v6.totalSubnets);
        assertEquals(4, v6.subnets.size());
        assertTrue(v6.subnets.get(0).startsWith("2001:db8::/66"));
        assertTrue(v6.subnets.get(1).startsWith("2001:db8:0:0:4000::/66"));

        assertEquals(26, WolSubnetCore.parseTargetPrefix("26"));
        assertEquals(26, WolSubnetCore.parseTargetPrefix("/26"));
    }

    @Test
    public void splitSubnetsRejectsInvalidTargetPrefix() {
        try {
            WolSubnetCore.splitSubnets("192.168.1.0/24", 24, 64);
            fail("Target prefix must be strictly larger than source prefix");
        } catch (IllegalArgumentException expected) {
            // ok
        }
        try {
            WolSubnetCore.splitSubnets("2001:db8::/64", 129, 64);
            fail("IPv6 target prefix > 128 must fail");
        } catch (IllegalArgumentException expected) {
            // ok
        }
    }

    // ==================== Profile & History JSON ====================

    @Test
    public void profileAndHistoryJsonRoundTripAndCorruptionResilience() {
        WolSubnetCore.DeviceProfile p1 = new WolSubnetCore.DeviceProfile(
                "书房 \"主\" PC", "aa-bb-cc-dd-ee-ff", "192.168.1.20", "192.168.1.255", 9);
        WolSubnetCore.DeviceProfile p2 = new WolSubnetCore.DeviceProfile(
                "NAS", "112233445566", "192.168.1.30", "192.168.1.255", 7);

        List<WolSubnetCore.DeviceProfile> list = WolSubnetCore.upsertProfile(null, p1);
        list = WolSubnetCore.upsertProfile(list, p2);
        // Upsert existing MAC updates in place
        WolSubnetCore.DeviceProfile p1Updated = new WolSubnetCore.DeviceProfile(
                "书房台式机", "AA:BB:CC:DD:EE:FF", "192.168.1.21", "192.168.1.255", 9);
        list = WolSubnetCore.upsertProfile(list, p1Updated);
        assertEquals(2, list.size());

        String encoded = WolSubnetCore.encodeProfilesJson(list);
        List<WolSubnetCore.DeviceProfile> decoded = WolSubnetCore.decodeProfilesJson(encoded);
        assertEquals(2, decoded.size());
        assertEquals("书房台式机", decoded.get(0).name);
        assertEquals("AA:BB:CC:DD:EE:FF", decoded.get(0).mac);
        assertEquals("192.168.1.21", decoded.get(0).ip);
        assertEquals(7, decoded.get(1).port);

        // History cap at MAX_HISTORY_ENTRIES
        List<WolSubnetCore.WakeRecord> history = null;
        for (int i = 0; i < 25; i++) {
            history = WolSubnetCore.prependHistory(history, new WolSubnetCore.WakeRecord(
                    1000L + i, "Host" + i, "AA:BB:CC:DD:EE:FF", "192.168.1.255", 9, true, "ok"));
        }
        assertEquals(WolSubnetCore.MAX_HISTORY_ENTRIES, history.size());
        List<WolSubnetCore.WakeRecord> decodedHist = WolSubnetCore.decodeHistoryJson(WolSubnetCore.encodeHistoryJson(history));
        assertEquals(WolSubnetCore.MAX_HISTORY_ENTRIES, decodedHist.size());
        assertEquals("Host24", decodedHist.get(0).deviceName);

        // Malformed JSON degrades safely to empty lists
        assertTrue(WolSubnetCore.decodeProfilesJson("{broken").isEmpty());
        assertTrue(WolSubnetCore.decodeHistoryJson("not-json").isEmpty());
    }
}
