package cn.xianhua.pocketkit.proxy;

import android.net.*;
import android.os.Build;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.system.ErrnoException;
import android.system.OsConstants;
import io.nekohasekai.libbox.*;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.util.*;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Android network integration; every core socket must escape its own TUN. */
final class ProxyPlatform implements PlatformInterface {
    private static final long NETWORK_DEBOUNCE_MS = 250L;
    private static final int DNS_RCODE_SERVFAIL = 2;
    private static final int DNS_RCODE_NXDOMAIN = 3;

    private final PocketVpnService service;
    private final ConnectivityManager connectivity;
    private final Handler debounceHandler = new Handler(Looper.getMainLooper());
    private final Runnable debouncedRefresh = this::refreshDefault;
    private final NetworkHandoffCoordinator coordinator = new NetworkHandoffCoordinator();
    private final Map<Long, Network> trackedNetworks = new LinkedHashMap<>();
    private final ThreadPoolExecutor dnsExecutor = createDnsExecutor();
    private final LocalDNSTransport localDnsTransport = new PlatformLocalDnsTransport();
    private volatile InterfaceUpdateListener listener;
    private ConnectivityManager.NetworkCallback callback;
    private volatile Network underlying;
    private volatile long dnsCacheClearedAtMs;

    private static ThreadPoolExecutor createDnsExecutor() {
        ThreadPoolExecutor executor = new ThreadPoolExecutor(
                4, 4, 15L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(),
                r -> {
                    Thread t = new Thread(r, "PocketKit-LocalDNS");
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.CallerRunsPolicy());
        executor.allowCoreThreadTimeOut(true);
        return executor;
    }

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
                public void onAvailable(Network network) { handleNetworkAvailable(network); }
                public void onLost(Network network) { handleNetworkLost(network); }
                public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
                    handleCapabilitiesChanged(network, caps);
                }
                public void onLinkPropertiesChanged(Network network, LinkProperties links) {
                    handleLinkPropertiesChanged(network);
                }
            };
            connectivity.registerNetworkCallback(new NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build(), callback);
        }
        refreshDefault();
    }

    private synchronized void handleNetworkAvailable(Network network) {
        if (network == null || connectivity == null) return;
        NetworkCapabilities caps = connectivity.getNetworkCapabilities(network);
        if (caps != null && !isUsableCaps(caps)) return;
        long handle = network.getNetworkHandle();
        boolean metered = caps == null || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
        boolean validated = caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
        trackedNetworks.put(handle, network);
        coordinator.onAvailable(handle, metered, validated);
        scheduleRefreshDefault();
    }

    private synchronized void handleNetworkLost(Network network) {
        if (network == null) return;
        long handle = network.getNetworkHandle();
        trackedNetworks.remove(handle);
        if (coordinator.onLost(handle)) {
            scheduleRefreshDefault();
        }
    }

    private synchronized void handleCapabilitiesChanged(Network network, NetworkCapabilities caps) {
        if (network == null) return;
        long handle = network.getNetworkHandle();
        if (caps == null) {
            scheduleRefreshDefault();
            return;
        }
        if (!isUsableCaps(caps)) {
            trackedNetworks.remove(handle);
            if (coordinator.removeCandidate(handle)) {
                scheduleRefreshDefault();
            }
            return;
        }
        boolean metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
        boolean validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
        trackedNetworks.put(handle, network);
        if (coordinator.onCapabilitiesChanged(handle, metered, validated)) {
            scheduleRefreshDefault();
        }
    }

    private synchronized void handleLinkPropertiesChanged(Network network) {
        if (network == null) return;
        if (coordinator.onLinkPropertiesChanged(network.getNetworkHandle())) {
            scheduleRefreshDefault();
        }
    }

    /** Re-applies the committed physical network immediately after VpnService.Builder.establish(). */
    synchronized void onTunEstablished() {
        long rebindHandle = coordinator.onTunEstablished();
        if (rebindHandle == NetworkHandoffCoordinator.NO_NETWORK) return;
        Network target = (underlying != null && underlying.getNetworkHandle() == rebindHandle)
                ? underlying : trackedNetworks.get(rebindHandle);
        if (target != null) {
            service.setUnderlyingNetworks(new Network[]{target});
        }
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
        if (chosen == null) {
            NetworkHandoffCoordinator.CommitResult result = coordinator.commitNoNetwork();
            if (result.applied) {
                underlying = null;
                service.setUnderlyingNetworks(null);
                update.updateDefaultInterface("", -1, false, false);
            }
            return;
        }
        LinkProperties links = connectivity.getLinkProperties(chosen);
        NetworkCapabilities caps = connectivity.getNetworkCapabilities(chosen);
        if (links == null || links.getInterfaceName() == null || caps == null || !isUsableCaps(caps)) return;
        try {
            java.net.NetworkInterface net = java.net.NetworkInterface.getByName(links.getInterfaceName());
            if (net == null) return;
            String ifName = net.getName();
            int ifIndex = net.getIndex();
            boolean metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
            boolean validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
            long netHandle = chosen.getNetworkHandle();

            NetworkHandoffCoordinator.CommitResult result =
                    coordinator.commitReady(netHandle, ifName, ifIndex, metered, validated);
            if (!result.applied) return;

            underlying = chosen;
            trackedNetworks.put(netHandle, chosen);
            service.setUnderlyingNetworks(new Network[]{chosen});
            update.updateDefaultInterface(ifName, ifIndex, metered, false);
            // 物理默认网络发生真实切换时，主动重置内核旧连接并刷新出口 IP 探测
            if (result.triggerReset) {
                service.onUnderlyingNetworkChanged();
            }
        } catch (java.net.SocketException ignored) { }
    }

    /** 基于回调维护的物理网络候选集确定性择优：已验证优先 > 非计费优先 > 当前活跃网络粘滞。 */
    private Network selectBestPhysicalNetwork() {
        Network active = connectivity.getActiveNetwork();
        if (active != null) {
            NetworkCapabilities activeCaps = connectivity.getNetworkCapabilities(active);
            if (isUsableCaps(activeCaps)) {
                long handle = active.getNetworkHandle();
                trackedNetworks.put(handle, active);
                coordinator.seedCandidate(
                        handle,
                        !activeCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
                        activeCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED));
            }
        }
        List<Map.Entry<Long, Network>> snapshot = new ArrayList<>(trackedNetworks.entrySet());
        for (Map.Entry<Long, Network> entry : snapshot) {
            long handle = entry.getKey();
            Network network = entry.getValue();
            if (network == null) {
                trackedNetworks.remove(handle);
                coordinator.removeCandidate(handle);
                continue;
            }
            NetworkCapabilities caps = connectivity.getNetworkCapabilities(network);
            if (caps == null) {
                continue;
            }
            if (!isUsableCaps(caps)) {
                trackedNetworks.remove(handle);
                coordinator.removeCandidate(handle);
                continue;
            }
            coordinator.updateCandidateCapabilities(
                    handle,
                    !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED));
        }
        long bestHandle = coordinator.selectBestCandidate();
        if (bestHandle == NetworkHandoffCoordinator.NO_NETWORK) return null;
        return trackedNetworks.get(bestHandle);
    }

    private static boolean isUsableCaps(NetworkCapabilities caps) {
        return caps != null
                && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
    }

    private boolean usable(Network network) {
        if (network == null || connectivity == null) return false;
        return isUsableCaps(connectivity.getNetworkCapabilities(network));
    }

    public synchronized void closeDefaultInterfaceMonitor(InterfaceUpdateListener ignored) {
        listener = null;
        debounceHandler.removeCallbacks(debouncedRefresh);
        if (callback != null) {
            ConnectivityManager.NetworkCallback previous = callback;
            callback = null;
            try { connectivity.unregisterNetworkCallback(previous); } catch (RuntimeException ignoredError) { }
        }
        trackedNetworks.clear();
        coordinator.reset();
        underlying = null;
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
    public LocalDNSTransport localDNSTransport() { return localDnsTransport; }

    /**
     * 获取当前可用于本地 DNS 查询的物理网络（绝不回退到默认/TUN 网络，避免解析回环）。
     */
    private Network resolvePhysicalNetwork() {
        Network current = underlying;
        if (current != null) return current;
        if (connectivity == null) return null;
        Network active = connectivity.getActiveNetwork();
        return usable(active) ? active : null;
    }

    /**
     * Android 平台本地 DNS 传输层实现：绑定底层物理 Network 绕过 TUN，
     * API 29+ 走 {@link DnsResolver#rawQuery}，API 26–28 走 {@link Network#getAllByName}。
     */
    private final class PlatformLocalDnsTransport implements LocalDNSTransport {
        @Override
        public boolean raw() {
            return Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q;
        }

        @Override
        public void exchange(ExchangeContext ctx, byte[] message) throws Exception {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                throw new UnsupportedOperationException("Raw local DNS exchange requires Android 10+");
            }
            if (message == null || message.length == 0) {
                throw new IOException("Empty DNS query message");
            }
            Network network = resolvePhysicalNetwork();
            if (network == null) {
                throw new IOException("No underlying physical network available for local DNS");
            }
            CancellationSignal signal = new CancellationSignal();
            ctx.onCancel(signal::cancel);
            DnsResolver.getInstance().rawQuery(
                    network,
                    message,
                    DnsResolver.FLAG_NO_RETRY,
                    dnsExecutor,
                    signal,
                    new DnsResolver.Callback<byte[]>() {
                        @Override
                        public void onAnswer(byte[] answer, int rcode) {
                            if (answer != null && answer.length > 0) {
                                ctx.rawSuccess(answer);
                            } else {
                                ctx.errorCode(rcode != 0 ? rcode : DNS_RCODE_SERVFAIL);
                            }
                        }

                        @Override
                        public void onError(DnsResolver.DnsException error) {
                            Throwable cause = error != null ? error.getCause() : null;
                            if (cause instanceof ErrnoException) {
                                ctx.errnoCode(((ErrnoException) cause).errno);
                            } else {
                                ctx.errorCode(DNS_RCODE_SERVFAIL);
                            }
                        }
                    });
        }

        @Override
        public void lookup(ExchangeContext ctx, String networkType, String domain) throws Exception {
            if (domain == null || domain.isEmpty()) {
                throw new UnknownHostException("Empty domain");
            }
            Network network = resolvePhysicalNetwork();
            if (network == null) {
                throw new UnknownHostException("No underlying physical network available for local DNS");
            }
            try {
                InetAddress[] resolved = network.getAllByName(domain);
                StringBuilder out = new StringBuilder();
                if (resolved != null) {
                    for (InetAddress address : resolved) {
                        if (address == null) continue;
                        if ("ip4".equals(networkType) && !(address instanceof Inet4Address)) continue;
                        if ("ip6".equals(networkType) && !(address instanceof Inet6Address)) continue;
                        String host = address.getHostAddress();
                        if (host == null || host.isEmpty()) continue;
                        if (out.length() > 0) out.append('\n');
                        out.append(host);
                    }
                }
                ctx.success(out.toString());
            } catch (UnknownHostException e) {
                Throwable cause = e.getCause();
                if (cause instanceof ErrnoException) {
                    ctx.errnoCode(((ErrnoException) cause).errno);
                } else {
                    ctx.errorCode(DNS_RCODE_NXDOMAIN);
                }
            }
        }
    }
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
