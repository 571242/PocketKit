package cn.xianhua.pocketkit;

import android.os.Build;
import android.view.DisplayCutout;
import android.view.WindowInsets;
import android.view.WindowInsetsController;

/** 统一计算系统栏/刘海/输入法安全边距，并同步状态栏与导航栏图标深浅色。 */
public final class WindowInsetsHelper {
    private WindowInsetsHelper() {}

    /** 四边物理像素安全边距（不随 RTL 镜像翻转）。 */
    public static final class EdgeInsets {
        public final int left;
        public final int top;
        public final int right;
        public final int bottom;

        public EdgeInsets(int left, int top, int right, int bottom) {
            this.left = left;
            this.top = top;
            this.right = right;
            this.bottom = bottom;
        }
    }

    /** 计算系统栏与刘海合并后的物理边距；按需将底部与软键盘高度取较大值。 */
    public static EdgeInsets edgeInsets(WindowInsets insets, boolean includeIme) {
        if (insets == null) {
            return new EdgeInsets(0, 0, 0, 0);
        }
        if (Build.VERSION.SDK_INT >= 30) {
            android.graphics.Insets bars = insets.getInsets(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            int imeBottom = includeIme ? insets.getInsets(WindowInsets.Type.ime()).bottom : 0;
            return mergeInsets(bars.left, bars.top, bars.right, bars.bottom, 0, 0, 0, 0, imeBottom);
        }
        return legacyEdgeInsets(insets);
    }

    /** 计算忽略可见性后的系统栏与刘海物理边距（用于沉浸式全屏界面避让临时系统栏）。 */
    public static EdgeInsets edgeInsetsIgnoringVisibility(WindowInsets insets) {
        if (insets == null) {
            return new EdgeInsets(0, 0, 0, 0);
        }
        if (Build.VERSION.SDK_INT >= 30) {
            android.graphics.Insets bars = insets.getInsetsIgnoringVisibility(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            return mergeInsets(bars.left, bars.top, bars.right, bars.bottom, 0, 0, 0, 0, 0);
        }
        return legacyEdgeInsets(insets);
    }

    private static EdgeInsets legacyEdgeInsets(WindowInsets insets) {
        int sysLeft = insets.getSystemWindowInsetLeft();
        int sysTop = insets.getSystemWindowInsetTop();
        int sysRight = insets.getSystemWindowInsetRight();
        int sysBottom = insets.getSystemWindowInsetBottom();
        int cutLeft = 0;
        int cutTop = 0;
        int cutRight = 0;
        int cutBottom = 0;
        if (Build.VERSION.SDK_INT >= 28) {
            DisplayCutout cutout = insets.getDisplayCutout();
            if (cutout != null) {
                cutLeft = cutout.getSafeInsetLeft();
                cutTop = cutout.getSafeInsetTop();
                cutRight = cutout.getSafeInsetRight();
                cutBottom = cutout.getSafeInsetBottom();
            }
        }
        return mergeInsets(sysLeft, sysTop, sysRight, sysBottom, cutLeft, cutTop, cutRight, cutBottom, 0);
    }

    static EdgeInsets mergeInsets(
            int sysLeft, int sysTop, int sysRight, int sysBottom,
            int cutLeft, int cutTop, int cutRight, int cutBottom,
            int imeBottom) {
        return new EdgeInsets(
                Math.max(sysLeft, cutLeft),
                Math.max(sysTop, cutTop),
                Math.max(sysRight, cutRight),
                Math.max(Math.max(sysBottom, cutBottom), imeBottom));
    }

    static int appearanceFlags(boolean lightBars, int mask) {
        return lightBars ? mask : 0;
    }

    /** 在 API 30+ 上同步设置状态栏与导航栏图标浅底深字/深底浅字外观。 */
    public static void applySystemBarAppearance(WindowInsetsController controller, boolean lightBars) {
        if (Build.VERSION.SDK_INT < 30 || controller == null) {
            return;
        }
        int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
        controller.setSystemBarsAppearance(appearanceFlags(lightBars, mask), mask);
    }
}
