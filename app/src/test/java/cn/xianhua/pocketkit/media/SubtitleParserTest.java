package cn.xianhua.pocketkit.media;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import cn.xianhua.pocketkit.media.video.SubtitleParser;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class SubtitleParserTest {

    @Test
    public void parsesSrtWithBomCrlfAndHtmlTags() throws Exception {
        String srt = "\uFEFF1\r\n"
                + "00:00:01,500 --> 00:00:04,250\r\n"
                + "<i>Hello</i> <b>World</b> &amp; PocketKit\r\n"
                + "Second line\r\n\r\n"
                + "2\r\n"
                + "00:00:05,000 --> 00:00:07,000\r\n"
                + "你好，世界\r\n";

        List<SubtitleParser.Cue> cues = SubtitleParser.parse(
                new ByteArrayInputStream(srt.getBytes(StandardCharsets.UTF_8)));

        assertEquals(2, cues.size());
        assertEquals(1_500_000L, cues.get(0).startUs);
        assertEquals(4_250_000L, cues.get(0).endUs);
        assertEquals("Hello World & PocketKit\nSecond line", cues.get(0).text);

        assertEquals(5_000_000L, cues.get(1).startUs);
        assertEquals(7_000_000L, cues.get(1).endUs);
        assertEquals("你好，世界", cues.get(1).text);
    }

    @Test
    public void parsesWebVttWithHeaderNotesAndShortTimestamps() {
        String vtt = "WEBVTT - Example\n\n"
                + "NOTE This is a comment block\n"
                + "spanning two lines.\n\n"
                + "STYLE\n"
                + "::cue { color: white; }\n\n"
                + "intro\n"
                + "00:02.5 --> 00:05.00 align:center\n"
                + "First cue\n\n"
                + "01:02:03.456 --> 01:02:06.789\n"
                + "Late cue\n";

        List<SubtitleParser.Cue> cues = SubtitleParser.parse(vtt);
        assertEquals(2, cues.size());
        assertEquals(2_500_000L, cues.get(0).startUs);
        assertEquals(5_000_000L, cues.get(0).endUs);
        assertEquals("First cue", cues.get(0).text);

        long expectedStart = ((3600L + 120L + 3L) * 1000L + 456L) * 1000L;
        assertEquals(expectedStart, cues.get(1).startUs);
        assertEquals("Late cue", cues.get(1).text);
    }

    @Test
    public void activeTextAtHandlesGapsAndOverlappingCues() {
        String srt = "1\n00:00:01,000 --> 00:00:04,000\nLine A\n\n"
                + "2\n00:00:03,000 --> 00:00:05,000\nLine B\n";
        List<SubtitleParser.Cue> cues = SubtitleParser.parse(srt);

        assertNull(SubtitleParser.activeTextAt(cues, 500_000L));
        assertEquals("Line A", SubtitleParser.activeTextAt(cues, 1_000_000L));
        assertEquals("Line A\nLine B", SubtitleParser.activeTextAt(cues, 3_500_000L));
        assertEquals("Line B", SubtitleParser.activeTextAt(cues, 4_000_000L));
        assertNull(SubtitleParser.activeTextAt(cues, 5_000_000L));
        assertTrue(SubtitleParser.parse("").isEmpty());
    }
}
