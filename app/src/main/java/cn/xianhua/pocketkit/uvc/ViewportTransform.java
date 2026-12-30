package cn.xianhua.pocketkit.uvc;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;

/**
 * Pure-Java 3×3 affine {@link Matrix} calculator for {@link android.view.TextureView} transforms.
 *
 * <p>Computes aspect-preserving {@code FIT}, {@code FILL}, and {@code 16:9} zoom transforms
 * combined with 90-degree rotation steps and screen-space horizontal/vertical mirroring.
 * {@link #computeMatrixValues(int, int, int, int, State)} has no Android runtime dependency so it
 * can be verified directly on the host JVM.
 */
public final class ViewportTransform {

    private static final float ASPECT_16_9 = 16f / 9f;

    public enum ScaleMode {
        FIT("自适应"),
        FILL("铺满"),
        ZOOM_16_9("16:9");

        public final String label;

        ScaleMode(String label) {
            this.label = label;
        }

        public ScaleMode next() {
            ScaleMode[] all = values();
            return all[(ordinal() + 1) % all.length];
        }
    }

    /** Immutable transform configuration for the live viewport. */
    public static final class State {
        public final ScaleMode scaleMode;
        public final int rotationDegrees;
        public final boolean mirrorHorizontal;
        public final boolean mirrorVertical;

        public State(ScaleMode scaleMode, int rotationDegrees, boolean mirrorHorizontal, boolean mirrorVertical) {
            this.scaleMode = scaleMode == null ? ScaleMode.FIT : scaleMode;
            this.rotationDegrees = normalizeRotation(rotationDegrees);
            this.mirrorHorizontal = mirrorHorizontal;
            this.mirrorVertical = mirrorVertical;
        }

        public static State initial() {
            return new State(ScaleMode.FIT, 0, false, false);
        }

        public State withNextScaleMode() {
            return new State(scaleMode.next(), rotationDegrees, mirrorHorizontal, mirrorVertical);
        }

        public State withNextRotation() {
            return new State(scaleMode, (rotationDegrees + 90) % 360, mirrorHorizontal, mirrorVertical);
        }

        public State withToggledMirrorHorizontal() {
            return new State(scaleMode, rotationDegrees, !mirrorHorizontal, mirrorVertical);
        }

        public State withToggledMirrorVertical() {
            return new State(scaleMode, rotationDegrees, mirrorHorizontal, !mirrorVertical);
        }

        public static int normalizeRotation(int degrees) {
            int mod = ((degrees % 360) + 360) % 360;
            return ((mod + 45) / 90 % 4) * 90;
        }
    }

    private ViewportTransform() {
    }

    /**
     * Computes the 3×3 row-major affine matrix values compatible with {@link Matrix#setValues(float[])}.
     *
     * <p>Android's {@code TextureView} maps the video buffer linearly onto {@code [0, viewW] × [0, viewH]}
     * when given the identity matrix. This method computes a transform centered at
     * {@code (viewW / 2, viewH / 2)} that:
     * <ol>
     *   <li>Scales the buffer to its aspect-correct pre-rotation dimensions,</li>
     *   <li>Rotates clockwise by {@code 0° / 90° / 180° / 270°},</li>
     *   <li>Applies horizontal and/or vertical mirroring in display coordinates.</li>
     * </ol>
     */
    public static float[] computeMatrixValues(int viewW, int viewH, int videoW, int videoH, State state) {
        if (viewW <= 0 || viewH <= 0) {
            return identity();
        }
        State s = state == null ? State.initial() : state;
        float srcW = videoW > 0 ? videoW : 1920f;
        float srcH = videoH > 0 ? videoH : 1080f;

        boolean quarterTurn = (s.rotationDegrees % 180) != 0;
        float effSrcW = quarterTurn ? srcH : srcW;
        float effSrcH = quarterTurn ? srcW : srcH;

        float scale;
        switch (s.scaleMode) {
            case FILL:
                scale = Math.max(viewW / effSrcW, viewH / effSrcH);
                break;
            case ZOOM_16_9: {
                float boxW = Math.min(viewW, viewH * ASPECT_16_9);
                float boxH = boxW / ASPECT_16_9;
                scale = Math.max(boxW / effSrcW, boxH / effSrcH);
                break;
            }
            case FIT:
            default:
                scale = Math.min(viewW / effSrcW, viewH / effSrcH);
                break;
        }

        float targetW = effSrcW * scale;
        float targetH = effSrcH * scale;
        float preRotW = quarterTurn ? targetH : targetW;
        float preRotH = quarterTurn ? targetW : targetH;

        float sx = preRotW / viewW;
        float sy = preRotH / viewH;

        float cos;
        float sin;
        switch (s.rotationDegrees) {
            case 90:
                cos = 0f;
                sin = 1f;
                break;
            case 180:
                cos = -1f;
                sin = 0f;
                break;
            case 270:
                cos = 0f;
                sin = -1f;
                break;
            case 0:
            default:
                cos = 1f;
                sin = 0f;
                break;
        }

        float mx = s.mirrorHorizontal ? -1f : 1f;
        float my = s.mirrorVertical ? -1f : 1f;

        // Linear part L = M_mirror * R_rot * S_pre
        // [ mx  0 ] [ cos -sin ] [ sx  0 ] = [ mx*cos*sx   -mx*sin*sy ]
        // [ 0  my ] [ sin  cos ] [ 0  sy ]   [ my*sin*sx    my*cos*sy ]
        float m00 = mx * cos * sx;
        float m01 = -mx * sin * sy;
        float m10 = my * sin * sx;
        float m11 = my * cos * sy;

        float cx = viewW * 0.5f;
        float cy = viewH * 0.5f;
        // Translation t = c - L * c so the viewport center stays fixed.
        float tx = cx - (m00 * cx + m01 * cy);
        float ty = cy - (m10 * cx + m11 * cy);

        return new float[]{
                m00, m01, tx,
                m10, m11, ty,
                0f, 0f, 1f
        };
    }

    /** Maps point {@code (x, y)} through a 3×3 row-major affine matrix. */
    public static float[] mapPoint(float[] m, float x, float y) {
        return new float[]{
                m[0] * x + m[1] * y + m[2],
                m[3] * x + m[4] * y + m[5]
        };
    }

    /** Populates and returns an Android {@link Matrix} for {@link android.view.TextureView#setTransform(Matrix)}. */
    public static Matrix toAndroidMatrix(int viewW, int viewH, int videoW, int videoH, State state) {
        Matrix matrix = new Matrix();
        matrix.setValues(computeMatrixValues(viewW, viewH, videoW, videoH, state));
        return matrix;
    }

    /**
     * Applies the current viewport transform onto a raw {@link android.view.TextureView#getBitmap()} frame
     * on a background thread so saved screenshots match what is displayed on screen.
     *
     * <p>Returns {@code raw} directly when the transform is the identity matrix; otherwise allocates
     * a new bitmap (caller must recycle both when distinct).
     */
    public static Bitmap applyToBitmap(Bitmap raw, int videoW, int videoH, State state) {
        if (raw == null || raw.isRecycled()) {
            return raw;
        }
        Matrix matrix = toAndroidMatrix(raw.getWidth(), raw.getHeight(), videoW, videoH, state);
        if (matrix.isIdentity()) {
            return raw;
        }
        Bitmap out = Bitmap.createBitmap(raw.getWidth(), raw.getHeight(), Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(out);
        canvas.drawColor(Color.BLACK);
        Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
        canvas.drawBitmap(raw, matrix, paint);
        return out;
    }

    private static float[] identity() {
        return new float[]{
                1f, 0f, 0f,
                0f, 1f, 0f,
                0f, 0f, 1f
        };
    }
}
