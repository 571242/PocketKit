package cn.xianhua.pocketkit.pack.sample;

import android.view.View;
import android.widget.TextView;
import cn.xianhua.pocketkit.pack.api.PackHostBridge;
import cn.xianhua.pocketkit.pack.api.PackTool;

/**
 * 示例独立 `.apk` 插件工具：演示同时使用 {@link PackHostBridge} 程序化控件与编译后的插件 XML 资源。
 */
public final class SamplePackTool implements PackTool {

    @Override
    public void build(String toolId, PackHostBridge host) {
        View panel = host.pluginLayoutInflater().inflate(R.layout.sample_pack_panel, host.body(), false);
        TextView messageView = panel.findViewById(R.id.sample_pack_message);
        if (messageView != null) {
            messageView.setTextColor(host.ink());
        }
        host.body().addView(panel);

        String greeting = host.pluginResources().getString(R.string.sample_pack_greeting);
        String packageIdHex = String.format("0x%02x", (R.string.sample_pack_greeting >>> 24) & 0xFF);

        host.button("检查插件资源包 ID", () ->
                host.show(greeting + "\n工具编号：" + toolId + "\n资源包 ID：" + packageIdHex));
    }

    @Override
    public boolean supports(String toolId) {
        return "P901".equals(toolId);
    }

    @Override
    public String limitation(String toolId) {
        return supports(toolId) ? "" : "示例插件仅支持工具编号 P901。";
    }
}
