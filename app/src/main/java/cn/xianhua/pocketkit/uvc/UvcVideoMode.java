package cn.xianhua.pocketkit.uvc;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** Immutable UVC video stream resolution, FPS, and pixel format preset. */
public final class UvcVideoMode {

    public static final List<UvcVideoMode> DEFAULTS = Collections.unmodifiableList(Arrays.asList(
            new UvcVideoMode(1920, 1080, 60, "MJPEG"),
            new UvcVideoMode(1920, 1080, 30, "MJPEG"),
            new UvcVideoMode(1280, 720, 60, "MJPEG"),
            new UvcVideoMode(1280, 720, 30, "MJPEG"),
            new UvcVideoMode(640, 480, 30, "YUYV")
    ));

    public final int width;
    public final int height;
    public final int fps;
    public final String format;

    public UvcVideoMode(int width, int height, int fps, String format) {
        this.width = Math.max(1, width);
        this.height = Math.max(1, height);
        this.fps = Math.max(1, fps);
        this.format = format == null || format.trim().isEmpty() ? "MJPEG" : format.trim();
    }

    /** Short HUD label such as {@code 1080p@30}. */
    public String shortLabel() {
        return height + "p@" + fps;
    }

    /** Full descriptive label such as {@code 1920×1080 @ 30fps (MJPEG)}. */
    public String detailLabel() {
        return width + "×" + height + " @ " + fps + "fps (" + format + ")";
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof UvcVideoMode)) return false;
        UvcVideoMode other = (UvcVideoMode) o;
        return width == other.width && height == other.height && fps == other.fps && format.equals(other.format);
    }

    @Override
    public int hashCode() {
        int h = width;
        h = 31 * h + height;
        h = 31 * h + fps;
        h = 31 * h + format.hashCode();
        return h;
    }

    @Override
    public String toString() {
        return detailLabel();
    }
}
