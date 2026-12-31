package cn.xianhua.pocketkit.media.video;

/**
 * Pure-Java geometry and 4x4 column-major matrix math for video crop, rotation, flip, and scale.
 *
 * <p>Avoids {@code android.opengl.Matrix} so unit tests can verify exact UV/NDC transforms on the
 * host JVM without Android framework stubs.
 */
public final class VideoTransformMath {

    private VideoTransformMath() {
    }

    /**
     * Computes baked output dimensions {@code [outW, outH]} (even integers {@code >= 2}) after
     * applying {@code totalRotationDegrees} (source metadata + user rotation), normalized crop,
     * and the target resolution preset (0=keep, 1=1080p, 2=720p, 3=480p).
     */
    public static int[] computeOutputDimensions(
            int srcWidth,
            int srcHeight,
            int totalRotationDegrees,
            VideoEditSpec.CropRect crop,
            int resolutionIndex) {
        if (srcWidth <= 0 || srcHeight <= 0) {
            throw new IllegalArgumentException("Invalid source dimensions: " + srcWidth + "x" + srcHeight);
        }
        int rot = VideoEditSpec.normalizeRotation(totalRotationDegrees);
        int uprightW = (rot == 90 || rot == 270) ? srcHeight : srcWidth;
        int uprightH = (rot == 90 || rot == 270) ? srcWidth : srcHeight;

        VideoEditSpec.CropRect c = crop == null ? VideoEditSpec.CropRect.FULL : crop;
        double croppedW = Math.max(2.0, uprightW * c.width());
        double croppedH = Math.max(2.0, uprightH * c.height());

        double longEdge = Math.max(croppedW, croppedH);
        double targetLongEdge;
        switch (resolutionIndex) {
            case 1:
                targetLongEdge = Math.min(longEdge, 1920.0);
                break;
            case 2:
                targetLongEdge = Math.min(longEdge, 1280.0);
                break;
            case 3:
                targetLongEdge = Math.min(longEdge, 854.0);
                break;
            default:
                targetLongEdge = longEdge;
                break;
        }
        double scale = targetLongEdge / longEdge;
        int outW = snapEven((int) Math.round(croppedW * scale));
        int outH = snapEven((int) Math.round(croppedH * scale));
        return new int[]{Math.max(2, outW), Math.max(2, outH)};
    }

    public static int snapEven(int value) {
        int clamped = Math.max(2, value);
        return (clamped & 1) == 0 ? clamped : clamped - 1;
    }

    /**
     * Builds a 4x4 column-major texture transform matrix mapping output screen UV coordinates
     * {@code (u, v) in [0,1]^2} (bottom-left origin) into raw decoded frame UV coordinates before
     * multiplying by {@code SurfaceTexture.getTransformMatrix()}.
     *
     * <p>Order of operations on input output-space UV {@code p}:
     * <ol>
     *   <li>Optional horizontal/vertical flip around {@code (0.5, 0.5)}.</li>
     *   <li>Map {@code [0,1]^2} into upright crop rect {@code [left, right] x [1 - bottom, 1 - top]}.</li>
     *   <li>Inverse-rotate around {@code (0.5, 0.5)} by {@code totalRotationDegrees} CW so the
     *       output frame appears rotated clockwise by {@code totalRotationDegrees}.</li>
     * </ol>
     */
    public static float[] buildTextureTransformMatrix(
            VideoEditSpec.CropRect crop,
            int totalRotationDegrees,
            boolean flipHorizontal,
            boolean flipVertical) {
        VideoEditSpec.CropRect c = crop == null ? VideoEditSpec.CropRect.FULL : crop;
        int rot = VideoEditSpec.normalizeRotation(totalRotationDegrees);

        // Step 1: flip in output UV space
        float[] mFlip = identity();
        if (flipHorizontal || flipVertical) {
            float[] t1 = translation(0.5f, 0.5f, 0f);
            float[] sc = scale(flipHorizontal ? -1f : 1f, flipVertical ? -1f : 1f, 1f);
            float[] t2 = translation(-0.5f, -0.5f, 0f);
            mFlip = multiply(t1, multiply(sc, t2));
        }

        // Step 2: map [0,1]^2 into crop rect (bottom-left UV origin: v_bottom = 1 - c.bottom, v_top = 1 - c.top)
        float[] mCrop = multiply(
                translation(c.left, 1f - c.bottom, 0f),
                scale(c.width(), c.height(), 1f));

        // Step 3: inverse rotation around (0.5, 0.5).
        // Rotating the image clockwise by +rot means sampling the source rotated counter-clockwise by +rot
        // (angle = +rot in standard math coordinates where +Y is up).
        float[] mRot = identity();
        if (rot != 0) {
            float[] t1 = translation(0.5f, 0.5f, 0f);
            float[] rz = rotationZDegrees(rot);
            float[] t2 = translation(-0.5f, -0.5f, 0f);
            mRot = multiply(t1, multiply(rz, t2));
        }

        // Combined: M = mRot * mCrop * mFlip
        return multiply(mRot, multiply(mCrop, mFlip));
    }

    /**
     * Builds a 4x4 column-major vertex MVP matrix that scales the fullscreen quad to preserve
     * aspect ratio (letterbox/pillarbox) when source display aspect differs from output aspect.
     */
    public static float[] buildAspectScaleMvp(float contentAspect, float outputAspect) {
        if (contentAspect <= 0f || outputAspect <= 0f
                || Math.abs(contentAspect - outputAspect) < 1e-4f) {
            return identity();
        }
        if (contentAspect > outputAspect) {
            return scale(1f, outputAspect / contentAspect, 1f);
        }
        return scale(contentAspect / outputAspect, 1f, 1f);
    }

    public static float[] identity() {
        return new float[]{
                1f, 0f, 0f, 0f,
                0f, 1f, 0f, 0f,
                0f, 0f, 1f, 0f,
                0f, 0f, 0f, 1f
        };
    }

    public static float[] translation(float tx, float ty, float tz) {
        return new float[]{
                1f, 0f, 0f, 0f,
                0f, 1f, 0f, 0f,
                0f, 0f, 1f, 0f,
                tx, ty, tz, 1f
        };
    }

    public static float[] scale(float sx, float sy, float sz) {
        return new float[]{
                sx, 0f, 0f, 0f,
                0f, sy, 0f, 0f,
                0f, 0f, sz, 0f,
                0f, 0f, 0f, 1f
        };
    }

    public static float[] rotationZDegrees(int degrees) {
        double rad = Math.toRadians(degrees);
        float cos = (float) Math.cos(rad);
        float sin = (float) Math.sin(rad);
        if (degrees == 90) {
            cos = 0f;
            sin = 1f;
        } else if (degrees == 180) {
            cos = -1f;
            sin = 0f;
        } else if (degrees == 270) {
            cos = 0f;
            sin = -1f;
        }
        return new float[]{
                cos, sin, 0f, 0f,
                -sin, cos, 0f, 0f,
                0f, 0f, 1f, 0f,
                0f, 0f, 0f, 1f
        };
    }

    /** Multiplies two 4x4 column-major matrices: {@code result = lhs * rhs}. */
    public static float[] multiply(float[] lhs, float[] rhs) {
        float[] out = new float[16];
        for (int col = 0; col < 4; col++) {
            for (int row = 0; row < 4; row++) {
                float sum = 0f;
                for (int k = 0; k < 4; k++) {
                    sum += lhs[k * 4 + row] * rhs[col * 4 + k];
                }
                out[col * 4 + row] = sum;
            }
        }
        return out;
    }

    /** Transforms a 2D point {@code (x, y, 0, 1)} by a 4x4 column-major matrix. */
    public static float[] transformPoint2D(float[] m, float x, float y) {
        float rx = m[0] * x + m[4] * y + m[12];
        float ry = m[1] * x + m[5] * y + m[13];
        return new float[]{rx, ry};
    }
}
