package cn.xianhua.pocketkit.pack.api;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** Pure JVM unit tests for PackManifest parsing and fail-closed compatibility validation. */
public final class PackManifestTest {

    private static final String VALID_MANIFEST = "{\n"
            + "  \"packId\": \"cn.xianhua.pocketkit.pack.sample\",\n"
            + "  \"packVersion\": 1,\n"
            + "  \"packVersionName\": \"1.0.0\",\n"
            + "  \"packApiVersion\": 1,\n"
            + "  \"minBaseVersionCode\": 60,\n"
            + "  \"tools\": [\n"
            + "    {\n"
            + "      \"id\": \"P901\",\n"
            + "      \"name\": \"示例资源插件\",\n"
            + "      \"category\": \"开发与文本\",\n"
            + "      \"description\": \"验证独立签名 APK 插件\",\n"
            + "      \"entryClass\": \"cn.xianhua.pocketkit.pack.sample.SamplePackTool\",\n"
            + "      \"keywords\": \"插件 示例\"\n"
            + "    }\n"
            + "  ]\n"
            + "}";

    @Test
    public void parsesAndValidatesWellFormedManifest() throws Exception {
        PackManifest manifest = PackManifest.parse(VALID_MANIFEST);
        manifest.validate(61);
        assertEquals("cn.xianhua.pocketkit.pack.sample", manifest.packId);
        assertEquals(1, manifest.packVersion);
        assertEquals("1.0.0", manifest.packVersionName);
        assertEquals(PackApiVersion.CURRENT, manifest.packApiVersion);
        assertEquals(60, manifest.minBaseVersionCode);
        assertEquals(1, manifest.tools.size());
        assertNotNull(manifest.findTool("P901"));
        assertTrue(PackApiVersion.isCompatible(PackApiVersion.CURRENT));
        assertFalse(PackApiVersion.isCompatible(0));
        assertFalse(PackApiVersion.isCompatible(PackApiVersion.CURRENT + 1));
    }

    @Test
    public void rejectsMissingRequiredFields() {
        assertParseFails("{}", PackValidationException.Code.MISSING_FIELD);
        assertParseFails("{\"packId\":\"a.b\",\"packVersion\":1,\"packVersionName\":\"1.0\",\"packApiVersion\":1}",
                PackValidationException.Code.MISSING_FIELD);
        assertParseFails("{\"packId\":\"a.b\",\"packVersion\":1,\"packVersionName\":\"1.0\",\"packApiVersion\":1,\"minBaseVersionCode\":60,\"tools\":[]}",
                PackValidationException.Code.EMPTY_TOOLS);
        assertParseFails("{\"packId\":\"../evil\",\"packVersion\":1,\"packVersionName\":\"1.0\",\"packApiVersion\":1,\"minBaseVersionCode\":60,"
                        + "\"tools\":[{\"id\":\"P1\",\"name\":\"n\",\"category\":\"c\",\"description\":\"d\",\"entryClass\":\"a.B\"}]}",
                PackValidationException.Code.INVALID_PACK_ID);
        assertParseFails("{\"packId\":\"a.b\",\"packVersion\":1,\"packVersionName\":\"1.0\",\"packApiVersion\":1,\"minBaseVersionCode\":60,"
                        + "\"tools\":[{\"id\":\"P1\",\"name\":\"n\",\"category\":\"c\",\"description\":\"d\",\"entryClass\":\"NoPackage\"}]}",
                PackValidationException.Code.INVALID_ENTRY_CLASS);
    }

    @Test
    public void rejectsDuplicateToolIds() {
        String duplicate = "{\"packId\":\"a.b\",\"packVersion\":1,\"packVersionName\":\"1.0\",\"packApiVersion\":1,\"minBaseVersionCode\":60,"
                + "\"tools\":["
                + "{\"id\":\"P1\",\"name\":\"n1\",\"category\":\"c\",\"description\":\"d\",\"entryClass\":\"a.B1\"},"
                + "{\"id\":\"P1\",\"name\":\"n2\",\"category\":\"c\",\"description\":\"d\",\"entryClass\":\"a.B2\"}"
                + "]}";
        assertParseFails(duplicate, PackValidationException.Code.DUPLICATE_TOOL_ID);
    }

    @Test
    public void rejectsMismatchedPackApiVersion() throws Exception {
        String mismatchedApi = VALID_MANIFEST.replace("\"packApiVersion\": 1", "\"packApiVersion\": 99");
        PackManifest manifest = PackManifest.parse(mismatchedApi);
        try {
            manifest.validate(61);
            fail("Expected UNSUPPORTED_API_VERSION");
        } catch (PackValidationException ex) {
            assertEquals(PackValidationException.Code.UNSUPPORTED_API_VERSION, ex.code);
        }
    }

    @Test
    public void rejectsMinBaseVersionCodeAboveHostVersion() throws Exception {
        String tooNew = VALID_MANIFEST.replace("\"minBaseVersionCode\": 60", "\"minBaseVersionCode\": 999");
        PackManifest manifest = PackManifest.parse(tooNew);
        try {
            manifest.validate(61);
            fail("Expected BASE_VERSION_TOO_OLD");
        } catch (PackValidationException ex) {
            assertEquals(PackValidationException.Code.BASE_VERSION_TOO_OLD, ex.code);
        }
    }

    private static void assertParseFails(String json, PackValidationException.Code expectedCode) {
        try {
            PackManifest.parse(json);
            fail("Expected " + expectedCode + " for " + json);
        } catch (PackValidationException ex) {
            assertEquals(expectedCode, ex.code);
        }
    }
}
