package cn.xianhua.pocketkit.proxy;

import android.net.*;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.system.OsConstants;
import io.nekohasekai.libbox.*;
import java.net.InetSocketAddress;
import java.util.*;

/** Android network integration; every core socket must escape its own TUN. */
final class ProxyPlatform implements PlatformInterface {
    private static final long NETWORK_DEBOUNCE_MS = 250L;

    private final PocketVpnService service;
    private final ConnectivityManager connectivity;
    private final Handler debounceHandler = new Handler(Looper.getMainLooper());
    private final Runnable debouncedRefresh = this::refreshDefault;
    private volatile InterfaceUpdateListener listener;
    private ConnectivityManager.NetworkCallback callback;
    private volatile Network underlying;
    private boolean hasReportedDefault;
    private long lastNetHandle = -1L;
    private String lastIfName = "";
    private int lastIfIndex = -1;
    private boolean lastMetered;
    private boolean lastValidated;
    private volatile long dnsCacheClearedAtMs;

    ProxyPlatform(PocketVpnService service) {
        this.service = service;
        connectivity = service.getSystemService(ConnectivityManager.class);
    }

    public boolean usePlatformAutoDetectInterfaceControl() { return true; }
    public void autoDetectInterfaceControl(int fd) throws Exception {
        if (!service.protect(fd)) throw new java.io.IOException("Cannot protect proxy socket");
    }
    public int openTun(TunOptions options) throws Exception { return service.openTun(options); }
    public boolean useProcFS() { return Build.VERSION.SDK_INT < 29; }
    public ConnectionOwner findConnectionOwner(int protocol, String src, int srcPort, String dst, int dstPort) throws Exception {
        if (Build.VERSION.SDK_INT < 29) throw new UnsupportedOperationException("Process lookup requires Android 10");
        int uid = connectivity.getConnectionOwnerUid(protocol, new InetSocketAddress(src, srcPort), new InetSocketAddress(dst, dstPort));
        if (uid == Process.INVALID_UID) throw new java.io.IOException("Connection owner unavailable");
        ConnectionOwner result = new ConnectionOwner();
        result.setUserId(uid);
        String[] packages = service.getPackageManager().getPackagesForUid(uid);
        result.setAndroidPackageNames(strings(packages == null ? Collections.emptyList() : Arrays.asList(packages)));
        return result;
    }

    public synchronized void startDefaultInterfaceMonitor(InterfaceUpdateListener update) {
        listener = update;
        if (callback == null) {
            callback = new ConnectivityManager.NetworkCallback() {
                public void onAvailable(Network network) { scheduleRefreshDefault(); }
                public void onLost(Network network) { scheduleRefreshDefault(); }
                public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
                    if (caps != null && sameNetwork(network, underlying) && hasReportedDefault) {
                        boolean metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
                        boolean validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
                        if (metered == lastMetered && validated == lastValidated) return;
                    }
                    scheduleRefreshDefault();
                }
                public void onLinkPropertiesChanged(Network network, LinkProperties links) { scheduleRefreshDefault(); }
            };
            connectivity.registerNetworkCallback(new NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build(), callback);
        }
        refreshDefault();
    }

    /** 对系统高频网络状态回调做 250ms 防抖合并，避免切网瞬间反复冲击内核默认路由。 */
    private void scheduleRefreshDefault() {
        debounceHandler.removeCallbacks(debouncedRefresh);
        debounceHandler.postDelayed(debouncedRefresh, NETWORK_DEBOUNCE_MS);
    }

    private synchronized void refreshDefault() {
        InterfaceUpdateListener update = listener;
        if (update == null || connectivity == null) return;
        Network chosen = selectBestPhysicalNetwork();
        boolean netChanged = !sameNetwork(chosen, underlying);
        underlying = chosen;
        if (chosen == null) {
            if (!hasReportedDefault || lastNetHandle != -1L || !lastIfName.isEmpty() || lastIfIndex != -1) {
                hasReportedDefault = true;
                lastNetHandle = -1L;
                lastIfName = "";
                lastIfIndex = -1;
                lastMetered = false;
                lastValidated = false;
                service.setUnderlyingNetworks(null);
                update.updateDefaultInterface("", -1, false, false);
            }
            return;
        }
        LinkProperties links = connectivity.getLinkProperties(chosen);
        NetworkCapabilities caps = connectivity.getNetworkCapabilities(chosen);
        if (links == null || links.getInterfaceName() == null || caps == null) return;
        try {
            java.net.NetworkInterface net = java.net.NetworkInterface.getByName(links.getInterfaceName());
            if (net == null) return;
            String ifName = net.getName();
            int ifIndex = net.getIndex();
            boolean metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
            boolean validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
            long netHandle = chosen.getNetworkHandle();
            boolean sameSignature = hasReportedDefault
                    && lastNetHandle == netHandle
                    && lastIfIndex == ifIndex
                    && lastMetered == metered
                    && lastValidated == validated
                    && ifName.equals(lastIfName);
            if (sameSignature) return;

            boolean realTopologySwitch = hasReportedDefault
                    && (netChanged || lastNetHandle != netHandle || !ifName.equals(lastIfName) || lastIfIndex != ifIndex);
            hasReportedDefault = true;
            lastNetHandle = netHandle;
            lastIfName = ifName;
            lastIfIndex = ifIndex;
            lastMetered = metered;
            lastValidated = validated;
            service.setUnderlyingNetworks(new Network[]{chosen});
            update.updateDefaultInterface(ifName, ifIndex, metered, false);
            // 物理默认网络发生真实切换时，主动重置内核旧连接并刷新出口 IP 探测
            if (realTopologySwitch) {
                service.onUnderlyingNetworkChanged();
            }
        } catch (java.net.SocketException ignored) { }
    }

    /** 优先挑选已通过系统连通性验证（VALIDATED）的物理网卡；无已验证网络时再优雅降级。 */
    private Network selectBestPhysicalNetwork() {
        Network active = connectivity.getActiveNetwork();
        if (usable(active, true)) return active;
        for (Network network : connectivity.getAllNetworks()) {
            if (usable(network, true)) return network;
        }
        if (usable(active, false)) return active;
        if (usable(underlying, false)) return underlying;
        for (Network network : connectivity.getAllNetworks()) {
            if (usable(network, false)) return network;
        }
        return null;
    }

    private static boolean sameNetwork(Network a, Network b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        return a.getNetworkHandle() == b.getNetworkHandle();
    }

    private boolean usable(Network network) {
        return usable(network, false);
    }

    private boolean usable(Network network, boolean requireValidated) {
        if (network == null || connectivity == null) return false;
        NetworkCapabilities caps = connectivity.getNetworkCapabilities(network);
        if (caps == null
                || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
            return false;
        }
        return !requireValidated || caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
    }

    public synchronized void closeDefaultInterfaceMonitor(InterfaceUpdateListener ignored) {
        listener = null;
        debounceHandler.removeCallbacks(debouncedRefresh);
        if (callback != null) {
            ConnectivityManager.NetworkCallback previous = callback;
            callback = null;
            try { connectivity.unregisterNetworkCallback(previous); } catch (RuntimeException ignoredError) { }
        }
        underlying = null;
        hasReportedDefault = false;
        lastNetHandle = -1L;
        lastIfName = "";
        lastIfIndex = -1;
        lastMetered = false;
        lastValidated = false;
    }
    void close() { closeDefaultInterfaceMonitor(null); }

    public NetworkInterfaceIterator getInterfaces() throws Exception {
        List<io.nekohasekai.libbox.NetworkInterface> result = new ArrayList<>();
        for (Network network : connectivity.getAllNetworks()) {
            if (!usable(network)) continue;
            LinkProperties links = connectivity.getLinkProperties(network);
            NetworkCapabilities caps = connectivity.getNetworkCapabilities(network);
            if (links == null || links.getInterfaceName() == null || caps == null) continue;
            java.net.NetworkInterface nativeInterface = java.net.NetworkInterface.getByName(links.getInterfaceName());
            if (nativeInterface == null) continue;
            io.nekohasekai.libbox.NetworkInterface item = new io.nekohasekai.libbox.NetworkInterface();
            item.setName(nativeInterface.getName());
            item.setIndex(nativeInterface.getIndex());
            item.setMTU(nativeInterface.getMTU());
            int flags = OsConstants.IFF_UP | OsConstants.IFF_RUNNING;
            if (nativeInterface.isLoopback()) flags |= OsConstants.IFF_LOOPBACK;
            if (nativeInterface.isPointToPoint()) flags |= OsConstants.IFF_POINTOPOINT;
            if (nativeInterface.supportsMulticast()) flags |= OsConstants.IFF_MULTICAST;
            item.setFlags(flags);
            item.setType(caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ? Libbox.InterfaceTypeWIFI
                    : caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ? Libbox.InterfaceTypeCellular
                    : caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ? Libbox.InterfaceTypeEthernet : Libbox.InterfaceTypeOther);
            item.setMetered(!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED));
            List<String> addresses = new ArrayList<>(), dns = new ArrayList<>(), gateways = new ArrayList<>();
            for (LinkAddress address : links.getLinkAddresses()) addresses.add(address.toString());
            for (java.net.InetAddress address : links.getDnsServers()) dns.add(address.getHostAddress());
            for (RouteInfo route : links.getRoutes()) if (route.isDefaultRoute() && route.getGateway() != null) gateways.add(route.getGateway().getHostAddress());
            item.setAddresses(strings(addresses));
            item.setDNSServer(strings(dns));
            item.setGateway(strings(gateways));
            result.add(item);
        }
        Iterator<io.nekohasekai.libbox.NetworkInterface> iterator = result.iterator();
        return new NetworkInterfaceIterator() {
            public boolean hasNext() { return iterator.hasNext(); }
            public io.nekohasekai.libbox.NetworkInterface next() { return iterator.next(); }
        };
    }

    static StringIterator strings(List<String> values) {
        Iterator<String> iterator = values.iterator();
        return new StringIterator() {
            public int len() { return values.size(); }
            public boolean hasNext() { return iterator.hasNext(); }
            public String next() { return iterator.next(); }
        };
    }
    public boolean underNetworkExtension() { return false; }
    public boolean includeAllNetworks() { return false; }
    public LocalDNSTransport localDNSTransport() { return null; }
    /**
     * 平台层 DNS 缓存清理回调：libbox 在清缓存或重置网络时回调至此。
     * 仅记录清理时间戳，绝不清空 lastNetHandle / lastIfName / lastIfIndex，
     * 否则下一次信号强度波动触发 onCapabilitiesChanged 时会被误判为物理切网，引发无限 resetNetwork 断流循环。
     */
    public void clearDNSCache() {
        dnsCacheClearedAtMs = System.currentTimeMillis();
    }

    long getDnsCacheClearedAtMs() {
        return dnsCacheClearedAtMs;
    }
    public WIFIState readWIFIState() { return null; }
    public void registerMyInterface(String name) { }
    public void sendNotification(io.nekohasekai.libbox.Notification notification) { }
    public void cancelNotification(String id, int type) { }
    public void startNeighborMonitor(NeighborUpdateListener listener) { }
    public void closeNeighborMonitor(NeighborUpdateListener listener) { }
    public boolean usePlatformShell() { return false; }
    public boolean usePlatformBridge() { return false; }
    public void checkPlatformShell() { throw new UnsupportedOperationException(); }
    public ShellSession openShellSession(PlatformUser user, String cmd, StringIterator env, String term, int rows, int cols) { throw new UnsupportedOperationException(); }
    public String readSystemSSHHostKey() { throw new UnsupportedOperationException(); }
    public String lookupSFTPServer() { throw new UnsupportedOperationException(); }
    public PlatformUser lookupUser(String name) { throw new UnsupportedOperationException(); }
    public String tailscaleHostname() { return "PocketKit"; }
    public BridgeSession createBridge(BridgeOptions options) { throw new UnsupportedOperationException(); }
}
