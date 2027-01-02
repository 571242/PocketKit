package cn.xianhua.pocketkit;

import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.MotionEvent;
import android.view.TouchDelegate;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Small native visual language shared by the home page and tool forms. */
public final class ToolUi {
    public static final int MIN_TOUCH_DP = 48;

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
    public static int enforceTouchPx(int requestedPx, float density) {
        int floor = Math.round(MIN_TOUCH_DP * Math.max(0f, density));
        return Math.max(requestedPx, floor);
    }
    public static GradientDrawable fill(int color, float radius, int strokeColor, int strokeWidth) { GradientDrawable shape = new GradientDrawable(); shape.setColor(color); shape.setCornerRadius(radius); if (strokeWidth > 0) shape.setStroke(strokeWidth, strokeColor); return shape; }
    public static RippleDrawable ripple(android.content.Context c, int color, float radius, int strokeColor, int strokeWidth) { return new RippleDrawable(ColorStateList.valueOf(Color.luminance(color) > 0.3f ? Color.argb(28, 0, 0, 0) : Color.argb(48, 255, 255, 255)), fill(color, radius, strokeColor, strokeWidth), fill(Color.WHITE, radius, Color.TRANSPARENT, 0)); }
    public static void text(TextView view, int color, float size) { view.setTextColor(color); view.setTextSize(size); view.setIncludeFontPadding(true); }
    public static void touch(View view, int minimumHeight) {
        if (view == null) return;
        int floor = view.getContext() != null ? dp(view.getContext(), MIN_TOUCH_DP) : minimumHeight;
        int target = Math.max(minimumHeight, floor);
        view.setMinimumHeight(target);
        if (view instanceof TextView) {
            ((TextView) view).setMinHeight(target);
        }
        view.setFocusable(true);
    }

    /** Pure-Java immutable rectangle used for hit-target expansion math and unit testing. */
    public static final class HitRect {
        public final int left;
        public final int top;
        public final int right;
        public final int bottom;

        public HitRect(int left, int top, int right, int bottom) {
            this.left = left;
            this.top = top;
            this.right = right;
            this.bottom = bottom;
        }

        public int width() { return Math.max(0, right - left); }
        public int height() { return Math.max(0, bottom - top); }
        public boolean contains(int x, int y) { return x >= left && x < right && y >= top && y < bottom; }

        public long centerDistanceSq(int x, int y) {
            long dx = (left + right) - 2L * x;
            long dy = (top + bottom) - 2L * y;
            return dx * dx + dy * dy;
        }
    }

    /**
     * Expands a compact visual rect symmetrically to at least {@code minWidthPx x minHeightPx},
     * clamping within {@code [0, parentWidth] x [0, parentHeight]} when parent bounds are positive.
     */
    public static HitRect expandHitRect(int left, int top, int right, int bottom,
                                        int minWidthPx, int minHeightPx,
                                        int parentWidth, int parentHeight) {
        int curW = Math.max(0, right - left);
        int curH = Math.max(0, bottom - top);
        int padX = Math.max(0, minWidthPx - curW);
        int padY = Math.max(0, minHeightPx - curH);

        int l = left - (padX / 2);
        int r = right + (padX - padX / 2);
        int t = top - (padY / 2);
        int b = bottom + (padY - padY / 2);

        if (parentWidth > 0) {
            if (r - l >= parentWidth) {
                l = 0;
                r = parentWidth;
            } else if (l < 0) {
                r -= l;
                l = 0;
            } else if (r > parentWidth) {
                l -= (r - parentWidth);
                r = parentWidth;
            }
        }
        if (parentHeight > 0) {
            if (b - t >= parentHeight) {
                t = 0;
                b = parentHeight;
            } else if (t < 0) {
                b -= t;
                t = 0;
            } else if (b > parentHeight) {
                t -= (b - parentHeight);
                b = parentHeight;
            }
        }
        return new HitRect(l, t, r, b);
    }

    /**
     * Selects the best target index for a touch point {@code (x, y)}.
     * When multiple expanded sibling hit rects overlap, chooses the target whose visual center is closest.
     */
    public static int selectTargetIndex(List<HitRect> hitRects, List<HitRect> visualRects, int x, int y) {
        int bestIndex = -1;
        long bestDistSq = Long.MAX_VALUE;
        for (int i = 0; i < hitRects.size(); i++) {
            HitRect hit = hitRects.get(i);
            if (hit == null || !hit.contains(x, y)) continue;
            HitRect ref = (visualRects != null && i < visualRects.size() && visualRects.get(i) != null)
                    ? visualRects.get(i) : hit;
            long distSq = ref.centerDistanceSq(x, y);
            if (bestIndex < 0 || distSq < bestDistSq) {
                bestIndex = i;
                bestDistSq = distSq;
            }
        }
        return bestIndex;
    }

    /**
     * Multi-child {@link TouchDelegate} so multiple compact sibling views can share one parent
     * without overwriting each other's delegate.
     */
    public static final class CompositeTouchDelegate extends TouchDelegate {
        private static final class Entry {
            final View target;
            final HitRect hitRect;
            final HitRect visualRect;
            final TouchDelegate delegate;

            Entry(View target, HitRect hitRect, HitRect visualRect, TouchDelegate delegate) {
                this.target = target;
                this.hitRect = hitRect;
                this.visualRect = visualRect;
                this.delegate = delegate;
            }
        }

        private final Map<View, Entry> entries = new LinkedHashMap<>();
        private TouchDelegate activeDelegate;

        public CompositeTouchDelegate(View host) {
            super(new Rect(), host);
        }

        public void put(View target, HitRect hitRect, HitRect visualRect) {
            if (target == null || hitRect == null) return;
            Rect bounds = new Rect(hitRect.left, hitRect.top, hitRect.right, hitRect.bottom);
            entries.put(target, new Entry(target, hitRect, visualRect != null ? visualRect : hitRect,
                    new TouchDelegate(bounds, target)));
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                activeDelegate = null;
                int x = Math.round(event.getX());
                int y = Math.round(event.getY());
                List<Entry> activeEntries = new ArrayList<>();
                List<HitRect> hitRects = new ArrayList<>();
                List<HitRect> visualRects = new ArrayList<>();
                for (Entry entry : entries.values()) {
                    if (entry.target.getVisibility() != View.VISIBLE || !entry.target.isEnabled()) {
                        continue;
                    }
                    activeEntries.add(entry);
                    hitRects.add(entry.hitRect);
                    visualRects.add(entry.visualRect);
                }
                int idx = selectTargetIndex(hitRects, visualRects, x, y);
                if (idx >= 0) {
                    TouchDelegate candidate = activeEntries.get(idx).delegate;
                    if (candidate.onTouchEvent(event)) {
                        activeDelegate = candidate;
                        return true;
                    }
                }
                return false;
            }
            TouchDelegate current = activeDelegate;
            if (current != null) {
                boolean handled = current.onTouchEvent(event);
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    activeDelegate = null;
                }
                return handled;
            }
            return false;
        }
    }

    /** Expands {@code target}'s touch bounds on its immediate parent to at least 48dp x 48dp. */
    public static void expandTouchTarget(View target) {
        if (target == null) return;
        if (target.getParent() instanceof View) {
            expandTouchTarget((View) target.getParent(), target, MIN_TOUCH_DP, MIN_TOUCH_DP);
        } else {
            target.post(() -> {
                if (target.getParent() instanceof View) {
                    expandTouchTarget((View) target.getParent(), target, MIN_TOUCH_DP, MIN_TOUCH_DP);
                }
            });
        }
    }

    /**
     * Expands {@code target}'s touch bounds on {@code parent} (immediate parent or ancestor
     * {@link ViewGroup}) to at least {@code minWidthDp x minHeightDp} using a shared
     * {@link CompositeTouchDelegate}.
     */
    public static void expandTouchTarget(View parent, View target, int minWidthDp, int minHeightDp) {
        if (parent == null || target == null) return;
        int targetWdp = Math.max(MIN_TOUCH_DP, minWidthDp);
        int targetHdp = Math.max(MIN_TOUCH_DP, minHeightDp);
        Runnable apply = () -> {
            if (target.getWidth() <= 0 || target.getHeight() <= 0) return;
            Rect visual = new Rect(0, 0, target.getWidth(), target.getHeight());
            try {
                if (parent instanceof ViewGroup) {
                    ((ViewGroup) parent).offsetDescendantRectToMyCoords(target, visual);
                } else {
                    target.getHitRect(visual);
                }
            } catch (IllegalArgumentException ignored) {
                return;
            }
            int minW = dp(target.getContext(), targetWdp);
            int minH = dp(target.getContext(), targetHdp);
            HitRect expanded = expandHitRect(
                    visual.left, visual.top, visual.right, visual.bottom,
                    minW, minH, parent.getWidth(), parent.getHeight());
            HitRect visualHit = new HitRect(visual.left, visual.top, visual.right, visual.bottom);
            TouchDelegate existing = parent.getTouchDelegate();
            CompositeTouchDelegate composite;
            if (existing instanceof CompositeTouchDelegate) {
                composite = (CompositeTouchDelegate) existing;
            } else {
                composite = new CompositeTouchDelegate(parent);
                parent.setTouchDelegate(composite);
            }
            composite.put(target, expanded, visualHit);
        };
        parent.post(apply);
        target.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> parent.post(apply));
        parent.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> parent.post(apply));
    }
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

