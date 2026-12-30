package cn.xianhua.pocketkit.mtkit;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Build;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.Locale;

import cn.xianhua.pocketkit.PredictiveBackBridge;
import cn.xianhua.pocketkit.ToolUi;

/**
 * MT 内置极客工具套件统一视觉主题、深浅色动态色板与全屏沉浸式窗口底座。
 * 严格对齐宿主 BaseToolActivity 与 ToolUi 的视觉规范，遵循先 setContentView 后访问 InsetsController 铁律。
 */
public final class MtTheme {
    public final boolean dark;
    public final int base;
    public final int surface;
    public final int surfaceAlt;
    public final int ink;
    public final int muted;
    public final int accent;
    public final int outline;
    public final int danger;
    public final int success;
    public final int warn;

    // 代码语法高亮色板
    public final int gutterBg;
    public final int gutterText;
    public final int activeLineBg;
    public final int searchHitBg;
    public final int searchCurrentBg;
    public final int synKeyword;
    public final int synType;
    public final int synString;
    public final int synNumber;
    public final int synComment;
    public final int synAttr;
    public final int synTag;

    // 差异对比色板
    public final int diffAddBg;
    public final int diffAddStrongBg;
    public final int diffAddText;
    public final int diffDelBg;
    public final int diffDelStrongBg;
    public final int diffDelText;
    public final int diffHunkBg;

    // 十六进制编辑器色板
    public final int hexOffset;
    public final int hexZero;
    public final int hexDirty;
    public final int hexSelectedBg;
    public final int hexAscii;

    private MtTheme(boolean dark) {
        this.dark = dark;
        this.base = Color.parseColor(dark ? "#101B2B" : "#F3F6FB");
        this.surface = Color.parseColor(dark ? "#1B293E" : "#FFFFFF");
        this.surfaceAlt = Color.parseColor(dark ? "#22334D" : "#E9EFF8");
        this.ink = Color.parseColor(dark ? "#E7EEFC" : "#172D4D");
        this.muted = Color.parseColor(dark ? "#A8B8D1" : "#61718A");
        this.accent = Color.parseColor(dark ? "#9BBCFF" : "#2264DC");
        this.outline = Color.parseColor(dark ? "#40516C" : "#D7E0ED");
        this.danger = Color.parseColor(dark ? "#FF897D" : "#B3261E");
        this.success = Color.parseColor(dark ? "#7FD89A" : "#1B7F3B");
        this.warn = Color.parseColor(dark ? "#FFD166" : "#B26A00");

        this.gutterBg = Color.parseColor(dark ? "#152235" : "#EDF2FA");
        this.gutterText = Color.parseColor(dark ? "#6E82A3" : "#7B8CA6");
        this.activeLineBg = Color.parseColor(dark ? "#243754" : "#E8F0FE");
        this.searchHitBg = Color.parseColor(dark ? "#5C4B1B" : "#FFF1A8");
        this.searchCurrentBg = Color.parseColor(dark ? "#8F5A14" : "#FFC857");

        this.synKeyword = Color.parseColor(dark ? "#FF7B72" : "#CF222E");
        this.synType = Color.parseColor(dark ? "#79C0FF" : "#0550AE");
        this.synString = Color.parseColor(dark ? "#A5D6FF" : "#0A6640");
        this.synNumber = Color.parseColor(dark ? "#D2A8FF" : "#8250DF");
        this.synComment = Color.parseColor(dark ? "#7D8FA9" : "#6E7781");
        this.synAttr = Color.parseColor(dark ? "#FFA657" : "#953800");
        this.synTag = Color.parseColor(dark ? "#7EE787" : "#116329");

        this.diffAddBg = Color.parseColor(dark ? "#173828" : "#E6FFEC");
        this.diffAddStrongBg = Color.parseColor(dark ? "#265E40" : "#ACEEBB");
        this.diffAddText = Color.parseColor(dark ? "#8CE8A6" : "#116329");
        this.diffDelBg = Color.parseColor(dark ? "#3D1E24" : "#FFEBE9");
        this.diffDelStrongBg = Color.parseColor(dark ? "#6E2E39" : "#FFCECB");
        this.diffDelText = Color.parseColor(dark ? "#FFA198" : "#A40E26");
        this.diffHunkBg = Color.parseColor(dark ? "#1D304F" : "#DDF4FF");

        this.hexOffset = Color.parseColor(dark ? "#79C0FF" : "#1D56C2");
        this.hexZero = Color.parseColor(dark ? "#546682" : "#9AA8BE");
        this.hexDirty = Color.parseColor(dark ? "#FF9E64" : "#D9480F");
        this.hexSelectedBg = Color.parseColor(dark ? "#34548A" : "#C7DCFF");
        this.hexAscii = Color.parseColor(dark ? "#C3D4EC" : "#2D4263");
    }

    /** 根据当前上下文配置生成动态主题色板 */
    public static MtTheme of(Context context) {
        boolean night = (context.getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        return new MtTheme(night);
    }

    /** 判断宿主 Activity 是否处于可安全操作 UI 的存活状态 */
    public static boolean alive(Activity host) {
        return host != null && !host.isFinishing() && !host.isDestroyed();
    }

    /** dp 转像素 */
    public static int dp(Context context, float value) {
        return ToolUi.dp(context, value);
    }

    /**
     * 创建全屏无边框沉浸式 Dialog，统一处理状态栏、导航栏与软键盘避让，并在关闭时释放后台资源。
     */
    public Dialog createFullscreenDialog(Activity host, View root, Runnable onRelease) {
        return createFullscreenDialog(host, root, onRelease, null);
    }

    /**
     * 创建全屏无边框沉浸式 Dialog，支持通过统一返回桥接在 API 33+ 与 API 26–32 上拦截系统返回。
     */
    public Dialog createFullscreenDialog(Activity host, View root, Runnable onRelease,
                                         PredictiveBackBridge.BackInterceptor onBack) {
        int style = dark
                ? android.R.style.Theme_Material_NoActionBar
                : android.R.style.Theme_Material_Light_NoActionBar;
        Dialog dialog = new Dialog(host, style);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        root.setBackgroundColor(base);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int left;
            int top;
            int right;
            int bottom;
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars());
                android.graphics.Insets ime = insets.getInsets(WindowInsets.Type.ime());
                left = bars.left;
                top = bars.top;
                right = bars.right;
                bottom = Math.max(bars.bottom, ime.bottom);
            } else {
                left = insets.getSystemWindowInsetLeft();
                top = insets.getSystemWindowInsetTop();
                right = insets.getSystemWindowInsetRight();
                bottom = insets.getSystemWindowInsetBottom();
            }
            v.setPadding(left, top, right, bottom);
            return insets;
        });

        // 严格遵守先 setContentView 创建 DecorView，再配置 Window 与 WindowInsetsController
        dialog.setContentView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        Window window = dialog.getWindow();
        if (window != null) {
            window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
            window.setBackgroundDrawable(ToolUi.fill(base, 0, Color.TRANSPARENT, 0));
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            window.setStatusBarColor(surface);
            window.setNavigationBarColor(base);
            if (Build.VERSION.SDK_INT >= 30) {
                window.setDecorFitsSystemWindows(false);
                WindowInsetsController controller = window.getInsetsController();
                if (controller != null) {
                    int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS;
                    controller.setSystemBarsAppearance(dark ? 0 : mask, mask);
                }
            }
        }
        PredictiveBackBridge.Handle backHandle = PredictiveBackBridge.attachDialog(dialog, onBack);
        if (onRelease != null || onBack != null) {
            dialog.setOnDismissListener(d -> {
                backHandle.unregister();
                if (onRelease != null) {
                    onRelease.run();
                }
            });
        }
        root.requestApplyInsets();
        return dialog;
    }

    /** 构建标准全屏组件顶部栏（返回按钮 + 主副标题区 + 右侧操作容器） */
    public TopBar buildTopBar(Context context, String titleText, String subtitleText, Runnable onBack) {
        LinearLayout bar = new LinearLayout(context);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(surface);
        bar.setPadding(dp(context, 6), dp(context, 4), dp(context, 8), dp(context, 4));
        bar.setMinimumHeight(dp(context, 52));

        Button back = actionButton(context, "← 返回", false, onBack);
        bar.addView(back, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(context, 42)));

        LinearLayout titles = new LinearLayout(context);
        titles.setOrientation(LinearLayout.VERTICAL);
        titles.setPadding(dp(context, 6), dp(context, 2), dp(context, 6), dp(context, 2));

        TextView title = new TextView(context);
        title.setText(titleText == null ? "" : titleText);
        ToolUi.text(title, ink, 16);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        titles.addView(title);

        TextView subtitle = new TextView(context);
        subtitle.setText(subtitleText == null ? "" : subtitleText);
        ToolUi.text(subtitle, muted, 11.5f);
        subtitle.setSingleLine(true);
        subtitle.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        if (subtitleText == null || subtitleText.isEmpty()) {
            subtitle.setVisibility(View.GONE);
        }
        titles.addView(subtitle);

        bar.addView(titles, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout actions = new LinearLayout(context);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.CENTER_VERTICAL);
        bar.addView(actions, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        return new TopBar(bar, title, subtitle, actions);
    }

    /** 顶部栏结构封装 */
    public static final class TopBar {
        public final LinearLayout container;
        public final TextView title;
        public final TextView subtitle;
        public final LinearLayout actions;

        TopBar(LinearLayout container, TextView title, TextView subtitle, LinearLayout actions) {
            this.container = container;
            this.title = title;
            this.subtitle = subtitle;
            this.actions = actions;
        }

        public void setSubtitle(String text) {
            subtitle.setText(text == null ? "" : text);
            subtitle.setVisibility(text == null || text.isEmpty() ? View.GONE : View.VISIBLE);
        }
    }

    /** 创建紧凑型工具按钮 */
    public Button actionButton(Context context, String label, boolean primary, Runnable onClick) {
        Button b = new Button(context);
        b.setText(label);
        b.setAllCaps(false);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(dp(context, 38));
        b.setMinimumHeight(dp(context, 38));
        b.setPadding(dp(context, 10), dp(context, 4), dp(context, 10), dp(context, 4));
        b.setStateListAnimator(null);
        ToolUi.text(b, primary ? (dark ? base : Color.WHITE) : accent, 13.5f);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        b.setBackground(ToolUi.ripple(context,
                primary ? accent : Color.TRANSPARENT,
                dp(context, 10), Color.TRANSPARENT, 0));
        if (onClick != null) {
            b.setOnClickListener(v -> onClick.run());
        }
        return b;
    }

    /** 创建带边框的次级操作胶囊按钮 */
    public Button chipButton(Context context, String label, Runnable onClick) {
        Button b = new Button(context);
        b.setText(label);
        b.setAllCaps(false);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(dp(context, 36));
        b.setMinimumHeight(dp(context, 36));
        b.setPadding(dp(context, 10), dp(context, 2), dp(context, 10), dp(context, 2));
        b.setStateListAnimator(null);
        ToolUi.text(b, ink, 12.5f);
        b.setBackground(ToolUi.ripple(context, surfaceAlt, dp(context, 9), outline, dp(context, 1)));
        if (onClick != null) {
            b.setOnClickListener(v -> onClick.run());
        }
        return b;
    }

    /** 创建 1dp 水平分割线 */
    public View divider(Context context) {
        View line = new View(context);
        line.setBackgroundColor(outline);
        line.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(context, 0.75f))));
        return line;
    }

    /** 复制文本到系统剪贴板并给出轻提示 */
    public static void copyText(Context context, String label, String content) {
        ClipboardManager cm = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText(label, content == null ? "" : content));
            Toast.makeText(context, "已复制" + (label == null || label.isEmpty() ? "" : "：" + label), Toast.LENGTH_SHORT).show();
        }
    }

    /** 统一可读字节大小格式化 */
    public static String formatSize(long bytes) {
        if (bytes < 0) return "未知大小";
        if (bytes < 1024) return bytes + " B";
        double kb = bytes / 1024.0;
        if (kb < 1024) return String.format(Locale.ROOT, "%.2f KB (%d B)", kb, bytes);
        double mb = kb / 1024.0;
        if (mb < 1024) return String.format(Locale.ROOT, "%.2f MB (%,d B)", mb, bytes);
        double gb = mb / 1024.0;
        return String.format(Locale.ROOT, "%.2f GB (%,d B)", gb, bytes);
    }

    /** 弹出简洁错误对话框 */
    public static void showError(Activity host, String title, Throwable error) {
        if (!alive(host)) return;
        String msg = error == null ? "未知错误" : error.getMessage();
        if (msg == null || msg.trim().isEmpty()) {
            msg = error.getClass().getSimpleName();
        }
        new AlertDialog.Builder(host)
                .setTitle(title == null ? "操作未完成" : title)
                .setMessage(msg)
                .setPositiveButton("知道了", null)
                .show();
    }
}
