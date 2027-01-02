package cn.xianhua.pocketkit.device;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import cn.xianhua.pocketkit.device.RulerTool.ScaleMode;
import org.junit.Test;

/**
 * Pure JVM JUnit 4 unit tests for RulerTool scale switching, metric-to-inch conversion,
 * 1/16" rounding, inch tick placement, vertical caliper delta clamping, and card placement.
 */
public final class RulerToolLogicTest {

    @Test
    public void scaleModeCyclesAndParsesPreferences() {
        assertEquals(ScaleMode.IMPERIAL, ScaleMode.METRIC.next());
        assertEquals(ScaleMode.DUAL, ScaleMode.IMPERIAL.next());
        assertEquals(ScaleMode.METRIC, ScaleMode.DUAL.next());

        assertEquals(ScaleMode.METRIC, ScaleMode.fromPref("metric"));
        assertEquals(ScaleMode.IMPERIAL, ScaleMode.fromPref("IMPERIAL"));
        assertEquals(ScaleMode.DUAL, ScaleMode.fromPref(" dual "));
        assertEquals(ScaleMode.METRIC, ScaleMode.fromPref(null));
        assertEquals(ScaleMode.METRIC, ScaleMode.fromPref("unknown"));
    }

    @Test
    public void metricToInchAndSixteenthTickPlacementAreAccurate() {
        assertEquals(0f, RulerTool.mmToInches(0f), 0.0001f);
        assertEquals(0f, RulerTool.mmToInches(-5f), 0.0001f);
        assertEquals(0f, RulerTool.mmToInches(Float.NaN), 0.0001f);
        assertEquals(1.0f, RulerTool.mmToInches(25.4f), 0.0001f);
        assertEquals(0.5f, RulerTool.mmToInches(12.7f), 0.0001f);
        assertEquals(2.0f, RulerTool.mmToInches(50.8f), 0.0001f);

        float pxPerMm = 16.5f;
        assertEquals(0f, RulerTool.inchSixteenthPx(0, pxPerMm), 0.0001f);
        assertEquals(25.4f * pxPerMm, RulerTool.inchSixteenthPx(16, pxPerMm), 0.001f);
        assertEquals(12.7f * pxPerMm, RulerTool.inchSixteenthPx(8, pxPerMm), 0.001f);
        assertEquals(6.35f * pxPerMm, RulerTool.inchSixteenthPx(4, pxPerMm), 0.001f);
        assertEquals(25.4f * 3f * pxPerMm, RulerTool.inchSixteenthPx(48, pxPerMm), 0.002f);
    }

    @Test
    public void formatNearestSixteenthReducesFractionsAndCarriesWholeInches() {
        assertEquals("0\"", RulerTool.formatNearestSixteenth(0f));
        assertEquals("0\"", RulerTool.formatNearestSixteenth(-0.25f));
        assertEquals("0\"", RulerTool.formatNearestSixteenth(Float.NaN));
        assertEquals("0\"", RulerTool.formatNearestSixteenth(0.02f)); // < 1/32"

        assertEquals("1/16\"", RulerTool.formatNearestSixteenth(1f / 16f));
        assertEquals("1/8\"", RulerTool.formatNearestSixteenth(2f / 16f));
        assertEquals("3/16\"", RulerTool.formatNearestSixteenth(3f / 16f));
        assertEquals("1/4\"", RulerTool.formatNearestSixteenth(4f / 16f));
        assertEquals("1/2\"", RulerTool.formatNearestSixteenth(8f / 16f));
        assertEquals("3/4\"", RulerTool.formatNearestSixteenth(12f / 16f));
        assertEquals("15/16\"", RulerTool.formatNearestSixteenth(15f / 16f));

        // Carry into next whole inch when rounding 15.7/16" -> 16/16" == 1"
        assertEquals("1\"", RulerTool.formatNearestSixteenth(15.7f / 16f));
        assertEquals("1\"", RulerTool.formatNearestSixteenth(1.0f));
        assertEquals("1 1/4\"", RulerTool.formatNearestSixteenth(1.25f));
        assertEquals("1 1/2\"", RulerTool.formatNearestSixteenth(1.50f));
        assertEquals("2\"", RulerTool.formatNearestSixteenth(1.98f));
        assertEquals("2 15/16\"", RulerTool.formatNearestSixteenth(2f + 15f / 16f));
    }

    @Test
    public void readoutFormattingMatchesSelectedScaleMode() {
        // 25.4 mm == 2.54 cm == 1.00 in == 1"
        assertEquals("25.4 mm", RulerTool.formatReadoutPrimary(25.4f, ScaleMode.METRIC));
        assertEquals("( 2.54 cm )", RulerTool.formatReadoutSecondary(25.4f, ScaleMode.METRIC));

        assertEquals("1.00 in", RulerTool.formatReadoutPrimary(25.4f, ScaleMode.IMPERIAL));
        assertEquals("≈ 1\"", RulerTool.formatReadoutSecondary(25.4f, ScaleMode.IMPERIAL));

        assertEquals("25.4 mm · 2.54 cm", RulerTool.formatReadoutPrimary(25.4f, ScaleMode.DUAL));
        assertEquals("1.00 in (1\")", RulerTool.formatReadoutSecondary(25.4f, ScaleMode.DUAL));

        // 31.75 mm == 1.25 in == 1 1/4"
        assertEquals("1.25 in", RulerTool.formatReadoutPrimary(31.75f, ScaleMode.IMPERIAL));
        assertEquals("≈ 1 1/4\"", RulerTool.formatReadoutSecondary(31.75f, ScaleMode.IMPERIAL));
        assertEquals("1.25 in (1 1/4\")", RulerTool.formatReadoutSecondary(31.75f, ScaleMode.DUAL));
    }

    @Test
    public void verticalCaliperDeltaClampsToUsableHeightAndIsOrderIndependent() {
        float usable = 1000f;
        float pxPerMm = 20f;

        assertEquals(20f, RulerTool.caliperDeltaMm(200f, 600f, usable, pxPerMm), 0.0001f);
        assertEquals(20f, RulerTool.caliperDeltaMm(600f, 200f, usable, pxPerMm), 0.0001f);
        assertEquals(0f, RulerTool.caliperDeltaMm(350f, 350f, usable, pxPerMm), 0.0001f);

        // Out-of-bounds coordinates clamp to [0, usable]
        assertEquals(50f, RulerTool.caliperDeltaMm(-120f, 1500f, usable, pxPerMm), 0.0001f);
        assertEquals(10f, RulerTool.caliperDeltaMm(-50f, 200f, usable, pxPerMm), 0.0001f);
        assertEquals(15f, RulerTool.caliperDeltaMm(700f, 1400f, usable, pxPerMm), 0.0001f);

        // Invalid dimensions safely yield 0
        assertEquals(0f, RulerTool.caliperDeltaMm(100f, 300f, 0f, pxPerMm), 0.0001f);
        assertEquals(0f, RulerTool.caliperDeltaMm(100f, 300f, usable, 0f), 0.0001f);
    }

    @Test
    public void caliperHandleSelectionPicksNearestAndSplitsOverlappedLines() {
        assertEquals(1, RulerTool.selectCaliperHandle(180f, 200f, 600f));
        assertEquals(2, RulerTool.selectCaliperHandle(580f, 200f, 600f));

        // When overlapped at 400f, dragging above picks line 1 and below picks line 2
        assertEquals(1, RulerTool.selectCaliperHandle(390f, 400f, 400f));
        assertEquals(2, RulerTool.selectCaliperHandle(410f, 400f, 400f));
    }

    @Test
    public void cardCenterYAvoidsSingleAndDualCursorLines() {
        float usable = 1000f;
        float cardH = 160f;
        float margin = 20f;
        float clearance = cardH / 2f + margin;

        // Single cursor near default center (480f) forces card to shift away
        float singleCy = RulerTool.pickCardCenterY(usable, cardH, margin, false, 480f, 480f);
        assertTrue("Card should avoid single cursor", Math.abs(singleCy - 480f) >= clearance);

        // Dual caliper lines at 420f and 540f -> card should move outside both lines
        float dualCy = RulerTool.pickCardCenterY(usable, cardH, margin, true, 420f, 540f);
        assertTrue("Card should avoid caliper y1", Math.abs(dualCy - 420f) >= clearance);
        assertTrue("Card should avoid caliper y2", Math.abs(dualCy - 540f) >= clearance);

        // Wide caliper span (100f to 900f) -> card fits cleanly inside the middle
        float wideCy = RulerTool.pickCardCenterY(usable, cardH, margin, true, 100f, 900f);
        assertTrue("Card should stay within usable bounds", wideCy >= clearance && wideCy <= usable - clearance);
        assertTrue("Card should avoid y1 in wide span", Math.abs(wideCy - 100f) >= clearance);
        assertTrue("Card should avoid y2 in wide span", Math.abs(wideCy - 900f) >= clearance);
    }

    @Test
    public void pickOverlayTopRespectsSafeTopInsetAndRelocatesWhenCursorOverlaps() {
        float safeTop = 80f;
        float usable = 1000f;
        float hudH = 200f;
        float topMargin = 24f;
        float bottomReserve = 76f;
        float cursorPad = 32f;

        // Cursor far from top -> HUD stays below safeTopInset
        float topSlot = RulerTool.pickOverlayTop(
                safeTop, usable, hudH, topMargin, bottomReserve, cursorPad, false, 600f, 600f);
        assertEquals(safeTop + topMargin, topSlot, 0.001f);

        // Single cursor overlapping top HUD -> relocates above bottom reserve
        float bottomSlot = RulerTool.pickOverlayTop(
                safeTop, usable, hudH, topMargin, bottomReserve, cursorPad, false, 180f, 180f);
        assertEquals(usable - hudH - bottomReserve, bottomSlot, 0.001f);

        // Caliper cursor y2 overlapping top HUD -> relocates above bottom reserve
        float caliperBottomSlot = RulerTool.pickOverlayTop(
                safeTop, usable, hudH, topMargin, bottomReserve, cursorPad, true, 700f, 220f);
        assertEquals(usable - hudH - bottomReserve, caliperBottomSlot, 0.001f);

        // Very short split-screen height where bottom slot is not below top slot -> stays at top
        float tightSlot = RulerTool.pickOverlayTop(
                safeTop, 300f, hudH, topMargin, bottomReserve, cursorPad, false, 150f, 150f);
        assertEquals(safeTop + topMargin, tightSlot, 0.001f);
    }

    @Test
    public void cardCenterYRespectsSafeTopInset() {
        float usable = 1000f;
        float cardH = 160f;
        float margin = 20f;
        float topInset = 120f;
        float minCenter = topInset + cardH / 2f + margin;

        // Single cursor near bottom-middle pushing card upward must not cross safeTopInset
        float singleCy = RulerTool.pickCardCenterY(
                usable, cardH, margin, topInset, Float.NaN, Float.NaN, false, 480f, 480f);
        assertTrue("Card top must clear safeTopInset + margin", singleCy >= minCenter);

        // Caliper lines near bottom pushing card to minCenter must still clear safeTopInset
        float caliperCy = RulerTool.pickCardCenterY(
                usable, cardH, margin, topInset, Float.NaN, Float.NaN, true, 500f, 800f);
        assertTrue("Caliper card top must clear safeTopInset + margin", caliperCy >= minCenter);
    }

    @Test
    public void cardCenterYAvoidsTopAndBottomLevelHud() {
        float usable = 1200f;
        float cardH = 176f;
        float margin = 28f;
        float topInset = 90f;
        float hudH = 220f;
        float clearance = cardH / 2f + margin;

        // Top HUD [114, 334] with single cursor at 560 -> card should avoid both HUD and cursor
        float topHudTop = RulerTool.pickOverlayTop(
                topInset, usable, hudH, 24f, 76f, 32f, false, 560f, 560f);
        float topHudBottom = topHudTop + hudH;
        float singleCy = RulerTool.pickCardCenterY(
                usable, cardH, margin, topInset, topHudTop, topHudBottom, false, 560f, 560f);
        assertTrue("Card should clear single cursor", Math.abs(singleCy - 560f) >= clearance);
        assertTrue("Card should not overlap top HUD",
                singleCy + cardH / 2f <= topHudTop || singleCy - cardH / 2f >= topHudBottom);

        // Cursor near top (180) moves HUD to bottom [904, 1124]; caliper y2 at 720 -> card clears both
        float bottomHudTop = RulerTool.pickOverlayTop(
                topInset, usable, hudH, 24f, 76f, 32f, true, 180f, 720f);
        float bottomHudBottom = bottomHudTop + hudH;
        assertTrue("HUD should relocate to bottom", bottomHudTop > topInset + 24f);
        float caliperCy = RulerTool.pickCardCenterY(
                usable, cardH, margin, topInset, bottomHudTop, bottomHudBottom, true, 180f, 720f);
        assertTrue("Card should clear caliper y1", Math.abs(caliperCy - 180f) >= clearance);
        assertTrue("Card should clear caliper y2", Math.abs(caliperCy - 720f) >= clearance);
        assertTrue("Card should not overlap bottom HUD",
                caliperCy + cardH / 2f <= bottomHudTop || caliperCy - cardH / 2f >= bottomHudBottom);
    }

    @Test
    public void cardCenterYAvoidsSensorNotice() {
        float usable = 900f;
        float cardH = 176f;
        float margin = 28f;
        float topInset = 80f;
        float noticeH = 68f;
        float clearance = cardH / 2f + margin;

        // Sensor notice stays at top [104, 172], cursor near 430 -> card avoids both
        float noticeTop = RulerTool.pickOverlayTop(
                topInset, usable, noticeH, 24f, 76f, 24f, false, 430f, 430f);
        float noticeBottom = noticeTop + noticeH;
        float cy = RulerTool.pickCardCenterY(
                usable, cardH, margin, topInset, noticeTop, noticeBottom, false, 430f, 430f);
        assertTrue("Card should clear cursor", Math.abs(cy - 430f) >= clearance);
        assertTrue("Card should clear sensor notice",
                cy + cardH / 2f <= noticeTop || cy - cardH / 2f >= noticeBottom);
    }

    @Test
    public void cardCenterYTightHeightPrefersZeroOverlayOverlapAndClampsSafely() {
        // Space fits HUD + card without overlap, though cursor cannot also be cleared
        float usable = 520f;
        float cardH = 160f;
        float margin = 20f;
        float topInset = 40f;
        float hudTop = 60f;
        float hudBottom = 260f;
        float cy = RulerTool.pickCardCenterY(
                usable, cardH, margin, topInset, hudTop, hudBottom, false, 360f, 360f);
        assertTrue("Card should stay within safe vertical bounds",
                cy >= topInset + cardH / 2f + margin && cy <= usable - cardH / 2f - margin);
        assertTrue("Card should prefer zero overlap with HUD in tight height",
                cy - cardH / 2f >= hudBottom || cy + cardH / 2f <= hudTop);

        // Extreme split-screen where minCenter >= maxCenter -> centers inside [topInset, usable]
        float extremeCy = RulerTool.pickCardCenterY(
                220f, 160f, 20f, 60f, 80f, 180f, false, 140f, 140f);
        assertEquals((60f + 220f) * 0.5f, extremeCy, 0.001f);
    }

    @Test
    public void horizontalSpansOverlapDetectsIntersectionOnly() {
        assertTrue(RulerTool.horizontalSpansOverlap(100f, 300f, 200f, 400f));
        assertTrue(RulerTool.horizontalSpansOverlap(100f, 300f, 120f, 280f));
        // Touching edges or separated on wide screens do not overlap
        assertFalse(RulerTool.horizontalSpansOverlap(100f, 300f, 300f, 500f));
        assertFalse(RulerTool.horizontalSpansOverlap(500f, 700f, 100f, 300f));
        assertFalse(RulerTool.horizontalSpansOverlap(Float.NaN, 300f, 100f, 400f));
    }
}
