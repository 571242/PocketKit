package cn.xianhua.pocketkit;

import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.View;
import android.widget.TextView;

/** Small native visual language shared by the home page and tool forms. */
public final class ToolUi {
    private ToolUi() {}

    /** Immutable light/dark theme token bundle shared across PocketKit screens and dialogs. */
    public static final class Palette {
        private static final Palette LIGHT = new Palette(
                false,
                0xFF172D4D,
                0xFF61718A,
                0xFFFFFFFF,
                0xFFF4F7FC,
                0xFFF3F6FB,
                0xFF2264DC,
                0xFFD7E0ED
        );
        private static final Palette DARK = new Palette(
                true,
                0xFFE7EEFC,
                0xFFA8B8D1,
                0xFF1B293E,
                0xFF23334D,
                0xFF101B2B,
                0xFF9BBCFF,
                0xFF40516C
        );

        public final boolean dark;
        public final int ink;
        public final int muted;
        public final int surface;
        public final int surfaceTonal;
        public final int base;
        public final int accent;
        public final int onAccent;
        public final int outline;
        public final int error;

        private Palette(boolean dark, int ink, int muted, int surface, int surfaceTonal,
                        int base, int accent, int outline) {
            this.dark = dark;
            this.ink = ink;
            this.muted = muted;
            this.surface = surface;
            this.surfaceTonal = surfaceTonal;
            this.base = base;
            this.accent = accent;
            this.onAccent = onAccentColor(accent);
            this.outline = outline;
            this.error = errorTextColor(surface);
        }

        public static Palette of(boolean dark) {
            return dark ? DARK : LIGHT;
        }

        public static Palette fromUiMode(int uiMode) {
            return of((uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES);
        }

        public static Palette from(Configuration config) {
            return fromUiMode(config == null ? 0 : config.uiMode);
        }
    }
    public static int dp(android.content.Context c, float value) { return Math.round(value * c.getResources().getDisplayMetrics().density); }
    public static GradientDrawable fill(int color, float radius, int strokeColor, int strokeWidth) { GradientDrawable shape = new GradientDrawable(); shape.setColor(color); shape.setCornerRadius(radius); if (strokeWidth > 0) shape.setStroke(strokeWidth, strokeColor); return shape; }
    public static RippleDrawable ripple(android.content.Context c, int color, float radius, int strokeColor, int strokeWidth) { return new RippleDrawable(ColorStateList.valueOf(Color.luminance(color) > 0.3f ? Color.argb(28, 0, 0, 0) : Color.argb(48, 255, 255, 255)), fill(color, radius, strokeColor, strokeWidth), fill(Color.WHITE, radius, Color.TRANSPARENT, 0)); }
    public static void text(TextView view, int color, float size) { view.setTextColor(color); view.setTextSize(size); view.setIncludeFontPadding(true); }
    public static void touch(View view, int minimumHeight) { view.setMinimumHeight(minimumHeight); view.setFocusable(true); }
    public static double relativeLuminance(int argb) {
        double r = linearize(((argb >> 16) & 0xFF) / 255.0);
        double g = linearize(((argb >> 8) & 0xFF) / 255.0);
        double b = linearize((argb & 0xFF) / 255.0);
        return 0.2126 * r + 0.7152 * g + 0.0722 * b;
    }
    private static double linearize(double channel) {
        return channel <= 0.03928 ? channel / 12.92 : Math.pow((channel + 0.055) / 1.055, 2.4);
    }
    public static double contrastRatio(int foregroundArgb, int backgroundArgb) {
        double l1 = relativeLuminance(foregroundArgb);
        double l2 = relativeLuminance(backgroundArgb);
        return (Math.max(l1, l2) + 0.05) / (Math.min(l1, l2) + 0.05);
    }
    public static int onAccentColor(int accent) {
        return relativeLuminance(accent) > 0.35 ? 0xFF0B1A33 : 0xFFFFFFFF;
    }
    public static int errorTextColor(int surface) {
        return relativeLuminance(surface) < 0.30 ? 0xFFF2B8B5 : 0xFFB3261E;
    }
}

