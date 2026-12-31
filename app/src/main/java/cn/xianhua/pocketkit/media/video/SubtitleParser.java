package cn.xianhua.pocketkit.media.video;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java parser for UTF-8 SubRip ({@code .srt}) and WebVTT ({@code .vtt}) subtitle files.
 */
public final class SubtitleParser {

    /**
     * Matches cue timestamp lines:
     * {@code 00:01:02,345 --> 00:01:05,678} or {@code 01:02.345 --> 01:05.678 align:center}
     */
    private static final Pattern TIMING_LINE = Pattern.compile(
            "^\\s*(?:(\\d{1,3}):)?(\\d{1,2}):(\\d{1,2})[,.](\\d{1,3})\\s*-->\\s*"
                    + "(?:(\\d{1,3}):)?(\\d{1,2}):(\\d{1,2})[,.](\\d{1,3})(?:\\s.*)?$");

    private static final Pattern HTML_TAG = Pattern.compile("<[^>]+>");

    public static final class Cue {
        public final long startUs;
        public final long endUs;
        public final String text;

        public Cue(long startUs, long endUs, String text) {
            this.startUs = startUs;
            this.endUs = endUs;
            this.text = text;
        }
    }

    private SubtitleParser() {
    }

    /** Parses UTF-8 SRT or WebVTT content from a stream. */
    public static List<Cue> parse(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            char[] buf = new char[4096];
            int n;
            while ((n = reader.read(buf)) != -1) {
                sb.append(buf, 0, n);
            }
        }
        return parse(sb.toString());
    }

    /** Parses UTF-8 SRT or WebVTT text into cues sorted by {@link Cue#startUs}. */
    public static List<Cue> parse(String raw) {
        if (raw == null || raw.isEmpty()) {
            return Collections.emptyList();
        }
        String content = raw;
        if (content.charAt(0) == '\uFEFF') {
            content = content.substring(1);
        }
        content = content.replace("\r\n", "\n").replace('\r', '\n');
        String[] lines = content.split("\n", -1);

        List<Cue> cues = new ArrayList<>();
        int i = 0;
        while (i < lines.length) {
            String line = lines[i].trim();
            if (line.isEmpty()) {
                i++;
                continue;
            }
            // Skip WebVTT header and NOTE / STYLE / REGION blocks.
            if (line.startsWith("WEBVTT") || line.startsWith("NOTE")
                    || line.startsWith("STYLE") || line.startsWith("REGION")) {
                i++;
                while (i < lines.length && !lines[i].trim().isEmpty()) {
                    i++;
                }
                continue;
            }

            Matcher matcher = TIMING_LINE.matcher(line);
            if (!matcher.matches()) {
                // Could be a numeric SRT cue index or WebVTT cue identifier; check next line.
                if (i + 1 < lines.length) {
                    Matcher next = TIMING_LINE.matcher(lines[i + 1].trim());
                    if (next.matches()) {
                        matcher = next;
                        i++;
                    } else {
                        i++;
                        continue;
                    }
                } else {
                    i++;
                    continue;
                }
            }

            long startUs = parseTimestampUs(
                    matcher.group(1), matcher.group(2), matcher.group(3), matcher.group(4));
            long endUs = parseTimestampUs(
                    matcher.group(5), matcher.group(6), matcher.group(7), matcher.group(8));
            i++;

            StringBuilder text = new StringBuilder();
            while (i < lines.length && !lines[i].trim().isEmpty()) {
                String cleaned = cleanLine(lines[i]);
                if (!cleaned.isEmpty()) {
                    if (text.length() > 0) {
                        text.append('\n');
                    }
                    text.append(cleaned);
                }
                i++;
            }

            if (endUs > startUs && text.length() > 0) {
                cues.add(new Cue(startUs, endUs, text.toString()));
            }
        }

        cues.sort(Comparator.comparingLong((Cue c) -> c.startUs).thenComparingLong(c -> c.endUs));
        return Collections.unmodifiableList(cues);
    }

    /**
     * Returns the combined subtitle text active at {@code timeUs}, or {@code null} when no cue is
     * active. Overlapping cues are joined with a newline in chronological order.
     */
    public static String activeTextAt(List<Cue> cues, long timeUs) {
        if (cues == null || cues.isEmpty() || timeUs < 0) {
            return null;
        }
        String first = null;
        StringBuilder multiple = null;
        for (int i = 0; i < cues.size(); i++) {
            Cue cue = cues.get(i);
            if (cue.startUs > timeUs) {
                break;
            }
            if (timeUs < cue.endUs) {
                if (first == null) {
                    first = cue.text;
                } else {
                    if (multiple == null) {
                        multiple = new StringBuilder(first);
                    }
                    multiple.append('\n').append(cue.text);
                }
            }
        }
        return multiple != null ? multiple.toString() : first;
    }

    private static long parseTimestampUs(String hours, String minutes, String seconds, String millis) {
        long h = hours == null ? 0L : Long.parseLong(hours);
        long m = Long.parseLong(minutes);
        long s = Long.parseLong(seconds);
        long ms = parseMillis(millis);
        return ((h * 3600L + m * 60L + s) * 1000L + ms) * 1000L;
    }

    private static long parseMillis(String digits) {
        if (digits.length() == 1) {
            return Long.parseLong(digits) * 100L;
        }
        if (digits.length() == 2) {
            return Long.parseLong(digits) * 10L;
        }
        return Long.parseLong(digits);
    }

    private static String cleanLine(String line) {
        String stripped = HTML_TAG.matcher(line).replaceAll("");
        stripped = stripped.replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&nbsp;", " ");
        return stripped.trim();
    }
}
