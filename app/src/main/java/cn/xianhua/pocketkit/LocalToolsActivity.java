package cn.xianhua.pocketkit;

import android.os.Bundle;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.TextView;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

import cn.xianhua.pocketkit.local.AiApiChatTool;
import cn.xianhua.pocketkit.local.CalcTools;
import cn.xianhua.pocketkit.local.ColorTools;
import cn.xianhua.pocketkit.local.DevWorkbenchTool;
import cn.xianhua.pocketkit.local.KeyCleanTool;
import cn.xianhua.pocketkit.local.LifeTools;
import cn.xianhua.pocketkit.local.LocalTool;
import cn.xianhua.pocketkit.local.MoneyTools;
import cn.xianhua.pocketkit.local.TextTools;

/**
 * 本地工具宿主（002 003 035–066、B02 B05 以及开发者编码/安全套件 D02 D03）。
 *
 * 每个工具是一个 LocalTool 实现，每次 Activity 创建时通过工厂生成独立实例，
 * 彻底杜绝屏幕旋转或深浅色切换重建时旧实例 onDestroy 误释放新实例资源的竞态问题。
 */
public class LocalToolsActivity extends BaseToolActivity {

    private static final Map<String, Supplier<LocalTool>> FACTORIES = new LinkedHashMap<>();
    private static final Map<String, String> LIMITS = new LinkedHashMap<>();

    static {
        register(ColorTools::new);
        register(TextTools::new);
        register(CalcTools::new);
        register(LifeTools::new);
        register(MoneyTools::new);
        register(DevWorkbenchTool::new);
        register(KeyCleanTool::new);
        register(AiApiChatTool::new);
    }

    protected static void register(Supplier<LocalTool> factory) {
        LocalTool sample = factory.get();
        for (String id : sample.ids()) {
            FACTORIES.put(id, factory);
        }
        for (Map.Entry<String, String> e : sample.limitations().entrySet()) {
            LIMITS.put(e.getKey(), e.getValue());
        }
    }

    /** 主界面用：该入口是否有真实实现。 */
    public static boolean supports(String id) {
        return id != null && FACTORIES.containsKey(id);
    }

    /** 主界面用：入口说明或已知边界。空字符串表示无特别说明。 */
    public static String limitation(String id) {
        if (id == null) {
            return "缺少 tool_id。";
        }
        if (!FACTORIES.containsKey(id)) {
            return LIMITS.getOrDefault(id, "暂时没有这个工具。");
        }
        return LIMITS.getOrDefault(id, "");
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        Supplier<LocalTool> factory = FACTORIES.get(toolId);
        if (factory == null) {
            String why = limitation(toolId);
            note(toolId.isEmpty() ? "没有指定要打开的工具。" : "工具 " + toolId + " 暂时不可用。");
            if (!why.isEmpty()) {
                note(why);
            }
            return;
        }
        LocalTool tool = factory.get();
        activeTool = tool;
        String why = LIMITS.get(toolId);
        if (why != null && !why.isEmpty()) {
            note(why);
        }
        try {
            tool.install(this);
        } catch (RuntimeException e) {
            fail(e);
        }
    }

    private LocalTool activeTool;

    @Override protected void onDestroy() {
        // 仅释放归属当前 Activity 独立持有的工具实例资源
        if (activeTool != null) {
            try {
                activeTool.release();
            } catch (RuntimeException ignored) {
                // 释放失败不应影响退出
            }
            activeTool = null;
        }
        super.onDestroy();
    }

    // ---------- 给 local 子包用的界面桥接 ----------

    /** 当前要打开的工具 id。 */
    public String toolIdOf() {
        return toolId == null ? "" : toolId;
    }

    public EditText uiField(String label, String hint) {
        return field(label, hint);
    }

    public Spinner uiSelect(String label, String... choices) {
        return select(label, choices);
    }

    public Button uiButton(String label, Runnable action) {
        return button(label, action);
    }

    public TextView uiNote(String text) {
        return note(text);
    }

    public void uiShow(String text) {
        show(text);
    }

    public void uiFail(Throwable ex) {
        fail(ex);
    }

    public void uiBackground(Work job) {
        background(job);
    }

    public LinearLayout uiBody() {
        return body;
    }

    public int uiDp(float n) {
        return dp(n);
    }

    /** 与基类同一套配色，供 local 子包里的自制控件复用。 */
    public int uiInk() {
        return ink;
    }

    public int uiMuted() {
        return muted;
    }

    public int uiAccent() {
        return accent;
    }

    public int uiSurface() {
        return surface;
    }

    /** 在当前界面追加一个可交互的自定义视图（例如色块行）。 */
    public void uiAdd(View v, int heightDp) {
        body.addView(v, new LinearLayout.LayoutParams(-1, dp(heightDp)));
    }

    public void uiAdd(View v) {
        body.addView(v, new LinearLayout.LayoutParams(-1, -2));
    }

    /** 工具在多线程里更新界面用。 */
    public void uiRunOnUiThread(Runnable r) {
        UiLifecycle.runIfAlive(LocalToolsActivity.this, r);
    }

    /** 给界面加一条分隔空隙。 */
    public void uiGap() {
        View v = new View(this);
        body.addView(v, new LinearLayout.LayoutParams(-1, dp(12)));
    }

    /** 追加只读的小号文本，用于展示长结果。 */
    public TextView uiOutputBlock() {
        TextView v = new TextView(this);
        v.setTextSize(15);
        v.setTextColor(ink);
        v.setTextIsSelectable(true);
        v.setPadding(dp(12), dp(12), dp(12), dp(12));
        v.setBackground(ToolUi.fill(surface, dp(14), android.graphics.Color.TRANSPARENT, 0));
        body.addView(v, new LinearLayout.LayoutParams(-1, -2));
        return v;
    }

    /**
     * 追加一个可反复重绘的容器。
     *
     * 需要动态刷新的面板必须用它，而不是直接操作 uiBody()：
     * body 里同时装着输入框与按钮，直接清空会把用户正在填的表单一起删掉，
     * 而不断往 body 追加又会让界面无限增长。
     */
    public LinearLayout uiContainer() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        body.addView(c, new LinearLayout.LayoutParams(-1, -2));
        return c;
    }
}
