package cn.xianhua.pocketkit.pack.webquery;

import cn.xianhua.pocketkit.device.Http;
import cn.xianhua.pocketkit.device.Ui;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 097 快递查询（扩展包副本，逻辑来自 {@code WebQueryTools.ExpressQuery}）。
 */
public final class ExpressQueryTool {

    private ExpressQueryTool() {
    }

    public static boolean supports(String id) {
        return "097".equals(id);
    }

    public static String limitation(String id) {
        return "097".equals(id)
                ? "使用快递100的公开查询页面接口。多数快递公司需要正确的运单号与承运商；未填承运商时会先尝试自动识别。该接口不是官方开放平台 API，可能限流或变更。"
                : "";
    }

    public static void build(Ui ui) {
        ui.note("查询快递物流轨迹。可以只填运单号（会先尝试自动识别承运商），也可以手动指定。");
        ui.note("联网说明：运单号会发送到快递100的公开查询接口。运单号属于个人信息，请注意分享屏幕时的隐私。");
        ui.note("该接口不是官方开放平台 API，可能限流或变更；查询不到时会如实说明原因。");

        android.widget.EditText number = ui.field("运单号", "例如 YT1234567890");
        android.widget.EditText carrier = ui.field("承运商代码（可留空自动识别）", "例如 yuantong、shunfeng、zhongtong");

        ui.button("自动识别承运商", () -> {
            String postId = number.getText().toString().trim();
            if (postId.isEmpty()) {
                ui.fail(new IllegalArgumentException("请先填写运单号。"));
                return;
            }
            ui.background(() -> {
                Http.Response response = Http.get(
                        "https://www.kuaidi100.com/autonumber/autoComNum?text=" + WebQueryPackSupport.encode(postId),
                        "application/json");
                String text;
                if (!response.ok()) {
                    text = "识别失败。\n" + WebQueryPackSupport.failureText(response);
                } else {
                    try {
                        JSONObject json = new JSONObject(response.body);
                        JSONArray auto = json.optJSONArray("auto");
                        StringBuilder sb = new StringBuilder();
                        sb.append("运单号：").append(postId).append('\n');
                        if (auto == null || auto.length() == 0) {
                            sb.append("未能识别出承运商，请手动指定承运商代码后查询。");
                        } else {
                            sb.append("可能的承运商：\n");
                            for (int i = 0; i < auto.length(); i++) {
                                JSONObject item = auto.optJSONObject(i);
                                if (item != null) {
                                    sb.append("  ").append(item.optString("name"))
                                            .append("（代码 ").append(item.optString("comCode")).append("）\n");
                                }
                            }
                        }
                        text = sb.toString();
                    } catch (Exception ex) {
                        text = "返回内容无法解析：" + response.body;
                    }
                }
                final String result = text;
                ui.activity().runOnUiThread(() -> ui.show(result));
            });
        });

        ui.button("查询物流轨迹", () -> {
            String postId = number.getText().toString().trim();
            String type = carrier.getText().toString().trim();
            if (postId.isEmpty() || type.isEmpty()) {
                ui.fail(new IllegalArgumentException("查询需要同时填写运单号和承运商代码；可先用上面的识别按钮获取代码。"));
                return;
            }
            ui.background(() -> {
                Http.Response response = Http.get(
                        "https://www.kuaidi100.com/query?type=" + WebQueryPackSupport.encode(type)
                                + "&postid=" + WebQueryPackSupport.encode(postId),
                        "application/json");
                ui.activity().runOnUiThread(() -> ui.show(renderExpress(postId, type, response)));
            });
        });
        ui.show("填写运单号后按「自动识别承运商」，再按「查询物流轨迹」。");
    }

    public static String renderExpress(String postId, String type, Http.Response response) {
        if (!response.ok()) {
            return "查询失败。\n" + WebQueryPackSupport.failureText(response);
        }
        try {
            JSONObject json = new JSONObject(response.body);
            String message = json.optString("message");
            if (!"ok".equalsIgnoreCase(message)) {
                return "接口返回失败：" + (message.isEmpty() ? response.body : message)
                        + "\n请确认运单号与承运商代码是否匹配。";
            }
            StringBuilder sb = new StringBuilder();
            sb.append("运单号：").append(json.optString("nu", postId)).append('\n');
            sb.append("承运商：").append(json.optString("com", type)).append('\n');
            String state = json.optString("state");
            sb.append("状态：").append(stateText(state)).append('\n');
            sb.append("是否已签收：").append("3".equals(state) ? "是" : "否").append("\n\n");

            JSONArray data = json.optJSONArray("data");
            if (data == null || data.length() == 0) {
                sb.append("暂无轨迹信息。可能是运单号刚生成、承运商未回传，或查询过于频繁被限流。");
            } else {
                sb.append("物流轨迹（最新在前）：\n");
                for (int i = 0; i < data.length(); i++) {
                    JSONObject item = data.optJSONObject(i);
                    if (item != null) {
                        sb.append('\n').append(item.optString("ftime", item.optString("time"))).append('\n');
                        sb.append("  ").append(item.optString("context")).append('\n');
                    }
                }
            }
            sb.append("\n数据来自快递100公开查询接口，非快递公司官方数据。");
            return sb.toString();
        } catch (Exception ex) {
            return "返回内容无法解析为 JSON。\n" + WebQueryPackSupport.failureText(response)
                    + "\n解析错误：" + ex.getMessage();
        }
    }

    private static String stateText(String state) {
        switch (state) {
            case "0": return "在途";
            case "1": return "揽收";
            case "2": return "疑难";
            case "3": return "已签收";
            case "4": return "退签";
            case "5": return "派件";
            case "6": return "退回";
            default: return "未知";
        }
    }
}
