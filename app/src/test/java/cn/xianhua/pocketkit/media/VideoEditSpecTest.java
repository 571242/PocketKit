package cn.xianhua.pocketkit.media;

import org.junit.Test;

import java.util.Collections;
import java.util.List;

import cn.xianhua.pocketkit.media.video.ContainerFormat;
import cn.xianhua.pocketkit.media.video.SubtitleParser;
import cn.xianhua.pocketkit.media.video.VideoEditSpec;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class VideoEditSpecTest {

    @Test
    public void routesTrimAndRotationOnlyToLosslessFastPath() {
        VideoEditSpec trimOnly = new VideoEditSpec.Builder()
                .addSegment(null, 5_000L, 15_000L)
                .build();
        assertTrue(trimOnly.canUseLosslessFastPath());

        VideoEditSpec rotateOnly = new VideoEditSpec.Builder()
                .addSegment(null, 0L, 30_000L)
                .rotationDegrees(90)
                .build();
        assertTrue(rotateOnly.canUseLosslessFastPath());
    }

    @Test
    public void routesEffectsSpeedSubtitlesSplitAndMergeToTranscoder() {
        assertFalse(new VideoEditSpec.Builder()
                .addSegment(null, 0L, 10_000L)
                .forceReencode(true)
                .build().canUseLosslessFastPath());

        assertFalse(new VideoEditSpec.Builder()
                .addSegment(null, 0L, 10_000L)
                .addSegment(null, 20_000L, 30_000L)
                .build().canUseLosslessFastPath());

        assertFalse(new VideoEditSpec.Builder()
                .addSegment(null, 0L, 10_000L)
                .crop(new VideoEditSpec.CropRect(0.1f, 0.1f, 0.9f, 0.9f))
                .build().canUseLosslessFastPath());

        assertFalse(new VideoEditSpec.Builder()
                .addSegment(null, 0L, 10_000L)
                .flipHorizontal(true)
                .build().canUseLosslessFastPath());

        assertFalse(new VideoEditSpec.Builder()
                .addSegment(null, 0L, 10_000L)
                .speed(1.5f)
                .build().canUseLosslessFastPath());

        assertFalse(new VideoEditSpec.Builder()
                .addSegment(null, 0L, 10_000L)
                .subtitles(Collections.singletonList(new SubtitleParser.Cue(0L, 2_000_000L, "hi")))
                .build().canUseLosslessFastPath());
    }

    @Test
    public void containerFormatSelectsMatchingMuxerAndExtension() {
        assertEquals(ContainerFormat.MUXER_MPEG_4, ContainerFormat.muxerFormatForAudio("audio/mp4a-latm", 34));
        assertEquals(".m4a", ContainerFormat.extensionForAudio("audio/mp4a-latm", 34));
        assertEquals("audio/mp4", ContainerFormat.mimeForAudio("audio/mp4a-latm", 34));

        assertEquals(ContainerFormat.MUXER_OGG, ContainerFormat.muxerFormatForAudio("audio/opus", 29));
        assertEquals(".opus", ContainerFormat.extensionForAudio("audio/opus", 29));
        assertEquals(ContainerFormat.MUXER_WEBM, ContainerFormat.muxerFormatForAudio("audio/opus", 28));
        assertEquals(".webm", ContainerFormat.extensionForAudio("audio/opus", 28));

        assertEquals(ContainerFormat.MUXER_WEBM, ContainerFormat.muxerFormatForAudio("audio/vorbis", 34));
        assertEquals("audio/webm", ContainerFormat.mimeForAudio("audio/vorbis", 34));
    }

    @Test
    public void parsesSplitSegmentRanges() {
        List<long[]> ranges = VideoTool.parseSegmentRanges("00:00-00:10, 00:20-00:35", 60_000L);
        assertEquals(2, ranges.size());
        assertEquals(0L, ranges.get(0)[0]);
        assertEquals(10_000L, ranges.get(0)[1]);
        assertEquals(20_000L, ranges.get(1)[0]);
        assertEquals(35_000L, ranges.get(1)[1]);
    }
}
