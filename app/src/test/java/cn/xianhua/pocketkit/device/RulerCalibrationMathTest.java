package cn.xianhua.pocketkit.device;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Pure JVM JUnit 4 unit tests for ruler DPI fallback, reference scaling,
 * clipping guard, drag calculation, and legacy calibration migration math.
 */
public final class RulerCalibrationMathTest {

    @Test
    public void resolveAxisDpiUsesValidYdpiWithinBounds() {
        assertEquals(420.5f, SensorMath.resolveAxisDpi(420.5f, 440), 1e-4f);
        assertEquals(100f, SensorMath.resolveAxisDpi(100f, 320), 1e-4f);
        assertEquals(800f, SensorMath.resolveAxisDpi(800f, 320), 1e-4f);
    }

    @Test
    public void resolveAxisDpiFallsBackToDensityDpiOrDefaultWhenOutOfBounds() {
        assertEquals(440f, SensorMath.resolveAxisDpi(0f, 440), 1e-4f);
        assertEquals(440f, SensorMath.resolveAxisDpi(99.9f, 440), 1e-4f);
        assertEquals(440f, SensorMath.resolveAxisDpi(800.1f, 440), 1e-4f);
        assertEquals(440f, SensorMath.resolveAxisDpi(Float.NaN, 440), 1e-4f);
        assertEquals(440f, SensorMath.resolveAxisDpi(Float.POSITIVE_INFINITY, 440), 1e-4f);

        // When densityDpi is also invalid (<= 0), fall back to 160f.
        assertEquals(160f, SensorMath.resolveAxisDpi(0f, 0), 1e-4f);
        assertEquals(160f, SensorMath.resolveAxisDpi(-50f, -1), 1e-4f);
    }

    @Test
    public void hardwarePxPerMmConvertsAndClampsToValidRange() {
        // Standard 406.4 ydpi -> 16.0 px/mm
        assertEquals(16.0f, SensorMath.hardwarePxPerMm(406.4f, 420), 1e-3f);
        // Out-of-bounds ydpi falls back to densityDpi=480 -> 480 / 25.4 = 18.8976 px/mm
        assertEquals(480f / 25.4f, SensorMath.hardwarePxPerMm(25.4f, 480), 1e-3f);
        // Very low DPI (160 -> 6.30 px/mm) clamps to MIN 8.0 px/mm
        assertEquals(SensorMath.RULER_MIN_PX_PER_MM, SensorMath.hardwarePxPerMm(0f, 0), 1e-4f);
        // Very high DPI (800 -> 31.496 px/mm) stays within MAX 32.0 px/mm
        assertEquals(800f / 25.4f, SensorMath.hardwarePxPerMm(800f, 480), 1e-3f);
        // Extremely high fallback densityDpi (960 -> 37.8 px/mm) clamps to MAX 32.0 px/mm
        assertEquals(SensorMath.RULER_MAX_PX_PER_MM, SensorMath.hardwarePxPerMm(900f, 960), 1e-4f);
    }

    @Test
    public void referenceScalingWorksForCardCoinsAndCustomLengths() {
        // ISO Card 85.60 mm
        assertEquals(16.0f, SensorMath.pxPerMm(1369.6f, 85.60f), 1e-3f);
        // RMB 1元 25.00 mm
        assertEquals(16.0f, SensorMath.pxPerMm(400.0f, 25.00f), 1e-3f);
        // RMB 5角 20.50 mm
        assertEquals(16.0f, SensorMath.pxPerMm(328.0f, 20.50f), 1e-3f);
        // RMB 1角 19.00 mm
        assertEquals(16.0f, SensorMath.pxPerMm(304.0f, 19.00f), 1e-3f);
        // US Quarter 24.26 mm
        assertEquals(16.0f, SensorMath.pxPerMm(388.16f, 24.26f), 1e-3f);
        // EUR 1€ 23.25 mm
        assertEquals(16.0f, SensorMath.pxPerMm(372.0f, 23.25f), 1e-3f);
        // Round-trip pxToMm
        assertEquals(25.00f, SensorMath.pxToMm(400.0f, 16.0f), 1e-3f);
    }

    @Test
    public void customReferenceMmValidationEnforcesRange() {
        assertTrue(SensorMath.isValidCustomReferenceMm(10.0f));
        assertTrue(SensorMath.isValidCustomReferenceMm(50.0f));
        assertTrue(SensorMath.isValidCustomReferenceMm(150.0f));

        assertFalse(SensorMath.isValidCustomReferenceMm(9.99f));
        assertFalse(SensorMath.isValidCustomReferenceMm(150.01f));
        assertFalse(SensorMath.isValidCustomReferenceMm(0f));
        assertFalse(SensorMath.isValidCustomReferenceMm(-25f));
        assertFalse(SensorMath.isValidCustomReferenceMm(Float.NaN));
        assertFalse(SensorMath.isValidCustomReferenceMm(Float.POSITIVE_INFINITY));
    }

    @Test
    public void clippingGuardAndSpacingRespectAvailableHeight() {
        // 85.60 mm * 16 px/mm = 1369.6 px -> fits in 1500 px
        assertTrue(SensorMath.canFitReference(85.60f, 16.0f, 1500f));
        assertFalse(SensorMath.isReferenceClipped(85.60f, 16.0f, 1500f));
        assertEquals(1369.6f, SensorMath.referenceSpacingPx(85.60f, 16.0f, 1500f), 1e-2f);

        // 85.60 mm * 16 px/mm = 1369.6 px -> clipped in 1000 px
        assertFalse(SensorMath.canFitReference(85.60f, 16.0f, 1000f));
        assertTrue(SensorMath.isReferenceClipped(85.60f, 16.0f, 1000f));
        assertEquals(1000f, SensorMath.referenceSpacingPx(85.60f, 16.0f, 1000f), 1e-2f);

        // Switching to RMB 1元 (25.00 mm) at same 16 px/mm = 400 px -> fits easily in 1000 px
        assertTrue(SensorMath.canFitReference(25.00f, 16.0f, 1000f));
        assertFalse(SensorMath.isReferenceClipped(25.00f, 16.0f, 1000f));
        assertEquals(400f, SensorMath.referenceSpacingPx(25.00f, 16.0f, 1000f), 1e-2f);
    }

    @Test
    public void draggedPxPerMmRespectsBoundsAndAvailableHeight() {
        // Dragging RMB 1元 (25 mm) to 400 px in 1000 px height -> 16.0 px/mm
        assertEquals(16.0f, SensorMath.draggedPxPerMm(400f, 25.0f, 1000f), 1e-3f);
        // Dragging beyond MAX_PX_PER_MM (32 px/mm -> 800 px for 25 mm) clamps to 32.0
        assertEquals(32.0f, SensorMath.draggedPxPerMm(950f, 25.0f, 1000f), 1e-3f);
        // Dragging below MIN_PX_PER_MM clamps to 8.0
        assertEquals(8.0f, SensorMath.draggedPxPerMm(50f, 25.0f, 1000f), 1e-3f);
        // Large reference (100 mm) in 1200 px height caps at fitMax = 12.0 px/mm
        assertEquals(12.0f, SensorMath.draggedPxPerMm(1500f, 100.0f, 1200f), 1e-3f);
    }

    @Test
    public void inferLegacyCalibratedHandlesMigrationSafely() {
        // Fresh install: no stored px_per_mm key
        assertFalse(SensorMath.inferLegacyCalibrated(false, 16.0f, 16.0f));
        assertFalse(SensorMath.inferLegacyCalibrated(false, 20.0f, 16.0f));
        // Stored key matches hardware default within tolerance
        assertFalse(SensorMath.inferLegacyCalibrated(true, 16.02f, 16.0f));
        // Stored key differs from hardware default -> migrated as calibrated
        assertTrue(SensorMath.inferLegacyCalibrated(true, 16.5f, 16.0f));
        assertTrue(SensorMath.inferLegacyCalibrated(true, 15.9f, 16.0f));
    }

    @Test
    public void formatCalibTextUsesExplicitCalibratedFlagAndReferenceLabel() {
        String uncal = RulerTool.formatCalibText(16.0f, false, "RMB 1元 (25.00 mm)");
        assertTrue(uncal.contains("16.00 px/mm"));
        assertTrue(uncal.contains("未校准"));
        assertFalse(uncal.contains("RMB 1元"));

        String cal = RulerTool.formatCalibText(16.0f, true, "RMB 1元 (25.00 mm)");
        assertTrue(cal.contains("16.00 px/mm"));
        assertTrue(cal.contains("已校准"));
        assertTrue(cal.contains("RMB 1元 (25.00 mm)"));
    }
}
