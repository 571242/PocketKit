package cn.xianhua.pocketkit;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import cn.xianhua.pocketkit.media.GallerySaver;
import cn.xianhua.pocketkit.uvc.UvcVideoMode;
import cn.xianhua.pocketkit.uvc.ViewportTransform;

/** Pure JVM assertions for UVC monitor matrix transforms, video modes, gallery naming, and wiring. */
public final class UvcMonitorTest {

    private static final float EPS = 0.01f;

    public static void main(String[] args) throws Exception {
        testFitPreservesAspectRatio();
        testFillCoversViewportWithoutDistortion();
        testZoom169On4x3Source();
        testRotation90And270SwapAspect();
        testMirrorHorizontalAndVertical();
        testDegenerateSizesReturnIdentity();
        testStateTransitions();
        testVideoModes();
        testGalleryFileName();
        testManifestAndCatalogWiring(args.length == 0 ? Path.of(".") : Path.of(args[0]));
        System.out.println("UvcMonitorTest PASS");
    }

    private static void testFitPreservesAspectRatio() {
        // 2000x1000 screen (2:1) displaying 1920x1080 (16:9) in FIT mode -> 1777.78 x 1000 centered
        float[] m = ViewportTransform.computeMatrixValues(2000, 1000, 1920, 1080, ViewportTransform.State.initial());
        float[] tl = ViewportTransform.mapPoint(m, 0, 0);
        float[] br = ViewportTransform.mapPoint(m, 2000, 1000);
        float width = br[0] - tl[0];
        float height = br[1] - tl[1];
        approx(width / height, 1920f / 1080f, "FIT preserves 16:9 aspect ratio");
        approx(height, 1000f, "FIT fills height on wider screen");
        approx((tl[0] + br[0]) * 0.5f, 1000f, "FIT horizontally centered");
        approx((tl[1] + br[1]) * 0.5f, 500f, "FIT vertically centered");
    }

    private static void testFillCoversViewportWithoutDistortion() {
        // 2000x1000 screen displaying 1920x1080 in FILL mode -> 2000 x 1125 centered
        ViewportTransform.State fill = new ViewportTransform.State(ViewportTransform.ScaleMode.FILL, 0, false, false);
        float[] m = ViewportTransform.computeMatrixValues(2000, 1000, 1920, 1080, fill);
        float[] tl = ViewportTransform.mapPoint(m, 0, 0);
        float[] br = ViewportTransform.mapPoint(m, 2000, 1000);
        float width = br[0] - tl[0];
        float height = br[1] - tl[1];
        approx(width, 2000f, "FILL covers full width");
        approx(height, 1125f, "FILL scales height proportionally");
        approx(width / height, 1920f / 1080f, "FILL preserves 16:9 aspect ratio");
    }

    private static void testZoom169On4x3Source() {
        // 1920x1080 screen displaying 640x480 (4:3) in ZOOM_16_9 -> zooms to 1920 x 1440 (no distortion)
        ViewportTransform.State zoom = new ViewportTransform.State(ViewportTransform.ScaleMode.ZOOM_16_9, 0, false, false);
        float[] m = ViewportTransform.computeMatrixValues(1920, 1080, 640, 480, zoom);
        float[] tl = ViewportTransform.mapPoint(m, 0, 0);
        float[] br = ViewportTransform.mapPoint(m, 1920, 1080);
        float width = br[0] - tl[0];
        float height = br[1] - tl[1];
        approx(width, 1920f, "ZOOM_16_9 fills 16:9 box width");
        approx(height, 1440f, "ZOOM_16_9 preserves 4:3 source aspect");
        approx(width / height, 4f / 3f, "ZOOM_16_9 does not distort source");
    }

    private static void testRotation90And270SwapAspect() {
        ViewportTransform.State rot90 = new ViewportTransform.State(ViewportTransform.ScaleMode.FIT, 90, false, false);
        float[] m = ViewportTransform.computeMatrixValues(2000, 1000, 1920, 1080, rot90);
        float[] p00 = ViewportTransform.mapPoint(m, 0, 0);
        float[] p10 = ViewportTransform.mapPoint(m, 2000, 0);
        float[] p11 = ViewportTransform.mapPoint(m, 2000, 1000);
        float[] p01 = ViewportTransform.mapPoint(m, 0, 1000);
        float minX = Math.min(Math.min(p00[0], p10[0]), Math.min(p11[0], p01[0]));
        float maxX = Math.max(Math.max(p00[0], p10[0]), Math.max(p11[0], p01[0]));
        float minY = Math.min(Math.min(p00[1], p10[1]), Math.min(p11[1], p01[1]));
        float maxY = Math.max(Math.max(p00[1], p10[1]), Math.max(p11[1], p01[1]));
        float width = maxX - minX;
        float height = maxY - minY;
        approx(height, 1000f, "90deg FIT fits height");
        approx(width, 562.5f, "90deg FIT width is 9:16 of height");
        approx((minX + maxX) * 0.5f, 1000f, "90deg centered X");
        approx((minY + maxY) * 0.5f, 500f, "90deg centered Y");
    }

    private static void testMirrorHorizontalAndVertical() {
        ViewportTransform.State mh = new ViewportTransform.State(ViewportTransform.ScaleMode.FIT, 0, true, false);
        float[] m = ViewportTransform.computeMatrixValues(1920, 1080, 1920, 1080, mh);
        float[] tl = ViewportTransform.mapPoint(m, 0, 0);
        float[] tr = ViewportTransform.mapPoint(m, 1920, 0);
        approx(tl[0], 1920f, "H-mirror flips left to right");
        approx(tr[0], 0f, "H-mirror flips right to left");
        approx(tl[1], 0f, "H-mirror keeps top Y");

        ViewportTransform.State mv = new ViewportTransform.State(ViewportTransform.ScaleMode.FIT, 0, false, true);
        float[] m2 = ViewportTransform.computeMatrixValues(1920, 1080, 1920, 1080, mv);
        float[] tl2 = ViewportTransform.mapPoint(m2, 0, 0);
        float[] bl2 = ViewportTransform.mapPoint(m2, 0, 1080);
        approx(tl2[1], 1080f, "V-mirror flips top to bottom");
        approx(bl2[1], 0f, "V-mirror flips bottom to top");
        approx(tl2[0], 0f, "V-mirror keeps left X");
    }

    private static void testDegenerateSizesReturnIdentity() {
        float[] m = ViewportTransform.computeMatrixValues(0, 1080, 1920, 1080, ViewportTransform.State.initial());
        approx(m[0], 1f, "identity m00");
        approx(m[4], 1f, "identity m11");
        approx(m[8], 1f, "identity m22");
    }

    private static void testStateTransitions() {
        ViewportTransform.State s = ViewportTransform.State.initial();
        require(s.scaleMode == ViewportTransform.ScaleMode.FIT, "initial FIT");
        s = s.withNextScaleMode();
        require(s.scaleMode == ViewportTransform.ScaleMode.FILL, "next FILL");
        s = s.withNextScaleMode();
        require(s.scaleMode == ViewportTransform.ScaleMode.ZOOM_16_9, "next ZOOM_16_9");
        s = s.withNextScaleMode();
        require(s.scaleMode == ViewportTransform.ScaleMode.FIT, "wrap FIT");
        s = s.withNextRotation();
        require(s.rotationDegrees == 90, "rotate 90");
        s = s.withNextRotation().withNextRotation().withNextRotation();
        require(s.rotationDegrees == 0, "rotate wraps to 0");
        require(ViewportTransform.State.normalizeRotation(-90) == 270, "negative rotation normalized");
    }

    private static void testVideoModes() {
        require(UvcVideoMode.DEFAULTS.size() >= 4, "default UVC presets present");
        UvcVideoMode m = new UvcVideoMode(1920, 1080, 60, "MJPEG");
        require("1080p@60".equals(m.shortLabel()), "shortLabel");
        require(m.detailLabel().contains("1920×1080"), "detailLabel");
    }

    private static void testGalleryFileName() {
        String name = GallerySaver.buildPngFileName("PocketKit_UVC", 1700000000000L);
        require(name.startsWith("PocketKit_UVC_") && name.endsWith(".png"), "PNG filename format: " + name);
        String sanitized = GallerySaver.buildPngFileName("../bad/prefix!", 1700000000000L);
        require(!sanitized.contains("/") && !sanitized.contains(".."), "sanitized filename: " + sanitized);
    }

    private static void testManifestAndCatalogWiring(Path root) throws Exception {
        String manifest = Files.readString(root.resolve("app/src/main/AndroidManifest.xml"), StandardCharsets.UTF_8);
        require(manifest.contains("android:name=\".UvcMonitorActivity\""), "UvcMonitorActivity declared in manifest");
        require(manifest.contains("android:screenOrientation=\"sensorLandscape\""), "landscape orientation in manifest");
        String catalog = Files.readString(root.resolve("app/src/main/assets/selected-tools.json"), StandardCharsets.UTF_8);
        require(catalog.contains("\"id\": \"D04\"") && catalog.contains("\"module\": \"UvcMonitorActivity\""), "D04 in catalog");
        require(ToolCatalog.category("D04", "").equals("设备测量"), "D04 category mapped");
        require(ToolCatalog.keywords("D04").contains("UVC"), "D04 searchable by UVC");
    }

    private static void approx(float actual, float expected, String label) {
        if (Math.abs(actual - expected) > EPS) {
            throw new AssertionError(label + ": expected " + expected + " but got " + actual);
        }
    }

    private static void require(boolean condition, String label) {
        if (!condition) {
            throw new AssertionError(label);
        }
    }
}
