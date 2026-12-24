package cn.xianhua.pocketkit.automation;

import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.provider.Settings;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;
import android.widget.Toast;
import cn.xianhua.pocketkit.device.TicketTapService;

/** 系统下拉控制中心快捷磁贴：一键武装或取消「分享秒回」。 */
public final class JumpReturnTileService extends TileService {

    public static void requestRefresh(Context context) {
        if (context == null) return;
        try {
            TileService.requestListeningState(
                    context.getApplicationContext(),
                    new ComponentName(context.getApplicationContext(), JumpReturnTileService.class));
        } catch (RuntimeException ignored) { }
    }

    @Override public void onStartListening() {
        super.onStartListening();
        syncTile();
    }

    @Override public void onClick() {
        super.onClick();
        if (!TicketTapService.isEnabled()) {
            Toast.makeText(this, "请先开启拾用无障碍服务", Toast.LENGTH_SHORT).show();
            openAccessibilitySettings();
            syncTile();
            return;
        }
        boolean armed = JumpReturnController.toggle(this, true);
        Toast.makeText(this, armed ? "分享秒回已武装" : "分享秒回已关闭", Toast.LENGTH_SHORT).show();
        syncTile();
    }

    private void syncTile() {
        Tile tile = getQsTile();
        if (tile == null) return;
        boolean armed = JumpReturnController.isArmed();
        tile.setLabel("分享秒回");
        tile.setState(armed ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        if (Build.VERSION.SDK_INT >= 29) {
            if (!TicketTapService.isEnabled()) {
                tile.setSubtitle("需开无障碍");
            } else if (armed) {
                tile.setSubtitle("剩余 " + JumpReturnController.remainingSeconds() + "s");
            } else {
                tile.setSubtitle("点按武装");
            }
        }
        tile.updateTile();
    }

    private void openAccessibilitySettings() {
        Intent intent = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (Build.VERSION.SDK_INT >= 34) {
            PendingIntent pi = PendingIntent.getActivity(
                    this, 2050, intent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            startActivityAndCollapse(pi);
        } else {
            startActivityAndCollapse(intent);
        }
    }
}
