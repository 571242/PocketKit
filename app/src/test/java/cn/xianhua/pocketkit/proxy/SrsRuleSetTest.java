package cn.xianhua.pocketkit.proxy;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.zip.DeflaterOutputStream;
import org.junit.Test;

/**
 * Pure-Java 17 JUnit 4 tests for {@link SrsRuleSet} binary parsing, matching, and safety limits.
 */
public final class SrsRuleSetTest {

    private static final int RULE_TYPE_DEFAULT = 0;
    private static final int RULE_TYPE_LOGICAL = 1;
    private static final int LOGICAL_AND = 0;
    private static final int LOGICAL_OR = 1;

    private static final int ITEM_DOMAIN_KEYWORD = 3;
    private static final int ITEM_DOMAIN_REGEX = 4;
    private static final int ITEM_IP_CIDR = 6;
    private static final int ITEM_FINAL = 0xFF;

    @Test
    public void parsesKeywordAndRegexDomainRules() throws Exception {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        writeUvarint(body, 1); // 1 rule
        body.write(RULE_TYPE_DEFAULT);
        body.write(ITEM_DOMAIN_KEYWORD);
        writeStringSlice(body, "tracker", "adserver");
        body.write(ITEM_DOMAIN_REGEX);
        writeStringSlice(body, "^ads-[0-9]+\\.example\\.com$");
        body.write(ITEM_FINAL);
        body.write(0); // invert = false

        SrsRuleSet set = SrsRuleSet.parse(wrapSrs(3, body.toByteArray()));
        assertEquals(3, set.version());
        assertEquals(1, set.ruleCount());
        assertEquals(3, set.entryCount());
        assertFalse(set.isEmpty());
        assertTrue(set.containsDomainRules());
        assertFalse(set.containsIpRules());

        assertTrue(set.matchesDomain("Sub.TRACKER.example.org"));
        assertTrue(set.matchesDomain("ads-42.example.com"));
        assertFalse(set.matchesDomain("clean.example.com"));
        assertNotNull(set.explainDomainMatch("my-adserver.net"));
        assertNull(set.explainDomainMatch("clean.example.com"));
    }

    @Test
    public void parsesIpv4AndIpv6RangesAndMatchesBinarySearch() throws Exception {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        writeUvarint(body, 1); // 1 rule
        body.write(RULE_TYPE_DEFAULT);
        body.write(ITEM_IP_CIDR);
        body.write(1); // IPSet version 1
        writeLongBE(body, 2L); // 2 ranges: 10.0.0.0/24 and 2001:db8::/32
        // Range 1: 10.0.0.0 - 10.0.0.255
        writeUvarint(body, 4);
        body.write(new byte[]{10, 0, 0, 0});
        writeUvarint(body, 4);
        body.write(new byte[]{10, 0, 0, (byte) 255});
        // Range 2: 2001:db8:: - 2001:db8:ffff:ffff:ffff:ffff:ffff:ffff
        writeUvarint(body, 16);
        body.write(new byte[]{0x20, 0x01, 0x0d, (byte) 0xb8, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0});
        writeUvarint(body, 16);
        body.write(new byte[]{0x20, 0x01, 0x0d, (byte) 0xb8,
                (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff,
                (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff,
                (byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff});
        body.write(ITEM_FINAL);
        body.write(0); // invert = false

        SrsRuleSet set = SrsRuleSet.parse(wrapSrs(2, body.toByteArray()));
        assertTrue(set.containsIpRules());
        assertFalse(set.containsDomainRules());
        assertEquals(2, set.entryCount());

        assertTrue(set.matchesIp(new byte[]{10, 0, 0, 42}));
        assertEquals("10.0.0.0/24", set.explainIpMatch(new byte[]{10, 0, 0, 42}));
        assertFalse(set.matchesIp(new byte[]{10, 0, 1, 1}));

        byte[] v6Hit = new byte[]{0x20, 0x01, 0x0d, (byte) 0xb8, 0, 1, 0, 2, 0, 0, 0, 0, 0, 0, 0, 1};
        byte[] v6Miss = new byte[]{0x20, 0x01, 0x0d, (byte) 0xb9, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1};
        assertTrue(set.matchesIp(v6Hit));
        assertFalse(set.matchesIp(v6Miss));

        // IPv4-mapped IPv6 ::ffff:10.0.0.7 should also match the IPv4 range
        byte[] v4Mapped = new byte[]{0, 0, 0, 0, 0, 0, 0, 0, 0, 0, (byte) 0xff, (byte) 0xff, 10, 0, 0, 7};
        assertTrue(set.matchesIp(v4Mapped));
    }

    @Test
    public void evaluatesLogicalAndInvertRules() throws Exception {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        writeUvarint(body, 1);
        body.write(RULE_TYPE_LOGICAL);
        body.write(LOGICAL_AND);
        writeUvarint(body, 2); // 2 subrules
        // Subrule 1: keyword "example"
        body.write(RULE_TYPE_DEFAULT);
        body.write(ITEM_DOMAIN_KEYWORD);
        writeStringSlice(body, "example");
        body.write(ITEM_FINAL);
        body.write(0);
        // Subrule 2: NOT keyword "allow"
        body.write(RULE_TYPE_DEFAULT);
        body.write(ITEM_DOMAIN_KEYWORD);
        writeStringSlice(body, "allow");
        body.write(ITEM_FINAL);
        body.write(1); // invert = true
        // Logical rule invert = false
        body.write(0);

        SrsRuleSet set = SrsRuleSet.parse(wrapSrs(3, body.toByteArray()));
        assertTrue(set.matchesDomain("ads.example.com"));
        assertFalse(set.matchesDomain("allow.example.com"));
        assertFalse(set.matchesDomain("other.org"));
    }

    @Test
    public void parseFileReadsValidSrsAndRejectsMissingFile() throws Exception {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        writeUvarint(body, 1);
        body.write(RULE_TYPE_DEFAULT);
        body.write(ITEM_DOMAIN_KEYWORD);
        writeStringSlice(body, "sample");
        body.write(ITEM_FINAL);
        body.write(0);

        File tmp = File.createTempFile("srs-test-", ".srs");
        try {
            Files.write(tmp.toPath(), wrapSrs(1, body.toByteArray()));
            SrsRuleSet parsed = SrsRuleSet.parseFile(tmp);
            assertTrue(parsed.matchesDomain("sample.test"));
            assertFalse(parsed.matchesDomain("other.test"));
        } finally {
            tmp.delete();
        }

        try {
            SrsRuleSet.parseFile(new File(tmp.getParentFile(), "nonexistent-" + System.nanoTime() + ".srs"));
            fail("Expected IOException for missing .srs file");
        } catch (IOException expected) {
            // expected
        }
    }

    @Test
    public void rejectsInvalidHeadersVersionsTrailingBytesAndSizeLimits() throws Exception {
        // Null / short data
        assertParseFails(null);
        assertParseFails(new byte[]{'S', 'R', 'S'});

        // Bad magic
        assertParseFails(new byte[]{'B', 'A', 'D', 1, 0});

        // Unsupported versions (0 and > MAX_SUPPORTED_VERSION)
        assertParseFails(wrapSrs(0, new byte[]{0}));
        assertParseFails(wrapSrs(SrsRuleSet.MAX_SUPPORTED_VERSION + 1, new byte[]{0}));

        // Trailing unparsed bytes
        assertParseFails(wrapSrs(3, new byte[]{0, 0x7F}));

        // Compressed size exceeding MAX_COMPRESSED_BYTES
        byte[] oversized = new byte[SrsRuleSet.MAX_COMPRESSED_BYTES + 1];
        oversized[0] = 'S';
        oversized[1] = 'R';
        oversized[2] = 'S';
        oversized[3] = 3;
        assertParseFails(oversized);

        // Zlib decompression bomb exceeding MAX_DECOMPRESSED_BYTES
        ByteArrayOutputStream bombOut = new ByteArrayOutputStream();
        bombOut.write('S');
        bombOut.write('R');
        bombOut.write('S');
        bombOut.write(3);
        try (DeflaterOutputStream deflater = new DeflaterOutputStream(bombOut)) {
            byte[] zeros = new byte[65536];
            int written = 0;
            while (written <= SrsRuleSet.MAX_DECOMPRESSED_BYTES) {
                deflater.write(zeros);
                written += zeros.length;
            }
        }
        assertParseFails(bombOut.toByteArray());
    }

    private static void assertParseFails(byte[] data) {
        try {
            SrsRuleSet.parse(data);
            fail("Expected IOException for invalid .srs payload");
        } catch (IOException expected) {
            // expected
        }
    }

    private static byte[] wrapSrs(int version, byte[] rawBody) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write('S');
        out.write('R');
        out.write('S');
        out.write(version & 0xFF);
        try (DeflaterOutputStream deflater = new DeflaterOutputStream(out)) {
            deflater.write(rawBody);
        }
        return out.toByteArray();
    }

    private static void writeUvarint(ByteArrayOutputStream out, long value) {
        long v = value;
        while ((v & ~0x7FL) != 0L) {
            out.write((int) ((v & 0x7FL) | 0x80L));
            v >>>= 7;
        }
        out.write((int) v);
    }

    private static void writeLongBE(ByteArrayOutputStream out, long value) {
        for (int shift = 56; shift >= 0; shift -= 8) {
            out.write((int) ((value >>> shift) & 0xFFL));
        }
    }

    private static void writeStringSlice(ByteArrayOutputStream out, String... values) throws IOException {
        writeUvarint(out, values.length);
        for (String value : values) {
            byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
            writeUvarint(out, bytes.length);
            out.write(bytes);
        }
    }
}
