package cn.xianhua.pocketkit.device;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Pure JVM JUnit 4 tests for RulerTool edge-tilt, relative-zero wrapping,
 * level-lock detection, and three-point protractor math in {@link SensorMath}.
 */
public final class SensorMathRulerTest {

    @Test
    public void edgeTiltComputesCardinalsAndHandlesInvalidInputs() {
        assertEquals(0f, SensorMath.edgeTiltDeg(new float[]{0f, 9.8f, 0f}), 1e-3f);
        assertEquals(90f, SensorMath.edgeTiltDeg(new float[]{9.8f, 0f, 0f}), 1e-3f);
        assertEquals(-90f, SensorMath.edgeTiltDeg(new float[]{-9.8f, 0f, 0f}), 1e-3f);
        assertEquals(180f, SensorMath.edgeTiltDeg(new float[]{0f, -9.8f, 0f}), 1e-3f);
        assertEquals(45f, SensorMath.edgeTiltDeg(new float[]{7f, 7f, 0f}), 1e-3f);
        assertEquals(-45f, SensorMath.edgeTiltDeg(new float[]{-7f, 7f, 0f}), 1e-3f);

        assertEquals(0f, SensorMath.edgeTiltDeg(null), 1e-6f);
        assertEquals(0f, SensorMath.edgeTiltDeg(new float[]{1f}), 1e-6f);
        assertEquals(0f, SensorMath.edgeTiltDeg(new float[]{0f, 0f, 9.8f}), 1e-6f);
        assertEquals(0f, SensorMath.edgeTiltDeg(new float[]{Float.NaN, 1f, 0f}), 1e-6f);
    }

    @Test
    public void relativeZeroWrappingAndSignedSmoothingAcrossBoundary() {
        assertEquals(0f, SensorMath.wrapSignedAngle(0f), 1e-6f);
        assertEquals(180f, SensorMath.wrapSignedAngle(180f), 1e-6f);
        assertEquals(180f, SensorMath.wrapSignedAngle(-180f), 1e-6f);
        assertEquals(-179f, SensorMath.wrapSignedAngle(181f), 1e-4f);
        assertEquals(179f, SensorMath.wrapSignedAngle(-181f), 1e-4f);
        assertEquals(0f, SensorMath.wrapSignedAngle(Float.POSITIVE_INFINITY), 1e-6f);

        // Relative zero across ±180° seam
        assertEquals(-2f, SensorMath.relativeAngle(179f, -179f), 1e-3f);
        assertEquals(2f, SensorMath.relativeAngle(-179f, 179f), 1e-3f);
        assertEquals(15f, SensorMath.relativeAngle(25f, 10f), 1e-3f);
        assertEquals(-15f, SensorMath.relativeAngle(-5f, 10f), 1e-3f);

        // Smooth signed angle crosses ±180° via shortest path
        assertEquals(180f, Math.abs(SensorMath.smoothSignedAngle(179f, -179f, 0.5f)), 1e-2f);
        assertEquals(15f, SensorMath.smoothSignedAngle(10f, 20f, 0.5f), 1e-3f);
    }

    @Test
    public void levelLockDetectsCardinalsWithinHalfDegree() {
        assertTrue(SensorMath.isLevelLocked(0f, 0.5f));
        assertTrue(SensorMath.isLevelLocked(0.49f, 0.5f));
        assertTrue(SensorMath.isLevelLocked(-0.5f, 0.5f));
        assertTrue(SensorMath.isLevelLocked(89.6f, 0.5f));
        assertTrue(SensorMath.isLevelLocked(-90.4f, 0.5f));
        assertTrue(SensorMath.isLevelLocked(179.7f, 0.5f));
        assertTrue(SensorMath.isLevelLocked(-179.6f, 0.5f));

        assertFalse(SensorMath.isLevelLocked(0.6f, 0.5f));
        assertFalse(SensorMath.isLevelLocked(45f, 0.5f));
        assertFalse(SensorMath.isLevelLocked(89.3f, 0.5f));
        assertFalse(SensorMath.isLevelLocked(0f, -0.1f));

        assertEquals(0f, SensorMath.signedOffsetFromCardinal(90f), 1e-4f);
        assertEquals(0.4f, SensorMath.signedOffsetFromCardinal(90.4f), 1e-3f);
        assertEquals(-0.4f, SensorMath.signedOffsetFromCardinal(89.6f), 1e-3f);
        assertEquals(-0.3f, SensorMath.signedOffsetFromCardinal(-0.3f), 1e-3f);
    }

    @Test
    public void threePointRayAnglesSupplementaryAndSnap() {
        assertEquals(0f, SensorMath.rayAngleDeg(0f, 0f, 10f, 0f), 1e-3f);
        assertEquals(90f, SensorMath.rayAngleDeg(0f, 0f, 0f, 10f), 1e-3f);
        assertEquals(180f, SensorMath.rayAngleDeg(0f, 0f, -10f, 0f), 1e-3f);
        assertEquals(270f, SensorMath.rayAngleDeg(0f, 0f, 0f, -10f), 1e-3f);
        assertEquals(0f, SensorMath.rayAngleDeg(5f, 5f, 5f, 5f), 1e-6f);

        assertEquals(90f, SensorMath.angleBetweenPoints(0f, 0f, 10f, 0f, 0f, 10f), 1e-3f);
        assertEquals(180f, SensorMath.angleBetweenPoints(10f, 10f, 20f, 10f, 0f, 10f), 1e-3f);
        assertEquals(0f, SensorMath.angleBetweenPoints(0f, 0f, 10f, 0f, 20f, 0f), 1e-3f);
        assertEquals(45f, SensorMath.angleBetweenPoints(0f, 0f, 10f, 0f, 10f, 10f), 1e-3f);
        assertEquals(0f, SensorMath.angleBetweenPoints(0f, 0f, 0f, 0f, 10f, 0f), 1e-6f);

        assertEquals(135f, SensorMath.supplementaryAngle(45f), 1e-3f);
        assertEquals(90f, SensorMath.supplementaryAngle(90f), 1e-3f);
        assertEquals(0f, SensorMath.supplementaryAngle(180f), 1e-3f);
        assertEquals(180f, SensorMath.supplementaryAngle(-5f), 1e-3f);

        assertEquals(45f, SensorMath.snapAngleDeg(46.9f, 5f), 1e-3f);
        assertEquals(50f, SensorMath.snapAngleDeg(47.6f, 5f), 1e-3f);
        assertEquals(12.3f, SensorMath.snapAngleDeg(12.3f, 0f), 1e-3f);
    }
}
