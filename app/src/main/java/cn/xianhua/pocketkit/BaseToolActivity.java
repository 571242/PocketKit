package cn.xianhua.pocketkit;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.text.Layout;
import android.text.Spannable;
import android.text.TextUtils;
import android.text.method.ArrowKeyMovementMethod;
import android.text.style.URLSpan;
import android.text.util.Linkify;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.widget.*;
import cn.xianhua.pocketkit.vault.SensitiveClipboardHelper;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/** 工具页面共享原生界面骨架，统一负责深浅色配色、状态栏与输入法边距及结果输出。 */
public abstract class BaseToolActivity extends Activity {
    protected String toolId;
    protected LinearLayout body;
    protected LinearLayout root;
    protected final ExecutorService workers = Executors.newSingleThreadExecutor();
    protected ToolUi.Palette palette;
    protected boolean dark;
    protected int ink, muted, surface, accent, outline;
    private TextView output;
    private ScrollView scrollView;
    private ProgressBar progressBar;
    private Button copyOutputBtn;
    private Button shareOutputBtn;
    private final AtomicLong activeJobToken = new AtomicLong(0L);
    private int nextFieldId = 1100;

    public interface Work { void run() throws Exception; }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        palette = ToolUi.Palette.from(getResources().getConfiguration());
        dark = palette.dark;
        ink = palette.ink;
        muted = palette.muted;
        surface = palette.surface;
        accent = palette.accent;
        int base = palette.base;
        outline = palette.outline;
        toolId = getIntent().getStringExtra("tool_id");
        if (toolId == null) toolId = "";
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(base);
        root.setPadding(dp(16), 0, dp(16), 0);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            WindowInsetsHelper.EdgeInsets edge = WindowInsetsHelper.edgeInsets(insets, true);
            v.setPadding(dp(16) + edge.left, edge.top, dp(16) + edge.right, edge.bottom);
            return insets;
        });
        if (Build.VERSION.SDK_INT >= 30) getWindow().setDecorFitsSystemWindows(false);
        LinearLayout header = new LinearLayout(this);
        header.setGravity(android.view.Gravity.CENTER_VERTICAL);
        Button back = new Button(this);
        back.setText("返回");
        back.setAllCaps(false);
        ToolUi.text(back, accent, 15);
        ToolUi.touch(back, dp(48));
        back.setBackground(ToolUi.ripple(this, Color.TRANSPARENT, dp(12), Color.TRANSPARENT, 0));
        back.setOnClickListener(v -> finish());
        if ("MainActivity".equals(getClass().getSimpleName())) back.setVisibility(View.GONE);
        header.addView(back, new LinearLayout.LayoutParams(dp(76), dp(52)));

        TextView title = new TextView(this);
        String pageTitle = getIntent().getStringExtra("title");
        if (pageTitle == null || pageTitle.isEmpty()) {
            CharSequence fallback = getTitle();
            pageTitle = fallback == null ? "" : fallback.toString();
        }
        title.setText(pageTitle);
        ToolUi.text(title, ink, 21);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        title.setMaxLines(1);
        title.setEllipsize(TextUtils.TruncateAt.END);
        header.addView(title, new LinearLayout.LayoutParams(0, -2, 1));

        copyOutputBtn = new Button(this);
        copyOutputBtn.setText("复制结果");
        copyOutputBtn.setAllCaps(false);
        ToolUi.text(copyOutputBtn, accent, 13);
        ToolUi.touch(copyOutputBtn, dp(48));
        copyOutputBtn.setMinHeight(dp(48));
        copyOutputBtn.setPadding(dp(10), 0, dp(10), 0);
        copyOutputBtn.setBackground(ToolUi.ripple(this, Color.TRANSPARENT, dp(12), outline, dp(1)));
        copyOutputBtn.setVisibility(View.GONE);
        copyOutputBtn.setOnClickListener(v -> copyOutputToClipboard());
        header.addView(copyOutputBtn, new LinearLayout.LayoutParams(-2, dp(48)));

        shareOutputBtn = new Button(this);
        shareOutputBtn.setText("分享");
        shareOutputBtn.setAllCaps(false);
        ToolUi.text(shareOutputBtn, accent, 13);
        ToolUi.touch(shareOutputBtn, dp(48));
        shareOutputBtn.setMinHeight(dp(48));
        shareOutputBtn.setMinWidth(dp(48));
        shareOutputBtn.setPadding(dp(10), 0, dp(10), 0);
        shareOutputBtn.setBackground(ToolUi.ripple(this, Color.TRANSPARENT, dp(12), outline, dp(1)));
        shareOutputBtn.setVisibility(View.GONE);
        shareOutputBtn.setOnClickListener(v -> shareOutput());
        LinearLayout.LayoutParams shareLp = new LinearLayout.LayoutParams(-2, dp(48));
        shareLp.leftMargin = dp(6);
        header.addView(shareOutputBtn, shareLp);

        root.addView(header);

        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setIndeterminate(true);
        progressBar.setIndeterminateTintList(ColorStateList.valueOf(accent));
        progressBar.setVisibility(View.GONE);
        root.addView(progressBar, new LinearLayout.LayoutParams(-1, dp(4)));
        if (!"MainActivity".equals(getClass().getSimpleName())
                && !getIntent().getBooleanExtra(WorkbenchTabBar.EXTRA_HIDE_TABS, false)) {
            HorizontalScrollView tabBar = WorkbenchTabBar.create(this, toolId, surface, accent, muted);
            if (tabBar != null) {
                LinearLayout.LayoutParams tabLp = new LinearLayout.LayoutParams(-1, -2);
                tabLp.setMargins(0, dp(2), 0, dp(6));
                root.addView(tabBar, tabLp);
            }
        }
        scrollView = new ScrollView(this);
        scrollView.setFillViewport(true);
        body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(0, dp(12), 0, dp(24));
        scrollView.addView(body);
        root.addView(scrollView, new LinearLayout.LayoutParams(-1, 0, 1));

        output = new TextView(this);
        ToolUi.text(output, ink, 16);
        output.setTextIsSelectable(true);
        output.setAutoLinkMask(Linkify.WEB_URLS);
        output.setLinksClickable(true);
        output.setLinkTextColor(accent);
        output.setMovementMethod(SelectableUrlMovementMethod.getInstance());
        output.setPadding(dp(14), dp(14), dp(14), dp(14));
        output.setBackground(ToolUi.fill(surface, dp(14), outline, dp(1)));
        setContentView(root);
        // 必须在 setContentView 创建 DecorView 之后再获取 WindowInsetsController，并在最后请求应用边距
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsHelper.applySystemBarAppearance(getWindow().getInsetsController(), !dark);
        }
        root.requestApplyInsets();
    }

    private void copyOutputToClipboard() {
        CharSequence content = output == null ? null : output.getText();
        if (content == null || content.length() == 0) return;
        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("拾用结果", content));
            Toast.makeText(this, "已复制结果到剪贴板", Toast.LENGTH_SHORT).show();
        }
    }

    private void shareOutput() {
        CharSequence content = output == null ? null : output.getText();
        String text = buildShareText(content);
        if (text.isEmpty()) return;
        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType("text/plain");
        send.putExtra(Intent.EXTRA_TEXT, text);
        try {
            startActivity(Intent.createChooser(send, "分享结果"));
        } catch (ActivityNotFoundException ex) {
            Toast.makeText(this, "未找到可用的分享应用", Toast.LENGTH_SHORT).show();
        }
    }

    static boolean isActionableOutput(CharSequence text) {
        if (text == null) return false;
        String trimmed = text.toString().trim();
        return !trimmed.isEmpty() && !"正在处理…".equals(trimmed);
    }

    static boolean shouldAutoScrollOutput(CharSequence text) {
        return isActionableOutput(text);
    }

    static boolean shouldHideProgress(long currentToken, long finishedToken) {
        return currentToken == finishedToken;
    }

    static String buildShareText(CharSequence text) {
        return isActionableOutput(text) ? text.toString().trim() : "";
    }

    protected int dp(float n) { return Math.round(n * getResources().getDisplayMetrics().density); }

    protected TextView note(String text) {
        TextView v = new TextView(this); v.setText(text); ToolUi.text(v, muted, 14); v.setPadding(0, dp(8), 0, dp(8)); body.addView(v); return v;
    }

    protected EditText field(String label, String hint) {
        note(label); EditText v = new EditText(this); v.setId(nextFieldId++); v.setTextColor(ink); v.setHintTextColor(muted); v.setHint(hint);
        ToolUi.text(v, ink, 16); v.setMinHeight(dp(52)); v.setPadding(dp(16), dp(12), dp(16), dp(12)); v.setBackground(ToolUi.ripple(this, surface, dp(16), outline, dp(1))); body.addView(v, new LinearLayout.LayoutParams(-1, -2)); return v;
    }

    protected Spinner select(String label, String... choices) {
        note(label); Spinner spinner = new Spinner(this); spinner.setId(nextFieldId++);
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, choices) {
            @Override public View getView(int p, View convert, android.view.ViewGroup parent) {
                TextView view = (TextView)super.getView(p, convert, parent); ToolUi.text(view, ink, 16); return view;
            }
        };
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item); spinner.setAdapter(adapter);
        spinner.setBackground(ToolUi.ripple(this, surface, dp(14), outline, dp(1))); spinner.setPadding(dp(12), 0, dp(12), 0);
        body.addView(spinner, new LinearLayout.LayoutParams(-1, dp(52))); return spinner;
    }

    private boolean isDestructive(String label) { return label.contains("删除") || label.contains("清空") || label.contains("移除") || label.contains("清除"); }

    protected Button button(String label, Runnable action) {
        int bg = isDestructive(label) ? Color.parseColor("#B3261E") : accent;
        Button b = new Button(this); b.setText(label); ToolUi.text(b, ToolUi.onAccentColor(bg), 15); b.setAllCaps(false); b.setMinHeight(dp(50)); b.setPadding(dp(16), dp(10), dp(16), dp(10)); b.setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)); b.setStateListAnimator(null); b.setBackground(ToolUi.ripple(this, bg, dp(15), Color.TRANSPARENT, 0));
        b.setOnClickListener(v -> { try { action.run(); } catch (Exception | LinkageError ex) { fail(ex); } });
        LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(-1, -2); layout.setMargins(0, dp(8), 0, 0);
        body.addView(b, layout); return b;
    }

    protected void show(String text) {
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            UiLifecycle.runIfAlive(this, () -> show(text)); return;
        }
        if (!UiLifecycle.isAlive(this)) return;
        String safe = text == null ? "" : text;
        if (output.getParent() == null) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
            lp.topMargin = dp(10);
            body.addView(output, lp);
        }
        output.setText(safe);
        boolean actionable = isActionableOutput(safe);
        if (copyOutputBtn != null) {
            copyOutputBtn.setVisibility(actionable ? View.VISIBLE : View.GONE);
        }
        if (shareOutputBtn != null) {
            shareOutputBtn.setVisibility(actionable ? View.VISIBLE : View.GONE);
        }
        if (shouldAutoScrollOutput(safe) && scrollView != null) {
            scrollView.post(() -> {
                if (isFinishing() || isDestroyed() || scrollView == null || output == null) return;
                int targetY = Math.max(0, output.getTop() - dp(12));
                scrollView.smoothScrollTo(0, targetY);
            });
        }
    }

    protected void fail(Throwable ex) {
        String message = ex.getMessage(); show("未完成：" + (message == null || message.trim().isEmpty() ? ex.getClass().getSimpleName() : message));
    }

    private void setProgressVisible(boolean visible) {
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            UiLifecycle.runIfAlive(this, () -> setProgressVisible(visible));
            return;
        }
        if (!UiLifecycle.isAlive(this) || progressBar == null) return;
        progressBar.setVisibility(visible ? View.VISIBLE : View.GONE);
    }

    private void finishBackgroundJob(long token) {
        if (!UiLifecycle.isAlive(this)) return;
        if (shouldHideProgress(activeJobToken.get(), token)) {
            setProgressVisible(false);
        }
    }

    protected void background(Work job) {
        long token = activeJobToken.incrementAndGet();
        setProgressVisible(true);
        show("正在处理…");
        try {
            workers.execute(() -> {
                try {
                    job.run();
                } catch (Exception | LinkageError ex) {
                    UiLifecycle.runIfAlive(this, () -> fail(ex));
                } finally {
                    UiLifecycle.runIfAlive(this, () -> finishBackgroundJob(token));
                }
            });
        } catch (RuntimeException ex) {
            finishBackgroundJob(token);
            fail(ex);
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            SensitiveClipboardHelper.flushPendingClearIfDue(this);
        }
    }

    @Override protected void onDestroy() { workers.shutdownNow(); super.onDestroy(); }

    /**
     * Preserves ArrowKeyMovementMethod long-press text selection while opening tapped URLSpans
     * when no selection is active and guarding against missing browser apps.
     */
    static final class SelectableUrlMovementMethod extends ArrowKeyMovementMethod {
        private static SelectableUrlMovementMethod instance;

        public static SelectableUrlMovementMethod getInstance() {
            if (instance == null) {
                instance = new SelectableUrlMovementMethod();
            }
            return instance;
        }

        static boolean isTouchWithinLineBounds(float x, int y, int layoutHeight, float lineLeft, float lineRight) {
            return y >= 0 && y < layoutHeight && x >= lineLeft && x <= lineRight;
        }

        @Override
        public boolean onTouchEvent(TextView widget, Spannable buffer, MotionEvent event) {
            if (event.getAction() == MotionEvent.ACTION_UP && !widget.hasSelection()) {
                Layout layout = widget.getLayout();
                if (layout != null) {
                    float x = event.getX() - widget.getTotalPaddingLeft() + widget.getScrollX();
                    int y = (int) event.getY() - widget.getTotalPaddingTop() + widget.getScrollY();
                    if (y >= 0 && y < layout.getHeight()) {
                        int line = layout.getLineForVertical(y);
                        float lineLeft = layout.getLineLeft(line);
                        float lineRight = layout.getLineRight(line);
                        if (isTouchWithinLineBounds(x, y, layout.getHeight(), lineLeft, lineRight)) {
                            int offset = layout.getOffsetForHorizontal(line, x);
                            URLSpan[] links = buffer.getSpans(offset, offset, URLSpan.class);
                            if (links.length > 0) {
                                try {
                                    links[0].onClick(widget);
                                } catch (ActivityNotFoundException noBrowser) {
                                    Toast.makeText(widget.getContext(), "这台设备没有能打开该链接的应用", Toast.LENGTH_SHORT).show();
                                }
                                return true;
                            }
                        }
                    }
                }
            }
            return super.onTouchEvent(widget, buffer, event);
        }
    }
}
