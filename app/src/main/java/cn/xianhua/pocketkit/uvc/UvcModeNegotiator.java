package cn.xianhua.pocketkit.uvc;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Pure-Java UVC video mode model and negotiation planner.
 *
 * <p>Negotiates 1080p@60/30 MJPEG first, then gracefully falls back to 720p MJPEG,
 * 720p YUYV, and VGA modes when a capture card (such as MS2109 or MS2130) rejects
 * higher bandwidth or unsupported combinations.
 */
public final class UvcModeNegotiator {
    public static final int FORMAT_YUYV = 0;
    public static final int FORMAT_MJPEG = 1;

    // libuvc / UVCCamera nativeGetSupportedSize JSON format type codes.
    public static final int UVC_TYPE_YUYV = 4;
    public static final int UVC_TYPE_MJPEG = 6;

    public static final class VideoMode {
        public final int width;
        public final int height;
        public final int fps;
        public final int frameFormat;

        public VideoMode(int width, int height, int fps, int frameFormat) {
            this.width = width;
            this.height = height;
            this.fps = fps;
            this.frameFormat = frameFormat;
        }

        public String formatName() {
            return frameFormat == FORMAT_MJPEG ? "MJPEG" : "YUYV";
        }

        public String label() {
            return String.format(Locale.US, "%dx%d · %dfps · %s", width, height, fps, formatName());
        }

        public String shortBadge() {
            return String.format(Locale.US, "%dp%d %s", height, fps, formatName());
        }

        public boolean sameResolutionAndFormat(VideoMode other) {
            return other != null
                    && width == other.width
                    && height == other.height
                    && frameFormat == other.frameFormat;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof VideoMode)) return false;
            VideoMode that = (VideoMode) o;
            return width == that.width
                    && height == that.height
                    && fps == that.fps
                    && frameFormat == that.frameFormat;
        }

        @Override
        public int hashCode() {
            return Objects.hash(width, height, fps, frameFormat);
        }

        @Override
        public String toString() {
            return label();
        }
    }

    private static final List<VideoMode> STANDARD_FALLBACKS = Collections.unmodifiableList(buildDefaults());

    private UvcModeNegotiator() {}

    private static List<VideoMode> buildDefaults() {
        List<VideoMode> list = new ArrayList<>();
        list.add(new VideoMode(1920, 1080, 60, FORMAT_MJPEG));
        list.add(new VideoMode(1920, 1080, 30, FORMAT_MJPEG));
        list.add(new VideoMode(1280, 720, 60, FORMAT_MJPEG));
        list.add(new VideoMode(1280, 720, 30, FORMAT_MJPEG));
        list.add(new VideoMode(1280, 720, 30, FORMAT_YUYV));
        list.add(new VideoMode(640, 480, 30, FORMAT_MJPEG));
        list.add(new VideoMode(640, 480, 30, FORMAT_YUYV));
        return list;
    }

    public static List<VideoMode> standardFallbacks() {
        return STANDARD_FALLBACKS;
    }

    /**
     * Parses the JSON string returned by {@code UVCCamera.getSupportedSize()} into a list of
     * {@link VideoMode} candidates (60fps + 30fps for MJPEG >= 720p, 30fps for YUYV / lower modes).
     */
    public static List<VideoMode> parseSupportedModes(String supportedJson) {
        if (supportedJson == null || supportedJson.trim().isEmpty()) {
            return Collections.emptyList();
        }
        LinkedHashSet<VideoMode> found = new LinkedHashSet<>();
        try {
            JSONObject root = new JSONObject(supportedJson);
            JSONArray formats = root.optJSONArray("formats");
            if (formats == null) return Collections.emptyList();
            for (int i = 0; i < formats.length(); i++) {
                JSONObject fmt = formats.optJSONObject(i);
                if (fmt == null) continue;
                int type = fmt.optInt("type", -1);
                int frameFormat;
                if (type == UVC_TYPE_MJPEG) {
                    frameFormat = FORMAT_MJPEG;
                } else if (type == UVC_TYPE_YUYV) {
                    frameFormat = FORMAT_YUYV;
                } else {
                    continue;
                }
                JSONArray sizes = fmt.optJSONArray("size");
                if (sizes == null) continue;
                for (int j = 0; j < sizes.length(); j++) {
                    String raw = sizes.optString(j, "");
                    int x = raw.indexOf('x');
                    if (x <= 0 || x >= raw.length() - 1) continue;
                    try {
                        int w = Integer.parseInt(raw.substring(0, x).trim());
                        int h = Integer.parseInt(raw.substring(x + 1).trim());
                        if (w < 160 || h < 120 || w > 3840 || h > 2160) continue;
                        if (frameFormat == FORMAT_MJPEG && w >= 1280) {
                            found.add(new VideoMode(w, h, 60, frameFormat));
                        }
                        found.add(new VideoMode(w, h, 30, frameFormat));
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
        } catch (JSONException ignored) {
            return Collections.emptyList();
        }
        List<VideoMode> result = new ArrayList<>(found);
        Collections.sort(result, modeComparator());
        return result;
    }

    /**
     * Builds an ordered list of candidate modes to attempt against the UVC device.
     *
     * <p>Order:
     * <ol>
     *   <li>Explicitly requested {@code preferred} mode (if non-null)</li>
     *   <li>Standard priority modes (1080p60/30 MJPEG -> 720p60/30 MJPEG -> 720p30 YUYV -> 480p)
     *       that match the device's reported resolutions/formats</li>
     *   <li>Other device-reported modes ordered by preference</li>
     *   <li>Remaining standard fallback modes (in case the device returned empty/incomplete descriptors)</li>
     * </ol>
     */
    public static List<VideoMode> buildNegotiationPlan(String supportedJson, VideoMode preferred) {
        LinkedHashSet<VideoMode> plan = new LinkedHashSet<>();
        if (preferred != null) {
            plan.add(preferred);
        }
        List<VideoMode> reported = parseSupportedModes(supportedJson);
        if (!reported.isEmpty()) {
            for (VideoMode std : STANDARD_FALLBACKS) {
                for (VideoMode rep : reported) {
                    if (std.sameResolutionAndFormat(rep)) {
                        plan.add(std);
                        break;
                    }
                }
            }
            plan.addAll(reported);
        }
        plan.addAll(STANDARD_FALLBACKS);
        return new ArrayList<>(plan);
    }

    /**
     * Builds a clean list of selectable modes for the UI resolution/FPS picker.
     */
    public static List<VideoMode> buildSelectableModes(String supportedJson) {
        List<VideoMode> reported = parseSupportedModes(supportedJson);
        LinkedHashSet<VideoMode> selectable = new LinkedHashSet<>();
        if (!reported.isEmpty()) {
            for (VideoMode std : STANDARD_FALLBACKS) {
                for (VideoMode rep : reported) {
                    if (std.sameResolutionAndFormat(rep)) {
                        selectable.add(std);
                        break;
                    }
                }
            }
            selectable.addAll(reported);
        } else {
            selectable.addAll(STANDARD_FALLBACKS);
        }
        return new ArrayList<>(selectable);
    }

    private static Comparator<VideoMode> modeComparator() {
        return (a, b) -> {
            // Prefer MJPEG over YUYV for higher FPS and lower USB bandwidth.
            if (a.frameFormat != b.frameFormat) {
                return a.frameFormat == FORMAT_MJPEG ? -1 : 1;
            }
            // Prefer 1080p (1920x1080) over 4K for low-latency portable monitoring.
            boolean aIs1080 = a.width == 1920 && a.height == 1080;
            boolean bIs1080 = b.width == 1920 && b.height == 1080;
            if (aIs1080 != bIs1080) return aIs1080 ? -1 : 1;
            boolean aIs720 = a.width == 1280 && a.height == 720;
            boolean bIs720 = b.width == 1280 && b.height == 720;
            if (aIs720 != bIs720) return aIs720 ? -1 : 1;

            int areaCmp = Integer.compare(b.width * b.height, a.width * a.height);
            if (areaCmp != 0) return areaCmp;
            return Integer.compare(b.fps, a.fps);
        };
    }
}
