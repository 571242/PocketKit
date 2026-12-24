package cn.xianhua.pocketkit.browser;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import org.json.JSONObject;

/**
 * Optionally restarts enabled background script tasks after device reboot or app update.
 * Runs in :script_browser and gracefully logs if the OS blocks background FGS start.
 */
public final class ScriptBootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action) && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            return;
        }
        try {
            BrowserScriptStore store = new BrowserScriptStore(context);
            JSONObject settings = store.readSettings();
            if (!settings.optBoolean("autoStartOnBoot", false)) return;
            if (!store.hasEnabledTasks()) return;
            BrowserTaskService.startAllEnabled(context);
            store.appendLog("开机自启", "LOG", "已触发自动拉起后台网页任务");
        } catch (Exception ex) {
            try {
                new BrowserScriptStore(context).appendLog(
                        "开机自启", "ERR", "系统限制后台自启（请确认已加入电池优化白名单并开启自启权限）：" + ex.getMessage());
            } catch (Exception ignored) { }
        }
    }
}
