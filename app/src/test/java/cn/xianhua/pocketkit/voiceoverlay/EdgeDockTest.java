package cn.xianhua.pocketkit.voiceoverlay;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/** Pure-Java JUnit 4 tests for {@link EdgeDock}. */
public final class EdgeDockTest {

    @Test
    public void nearEdgeDetectsLeftRightAndMiddle() {
        assertEquals(-1, EdgeDock.nearEdge(0, 226, 1080, 24));
        assertEquals(-1, EdgeDock.nearEdge(24, 226, 1080, 24));
        assertEquals(1, EdgeDock.nearEdge(854, 226, 1080, 24));
        assertEquals(1, EdgeDock.nearEdge(830, 226, 1080, 24));
        assertEquals(0, EdgeDock.nearEdge(300, 226, 1080, 24));
    }

    @Test
    public void dockedXHandlesNormalAndSmallScreens() {
        assertEquals(0, EdgeDock.x(-1, 48, 1080));
        assertEquals(1032, EdgeDock.x(1, 48, 1080));
        assertEquals(0, EdgeDock.x(1, 48, 32));
    }

    @Test
    public void clampBoundsCoordinatesIncludingNegativeMax() {
        assertEquals(672, EdgeDock.clamp(1500, 720 - 48));
        assertEquals(0, EdgeDock.clamp(-20, 720));
        assertEquals(0, EdgeDock.clamp(100, -10));
        assertEquals(200, EdgeDock.clamp(200, 720));
    }

    @Test
    public void nearestPicksClosestScreenEdge() {
        assertEquals(1, EdgeDock.nearest(600, 226, 1080));
        assertEquals(-1, EdgeDock.nearest(0, 226, 1080));
        assertEquals(1, EdgeDock.nearest(540, 0, 1080));
        assertEquals(-1, EdgeDock.nearest(539, 0, 1080));
    }
}
