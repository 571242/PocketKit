package cn.xianhua.pocketkit;

import android.content.Intent;
import android.os.Bundle;

/** Legacy V03 entry kept so old launcher shortcuts forward cleanly into AvWorkbenchActivity. */
public final class VoiceOverlayActivity extends BaseToolActivity {
    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        Intent forward = new Intent(this, AvWorkbenchActivity.class)
                .putExtra("tool_id", "V01")
                .putExtra("legacy_tool_id", "V03")
                .putExtra("title", ToolCatalog.name("V01", "影音工作台"));
        startActivity(forward);
        finish();
    }

    public static boolean supports(String id) { return "V03".equals(id); }

    public static String limitation(String id) {
        return "悬浮窗流式录音、本地 DSP 8 种音色变声、试听与 M4A/WAV 媒体库导出分享；不支持向游戏麦克风直接注入音频。";
    }
}
