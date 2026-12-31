package cn.xianhua.pocketkit.media;

import org.junit.Test;

import cn.xianhua.pocketkit.media.video.TimelineRebaser;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class TimelineRebaserTest {

    @Test
    public void rebasesAgainstSharedBaseWithoutClampingPreRollToZero() {
        TimelineRebaser rebaser = new TimelineRebaser(1.0f);
        // Suppose requested start is 10s, actual previous keyframe is 9.2s
        long firstSyncUs = 9_200_000L;
        rebaser.beginSegment(firstSyncUs);

        // Pre-roll sample before baseUs is dropped (-1), never clamped to 0
        assertEquals(-1L, rebaser.rebaseSample(9_100_000L));
        // Keyframe itself starts at 0, subsequent frames keep exact inter-frame deltas
        assertEquals(0L, rebaser.rebaseSample(9_200_000L));
        assertEquals(33_333L, rebaser.rebaseSample(9_233_333L));
        assertEquals(800_000L, rebaser.rebaseSample(10_000_000L));
    }

    @Test
    public void sharedBaseKeepsVideoAndAudioInSyncForNonZeroStartMs() {
        TimelineRebaser rebaser = new TimelineRebaser(1.0f);
        long startUs = 15_000_000L;
        rebaser.beginSegment(startUs);

        long videoOut = rebaser.rebaseSample(15_040_000L);
        long audioOut = rebaser.rebaseSample(15_040_000L);
        assertEquals(40_000L, videoOut);
        assertEquals(videoOut, audioOut);
    }

    @Test
    public void multiSegmentSplitAndMergeProducesContinuousMonotonicTimeline() {
        TimelineRebaser rebaser = new TimelineRebaser(1.0f);
        TimelineRebaser.MonotonicClock clock = new TimelineRebaser.MonotonicClock();

        // Segment 1: 10s .. 12s
        rebaser.beginSegment(10_000_000L);
        long p1 = clock.next(rebaser.rebaseSample(10_000_000L));
        long p2 = clock.next(rebaser.rebaseSample(12_000_000L));
        rebaser.endSegment(33_333L);

        // Segment 2: 30s .. 31s
        rebaser.beginSegment(30_000_000L);
        long p3 = clock.next(rebaser.rebaseSample(30_000_000L));
        long p4 = clock.next(rebaser.rebaseSample(31_000_000L));
        rebaser.endSegment(33_333L);

        assertEquals(0L, p1);
        assertEquals(2_000_000L, p2);
        assertEquals(2_033_333L, p3);
        assertEquals(3_033_333L, p4);
        assertTrue(p1 < p2 && p2 < p3 && p3 < p4);
    }

    @Test
    public void speedScalingAdjustsPtsAndProgressIsMonotonic() {
        TimelineRebaser fast = new TimelineRebaser(2.0f);
        fast.beginSegment(5_000_000L);
        assertEquals(0L, fast.rebaseSample(5_000_000L));
        assertEquals(1_000_000L, fast.rebaseSample(7_000_000L));

        TimelineRebaser slow = new TimelineRebaser(0.5f);
        slow.beginSegment(5_000_000L);
        assertEquals(4_000_000L, slow.rebaseSample(7_000_000L));

        TimelineRebaser.ProgressTracker tracker = new TimelineRebaser.ProgressTracker(10_000_000L);
        float a = tracker.update(2_500_000L);
        float b = tracker.update(2_000_000L); // out-of-order B-frame should not regress progress
        float c = tracker.update(12_000_000L);
        assertEquals(0.25f, a, 1e-4f);
        assertEquals(0.25f, b, 1e-4f);
        assertEquals(1.0f, c, 1e-4f);
    }
}
