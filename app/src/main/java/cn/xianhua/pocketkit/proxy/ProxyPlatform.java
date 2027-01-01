package cn.xianhua.pocketkit.proxy;

import android.net.*;
import android.os.Build;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.HandlerThread;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/** Android network integration; every core socket must escape its own TUN. */
final class ProxyPlatform implements PlatformInterface {
    private static final long NETWORK_DEBOUNCE_MS = 250L;
    static final long LOCAL_DNS_EXCHANGE_TIMEOUT_MS = 10_000L;
    private static final int DNS_RCODE_SERVFAIL = 2;
    private static final int DNS_RCODE_NXDOMAIN = 3;

    private final PocketVpnService service;
    private final ConnectivityManager connectivity;
    private final Object stateLock = new Object();
    private final NetworkHandoffCoordinator coordinator = new NetworkHandoffCoordinator();
    private final Map<Long, Network> trackedNetworks = new LinkedHashMap<>();
    private final ThreadPoolExecutor dnsExecutor = createDnsExecutor();
    private final LocalDNSTransport localDnsTransport = new PlatformLocalDnsTransport();
    private HandlerThread handoffThread;
    private Handler handoffHandler;
    private Runnable pendingRefresh;
    private long monitorGeneration;
    private InterfaceUpdateListener listener;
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
        if (connectivity == null) throw new java.io.IOException("ConnectivityManager unavailable");
        int uid = connectivity.getConnectionOwnerUid(protocol, new InetSocketAddress(src, srcPort), new InetSocketAddress(dst, dstPort));
        if (uid == Process.INVALID_UID) throw new java.io.IOException("Connection owner unavailable");
        ConnectionOwner result = new ConnectionOwner();
        result.setUserId(uid);
        String[] packages = service.getPackageManager().getPackagesForUid(uid);
        result.setAndroidPackageNames(strings(packages == null ? Collections.emptyList() : Arrays.asList(packages)));
        return result;
    }

    static final class CapabilitySnapshot {
        final boolean usable;
        final boolean metered;
        final boolean validated;

        CapabilitySnapshot(boolean usable, boolean metered, boolean validated) {
            this.usable = usable;
            this.metered = metered;
            this.validated = validated;
        }
    }

    static final class ReadyInterface {
        final String ifName;
        final int ifIndex;
        final boolean metered;
        final boolean validated;

        ReadyInterface(String ifName, int ifIndex, boolean metered, boolean validated) {
            this.ifName = ifName;
            this.ifIndex = ifIndex;
            this.metered = metered;
            this.validated = validated;
        }
    }

    interface HandoffAdapter<N> {
        long networkHandle(N network);
        N activeNetwork();
        CapabilitySnapshot queryCapabilities(N network);
        ReadyInterface resolveReadyInterface(N network, CapabilitySnapshot caps);
        boolean isGenerationActive();
        void onCommittedNetwork(N network);
        void setUnderlyingNetwork(N network);
        void updateDefaultInterface(String ifName, int ifIndex, boolean metered);
        void onUnderlyingNetworkChanged();
    }

    public void startDefaultInterfaceMonitor(InterfaceUpdateListener update) {
        final long gen;
        final ConnectivityManager.NetworkCallback previousCallback;
        final ConnectivityManager.NetworkCallback newCallback;
        final Handler previousHandler;
        final HandlerThread previousThread;
        final Handler handler;
        synchronized (stateLock) {
            gen = ++monitorGeneration;
            listener = update;
            previousCallback = callback;
            callback = null;
            previousHandler = handoffHandler;
            previousThread = handoffThread;
            pendingRefresh = null;

            HandlerThread thread = new HandlerThread("PocketKit-NetHandoff");
            thread.start();
            handler = new Handler(thread.getLooper());
            handoffThread = thread;
            handoffHandler = handler;

            if (connectivity != null) {
                newCallback = new ConnectivityManager.NetworkCallback() {
                    @Override public void onAvailable(Network network) { handleNetworkAvailable(gen, network); }
                    @Override public void onLost(Network network) { handleNetworkLost(gen, network); }
                    @Override public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
                        handleCapabilitiesChanged(gen, network, caps);
                    }
                    @Override public void onLinkPropertiesChanged(Network network, LinkProperties links) {
                        handleLinkPropertiesChanged(gen, network);
                    }
                };
                callback = newCallback;
            } else {
                newCallback = null;
            }
        }
        if (previousHandler != null) {
            previousHandler.removeCallbacksAndMessages(null);
        }
        if (previousCallback != null && connectivity != null) {
            try {
                connectivity.unregisterNetworkCallback(previousCallback);
            } catch (RuntimeException ignoredError) { }
        }
        if (previousThread != null) {
            previousThread.quitSafely();
        }
        if (newCallback != null) {
            NetworkRequest request = new NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .build();
            try {
                connectivity.registerNetworkCallback(request, newCallback, handler);
            } catch (RuntimeException error) {
                synchronized (stateLock) {
                    if (callback == newCallback) {
                        callback = null;
                    }
                }
                throw error;
            }
            if (!isGenerationActive(gen)) {
                try {
                    connectivity.unregisterNetworkCallback(newCallback);
                } catch (RuntimeException ignoredError) { }
                return;
            }
        }
        handler.post(() -> refreshDefault(gen));
    }

    private boolean isGenerationActive(long gen) {
        synchronized (stateLock) {
            return gen == monitorGeneration && listener != null;
        }
    }

    private void handleNetworkAvailable(long gen, Network network) {
        if (network == null || connectivity == null || !isGenerationActive(gen)) return;
        NetworkCapabilities caps = connectivity.getNetworkCapabilities(network);
        if (caps != null && !isUsableCaps(caps)) return;
        long handle = network.getNetworkHandle();
        boolean metered = caps == null || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
        boolean validated = caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
        synchronized (stateLock) {
            if (gen != monitorGeneration || listener == null) return;
            trackedNetworks.put(handle, network);
            coordinator.onAvailable(handle, metered, validated);
        }
        scheduleRefreshDefault(gen);
    }

    private void handleNetworkLost(long gen, Network network) {
        if (network == null) return;
        long handle = network.getNetworkHandle();
        boolean shouldRefresh;
        synchronized (stateLock) {
            if (gen != monitorGeneration || listener == null) return;
            trackedNetworks.remove(handle);
            shouldRefresh = coordinator.onLost(handle);
        }
        if (shouldRefresh) {
            scheduleRefreshDefault(gen);
        }
    }

    private void handleCapabilitiesChanged(long gen, Network network, NetworkCapabilities caps) {
        if (network == null) return;
        long handle = network.getNetworkHandle();
        if (caps == null) {
            synchronized (stateLock) {
                if (gen != monitorGeneration || listener == null) return;
                trackedNetworks.remove(handle);
                coordinator.removeCandidate(handle);
            }
            scheduleRefreshDefault(gen);
            return;
        }
        if (!isUsableCaps(caps)) {
            boolean shouldRefresh;
            synchronized (stateLock) {
                if (gen != monitorGeneration || listener == null) return;
                trackedNetworks.remove(handle);
                shouldRefresh = coordinator.removeCandidate(handle);
            }
            if (shouldRefresh) {
                scheduleRefreshDefault(gen);
            }
            return;
        }
        boolean metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
        boolean validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
        boolean shouldRefresh;
        synchronized (stateLock) {
            if (gen != monitorGeneration || listener == null) return;
            trackedNetworks.put(handle, network);
            shouldRefresh = coordinator.onCapabilitiesChanged(handle, metered, validated);
        }
        if (shouldRefresh) {
            scheduleRefreshDefault(gen);
        }
    }

    private void handleLinkPropertiesChanged(long gen, Network network) {
        if (network == null) return;
        boolean shouldRefresh;
        synchronized (stateLock) {
            if (gen != monitorGeneration || listener == null) return;
            shouldRefresh = coordinator.onLinkPropertiesChanged(network.getNetworkHandle());
        }
        if (shouldRefresh) {
            scheduleRefreshDefault(gen);
        }
    }

    /** Re-applies the committed physical network on the handoff thread after VpnService.Builder.establish(). */
    void onTunEstablished() {
        final Handler handler;
        final long gen;
        synchronized (stateLock) {
            handler = handoffHandler;
            gen = monitorGeneration;
            if (handler == null) {
                coordinator.onTunEstablished();
                return;
            }
        }
        handler.post(() -> runTunEstablishedPass(
                stateLock, coordinator, trackedNetworks, () -> underlying, createAdapter(gen)));
    }

    /** 对系统高频网络状态回调做 250ms 防抖合并，避免切网瞬间反复冲击内核默认路由。 */
    private void scheduleRefreshDefault(long gen) {
        final Handler handler;
        final Runnable previous;
        final Runnable next;
        synchronized (stateLock) {
            if (gen != monitorGeneration || listener == null || handoffHandler == null) return;
            handler = handoffHandler;
            previous = pendingRefresh;
            next = () -> refreshDefault(gen);
            pendingRefresh = next;
        }
        if (previous != null) {
            handler.removeCallbacks(previous);
        }
        handler.postDelayed(next, NETWORK_DEBOUNCE_MS);
    }

    private void refreshDefault(long gen) {
        if (connectivity == null || !isGenerationActive(gen)) return;
        runRankedHandoffPass(stateLock, coordinator, trackedNetworks, createAdapter(gen));
    }

    private HandoffAdapter<Network> createAdapter(long gen) {
        return new HandoffAdapter<Network>() {
            @Override public long networkHandle(Network network) {
                return network.getNetworkHandle();
            }

            @Override public Network activeNetwork() {
                return connectivity.getActiveNetwork();
            }

            @Override public CapabilitySnapshot queryCapabilities(Network network) {
                NetworkCapabilities caps = connectivity.getNetworkCapabilities(network);
                if (caps == null) return null;
                boolean usable = isUsableCaps(caps);
                boolean metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
                boolean validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED);
                return new CapabilitySnapshot(usable, metered, validated);
            }

            @Override public ReadyInterface resolveReadyInterface(Network network, CapabilitySnapshot caps) {
                LinkProperties links = connectivity.getLinkProperties(network);
                if (links == null || links.getInterfaceName() == null || links.getInterfaceName().isEmpty()) {
                    return null;
                }
                try {
                    java.net.NetworkInterface net = java.net.NetworkInterface.getByName(links.getInterfaceName());
                    if (net == null) return null;
                    String ifName = net.getName();
                    int ifIndex = net.getIndex();
                    if (ifName == null || ifName.isEmpty() || ifIndex < 0) return null;
                    return new ReadyInterface(ifName, ifIndex, caps.metered, caps.validated);
                } catch (java.net.SocketException ignored) {
                    return null;
                }
            }

            @Override public boolean isGenerationActive() {
                return ProxyPlatform.this.isGenerationActive(gen);
            }

            @Override public void onCommittedNetwork(Network network) {
                underlying = network;
            }

            @Override public void setUnderlyingNetwork(Network network) {
                service.setUnderlyingNetworks(network == null ? null : new Network[]{network});
            }

            @Override public void updateDefaultInterface(String ifName, int ifIndex, boolean metered) {
                InterfaceUpdateListener update;
                synchronized (stateLock) {
                    if (gen != monitorGeneration || listener == null) return;
                    update = listener;
                }
                update.updateDefaultInterface(ifName, ifIndex, metered, false);
            }

            @Override public void onUnderlyingNetworkChanged() {
                service.onUnderlyingNetworkChanged();
            }
        };
    }

    /**
     * Executes a single lock-free ranked handoff pass:
     * 1. Queries active and tracked capabilities outside {@code stateLock}.
     * 2. Evicts null-capability or unusable entries from both {@code trackedNetworks} and {@code coordinator}.
     * 3. Iterates ranked candidates and commits the first ready candidate outside {@code stateLock}.
     * 4. Commits no-network only when no tracked candidate remains.
     */
    static <N> void runRankedHandoffPass(
            Object stateLock,
            NetworkHandoffCoordinator coordinator,
            Map<Long, N> trackedNetworks,
            HandoffAdapter<N> adapter) {
        List<Map.Entry<Long, N>> snapshot;
        synchronized (stateLock) {
            if (!adapter.isGenerationActive()) return;
            snapshot = new ArrayList<>(trackedNetworks.entrySet());
        }

        N active = adapter.activeNetwork();
        CapabilitySnapshot activeCaps = active != null ? adapter.queryCapabilities(active) : null;

        List<Long> staleHandles = new ArrayList<>();
        Map<Long, CapabilitySnapshot> refreshedCaps = new LinkedHashMap<>();
        for (Map.Entry<Long, N> entry : snapshot) {
            if (!adapter.isGenerationActive()) return;
            long handle = entry.getKey();
            N network = entry.getValue();
            if (network == null) {
                staleHandles.add(handle);
                continue;
            }
            CapabilitySnapshot caps = adapter.queryCapabilities(network);
            if (caps == null || !caps.usable) {
                staleHandles.add(handle);
                continue;
            }
            refreshedCaps.put(handle, caps);
        }

        List<N> rankedNetworks = new ArrayList<>();
        boolean commitNoNetwork = false;
        synchronized (stateLock) {
            if (!adapter.isGenerationActive()) return;
            for (Long handle : staleHandles) {
                trackedNetworks.remove(handle);
                coordinator.removeCandidate(handle);
            }
            if (active != null && activeCaps != null && activeCaps.usable) {
                long activeHandle = adapter.networkHandle(active);
                if (!staleHandles.contains(activeHandle)) {
                    trackedNetworks.put(activeHandle, active);
                    coordinator.seedCandidate(activeHandle, activeCaps.metered, activeCaps.validated);
                    refreshedCaps.put(activeHandle, activeCaps);
                }
            }
            for (Map.Entry<Long, CapabilitySnapshot> entry : refreshedCaps.entrySet()) {
                long handle = entry.getKey();
                if (!trackedNetworks.containsKey(handle)) continue;
                CapabilitySnapshot caps = entry.getValue();
                coordinator.updateCandidateCapabilities(handle, caps.metered, caps.validated);
            }

            List<Long> rankedHandles = coordinator.rankCandidates();
            for (Long handle : rankedHandles) {
                N network = trackedNetworks.get(handle);
                if (network == null) {
                    coordinator.removeCandidate(handle);
                    continue;
                }
                rankedNetworks.add(network);
            }
            if (rankedNetworks.isEmpty()) {
                NetworkHandoffCoordinator.CommitResult noNet = coordinator.commitNoNetwork();
                if (noNet.applied) {
                    adapter.onCommittedNetwork(null);
                    commitNoNetwork = true;
                }
            }
        }
        if (commitNoNetwork) {
            if (!adapter.isGenerationActive()) return;
            adapter.setUnderlyingNetwork(null);
            if (!adapter.isGenerationActive()) return;
            adapter.updateDefaultInterface("", -1, false);
            return;
        }
        if (rankedNetworks.isEmpty()) {
            return;
        }

        for (N candidate : rankedNetworks) {
            if (!adapter.isGenerationActive()) return;
            long handle = adapter.networkHandle(candidate);
            CapabilitySnapshot caps = adapter.queryCapabilities(candidate);
            if (caps == null || !caps.usable) {
                synchronized (stateLock) {
                    if (!adapter.isGenerationActive()) return;
                    trackedNetworks.remove(handle);
                    coordinator.removeCandidate(handle);
                }
                continue;
            }
            ReadyInterface ready = adapter.resolveReadyInterface(candidate, caps);
            if (ready == null) {
                continue;
            }
            NetworkHandoffCoordinator.CommitResult result;
            synchronized (stateLock) {
                if (!adapter.isGenerationActive()) return;
                result = coordinator.commitReady(
                        handle, ready.ifName, ready.ifIndex, ready.metered, ready.validated);
                if (!result.applied) return;
                trackedNetworks.put(handle, candidate);
                adapter.onCommittedNetwork(candidate);
            }
            if (!adapter.isGenerationActive()) return;
            adapter.setUnderlyingNetwork(candidate);
            if (!adapter.isGenerationActive()) return;
            adapter.updateDefaultInterface(ready.ifName, ready.ifIndex, ready.metered);
            // 物理默认网络发生真实切换时，主动重置内核旧连接并刷新出口 IP 探测
            if (result.triggerReset && adapter.isGenerationActive()) {
                adapter.onUnderlyingNetworkChanged();
            }
            return;
        }

        // All ranked candidates were unready; only commit no-network if none remain tracked.
        boolean becameEmpty = false;
        synchronized (stateLock) {
            if (!adapter.isGenerationActive()) return;
            if (coordinator.candidateCount() == 0) {
                NetworkHandoffCoordinator.CommitResult noNet = coordinator.commitNoNetwork();
                if (noNet.applied) {
                    adapter.onCommittedNetwork(null);
                    becameEmpty = true;
                }
            }
        }
        if (becameEmpty) {
            if (!adapter.isGenerationActive()) return;
            adapter.setUnderlyingNetwork(null);
            if (!adapter.isGenerationActive()) return;
            adapter.updateDefaultInterface("", -1, false);
        }
    }

    static <N> void runTunEstablishedPass(
            Object stateLock,
            NetworkHandoffCoordinator coordinator,
            Map<Long, N> trackedNetworks,
            Supplier<N> underlyingSupplier,
            HandoffAdapter<N> adapter) {
        N target;
        synchronized (stateLock) {
            if (!adapter.isGenerationActive()) return;
            long rebindHandle = coordinator.onTunEstablished();
            if (rebindHandle == NetworkHandoffCoordinator.NO_NETWORK) return;
            N current = underlyingSupplier.get();
            target = (current != null && adapter.networkHandle(current) == rebindHandle)
                    ? current : trackedNetworks.get(rebindHandle);
        }
        if (target != null && adapter.isGenerationActive()) {
            adapter.setUnderlyingNetwork(target);
        }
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

    public void closeDefaultInterfaceMonitor(InterfaceUpdateListener ignored) {
        final ConnectivityManager.NetworkCallback previousCallback;
        final Handler previousHandler;
        final HandlerThread previousThread;
        synchronized (stateLock) {
            monitorGeneration++;
            listener = null;
            previousCallback = callback;
            callback = null;
            previousHandler = handoffHandler;
            handoffHandler = null;
            previousThread = handoffThread;
            handoffThread = null;
            pendingRefresh = null;
            trackedNetworks.clear();
            coordinator.reset();
            underlying = null;
        }
        if (previousHandler != null) {
            previousHandler.removeCallbacksAndMessages(null);
        }
        if (previousCallback != null && connectivity != null) {
            try {
                connectivity.unregisterNetworkCallback(previousCallback);
            } catch (RuntimeException ignoredError) { }
        }
        if (previousThread != null) {
            previousThread.quitSafely();
        }
    }
    void close() { closeDefaultInterfaceMonitor(null); }

    public NetworkInterfaceIterator getInterfaces() throws Exception {
        List<io.nekohasekai.libbox.NetworkInterface> result = new ArrayList<>();
        Network[] networks = connectivity == null ? null : connectivity.getAllNetworks();
        if (networks != null) {
            for (Network network : networks) {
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

    interface RawDnsExchangeContext {
        void onCancel(Runnable cancelAction);
        void rawSuccess(byte[] answer);
        void errnoCode(int errno);
        void errorCode(int rcode);
    }

    interface RawDnsCallback {
        void onAnswer(byte[] answer, int rcode);
        void onErrno(int errno);
        void onError();
    }

    @FunctionalInterface
    interface RawDnsQueryLauncher {
        void launch(RawDnsCallback callback) throws Exception;
    }

    /**
     * Synchronously bridges an asynchronous raw DNS query onto a blocking {@link LocalDNSTransport#exchange}
     * call. Guarantees at most one terminal writer to {@code ctx} and ensures {@code exchange()} never returns
     * while a callback is still writing to {@code ctx}.
     */
    static void executeRawDnsExchange(
            RawDnsExchangeContext ctx,
            Runnable cancelSignal,
            RawDnsQueryLauncher launcher,
            long timeoutMs) throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicBoolean completed = new AtomicBoolean(false);

        ctx.onCancel(() -> {
            if (completed.compareAndSet(false, true)) {
                try {
                    cancelSafely(cancelSignal);
                } finally {
                    latch.countDown();
                }
            }
        });

        if (completed.get()) {
            awaitLatchUninterruptibly(latch);
            return;
        }

        RawDnsCallback callback = new RawDnsCallback() {
            @Override
            public void onAnswer(byte[] answer, int rcode) {
                if (!completed.compareAndSet(false, true)) {
                    return;
                }
                try {
                    if (answer != null && answer.length > 0) {
                        ctx.rawSuccess(answer);
                    } else {
                        ctx.errorCode(rcode != 0 ? rcode : DNS_RCODE_SERVFAIL);
                    }
                } finally {
                    latch.countDown();
                }
            }

            @Override
            public void onErrno(int errno) {
                if (!completed.compareAndSet(false, true)) {
                    return;
                }
                try {
                    ctx.errnoCode(errno);
                } finally {
                    latch.countDown();
                }
            }

            @Override
            public void onError() {
                if (!completed.compareAndSet(false, true)) {
                    return;
                }
                try {
                    ctx.errorCode(DNS_RCODE_SERVFAIL);
                } finally {
                    latch.countDown();
                }
            }
        };

        try {
            launcher.launch(callback);
        } catch (Throwable error) {
            if (completed.compareAndSet(false, true)) {
                try {
                    if (cancelSignal != null) {
                        cancelSignal.run();
                    }
                } catch (Throwable cancelError) {
                    error.addSuppressed(cancelError);
                } finally {
                    latch.countDown();
                }
            } else {
                awaitLatchUninterruptibly(latch);
            }
            if (error instanceof Exception) {
                throw (Exception) error;
            }
            throw (Error) error;
        }

        try {
            if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                if (completed.compareAndSet(false, true)) {
                    try {
                        cancelSafely(cancelSignal);
                        ctx.errorCode(DNS_RCODE_SERVFAIL);
                    } finally {
                        latch.countDown();
                    }
                } else {
                    awaitLatchUninterruptibly(latch);
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            if (completed.compareAndSet(false, true)) {
                try {
                    cancelSafely(cancelSignal);
                    ctx.errorCode(DNS_RCODE_SERVFAIL);
                } finally {
                    latch.countDown();
                }
            } else {
                awaitLatchUninterruptibly(latch);
            }
        }
    }

    private static void cancelSafely(Runnable cancelSignal) {
        if (cancelSignal == null) {
            return;
        }
        try {
            cancelSignal.run();
        } catch (RuntimeException ignored) { }
    }

    private static void awaitLatchUninterruptibly(CountDownLatch latch) {
        boolean interrupted = Thread.interrupted();
        try {
            while (true) {
                try {
                    latch.await();
                    return;
                } catch (InterruptedException ignored) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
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
            if (ctx == null) {
                throw new IOException("Missing DNS exchange context");
            }
            if (message == null || message.length == 0) {
                throw new IOException("Empty DNS query message");
            }
            Network network = resolvePhysicalNetwork();
            if (network == null) {
                throw new IOException("No underlying physical network available for local DNS");
            }
            CancellationSignal signal = new CancellationSignal();
            executeRawDnsExchange(
                    new RawDnsExchangeContext() {
                        @Override
                        public void onCancel(Runnable cancelAction) {
                            ctx.onCancel(cancelAction::run);
                        }

                        @Override
                        public void rawSuccess(byte[] answer) {
                            ctx.rawSuccess(answer);
                        }

                        @Override
                        public void errnoCode(int errno) {
                            ctx.errnoCode(errno);
                        }

                        @Override
                        public void errorCode(int rcode) {
                            ctx.errorCode(rcode);
                        }
                    },
                    signal::cancel,
                    callback -> DnsResolver.getInstance().rawQuery(
                            network,
                            message,
                            DnsResolver.FLAG_NO_RETRY,
                            dnsExecutor,
                            signal,
                            new DnsResolver.Callback<byte[]>() {
                                @Override
                                public void onAnswer(byte[] answer, int rcode) {
                                    callback.onAnswer(answer, rcode);
                                }

                                @Override
                                public void onError(DnsResolver.DnsException error) {
                                    Throwable cause = error != null ? error.getCause() : null;
                                    if (cause instanceof ErrnoException) {
                                        callback.onErrno(((ErrnoException) cause).errno);
                                    } else {
                                        callback.onError();
                                    }
                                }
                            }),
                    LOCAL_DNS_EXCHANGE_TIMEOUT_MS);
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
