package cn.xianhua.pocketkit.device;

/**
 * 传感器与测量面板共用的纯数学。
 *
 * 这里刻意不引用任何 Android 类：设备子代理的算法自检用 javac + java 直接跑，
 * 不需要模拟器，也不受"无真机"限制。
 */
public final class SensorMath {

    private SensorMath() {
    }

    /** 标准重力加速度，用于把 m/s² 换算成 g。 */
    public static final float GRAVITY = 9.80665f;

    /** 分贝下限：低于此值一律当作静音，避免 -Infinity 进入界面。 */
    public static final float DB_FLOOR = -120f;

    /** 三轴向量模长。 */
    public static float magnitude(float[] v) {
        if (v == null || v.length < 3) {
            return 0f;
        }
        double sum = (double) v[0] * v[0] + (double) v[1] * v[1] + (double) v[2] * v[2];
        return (float) Math.sqrt(sum);
    }

    /**
     * 指数低通滤波。alpha 越接近 1 越跟手，越接近 0 越平稳。
     * alpha <= 0 时保持原值，>= 1 时直接采用输入。
     */
    public static float lowPass(float previous, float input, float alpha) {
        if (alpha <= 0f) {
            return previous;
        }
        if (alpha >= 1f) {
            return input;
        }
        return previous + alpha * (input - previous);
    }

    /** 16 位 PCM 采样块的均方根，范围 0..32768。count 超过实际长度时按实际长度算。 */
    public static float pcmRms(short[] samples, int count) {
        if (samples == null || count <= 0) {
            return 0f;
        }
        if (count > samples.length) {
            count = samples.length;
        }
        double sum = 0;
        for (int i = 0; i < count; i++) {
            double s = samples[i];
            sum += s * s;
        }
        return (float) Math.sqrt(sum / count);
    }

    /**
     * 满量程分贝（dBFS）：数字满刻度为 0，静音为 {@link #DB_FLOOR}。
     * 注意这是数字电平，不是声压级；见 {@link #UNCALIBRATED_SPL_NOTE}。
     */
    public static double dbfs(float rms, float fullScale) {
        if (fullScale <= 0f || rms <= 0f) {
            return DB_FLOOR;
        }
        double db = 20d * Math.log10(rms / fullScale);
        return db < DB_FLOOR ? DB_FLOOR : db;
    }

    /**
     * 校准说明。刻意不提供任何默认偏移量：
     * 手机麦克风没有可读取的绝对灵敏度标定，凭空给一个 +94 dB 只会把 dBFS 包装成假的声压级。
     */
    public static final String UNCALIBRATED_SPL_NOTE =
            "未校准：手机麦克风没有可读取的绝对灵敏度标定，dBFS 只能表示相对电平。"
                    + "要得到声压级，必须用外部声级计自行测定偏移量；未标定前，读数只能用于同一台设备的前后对比，"
                    + "不能作为声级计或噪声检测的法定依据。";

    /** 把角度规整到 [0, 360)。 */
    public static float normalizeHeading(float deg) {
        if (Float.isNaN(deg) || Float.isInfinite(deg)) {
            return 0f;
        }
        float r = deg % 360f;
        if (r < 0f) {
            r += 360f;
        }
        return r;
    }

    /**
     * 方位角的圆周平滑：直接对 359° 和 1° 做线性插值会绕远路，所以先取最短角差。
     */
    public static float smoothHeading(float previous, float next, float alpha) {
        float delta = normalizeHeading(next - previous + 180f) - 180f;
        if (alpha <= 0f) {
            return normalizeHeading(previous);
        }
        if (alpha >= 1f) {
            return normalizeHeading(next);
        }
        return normalizeHeading(previous + alpha * delta);
    }

    /**
     * 屏幕左右倾斜角（度）。设备平放时 x 与 z 的比为 0，回正为 0。
     * 用 atan2 而不是 asin，倾斜接近垂直时不会因为浮点误差崩掉。
     */
    public static float tiltX(float[] gravity) {
        if (gravity == null || gravity.length < 3) {
            return 0f;
        }
        return (float) Math.toDegrees(Math.atan2(gravity[0], gravity[2]));
    }

    /** 屏幕上下倾斜角（度），平放为 0。 */
    public static float tiltY(float[] gravity) {
        if (gravity == null || gravity.length < 3) {
            return 0f;
        }
        return (float) Math.toDegrees(Math.atan2(gravity[1], gravity[2]));
    }

    /** 把数值映射到 0..100 的显示百分比，超出范围直接截断。 */
    public static int percent(float value, float min, float max) {
        if (max <= min) {
            return 0;
        }
        float p = (value - min) / (max - min) * 100f;
        if (p < 0f) {
            return 0;
        }
        if (p > 100f) {
            return 100;
        }
        return Math.round(p);
    }

    /** 气泡相对中心的位移，范围 -1..1（满格即倾角超出 maxDeg）。 */
    public static float bubble(float tiltDeg, float maxDeg) {
        if (maxDeg <= 0f) {
            return 0f;
        }
        float v = tiltDeg / maxDeg;
        if (v < -1f) {
            return -1f;
        }
        if (v > 1f) {
            return 1f;
        }
        return v;
    }

    /** 尺子每毫米像素数下限（px/mm）。 */
    public static final float RULER_MIN_PX_PER_MM = 8.0f;

    /** 尺子每毫米像素数上限（px/mm）。 */
    public static final float RULER_MAX_PX_PER_MM = 32.0f;

    /** 硬件报告 DPI 的合理范围下限。 */
    public static final float RULER_MIN_VALID_DPI = 100f;

    /** 硬件报告 DPI 的合理范围上限。 */
    public static final float RULER_MAX_VALID_DPI = 800f;

    /** densityDpi 无效时的兜底 DPI。 */
    public static final float RULER_DEFAULT_DPI = 160f;

    /** 自定义参照物最小长度（mm）。 */
    public static final float RULER_MIN_CUSTOM_MM = 10.0f;

    /** 自定义参照物最大长度（mm）。 */
    public static final float RULER_MAX_CUSTOM_MM = 150.0f;

    /**
     * 尺子校准：由用户用一个已知长度的实物对齐后给出「每毫米多少像素」。
     * knownMm 必须为正，否则返回 0 表示尚未校准。
     */
    public static float pxPerMm(float measuredPx, float knownMm) {
        if (measuredPx <= 0f || knownMm <= 0f) {
            return 0f;
        }
        return measuredPx / knownMm;
    }

    /** 用校准系数把像素长度换算成毫米；未校准时返回 -1。 */
    public static float pxToMm(float px, float pxPerMm) {
        if (pxPerMm <= 0f) {
            return -1f;
        }
        return px / pxPerMm;
    }

    /** 将尺子 px/mm 限制在合法区间 [8.0, 32.0] 内；NaN/Infinity 回退到下限。 */
    public static float clampRulerPxPerMm(float value) {
        if (Float.isNaN(value) || Float.isInfinite(value)) {
            return RULER_MIN_PX_PER_MM;
        }
        return Math.max(RULER_MIN_PX_PER_MM, Math.min(RULER_MAX_PX_PER_MM, value));
    }

    /**
     * 解析轴向 DPI（如 DisplayMetrics.ydpi）：
     * 若 axisDpi 有限且在 [100, 800] 内则直接采用，否则回退到 densityDpi（>0）或 160f。
     */
    public static float resolveAxisDpi(float axisDpi, int densityDpi) {
        if (!Float.isNaN(axisDpi) && !Float.isInfinite(axisDpi)
                && axisDpi >= RULER_MIN_VALID_DPI && axisDpi <= RULER_MAX_VALID_DPI) {
            return axisDpi;
        }
        return densityDpi > 0 ? (float) densityDpi : RULER_DEFAULT_DPI;
    }

    /** 由轴向 DPI 与 densityDpi 计算硬件默认每毫米像素数，并夹取到 [8.0, 32.0]。 */
    public static float hardwarePxPerMm(float axisDpi, int densityDpi) {
        float dpi = resolveAxisDpi(axisDpi, densityDpi);
        return clampRulerPxPerMm(dpi / 25.4f);
    }

    /** 校验自定义参照长度是否在 [10.0, 150.0] mm 范围内。 */
    public static boolean isValidCustomReferenceMm(float mm) {
        return !Float.isNaN(mm) && !Float.isInfinite(mm)
                && mm >= RULER_MIN_CUSTOM_MM && mm <= RULER_MAX_CUSTOM_MM;
    }

    /** 计算给定参照长度在当前可用高度内实际绘制的像素间距（顶到边界时夹住）。 */
    public static float referenceSpacingPx(float referenceMm, float pxPerMm, float availableHeightPx) {
        if (referenceMm <= 0f || pxPerMm <= 0f || availableHeightPx <= 0f) {
            return 0f;
        }
        return Math.min(referenceMm * pxPerMm, availableHeightPx);
    }

    /** 判断参照物在当前 px/mm 与可用高度下是否完整放得下（不越界）。 */
    public static boolean canFitReference(float referenceMm, float pxPerMm, float availableHeightPx) {
        if (referenceMm <= 0f || pxPerMm <= 0f || availableHeightPx <= 0f) {
            return false;
        }
        return availableHeightPx >= referenceMm * pxPerMm;
    }

    /** 判断参照物在当前 px/mm 下是否超出可用高度（带 0.5 px 浮点容差）。 */
    public static boolean isReferenceClipped(float referenceMm, float pxPerMm, float availableHeightPx) {
        if (referenceMm <= 0f || pxPerMm <= 0f || availableHeightPx <= 0f) {
            return false;
        }
        return referenceMm * pxPerMm > availableHeightPx + 0.5f;
    }

    /** 拖动校准下线时，根据目标像素间距、参照长度和可用高度计算新的 px/mm。 */
    public static float draggedPxPerMm(float wantedPx, float referenceMm, float availableHeightPx) {
        if (referenceMm <= 0f || Float.isNaN(referenceMm) || Float.isInfinite(referenceMm)) {
            return RULER_MIN_PX_PER_MM;
        }
        float value = clampRulerPxPerMm(pxPerMm(wantedPx, referenceMm));
        if (availableHeightPx > 0f) {
            float fitMax = availableHeightPx / referenceMm;
            value = Math.min(value, Math.max(RULER_MIN_PX_PER_MM, fitMax));
        }
        return value;
    }

    /**
     * 兼容旧版配置迁移：当尚未写入显式 calibrated 布尔键、但已存在历史 px_per_mm 时，
     * 若其与硬件估计值之差 >= 0.05 px/mm，则视为已校准。
     */
    public static boolean inferLegacyCalibrated(boolean hasStoredPx, float storedPxPerMm, float hwDefaultPxPerMm) {
        if (!hasStoredPx || Float.isNaN(storedPxPerMm) || Float.isNaN(hwDefaultPxPerMm)) {
            return false;
        }
        return Math.abs(storedPxPerMm - hwDefaultPxPerMm) >= 0.05f;
    }

    /**
     * 屏幕平面内的边缘倾角（度），范围 (-180, 180]。
     * 竖屏直立时（gx=0, gy=+g）为 0°（贴边竖直），顺/逆时针横置时为 ±90°（贴边水平）。
     * 使用 atan2(gx, gy) 避免奇点；输入为空、长度不足或非有限数时返回 0。
     */
    public static float edgeTiltDeg(float[] gravity) {
        if (gravity == null || gravity.length < 2) {
            return 0f;
        }
        float gx = gravity[0];
        float gy = gravity[1];
        if (!Float.isFinite(gx) || !Float.isFinite(gy)) {
            return 0f;
        }
        if (gx == 0f && gy == 0f) {
            return 0f;
        }
        return wrapSignedAngle((float) Math.toDegrees(Math.atan2(gx, gy)));
    }

    /** 把任意有限角度规整到 (-180, 180]；NaN / Infinity 返回 0。 */
    public static float wrapSignedAngle(float deg) {
        if (!Float.isFinite(deg)) {
            return 0f;
        }
        float r = (deg + 180f) % 360f;
        if (r <= 0f) {
            r += 360f;
        }
        float wrapped = r - 180f;
        return wrapped == 0f ? 0f : wrapped;
    }

    /** 相对零位角度（度），结果规整到 (-180, 180]，跨 ±180° 边界不跳变。 */
    public static float relativeAngle(float angleDeg, float zeroDeg) {
        if (!Float.isFinite(angleDeg) || !Float.isFinite(zeroDeg)) {
            return 0f;
        }
        return wrapSignedAngle(angleDeg - zeroDeg);
    }

    /**
     * 有符号角度的平滑滤波：先取 (-180, 180] 内的最短角差，再通过 {@link #lowPass} 平滑，
     * 避免在 ±180° 边界处绕远路。
     */
    public static float smoothSignedAngle(float previous, float next, float alpha) {
        float prev = wrapSignedAngle(previous);
        float delta = wrapSignedAngle(next - prev);
        return wrapSignedAngle(lowPass(prev, prev + delta, alpha));
    }

    /** 到最近 90° 基准角（0°、±90°、±180°）的绝对角差，范围 [0, 45]。 */
    public static float distanceToCardinal(float angleDeg) {
        if (!Float.isFinite(angleDeg)) {
            return 0f;
        }
        float a = Math.abs(wrapSignedAngle(angleDeg));
        float mod = a % 90f;
        return Math.min(mod, 90f - mod);
    }

    /** 相对最近 90° 基准角（0°、±90°、±180°）的有符号偏移，范围 [-45, 45]，用于水平/垂直气泡居中。 */
    public static float signedOffsetFromCardinal(float angleDeg) {
        if (!Float.isFinite(angleDeg)) {
            return 0f;
        }
        float w = wrapSignedAngle(angleDeg);
        float nearest = Math.round(w / 90f) * 90f;
        return wrapSignedAngle(w - nearest);
    }

    /** 判断角度是否落在 0°、±90° 或 ±180° 的 ±toleranceDeg 水平/垂直锁定容差内。 */
    public static boolean isLevelLocked(float angleDeg, float toleranceDeg) {
        if (!Float.isFinite(angleDeg) || !Float.isFinite(toleranceDeg) || toleranceDeg < 0f) {
            return false;
        }
        return distanceToCardinal(angleDeg) <= toleranceDeg;
    }

    /** 射线 V -> P 的屏幕方位角（度），范围 [0, 360)。重合或非有限坐标返回 0。 */
    public static float rayAngleDeg(float vx, float vy, float px, float py) {
        if (!Float.isFinite(vx) || !Float.isFinite(vy) || !Float.isFinite(px) || !Float.isFinite(py)) {
            return 0f;
        }
        double dx = (double) px - vx;
        double dy = (double) py - vy;
        if (dx == 0d && dy == 0d) {
            return 0f;
        }
        return normalizeHeading((float) Math.toDegrees(Math.atan2(dy, dx)));
    }

    /** 三点夹角（顶点 V 与两条射线端点 A、B 的内角），范围 [0, 180]。任一边长为 0 返回 0。 */
    public static float angleBetweenPoints(float vx, float vy, float ax, float ay, float bx, float by) {
        if (!Float.isFinite(vx) || !Float.isFinite(vy)
                || !Float.isFinite(ax) || !Float.isFinite(ay)
                || !Float.isFinite(bx) || !Float.isFinite(by)) {
            return 0f;
        }
        double dax = (double) ax - vx;
        double day = (double) ay - vy;
        double dbx = (double) bx - vx;
        double dby = (double) by - vy;
        double na = Math.hypot(dax, day);
        double nb = Math.hypot(dbx, dby);
        if (na == 0d || nb == 0d) {
            return 0f;
        }
        double cos = (dax * dbx + day * dby) / (na * nb);
        if (cos < -1d) {
            cos = -1d;
        } else if (cos > 1d) {
            cos = 1d;
        }
        return (float) Math.toDegrees(Math.acos(cos));
    }

    /** 补角（180° - 内角），结果夹在 [0, 180]。 */
    public static float supplementaryAngle(float interiorDeg) {
        if (!Float.isFinite(interiorDeg)) {
            return 180f;
        }
        float clamped = Math.max(0f, Math.min(180f, interiorDeg));
        return 180f - clamped;
    }

    /** 按步进角度吸附（如 5°）。stepDeg <= 0 或输入非有限数时返回原值（非有限数返回 0）。 */
    public static float snapAngleDeg(float deg, float stepDeg) {
        if (!Float.isFinite(deg)) {
            return 0f;
        }
        if (!Float.isFinite(stepDeg) || stepDeg <= 0f) {
            return deg;
        }
        return Math.round(deg / stepDeg) * stepDeg;
    }
}
