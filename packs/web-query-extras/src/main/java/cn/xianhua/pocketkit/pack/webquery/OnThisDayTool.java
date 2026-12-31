package cn.xianhua.pocketkit.pack.webquery;

import cn.xianhua.pocketkit.device.Http;
import cn.xianhua.pocketkit.device.Ui;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Locale;

/**
 * 106 历史上的今天（扩展包副本，逻辑来自 {@code WebQueryTools.OnThisDay}）。
 */
public final class OnThisDayTool {

    private OnThisDayTool() {
    }

    public static boolean supports(String id) {
        return "106".equals(id);
    }

    public static String limitation(String id) {
        return "106".equals(id)
                ? "使用维基百科 OnThisDay 公开接口获取指定月日的历史事件；网络失败会明确提示，不会伪造空结果。"
                : "";
    }

    public static void build(Ui ui) {
        ui.note("获取「历史上的今天」发生的事件，来自维基百科 OnThisDay 公开接口。");
        ui.note("联网说明：只发送月日参数到 api.wikimedia.org，不发送任何个人信息。");
        ui.note("内容由维基百科社区维护，可能不完整或存在争议；某些网络环境下该接口不可达。");

        java.util.Calendar now = java.util.Calendar.getInstance();
        int month = now.get(java.util.Calendar.MONTH) + 1;
        int day = now.get(java.util.Calendar.DAY_OF_MONTH);

        android.widget.EditText monthField = ui.field("月（1-12）", String.valueOf(month));
        android.widget.EditText dayField = ui.field("日（1-31）", String.valueOf(day));

        ui.button("查询今天", () -> fetch(ui, month, day));
        ui.button("查询指定日期", () -> {
            int m = parseInt(monthField.getText().toString(), -1);
            int d = parseInt(dayField.getText().toString(), -1);
            if (m < 1 || m > 12 || d < 1 || d > 31) {
                ui.fail(new IllegalArgumentException("月和日必须是合法数字（月 1-12，日 1-31）。"));
                return;
            }
            fetch(ui, m, d);
        });
        ui.show("按「查询今天」，或填写月日后按「查询指定日期」。");
    }

    private static void fetch(Ui ui, int month, int day) {
        ui.background(() -> {
            String url = String.format(Locale.US,
                    "https://api.wikimedia.org/feed/v1/wikipedia/zh/onthisday/events/%d/%d", month, day);
            Http.Response response = Http.get(url, "application/json");
            ui.activity().runOnUiThread(() -> ui.show(render(response, month, day)));
        });
    }

    public static String render(Http.Response response, int month, int day) {
        if (!response.ok()) {
            return String.format(Locale.US, "%d 月 %d 日 查询失败。\n", month, day)
                    + WebQueryPackSupport.failureText(response)
                    + "\n提示：api.wikimedia.org 在部分网络环境下不可达。";
        }
        try {
            JSONObject json = new JSONObject(response.body);
            JSONArray events = json.optJSONArray("events");
            if (events == null || events.length() == 0) {
                return String.format(Locale.US, "%d 月 %d 日没有返回事件记录。", month, day);
            }
            StringBuilder sb = new StringBuilder();
            sb.append(String.format(Locale.US, "%d 月 %d 日 历史上的今天（共 %d 条）\n",
                    month, day, events.length()));
            int shown = Math.min(events.length(), 15);
            for (int i = 0; i < shown; i++) {
                JSONObject event = events.optJSONObject(i);
                if (event == null) {
                    continue;
                }
                sb.append('\n').append(event.optInt("year", 0)).append(" 年\n  ")
                        .append(event.optString("text")).append('\n');
                JSONArray pages = event.optJSONArray("pages");
                if (pages != null && pages.length() > 0) {
                    JSONObject page = pages.optJSONObject(0);
                    if (page != null) {
                        sb.append("  参考：").append(page.optString("title")).append('\n');
                    }
                }
            }
            if (events.length() > shown) {
                sb.append("\n…另有 ").append(events.length() - shown).append(" 条未显示。");
            }
            sb.append("\n\n来源：维基百科 OnThisDay（社区维护，CC BY-SA）。");
            return sb.toString();
        } catch (Exception ex) {
            return "返回内容无法解析为 JSON。\n" + WebQueryPackSupport.failureText(response)
                    + "\n解析错误：" + ex.getMessage();
        }
    }

    private static int parseInt(String raw, int fallback) {
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException ex) {
            return fallback;
        }
    }
}
