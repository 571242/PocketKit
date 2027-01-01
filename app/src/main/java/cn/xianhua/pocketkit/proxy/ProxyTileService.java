package cn.xianhua.pocketkit.proxy;

import android.annotation.SuppressLint;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.net.VpnService;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;
import cn.xianhua.pocketkit.ServiceStartGuard;

/**
 * 系统下拉控制中心快捷磁贴：一键启停代理，实时显示当前模式与节点。
 */
public final class ProxyTileService extends TileService {

    interface TileClickActions {
        boolean stopVpn();
        boolean stopVpnServiceFallback();
        boolean startVpn();
        void openWorkbench();
        void syncTile();
    }

    static void handleStopClick(TileClickActions actions) {
        if (!actions.stopVpn()) {
            actions.stopVpnServiceFallback();
        }
        actions.syncTile();
    }

    static void handleStartClick(TileClickActions actions) {
        if (!actions.startVpn()) {
            actions.openWorkbench();
        }
        actions.syncTile();
    }

    public static void requestRefresh(Context context) {
        if (context == null) return;
        try {
            TileService.requestListeningState(
                    context.getApplicationContext(),
                    new ComponentName(context.getApplicationContext(), ProxyTileService.class));
        } catch (RuntimeException ignored) { }
    }

    @Override
    public void onStartListening() {
        super.onStartListening();
        ProxyState.get().init(this);
        syncTile();
    }

    @Override
    public void onClick() {
        super.onClick();
        ProxyState.get().init(this);
        ProxyState state = ProxyState.get();
        ProxyState.Status status = state.getStatus();
        if (status == ProxyState.Status.DISCONNECTING) return;
        if (status == ProxyState.Status.CONNECTED || status == ProxyState.Status.CONNECTING) {
            handleStopClick(createTileClickActions());
            return;
        }
        // 非直连模式若尚未选有效节点，尝试自动选中首个可用节点；仍无节点或未获 VPN 授权则跳转代理工作台
        if (state.getMode() != ProxyState.Mode.DIRECT) {
            ProxyProfileManager profiles = new ProxyProfileManager(this);
            ProxyProfileManager.Node resolved = profiles.resolveSelectedNode(state.getSelectedProxy());
            if (resolved == null) {
                ProxyProfileManager.Node fallback = firstUsable(profiles.getEnabledNodes());
                if (fallback == null) fallback = firstUsable(profiles.getNodes());
                if (fallback == null) {
                    openProxyWorkbench();
                    return;
                }
                profiles.rememberSelectedNode(fallback);
                state.setSelectedNode(fallback.name, fallback, this);
            }
        }
        if (VpnService.prepare(this) != null) {
            openProxyWorkbench();
            return;
        }
        handleStartClick(createTileClickActions());
    }

    private TileClickActions createTileClickActions() {
        return new TileClickActions() {
            @Override public boolean stopVpn() {
                return PocketVpnService.stop(ProxyTileService.this);
            }

            @Override public boolean stopVpnServiceFallback() {
                return ServiceStartGuard.stopService(
                        ProxyTileService.this, new Intent(ProxyTileService.this, PocketVpnService.class)).succeeded();
            }

            @Override public boolean startVpn() {
                return PocketVpnService.start(ProxyTileService.this);
            }

            @Override public void openWorkbench() {
                openProxyWorkbench();
            }

            @Override public void syncTile() {
                ProxyTileService.this.syncTile();
            }
        };
    }

    private void syncTile() {
        Tile tile = getQsTile();
        if (tile == null) return;
        ProxyState state = ProxyState.get();
        ProxyState.Status status = state.getStatus();
        if (status == ProxyState.Status.CONNECTED) {
            tile.setState(Tile.STATE_ACTIVE);
            tile.setLabel("拾用代理");
            if (Build.VERSION.SDK_INT >= 29) {
                String sub = state.getMode() == ProxyState.Mode.DIRECT
                        ? state.getMode().label
                        : state.getMode().label + " · " + state.getSelectedProxy();
                tile.setSubtitle(sub);
            }
        } else if (status == ProxyState.Status.CONNECTING || status == ProxyState.Status.DISCONNECTING) {
            tile.setState(Tile.STATE_ACTIVE);
            tile.setLabel(status == ProxyState.Status.CONNECTING ? "正在连接…" : "正在断开…");
            if (Build.VERSION.SDK_INT >= 29) tile.setSubtitle(state.getMode().label);
        } else {
            tile.setState(Tile.STATE_INACTIVE);
            tile.setLabel("拾用代理");
            if (Build.VERSION.SDK_INT >= 29) tile.setSubtitle("未连接");
        }
        tile.updateTile();
    }

    private void openProxyWorkbench() {
        Intent intent = new Intent(this, ProxyActivity.class)
                .putExtra("tool_id", "P01")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (Build.VERSION.SDK_INT >= 34) {
            PendingIntent pi = PendingIntent.getActivity(
                    this, 2049, intent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            startActivityAndCollapse(pi);
        } else {
            startActivityAndCollapseLegacy(intent);
        }
    }

    @SuppressWarnings("deprecation")
    @SuppressLint("StartActivityAndCollapseDeprecated")
    private void startActivityAndCollapseLegacy(Intent intent) {
        startActivityAndCollapse(intent);
    }

    private static ProxyProfileManager.Node firstUsable(java.util.List<ProxyProfileManager.Node> list) {
        if (list == null) return null;
        for (ProxyProfileManager.Node n : list) {
            if (n != null && n.usable()) return n;
        }
        return null;
    }
}
