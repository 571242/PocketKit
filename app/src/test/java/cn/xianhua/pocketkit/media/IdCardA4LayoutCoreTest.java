package cn.xianhua.pocketkit.media;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** Pure JVM unit tests for {@link IdCardA4LayoutCore}. */
public final class IdCardA4LayoutCoreTest {

    @Test
    public void mmToPointsMatchesPdfA4AndId1Dimensions() {
        // PDRectangle.A4 is 595.27563 x 841.8898 pt.
        assertEquals(595.2756, IdCardA4LayoutCore.A4_WIDTH_PT, 0.01);
        assertEquals(841.8898, IdCardA4LayoutCore.A4_HEIGHT_PT, 0.01);

        // ISO/IEC 7810 ID-1: 85.6 x 53.98 mm -> 242.6457 x 153.0142 pt.
        assertEquals(242.6457, IdCardA4LayoutCore.mmToPoints(IdCardA4LayoutCore.ID1_WIDTH_MM), 0.01);
        assertEquals(153.0142, IdCardA4LayoutCore.mmToPoints(IdCardA4LayoutCore.ID1_HEIGHT_MM), 0.01);
    }

    @Test
    public void defaultId1LayoutIsCenteredWithBottomUpPdfCoordinates() {
        IdCardA4LayoutCore.PageLayout layout = IdCardA4LayoutCore.computeLayout(IdCardA4LayoutCore.CardPreset.ID1);

        assertEquals(IdCardA4LayoutCore.ID1_WIDTH_MM, layout.cardWidthMm, 1e-6);
        assertEquals(IdCardA4LayoutCore.ID1_HEIGHT_MM, layout.cardHeightMm, 1e-6);
        assertEquals(IdCardA4LayoutCore.DEFAULT_GAP_MM, layout.gapMm, 1e-6);

        // Horizontally centered on A4 (210 mm).
        double expectedLeft = (210.0 - 85.6) / 2.0;
        assertEquals(expectedLeft, layout.frontMm.x, 1e-6);
        assertEquals(expectedLeft, layout.backMm.x, 1e-6);

        // Vertically centered as a pair on A4 (297 mm).
        double expectedTop = (297.0 - (2 * 53.98 + 20.0)) / 2.0;
        assertEquals(expectedTop, layout.frontMm.y, 1e-6);
        assertEquals(expectedTop + 53.98 + 20.0, layout.backMm.y, 1e-6);
        assertEquals(expectedTop, 297.0 - layout.backMm.bottom(), 1e-6);

        // PDF coordinates are bottom-up: front card sits higher on the page than back card.
        assertTrue(layout.frontPt.y > layout.backPt.y);
        assertEquals(layout.frontPt.width, IdCardA4LayoutCore.mmToPoints(85.6), 1e-4);
        assertEquals(layout.frontPt.height, IdCardA4LayoutCore.mmToPoints(53.98), 1e-4);
        assertEquals(layout.backPt.y, IdCardA4LayoutCore.A4_HEIGHT_PT - IdCardA4LayoutCore.mmToPoints(layout.backMm.bottom()), 1e-4);
    }

    @Test
    public void computeCanvasSizeRespectsDefaultMaxPixelsAndAspectRatio() {
        long maxPixels = ImageIo.DEFAULT_MAX_PIXELS;
        int[] capped = IdCardA4LayoutCore.computeCanvasSize(300, maxPixels);
        assertTrue("Canvas width must be positive", capped[0] > 0);
        assertTrue("Canvas height must be positive", capped[1] > 0);
        assertTrue("Canvas pixels must not exceed DEFAULT_MAX_PIXELS",
                (long) capped[0] * capped[1] <= maxPixels);

        double expectedRatio = IdCardA4LayoutCore.A4_WIDTH_MM / IdCardA4LayoutCore.A4_HEIGHT_MM;
        double actualRatio = capped[0] / (double) capped[1];
        assertEquals(expectedRatio, actualRatio, 0.002);
        assertTrue("Effective DPI should stay high (~280+ DPI)", IdCardA4LayoutCore.effectiveDpi(capped[0]) >= 280);

        // Lower DPI (150) should not be clamped.
        int[] dpi150 = IdCardA4LayoutCore.computeCanvasSize(150, maxPixels);
        assertEquals(1240, dpi150[0]);
        assertEquals(1754, dpi150[1]);
    }

    @Test
    public void portraitPhotoAutoRotatesToLandscapeForHorizontalCard() {
        assertTrue(IdCardA4LayoutCore.shouldRotateToLandscape(1200, 1900, 85.6, 53.98));
        assertFalse(IdCardA4LayoutCore.shouldRotateToLandscape(1900, 1200, 85.6, 53.98));
        assertFalse(IdCardA4LayoutCore.shouldRotateToLandscape(1200, 1200, 85.6, 53.98));
        // Portrait target card should not rotate a portrait photo.
        assertFalse(IdCardA4LayoutCore.shouldRotateToLandscape(1200, 1900, 53.98, 85.6));

        int[] rotated = IdCardA4LayoutCore.orientedDimensions(1200, 1900, 85.6, 53.98);
        assertEquals(1900, rotated[0]);
        assertEquals(1200, rotated[1]);
    }

    @Test
    public void fitInsidePreservesAspectRatioWithoutClipping() {
        IdCardA4LayoutCore.RectD slot = new IdCardA4LayoutCore.RectD(62.2, 84.52, 85.6, 53.98);

        // Exact ID-1 aspect ratio fills the slot completely.
        IdCardA4LayoutCore.RectD exact = IdCardA4LayoutCore.fitInside(slot, 856, 540);
        assertEquals(slot.width, exact.width, 0.1);
        assertEquals(slot.height, exact.height, 0.1);

        // 4:3 full-frame fallback fits inside vertically and centers horizontally without stretching.
        IdCardA4LayoutCore.RectD fullFrame = IdCardA4LayoutCore.fitInside(slot, 1600, 1200);
        assertEquals(slot.height, fullFrame.height, 1e-6);
        assertEquals(slot.height * (4.0 / 3.0), fullFrame.width, 1e-6);
        assertTrue(fullFrame.x > slot.x);
        assertTrue(fullFrame.right() < slot.right());
    }

    @Test
    public void computePixelPlacementClampsSafelyWithinCanvas() {
        IdCardA4LayoutCore.PageLayout layout = IdCardA4LayoutCore.computeLayout(IdCardA4LayoutCore.CardPreset.ID1);
        int[] canvas = IdCardA4LayoutCore.computeCanvasSize(300, ImageIo.DEFAULT_MAX_PIXELS);
        IdCardA4LayoutCore.RectI frontPx = IdCardA4LayoutCore.computePixelPlacement(layout.frontMm, canvas[0], canvas[1]);
        IdCardA4LayoutCore.RectI backPx = IdCardA4LayoutCore.computePixelPlacement(layout.backMm, canvas[0], canvas[1]);

        assertTrue(frontPx.left > 0 && frontPx.right < canvas[0]);
        assertTrue(frontPx.top > 0 && frontPx.bottom < backPx.top);
        assertTrue(backPx.bottom < canvas[1]);
        assertEquals(frontPx.width(), backPx.width());
        assertEquals(frontPx.height(), backPx.height());

        // Out-of-bounds rectangle is clamped cleanly.
        IdCardA4LayoutCore.RectI clamped = IdCardA4LayoutCore.computePixelPlacement(
                new IdCardA4LayoutCore.RectD(-50, -50, 400, 500), 1000, 1414);
        assertEquals(0, clamped.left);
        assertEquals(0, clamped.top);
        assertEquals(1000, clamped.right);
        assertEquals(1414, clamped.bottom);
    }

    @Test
    public void customDimensionsParseAndClampSafely() {
        double[] parsed = IdCardA4LayoutCore.parseCustomSizeMm("88×60");
        assertNotNull(parsed);
        assertEquals(88.0, parsed[0], 1e-6);
        assertEquals(60.0, parsed[1], 1e-6);

        double[] parsedAscii = IdCardA4LayoutCore.parseCustomSizeMm("85.6 x 53.98");
        assertNotNull(parsedAscii);
        assertEquals(85.6, parsedAscii[0], 1e-6);
        assertEquals(53.98, parsedAscii[1], 1e-6);

        assertNull(IdCardA4LayoutCore.parseCustomSizeMm(""));
        assertNull(IdCardA4LayoutCore.parseCustomSizeMm("invalid"));
        assertNull(IdCardA4LayoutCore.parseCustomSizeMm("-10x50"));

        // Oversized custom dimensions are clamped inside A4 margins.
        IdCardA4LayoutCore.PageLayout clamped = IdCardA4LayoutCore.computeLayout(500.0, 500.0, 100.0);
        assertTrue(clamped.frontMm.x >= IdCardA4LayoutCore.MIN_MARGIN_MM - 1e-6);
        assertTrue(clamped.frontMm.right() <= IdCardA4LayoutCore.A4_WIDTH_MM - IdCardA4LayoutCore.MIN_MARGIN_MM + 1e-6);
        assertTrue(clamped.frontMm.y >= IdCardA4LayoutCore.MIN_MARGIN_MM - 1e-6);
        assertTrue(clamped.backMm.bottom() <= IdCardA4LayoutCore.A4_HEIGHT_MM - IdCardA4LayoutCore.MIN_MARGIN_MM + 1e-6);

        // NaN / negative fall back to ID-1 safely.
        IdCardA4LayoutCore.PageLayout fallback = IdCardA4LayoutCore.computeLayout(Double.NaN, -5.0, -1.0);
        assertEquals(IdCardA4LayoutCore.ID1_WIDTH_MM, fallback.cardWidthMm, 1e-6);
        assertEquals(IdCardA4LayoutCore.ID1_HEIGHT_MM, fallback.cardHeightMm, 1e-6);
    }

    @Test
    public void watermarkTextResolutionPrefersCustomAndSupportsDisable() {
        assertEquals(IdCardA4LayoutCore.WATERMARK_PRESETS[0],
                IdCardA4LayoutCore.resolveWatermarkText(0, ""));
        assertEquals("仅供自定义用途",
                IdCardA4LayoutCore.resolveWatermarkText(0, "  仅供自定义用途  "));
        assertEquals("",
                IdCardA4LayoutCore.resolveWatermarkText(IdCardA4LayoutCore.WATERMARK_PRESETS.length - 1, ""));
        assertEquals("覆盖无水印预设",
                IdCardA4LayoutCore.resolveWatermarkText(IdCardA4LayoutCore.WATERMARK_PRESETS.length - 1, "覆盖无水印预设"));
    }
}
