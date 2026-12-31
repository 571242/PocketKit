package cn.xianhua.pocketkit.stamp;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32;

import static org.junit.Assert.*;

/** Pure-JVM JUnit 4 unit tests for {@link PdfSecurityCore}. */
public final class PdfSecurityCoreTest {

    @Test
    public void parsePageRanges_allAndSpecificAndDeduplicated() {
        assertEquals(Arrays.asList(0, 1, 2, 3), PdfSecurityCore.parsePageRanges("", 4));
        assertEquals(Arrays.asList(0, 1, 2, 3), PdfSecurityCore.parsePageRanges("   ", 4));
        assertEquals(Arrays.asList(0, 2, 3, 4), PdfSecurityCore.parsePageRanges("1, 3-5, 3", 6));
        assertEquals(Arrays.asList(1, 2, 4), PdfSecurityCore.parsePageRanges("2～3，5", 5));
    }

    @Test
    public void parsePageRanges_rejectsInvalidInputs() {
        assertThrows(IllegalArgumentException.class, () -> PdfSecurityCore.parsePageRanges("0", 5));
        assertThrows(IllegalArgumentException.class, () -> PdfSecurityCore.parsePageRanges("6", 5));
        assertThrows(IllegalArgumentException.class, () -> PdfSecurityCore.parsePageRanges("4-2", 5));
        assertThrows(IllegalArgumentException.class, () -> PdfSecurityCore.parsePageRanges("1,,3", 5));
        assertThrows(IllegalArgumentException.class, () -> PdfSecurityCore.parsePageRanges("abc", 5));
        assertThrows(IllegalArgumentException.class, () -> PdfSecurityCore.parsePageRanges("1-2-3", 5));
        assertThrows(IllegalArgumentException.class, () -> PdfSecurityCore.parsePageRanges("", 0));
    }

    @Test
    public void validateEncryptOptions_defaultsOwnerPasswordAndValidatesKeyLength() {
        PdfSecurityCore.EncryptOptions opts = PdfSecurityCore.validateEncryptOptions(
                "secret123", "", true, false, false, 256);
        assertEquals("secret123", opts.userPassword);
        assertEquals("secret123", opts.ownerPassword);
        assertTrue(opts.allowPrint);
        assertFalse(opts.allowCopy);
        assertFalse(opts.allowModify);
        assertEquals(256, opts.keyLengthBits);

        PdfSecurityCore.EncryptOptions customOwner = PdfSecurityCore.validateEncryptOptions(
                "user", "owner", false, true, true, 128);
        assertEquals("owner", customOwner.ownerPassword);
        assertEquals(128, customOwner.keyLengthBits);

        assertThrows(IllegalArgumentException.class, () ->
                PdfSecurityCore.validateEncryptOptions("", "owner", true, true, false, 256));
        assertThrows(IllegalArgumentException.class, () ->
                PdfSecurityCore.validateEncryptOptions("user", "", true, true, false, 64));
    }

    @Test
    public void watermarkLayout_singlePositionsAndTiledCoverage() {
        PdfSecurityCore.WatermarkSpec spec = new PdfSecurityCore.WatermarkSpec(
                "仅供办理业务使用", true, PdfSecurityCore.POS_CENTER, 0.35f,
                0xFF6B7280, false, 0.05f, -30f, "");
        assertTrue(spec.isActive());
        assertEquals(50f, PdfSecurityCore.computeWatermarkFontSize(1000f, spec), 0.01f);
        assertEquals(12f, PdfSecurityCore.computeWatermarkFontSize(100f, spec), 0.01f);

        PdfSecurityCore.TextAnchor center = PdfSecurityCore.computeSingleAnchor(
                1000f, 800f, 200f, -40f, 10f, PdfSecurityCore.POS_CENTER);
        assertEquals(400f, center.x, 0.1f);

        PdfSecurityCore.TextAnchor br = PdfSecurityCore.computeSingleAnchor(
                1000f, 800f, 200f, -40f, 10f, PdfSecurityCore.POS_BOTTOM_RIGHT);
        assertTrue(br.x > 700f && br.y > 700f);

        PdfSecurityCore.TextAnchor tl = PdfSecurityCore.computeSingleAnchor(
                1000f, 800f, 200f, -40f, 10f, PdfSecurityCore.POS_TOP_LEFT);
        assertTrue(tl.x < 50f && tl.y < 100f);

        List<PdfSecurityCore.TextAnchor> tiles = PdfSecurityCore.computeTiledAnchors(1000f, 800f, 180f, 40f);
        assertTrue("Expected tiled grid to cover canvas", tiles.size() > 15);
    }

    @Test
    public void markedContentFilter_stripsTargetTagsAndPreservesNestedAndUnrelated() {
        List<PdfSecurityCore.StreamToken> tokens = Arrays.asList(
                op("q"),
                name("NormalLayer"), op("BMC"), op("BT"), op("ET"), op("EMC"),
                name(PdfSecurityCore.TAG_STAMP), op("BMC"),
                    op("q"),
                    name("Nested"), op("BMC"), op("Do"), op("EMC"),
                    op("Q"),
                op("EMC"),
                name(PdfSecurityCore.TAG_WATERMARK), raw("props"), op("BDC"),
                    op("Do"),
                op("EMC"),
                op("Q")
        );

        Map<String, Integer> counts = PdfSecurityCore.countMarkedContentTags(tokens);
        assertEquals(Integer.valueOf(1), counts.get("NormalLayer"));
        assertEquals(Integer.valueOf(1), counts.get(PdfSecurityCore.TAG_STAMP));
        assertEquals(Integer.valueOf(1), counts.get(PdfSecurityCore.TAG_WATERMARK));

        PdfSecurityCore.FilterResult res = PdfSecurityCore.stripMarkedContent(
                tokens, PdfSecurityCore.tagSet(PdfSecurityCore.TAG_STAMP, PdfSecurityCore.TAG_WATERMARK));
        assertEquals(2, res.removedBlocks);
        // Kept: q, NormalLayer, BMC, BT, ET, EMC, Q = 7 tokens
        assertEquals(7, res.keptRawTokens.size());
        assertEquals("q", res.keptRawTokens.get(0));
        assertEquals("Q", res.keptRawTokens.get(6));
    }

    @Test
    public void pngTextChunk_injectReadStripAndVerifySha256() throws IOException {
        byte[] minimalPng = buildMinimalPng();
        assertTrue(PdfSecurityCore.isPng(minimalPng));
        assertNull(PdfSecurityCore.readPngTextChunk(minimalPng, PdfSecurityCore.PNG_TEXT_KEY));

        String origSha = PdfSecurityCore.sha256Hex(minimalPng);
        PdfSecurityCore.StampMeta meta = new PdfSecurityCore.StampMeta(
                1, 1735600000000L, Arrays.asList("财务专用章", "张三签名"),
                "仅供内部审阅", 2, 1, origSha);
        String json = meta.toAsciiJson();
        // Verify JSON is strictly ASCII-safe for PNG tEXt chunk.
        for (int i = 0; i < json.length(); i++) {
            assertTrue(json.charAt(i) >= 0x20 && json.charAt(i) <= 0x7E);
        }

        byte[] injected = PdfSecurityCore.injectPngTextChunk(minimalPng, PdfSecurityCore.PNG_TEXT_KEY, json);
        String readBack = PdfSecurityCore.readPngTextChunk(injected, PdfSecurityCore.PNG_TEXT_KEY);
        assertNotNull(readBack);

        PdfSecurityCore.StampMeta parsed = PdfSecurityCore.StampMeta.fromAsciiJson(readBack);
        assertNotNull(parsed);
        assertEquals(2, parsed.stampCount);
        assertEquals(1, parsed.watermarkPageCount);
        assertEquals("仅供内部审阅", parsed.watermarkText);
        assertEquals(Arrays.asList("财务专用章", "张三签名"), parsed.stampLabels);
        assertEquals(origSha, parsed.payloadSha256);

        byte[] stripped = PdfSecurityCore.stripPngTextChunk(injected, PdfSecurityCore.PNG_TEXT_KEY);
        assertNull(PdfSecurityCore.readPngTextChunk(stripped, PdfSecurityCore.PNG_TEXT_KEY));
        assertEquals(origSha, PdfSecurityCore.sha256Hex(stripped));
    }

    private static PdfSecurityCore.StreamToken op(String name) {
        return new PdfSecurityCore.StreamToken(true, name, null, name);
    }

    private static PdfSecurityCore.StreamToken name(String cosName) {
        return new PdfSecurityCore.StreamToken(false, null, cosName, cosName);
    }

    private static PdfSecurityCore.StreamToken raw(Object obj) {
        return new PdfSecurityCore.StreamToken(false, null, null, obj);
    }

    private static byte[] buildMinimalPng() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A});
        byte[] ihdr = new byte[13];
        ihdr[3] = 1; // width = 1
        ihdr[7] = 1; // height = 1
        ihdr[8] = 8; // bit depth
        ihdr[9] = 6; // RGBA
        writeChunk(out, "IHDR", ihdr);
        writeChunk(out, "IEND", new byte[0]);
        return out.toByteArray();
    }

    private static void writeChunk(ByteArrayOutputStream out, String type, byte[] data) throws IOException {
        byte[] tb = type.getBytes(StandardCharsets.ISO_8859_1);
        out.write((data.length >>> 24) & 0xFF);
        out.write((data.length >>> 16) & 0xFF);
        out.write((data.length >>> 8) & 0xFF);
        out.write(data.length & 0xFF);
        out.write(tb);
        out.write(data);
        CRC32 crc = new CRC32();
        crc.update(tb);
        crc.update(data);
        int c = (int) crc.getValue();
        out.write((c >>> 24) & 0xFF);
        out.write((c >>> 16) & 0xFF);
        out.write((c >>> 8) & 0xFF);
        out.write(c & 0xFF);
    }
}
