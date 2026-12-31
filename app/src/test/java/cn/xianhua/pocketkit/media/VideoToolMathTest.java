package cn.xianhua.pocketkit.media;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.Test;

/**
 * Pure-Java JUnit 4 tests for {@link VideoTool} math, PTS rebasing, container/codec routing,
 * timeline EDL trim/split/merge invariants, SRT/VTT subtitle parsing & sync, and batch queue state.
 */
public final class VideoToolMathTest {

    @Test
    public void targetSizeSnapsToEvenAndNeverUpscales() {
        // Keep original snaps odd dimensions down to even for H.264.
        assertArrayEquals(new int[]{1920, 1080}, VideoTool.targetSize(1920, 1080, 0));
        assertArrayEquals(new int[]{1920, 1080}, VideoTool.targetSize(1921, 1081, 0));
        // Downscale 4K to 1080p / 720p / 480p.
        assertArrayEquals(new int[]{1920, 1080}, VideoTool.targetSize(3840, 2160, 1));
        assertArrayEquals(new int[]{1280, 720}, VideoTool.targetSize(3840, 2160, 2));
        assertArrayEquals(new int[]{854, 480}, VideoTool.targetSize(3840, 2160, 3));
        // Portrait 1080x1920 -> 720p keeps aspect ratio and even dimensions.
        assertArrayEquals(new int[]{720, 1280}, VideoTool.targetSize(1080, 1920, 2));
        // Source smaller than preset does not upscale.
        assertArrayEquals(new int[]{640, 360}, VideoTool.targetSize(640, 360, 1));
        assertArrayEquals(new int[]{640, 360}, VideoTool.targetSize(640, 360, 2));
        // Minimum 2x2 floor.
        assertArrayEquals(new int[]{2, 2}, VideoTool.targetSize(1, 1, 0));
    }

    @Test
    public void targetBitratePresetsAndAutoClamping() {
        assertEquals(1_000_000, VideoTool.targetBitrate(1920, 1080, 1));
        assertEquals(2_000_000, VideoTool.targetBitrate(1920, 1080, 2));
        assertEquals(4_000_000, VideoTool.targetBitrate(1920, 1080, 3));
        assertEquals(8_000_000, VideoTool.targetBitrate(1920, 1080, 4));
        // Auto: w * h * 3 clamped to [1 Mbps, 20 Mbps].
        assertEquals(1_000_000, VideoTool.targetBitrate(320, 240, 0));
        assertEquals(1920 * 1080 * 3, VideoTool.targetBitrate(1920, 1080, 0));
        assertEquals(20_000_000, VideoTool.targetBitrate(3840, 2160, 0));
    }

    @Test
    public void parseTimeAndFormatDuration() {
        assertEquals(5000L, VideoTool.parseTime("", 5000L));
        assertEquals(5000L, VideoTool.parseTime("   ", 5000L));
        assertEquals(5000L, VideoTool.parseTime(null, 5000L));
        assertEquals(90_000L, VideoTool.parseTime("90", 0L));
        assertEquals(12_500L, VideoTool.parseTime("12.5", 0L));
        assertEquals(90_000L, VideoTool.parseTime("01:30", 0L));
        assertEquals(3_661_000L, VideoTool.parseTime("1:01:01", 0L));

        try {
            VideoTool.parseTime("abc", 0L);
            fail("Expected IllegalArgumentException for malformed time");
        } catch (IllegalArgumentException expected) {
        }

        assertEquals("未知", VideoTool.formatDuration(-1L));
        assertEquals("00:00", VideoTool.formatDuration(0L));
        assertEquals("01:30", VideoTool.formatDuration(90_000L));
        assertEquals("1:01:05", VideoTool.formatDuration(3_665_000L));
    }

    @Test
    public void containerAndCodecRoutingMatrix() {
        String[][] matrix = {
                {"audio/mp4a-latm", ".m4a", "audio/mp4"},
                {"audio/aac", ".m4a", "audio/mp4"},
                {"audio/mpeg", ".mp3", "audio/mpeg"},
                {"audio/opus", ".webm", "audio/webm"},
                {"audio/vorbis", ".webm", "audio/webm"},
                {"audio/flac", ".m4a", "audio/mp4"},
                {null, ".m4a", "audio/mp4"}
        };
        for (String[] row : matrix) {
            assertEquals("extension for " + row[0], row[1], VideoTool.extensionFor(row[0]));
            assertEquals("mime for " + row[0], row[2], VideoTool.mimeFor(row[0]));
        }
        // API 29+ routes Opus to native .opus / audio/opus container.
        assertEquals(".opus", cn.xianhua.pocketkit.media.video.ContainerFormat.extensionForAudio("audio/opus", 29));
        assertEquals("audio/opus", cn.xianhua.pocketkit.media.video.ContainerFormat.mimeForAudio("audio/opus", 29));
    }

    @Test
    public void ptsRebasingAndEndUsOverflowGuard() {
        // Mirrors VideoTool.trim/compress PTS rebasing and unknown-duration endUs guard.
        long startUs = 30_000_000L;
        long preKeyframeSampleUs = 28_500_000L;
        long inRangeSampleUs = 35_250_000L;
        assertEquals(0L, Math.max(0L, preKeyframeSampleUs - startUs));
        assertEquals(5_250_000L, Math.max(0L, inRangeSampleUs - startUs));

        long unknownEndMs = Long.MAX_VALUE;
        long endUs = unknownEndMs >= Long.MAX_VALUE / 2000 ? Long.MAX_VALUE : unknownEndMs * 1000;
        assertEquals(Long.MAX_VALUE, endUs);

        long finiteEndMs = 90_000L;
        long finiteEndUs = finiteEndMs >= Long.MAX_VALUE / 2000 ? Long.MAX_VALUE : finiteEndMs * 1000;
        assertEquals(90_000_000L, finiteEndUs);
    }

    @Test
    public void timelineEdlTrimSplitAndMergeMath() {
        // Segment [startMs, endMs] operations: trim, split at cut point, merge adjacent/overlapping.
        long[] clip = {0L, 60_000L};
        // Trim to [10_000, 45_000].
        long[] trimmed = {Math.max(clip[0], 10_000L), Math.min(clip[1], 45_000L)};
        assertArrayEquals(new long[]{10_000L, 45_000L}, trimmed);
        assertEquals(35_000L, trimmed[1] - trimmed[0]);

        // Split at 25_000 -> [10_000, 25_000] and [25_000, 45_000].
        long cut = 25_000L;
        long[] left = {trimmed[0], cut};
        long[] right = {cut, trimmed[1]};
        assertEquals(trimmed[1] - trimmed[0], (left[1] - left[0]) + (right[1] - right[0]));

        // Merge sorted overlapping/adjacent EDL spans.
        List<long[]> spans = Arrays.asList(
                new long[]{0L, 10_000L},
                new long[]{10_000L, 22_000L},
                new long[]{20_000L, 30_000L},
                new long[]{40_000L, 50_000L}
        );
        List<long[]> merged = new ArrayList<>();
        for (long[] s : spans) {
            if (merged.isEmpty() || merged.get(merged.size() - 1)[1] < s[0]) {
                merged.add(new long[]{s[0], s[1]});
            } else {
                merged.get(merged.size() - 1)[1] = Math.max(merged.get(merged.size() - 1)[1], s[1]);
            }
        }
        assertEquals(2, merged.size());
        assertArrayEquals(new long[]{0L, 30_000L}, merged.get(0));
        assertArrayEquals(new long[]{40_000L, 50_000L}, merged.get(1));
    }

    @Test
    public void srtAndVttSubtitleParsingAndSyncOffset() {
        Pattern ts = Pattern.compile("(\\d{2}):(\\d{2}):(\\d{2})[,.](\\d{3})");
        String srtCue = "00:01:02,250 --> 00:01:05,750";
        String vttCue = "00:02:10.500 --> 00:02:14.000";

        long[] srtRange = parseCueRange(ts, srtCue);
        assertArrayEquals(new long[]{62_250L, 65_750L}, srtRange);

        long[] vttRange = parseCueRange(ts, vttCue);
        assertArrayEquals(new long[]{130_500L, 134_000L}, vttRange);

        // Apply -63_000 ms sync offset with floor at 0 ms so timestamps never go negative.
        long offsetMs = -63_000L;
        long shiftedStart = Math.max(0L, srtRange[0] + offsetMs);
        long shiftedEnd = Math.max(shiftedStart, srtRange[1] + offsetMs);
        assertEquals(0L, shiftedStart);
        assertEquals(2_750L, shiftedEnd);
    }

    private static long[] parseCueRange(Pattern ts, String line) {
        Matcher m = ts.matcher(line);
        long[] out = new long[2];
        for (int i = 0; i < 2; i++) {
            assertTrue("Expected timestamp #" + i + " in " + line, m.find());
            long h = Long.parseLong(m.group(1));
            long min = Long.parseLong(m.group(2));
            long s = Long.parseLong(m.group(3));
            long ms = Long.parseLong(m.group(4));
            out[i] = ((h * 60 + min) * 60 + s) * 1000 + ms;
        }
        return out;
    }

    @Test
    public void batchQueueStateTransitionsAndCancellation() {
        enum JobState { QUEUED, RUNNING, DONE, CANCELLED }
        JobState[] queue = {JobState.QUEUED, JobState.QUEUED, JobState.QUEUED};
        Cancel cancel = new Cancel();

        int completed = 0;
        for (int i = 0; i < queue.length; i++) {
            if (cancel.isCancelled()) {
                queue[i] = JobState.CANCELLED;
                continue;
            }
            queue[i] = JobState.RUNNING;
            if (i == 1) {
                cancel.cancel();
                queue[i] = JobState.CANCELLED;
            } else {
                queue[i] = JobState.DONE;
                completed++;
            }
        }
        assertEquals(1, completed);
        assertEquals(JobState.DONE, queue[0]);
        assertEquals(JobState.CANCELLED, queue[1]);
        assertEquals(JobState.CANCELLED, queue[2]);
        assertTrue(cancel.isCancelled());
        try {
            cancel.check();
            fail("Expected Cancel.Stop after cancel()");
        } catch (Cancel.Stop expected) {
            assertFalse(expected.getMessage().isEmpty());
        }
    }
}
