package cn.xianhua.pocketkit.idphoto;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Pure-Java host-JVM unit tests for 300 DPI ID photo presets, pan-and-zoom crop bounds,
 * 4R print-sheet tile layout math, and edge flood-fill background replacement.
 */
public final class IdPhotoLayoutMathTest {

    @Test
    public void presetDimensionsMatch300DpiStandard() {
        assertEquals(1205, IdPhotoLayoutMath.mmToPx300Dpi(IdPhotoLayoutMath.SHEET_4R_WIDTH_MM));
        assertEquals(1795, IdPhotoLayoutMath.mmToPx300Dpi(IdPhotoLayoutMath.SHEET_4R_HEIGHT_MM));

        IdPhotoLayoutMath.Preset oneInch = IdPhotoLayoutMath.findPreset("one_inch");
        assertEquals(295, oneInch.widthPx);
        assertEquals(413, oneInch.heightPx);

        IdPhotoLayoutMath.Preset smallOneInch = IdPhotoLayoutMath.findPreset("small_one_inch");
        assertEquals(260, smallOneInch.widthPx);
        assertEquals(378, smallOneInch.heightPx);

        IdPhotoLayoutMath.Preset twoInch = IdPhotoLayoutMath.findPreset("two_inch");
        assertEquals(413, twoInch.widthPx);
        assertEquals(579, twoInch.heightPx);

        IdPhotoLayoutMath.Preset passport = IdPhotoLayoutMath.findPreset("passport_cn");
        assertEquals(390, passport.widthPx);
        assertEquals(567, passport.heightPx);

        IdPhotoLayoutMath.Preset visaUs = IdPhotoLayoutMath.findPreset("visa_us");
        assertEquals(602, visaUs.widthPx);
        assertEquals(602, visaUs.heightPx);

        // Fallback on unknown id returns first preset
        assertEquals("one_inch", IdPhotoLayoutMath.findPreset("unknown_id").id);
    }

    @Test
    public void cropBoundsStayInsideSourceUnderExtremePanAndZoom() {
        int srcW = 1600;
        int srcH = 1200;
        float aspect = IdPhotoLayoutMath.findPreset("one_inch").aspectRatio();

        // Extreme out-of-range state gets clamped cleanly
        IdPhotoLayoutMath.CropState extreme = new IdPhotoLayoutMath.CropState(100f, -5f, 9f);
        IdPhotoLayoutMath.CropState clamped = IdPhotoLayoutMath.clampState(srcW, srcH, aspect, extreme);
        assertEquals(IdPhotoLayoutMath.MAX_ZOOM, clamped.zoom, 1e-4f);

        IdPhotoLayoutMath.CropRect rect = IdPhotoLayoutMath.computeCropRect(srcW, srcH, aspect, clamped);
        assertTrue(rect.left >= 0f);
        assertTrue(rect.top >= 0f);
        assertTrue(rect.right <= srcW + 1e-3f);
        assertTrue(rect.bottom <= srcH + 1e-3f);
        assertEquals(aspect, rect.width() / rect.height(), 1e-2f);

        // Zoom below MIN_ZOOM clamps to MIN_ZOOM and covers full height on landscape source
        IdPhotoLayoutMath.CropState under = IdPhotoLayoutMath.clampState(
                srcW, srcH, aspect, new IdPhotoLayoutMath.CropState(0.2f, 0.5f, 0.5f));
        assertEquals(IdPhotoLayoutMath.MIN_ZOOM, under.zoom, 1e-4f);
        IdPhotoLayoutMath.CropRect cover = IdPhotoLayoutMath.computeCropRect(srcW, srcH, aspect, under);
        assertEquals(srcH, cover.height(), 1e-2f);
        assertEquals(aspect, cover.width() / cover.height(), 1e-2f);
    }

    @Test
    public void panAndZoomPreserveAnchorAndBounds() {
        int srcW = 1000;
        int srcH = 1500;
        float aspect = IdPhotoLayoutMath.findPreset("two_inch").aspectRatio();

        IdPhotoLayoutMath.CropState s = IdPhotoLayoutMath.CropState.centered();
        s = IdPhotoLayoutMath.zoomAroundFocus(srcW, srcH, aspect, s, 2.0f, 0.2f, -0.1f);
        assertEquals(2.0f, s.zoom, 1e-4f);
        // Zooming around right-upper focus shifts crop center slightly right and up
        assertTrue(s.centerXNorm > 0.5f);
        assertTrue(s.centerYNorm < 0.5f);

        // Dragging photo right moves crop window left (centerX decreases)
        float cxBefore = s.centerXNorm;
        s = IdPhotoLayoutMath.panByViewportDelta(srcW, srcH, aspect, s, 100f, 0f, 500f, 700f);
        assertTrue(s.centerXNorm < cxBefore);

        IdPhotoLayoutMath.CropRect rect = IdPhotoLayoutMath.computeCropRect(srcW, srcH, aspect, s);
        assertTrue(rect.left >= 0f && rect.top >= 0f && rect.right <= srcW && rect.bottom <= srcH);
    }

    @Test
    public void printSheet4RLayoutFitsAllPresetsWithoutOverlap() {
        for (IdPhotoLayoutMath.Preset preset : IdPhotoLayoutMath.PRESETS) {
            IdPhotoLayoutMath.PrintSheetLayout layout = IdPhotoLayoutMath.compute4RLayout(
                    preset, IdPhotoLayoutMath.DEFAULT_SHEET_MARGIN_PX, IdPhotoLayoutMath.DEFAULT_SHEET_GAP_PX);
            assertNotNull(layout);
            assertEquals(IdPhotoLayoutMath.SHEET_4R_WIDTH_PX, layout.sheetWidth);
            assertEquals(IdPhotoLayoutMath.SHEET_4R_HEIGHT_PX, layout.sheetHeight);
            assertTrue("Preset " + preset.id + " must fit >= 2 tiles on 4R", layout.count() >= 2);
            assertEquals(layout.cols * layout.rows, layout.count());

            for (int i = 0; i < layout.tiles.size(); i++) {
                IdPhotoLayoutMath.TileRect a = layout.tiles.get(i);
                assertTrue(a.left >= IdPhotoLayoutMath.DEFAULT_SHEET_MARGIN_PX);
                assertTrue(a.top >= IdPhotoLayoutMath.DEFAULT_SHEET_MARGIN_PX);
                assertTrue(a.right <= layout.sheetWidth - IdPhotoLayoutMath.DEFAULT_SHEET_MARGIN_PX);
                assertTrue(a.bottom <= layout.sheetHeight - IdPhotoLayoutMath.DEFAULT_SHEET_MARGIN_PX);
                assertEquals(layout.tileWidth, a.width());
                assertEquals(layout.tileHeight, a.height());

                for (int j = i + 1; j < layout.tiles.size(); j++) {
                    IdPhotoLayoutMath.TileRect b = layout.tiles.get(j);
                    boolean disjoint = a.right <= b.left || b.right <= a.left
                            || a.bottom <= b.top || b.bottom <= a.top;
                    assertTrue("Tiles must not overlap for " + preset.id, disjoint);
                }
            }
        }

        // Verify 1-inch fits at least 9 copies on 4R sheet (3x4 = 12 with default 24/18 spacing)
        IdPhotoLayoutMath.PrintSheetLayout oneInchSheet = IdPhotoLayoutMath.compute4RLayout(
                IdPhotoLayoutMath.findPreset("one_inch"),
                IdPhotoLayoutMath.DEFAULT_SHEET_MARGIN_PX,
                IdPhotoLayoutMath.DEFAULT_SHEET_GAP_PX);
        assertEquals(12, oneInchSheet.count());
        assertFalse(oneInchSheet.rotated);
    }

    @Test
    public void edgeFloodFillReplacesOuterBackgroundAndPreservesInnerWhite() {
        int w = 40, h = 40;
        int[] src = new int[w * h];
        int bgWhite = 0xFFF5F5F5;
        int darkOutline = 0xFF202020;
        int innerWhite = 0xFFF5F5F5;

        // Fill entire image with off-white background
        for (int i = 0; i < src.length; i++) src[i] = bgWhite;
        // Draw a closed dark ring (representing subject silhouette) from [10..29]x[10..29]
        // with an inner white patch (representing white shirt/eyes) at [14..25]x[14..25]
        for (int y = 10; y <= 29; y++) {
            for (int x = 10; x <= 29; x++) {
                boolean insideCore = x >= 14 && x <= 25 && y >= 14 && y <= 25;
                src[y * w + x] = insideCore ? innerWhite : darkOutline;
            }
        }

        int[] out = IdPhotoBackgroundReplacer.replaceBackground(
                src, w, h, IdPhotoBackgroundReplacer.COLOR_BLUE, 30);

        // Corner pixel (border-connected) must become solid blue
        assertEquals(IdPhotoBackgroundReplacer.COLOR_BLUE, out[0]);
        assertEquals(IdPhotoBackgroundReplacer.COLOR_BLUE, out[w - 1]);
        // Inner white pixel surrounded by dark ring must remain untouched
        assertEquals(innerWhite, out[20 * w + 20]);
        // Dark ring pixel remains dark
        assertEquals(darkOutline, out[12 * w + 12]);
    }
}
