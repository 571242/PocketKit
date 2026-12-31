package cn.xianhua.pocketkit.proxy;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import cn.xianhua.pocketkit.proxy.ProxyPlatform.CapabilitySnapshot;
import cn.xianhua.pocketkit.proxy.ProxyPlatform.HandoffAdapter;
import cn.xianhua.pocketkit.proxy.ProxyPlatform.ReadyInterface;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;

/**
 * Pure-Java 17 JUnit tests for {@link NetworkHandoffCoordinator} ranked candidate ordering
 * and {@link ProxyPlatform} lock-free background handoff, stale candidate eviction, unready
 * top-candidate fallback, and generation-gated teardown invariants.
 */
public final class ProxyPlatformHandoffTest {

    private static final class FakeNetwork {
        final long handle;
        final String label;

        FakeNetwork(long handle, String label) {
            this.handle = handle;
            this.label = label;
        }
    }

    private static final class FakeEnv {
        final Object stateLock = new Object();
        final NetworkHandoffCoordinator coordinator = new NetworkHandoffCoordinator();
        final Map<Long, FakeNetwork> trackedNetworks = new LinkedHashMap<>();
        final AtomicLong generation = new AtomicLong(1L);
        final AtomicBoolean listenerActive = new AtomicBoolean(true);
        final AtomicReference<FakeNetwork> underlying = new AtomicReference<>();

        final Map<Long, CapabilitySnapshot> capsByHandle = new HashMap<>();
        final Map<Long, ReadyInterface> readyByHandle = new HashMap<>();
        FakeNetwork activeNetwork;

        final List<String> events = Collections.synchronizedList(new ArrayList<>());
        final AtomicBoolean lockHeldDuringExternalCall = new AtomicBoolean(false);
        Runnable onQueryCapabilitiesHook;
        Runnable onUpdateDefaultInterfaceHook;

        void assertNotHoldingStateLock() {
            if (Thread.holdsLock(stateLock)) {
                lockHeldDuringExternalCall.set(true);
            }
        }

        HandoffAdapter<FakeNetwork> adapterFor(long expectedGen) {
            return new HandoffAdapter<FakeNetwork>() {
                @Override public long networkHandle(FakeNetwork network) {
                    return network.handle;
                }

                @Override public FakeNetwork activeNetwork() {
                    assertNotHoldingStateLock();
                    return activeNetwork;
                }

                @Override public CapabilitySnapshot queryCapabilities(FakeNetwork network) {
                    assertNotHoldingStateLock();
                    if (onQueryCapabilitiesHook != null) {
                        onQueryCapabilitiesHook.run();
                    }
                    return capsByHandle.get(network.handle);
                }

                @Override public ReadyInterface resolveReadyInterface(
                        FakeNetwork network, CapabilitySnapshot caps) {
                    assertNotHoldingStateLock();
                    return readyByHandle.get(network.handle);
                }

                @Override public boolean isGenerationActive() {
                    synchronized (stateLock) {
                        return expectedGen == generation.get() && listenerActive.get();
                    }
                }

                @Override public void onCommittedNetwork(FakeNetwork network) {
                    underlying.set(network);
                }

                @Override public void setUnderlyingNetwork(FakeNetwork network) {
                    assertNotHoldingStateLock();
                    events.add("setUnderlying:" + (network == null ? "null" : network.label));
                }

                @Override public void updateDefaultInterface(
                        String ifName, int ifIndex, boolean metered) {
                    assertNotHoldingStateLock();
                    if (onUpdateDefaultInterfaceHook != null) {
                        onUpdateDefaultInterfaceHook.run();
                    }
                    events.add("updateInterface:" + ifName + ":" + ifIndex + ":" + metered);
                }

                @Override public void onUnderlyingNetworkChanged() {
                    assertNotHoldingStateLock();
                    events.add("resetNetwork");
                }
            };
        }

        void closeMonitor() {
            synchronized (stateLock) {
                generation.incrementAndGet();
                listenerActive.set(false);
                trackedNetworks.clear();
                coordinator.reset();
                underlying.set(null);
            }
        }
    }

    @Test
    public void rankCandidatesOrdersValidatedUnmeteredStickyAndInsertionOrder() {
        NetworkHandoffCoordinator c = new NetworkHandoffCoordinator();
        assertTrue("empty coordinator returns empty ranked list", c.rankCandidates().isEmpty());

        long unvalCell = 10L;
        long unvalWifi = 20L;
        long valCell = 30L;
        long valWifiA = 40L;
        long valWifiB = 50L;

        c.onAvailable(unvalCell, true, false);
        c.onAvailable(unvalWifi, false, false);
        c.onAvailable(valCell, true, true);
        c.onAvailable(valWifiA, false, true);
        c.onAvailable(valWifiB, false, true);

        List<Long> ranked = c.rankCandidates();
        assertEquals(
                Arrays.asList(valWifiA, valWifiB, valCell, unvalWifi, unvalCell),
                ranked);
        assertEquals("rankCandidates head must match selectBestCandidate",
                Long.valueOf(c.selectBestCandidate()), ranked.get(0));

        // Commit valWifiB: sticky active tie-breaker must move valWifiB ahead of valWifiA.
        assertTrue(c.commitReady(valWifiB, "wlan1", 15, false, true).applied);
        assertEquals(
                Arrays.asList(valWifiB, valWifiA, valCell, unvalWifi, unvalCell),
                c.rankCandidates());
        assertEquals(valWifiB, c.selectBestCandidate());
    }

    @Test
    public void nullCapabilitiesEvictStaleWifiAndFallBackToCellular() {
        FakeEnv env = new FakeEnv();
        FakeNetwork wifi = new FakeNetwork(1001L, "wifi");
        FakeNetwork cell = new FakeNetwork(2002L, "cell");

        // Initial state: Wi-Fi is committed, Cellular is tracked as backup.
        env.trackedNetworks.put(wifi.handle, wifi);
        env.trackedNetworks.put(cell.handle, cell);
        env.coordinator.onAvailable(wifi.handle, false, true);
        env.coordinator.onAvailable(cell.handle, true, true);
        env.capsByHandle.put(wifi.handle, new CapabilitySnapshot(true, false, true));
        env.readyByHandle.put(wifi.handle, new ReadyInterface("wlan0", 12, false, true));
        env.capsByHandle.put(cell.handle, new CapabilitySnapshot(true, true, true));
        env.readyByHandle.put(cell.handle, new ReadyInterface("rmnet0", 9, true, true));

        ProxyPlatform.runRankedHandoffPass(
                env.stateLock, env.coordinator, env.trackedNetworks, env.adapterFor(1L));
        assertEquals(wifi, env.underlying.get());
        env.events.clear();

        // Wi-Fi becomes stale: ConnectivityManager.getNetworkCapabilities(wifi) returns null.
        env.capsByHandle.remove(wifi.handle);

        ProxyPlatform.runRankedHandoffPass(
                env.stateLock, env.coordinator, env.trackedNetworks, env.adapterFor(1L));

        assertFalse("stale Wi-Fi must be evicted from trackedNetworks",
                env.trackedNetworks.containsKey(wifi.handle));
        assertEquals("stale Wi-Fi must be evicted from coordinator",
                Collections.singletonList(cell.handle), env.coordinator.rankCandidates());
        assertEquals("must fall back to Cellular", cell, env.underlying.get());
        assertEquals(
                Arrays.asList("setUnderlying:cell", "updateInterface:rmnet0:9:true", "resetNetwork"),
                env.events);
        assertFalse("stateLock must never be held during Binder/JNI callbacks",
                env.lockHeldDuringExternalCall.get());
    }

    @Test
    public void unreadyTopCandidateFallsBackToReadyCellularAndPromotesWhenReady() {
        FakeEnv env = new FakeEnv();
        FakeNetwork wifi = new FakeNetwork(1001L, "wifi");
        FakeNetwork cell = new FakeNetwork(2002L, "cell");

        // Wi-Fi is top-ranked (validated, unmetered) but lacks LinkProperties / NetworkInterface.
        // Cellular is validated, metered, and ready.
        env.trackedNetworks.put(wifi.handle, wifi);
        env.trackedNetworks.put(cell.handle, cell);
        env.coordinator.onAvailable(wifi.handle, false, true);
        env.coordinator.onAvailable(cell.handle, true, true);
        env.capsByHandle.put(wifi.handle, new CapabilitySnapshot(true, false, true));
        env.readyByHandle.put(wifi.handle, null);
        env.capsByHandle.put(cell.handle, new CapabilitySnapshot(true, true, true));
        env.readyByHandle.put(cell.handle, new ReadyInterface("rmnet0", 9, true, true));

        ProxyPlatform.runRankedHandoffPass(
                env.stateLock, env.coordinator, env.trackedNetworks, env.adapterFor(1L));

        assertEquals("must fall back to ready Cellular", cell, env.underlying.get());
        assertEquals(cell.handle, env.coordinator.committedNetHandle());
        assertTrue("unready Wi-Fi must remain tracked for future onLinkPropertiesChanged",
                env.trackedNetworks.containsKey(wifi.handle));
        assertEquals(Arrays.asList(wifi.handle, cell.handle), env.coordinator.rankCandidates());
        assertEquals(
                Arrays.asList("setUnderlying:cell", "updateInterface:rmnet0:9:true"),
                env.events);

        // Now Wi-Fi LinkProperties arrives; next pass promotes Wi-Fi and triggers reset.
        env.events.clear();
        env.readyByHandle.put(wifi.handle, new ReadyInterface("wlan0", 12, false, true));
        ProxyPlatform.runRankedHandoffPass(
                env.stateLock, env.coordinator, env.trackedNetworks, env.adapterFor(1L));

        assertEquals(wifi, env.underlying.get());
        assertEquals(wifi.handle, env.coordinator.committedNetHandle());
        assertEquals(
                Arrays.asList("setUnderlying:wifi", "updateInterface:wlan0:12:false", "resetNetwork"),
                env.events);
    }

    @Test
    public void unreadyCandidatesLeaveCommittedStateUntouchedAndEmptyCommitsNoNetwork() {
        FakeEnv env = new FakeEnv();
        FakeNetwork wifi = new FakeNetwork(1001L, "wifi");

        env.trackedNetworks.put(wifi.handle, wifi);
        env.coordinator.onAvailable(wifi.handle, false, true);
        env.capsByHandle.put(wifi.handle, new CapabilitySnapshot(true, false, true));
        env.readyByHandle.put(wifi.handle, null);

        ProxyPlatform.runRankedHandoffPass(
                env.stateLock, env.coordinator, env.trackedNetworks, env.adapterFor(1L));

        assertFalse("must not commit no-network while a tracked candidate exists",
                env.coordinator.hasReportedDefault());
        assertTrue("no Binder/JNI calls when tracked candidate is merely unready",
                env.events.isEmpty());

        // Now Wi-Fi disappears (null caps) -> evicted -> 0 candidates remain -> commit no-network.
        env.capsByHandle.remove(wifi.handle);
        ProxyPlatform.runRankedHandoffPass(
                env.stateLock, env.coordinator, env.trackedNetworks, env.adapterFor(1L));

        assertTrue("must commit no-network once no candidates remain",
                env.coordinator.hasReportedDefault());
        assertEquals(NetworkHandoffCoordinator.NO_NETWORK, env.coordinator.committedNetHandle());
        assertNull(env.underlying.get());
        assertEquals(
                Arrays.asList("setUnderlying:null", "updateInterface::-1:false"),
                env.events);
    }

    @Test
    public void concurrentTeardownDoesNotDeadlockAndBlocksStaleCallbacks() throws Exception {
        FakeEnv env = new FakeEnv();
        FakeNetwork wifi = new FakeNetwork(1001L, "wifi");
        env.trackedNetworks.put(wifi.handle, wifi);
        env.coordinator.onAvailable(wifi.handle, false, true);
        env.capsByHandle.put(wifi.handle, new CapabilitySnapshot(true, false, true));
        env.readyByHandle.put(wifi.handle, new ReadyInterface("wlan0", 12, false, true));

        CountDownLatch inProbe = new CountDownLatch(1);
        CountDownLatch allowProbeResume = new CountDownLatch(1);
        env.onQueryCapabilitiesHook = () -> {
            inProbe.countDown();
            try {
                allowProbeResume.await(2, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        };

        Thread handoffWorker = new Thread(() -> ProxyPlatform.runRankedHandoffPass(
                env.stateLock, env.coordinator, env.trackedNetworks, env.adapterFor(1L)));
        handoffWorker.start();
        assertTrue("handoff thread should enter capability probe", inProbe.await(2, TimeUnit.SECONDS));

        // Close monitor from another thread while handoffWorker is blocked in Binder IPC.
        // Because stateLock is released before queryCapabilities(), closeMonitor() must finish immediately.
        long startNs = System.nanoTime();
        env.closeMonitor();
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);
        assertTrue("closeMonitor must not block on in-flight Binder/JNI call", elapsedMs < 500L);

        allowProbeResume.countDown();
        handoffWorker.join(2_000L);
        assertFalse("handoff worker must exit promptly", handoffWorker.isAlive());
        assertTrue("stale generation must not call setUnderlyingNetworks or updateDefaultInterface",
                env.events.isEmpty());
        assertFalse("stateLock must never be held during external calls",
                env.lockHeldDuringExternalCall.get());

        // Stale onTunEstablished pass must also be ignored after closeMonitor().
        ProxyPlatform.runTunEstablishedPass(
                env.stateLock, env.coordinator, env.trackedNetworks, env.underlying::get, env.adapterFor(1L));
        assertTrue("stale onTunEstablished must not call setUnderlyingNetworks", env.events.isEmpty());
    }

    @Test
    public void tunEstablishedReplaysCommittedNetworkOutsideStateLock() {
        FakeEnv env = new FakeEnv();
        FakeNetwork wifi = new FakeNetwork(1001L, "wifi");
        env.trackedNetworks.put(wifi.handle, wifi);
        env.coordinator.onAvailable(wifi.handle, false, true);
        env.coordinator.commitReady(wifi.handle, "wlan0", 12, false, true);
        env.underlying.set(wifi);

        ProxyPlatform.runTunEstablishedPass(
                env.stateLock, env.coordinator, env.trackedNetworks, env.underlying::get, env.adapterFor(1L));

        assertEquals(Collections.singletonList("setUnderlying:wifi"), env.events);
        assertFalse("stateLock must not be held during setUnderlyingNetworks replay",
                env.lockHeldDuringExternalCall.get());
    }

    @Test
    public void proxyPlatformSourceEnforcesBackgroundHandlerThreadAndLockSplittingInvariants() throws Exception {
        String source = readProxyPlatformSource();

        assertFalse("ProxyPlatform must not reference Looper.getMainLooper()",
                source.contains("Looper.getMainLooper()"));
        assertTrue("ProxyPlatform must use a dedicated HandlerThread",
                source.contains("new HandlerThread(\"PocketKit-NetHandoff\")"));
        assertTrue("ProxyPlatform must preserve 250ms debounce window",
                source.contains("NETWORK_DEBOUNCE_MS = 250L"));
        assertTrue("ProxyPlatform must preserve clearDNSCache safeguard",
                source.contains("public void clearDNSCache()")
                        && source.contains("dnsCacheClearedAtMs = System.currentTimeMillis();"));
        assertFalse("ProxyPlatform must not declare synchronized methods",
                source.contains("synchronized void ") || source.contains("synchronized Network "));

        // Verify closeDefaultInterfaceMonitor increments generation, clears callbacks, unregisters, quits thread.
        int closeStart = source.indexOf("public void closeDefaultInterfaceMonitor(");
        int closeEnd = source.indexOf("void close()", closeStart);
        assertTrue("closeDefaultInterfaceMonitor must exist", closeStart >= 0 && closeEnd > closeStart);
        String closeBody = source.substring(closeStart, closeEnd);
        assertTrue("closeDefaultInterfaceMonitor must increment monitorGeneration",
                closeBody.contains("monitorGeneration++;"));
        assertTrue("closeDefaultInterfaceMonitor must remove pending callbacks",
                closeBody.contains("removeCallbacksAndMessages(null);"));
        assertTrue("closeDefaultInterfaceMonitor must unregister NetworkCallback",
                closeBody.contains("unregisterNetworkCallback("));
        assertTrue("closeDefaultInterfaceMonitor must quit HandlerThread cleanly",
                closeBody.contains("quitSafely();"));
        assertFalse("closeDefaultInterfaceMonitor must not touch CORE_LOCK",
                closeBody.contains("CORE_LOCK"));

        // Verify no synchronized(stateLock) block wraps Binder/JNI/service calls.
        int pos = 0;
        int syncBlockCount = 0;
        while ((pos = source.indexOf("synchronized (", pos)) >= 0) {
            int openBrace = source.indexOf('{', pos);
            assertTrue("synchronized block must have opening brace", openBrace > pos);
            int depth = 1;
            int cursor = openBrace + 1;
            while (cursor < source.length() && depth > 0) {
                char ch = source.charAt(cursor++);
                if (ch == '{') depth++;
                else if (ch == '}') depth--;
            }
            String block = source.substring(openBrace, cursor);
            syncBlockCount++;
            assertFalse("synchronized block must not call ConnectivityManager: " + block,
                    block.contains("connectivity."));
            assertFalse("synchronized block must not call setUnderlyingNetworks: " + block,
                    block.contains("setUnderlyingNetworks("));
            assertFalse("synchronized block must not call updateDefaultInterface: " + block,
                    block.contains("updateDefaultInterface("));
            assertFalse("synchronized block must not call onUnderlyingNetworkChanged: " + block,
                    block.contains("onUnderlyingNetworkChanged("));
            pos = cursor;
        }
        assertTrue("ProxyPlatform should use fine-grained synchronized(stateLock) blocks",
                syncBlockCount > 0);
    }

    @Test
    public void proxyPlatformGuardsNullConnectivityInFindConnectionOwnerAndGetInterfaces() throws Exception {
        String source = readProxyPlatformSource();

        int findStart = source.indexOf("public ConnectionOwner findConnectionOwner(");
        int findEnd = source.indexOf("static final class CapabilitySnapshot", findStart);
        assertTrue("findConnectionOwner must exist", findStart >= 0 && findEnd > findStart);
        String findBody = source.substring(findStart, findEnd);
        int nullCheckIdx = findBody.indexOf("if (connectivity == null)");
        int derefIdx = findBody.indexOf("connectivity.getConnectionOwnerUid(");
        assertTrue("findConnectionOwner must guard null connectivity before getConnectionOwnerUid",
                nullCheckIdx >= 0 && derefIdx > nullCheckIdx);
        assertTrue("findConnectionOwner must throw IOException when connectivity is null",
                findBody.substring(nullCheckIdx, derefIdx).contains("IOException"));

        int ifacesStart = source.indexOf("public NetworkInterfaceIterator getInterfaces()");
        int ifacesEnd = source.indexOf("static StringIterator strings(", ifacesStart);
        assertTrue("getInterfaces must exist", ifacesStart >= 0 && ifacesEnd > ifacesStart);
        String ifacesBody = source.substring(ifacesStart, ifacesEnd);
        int allNetworksGuardIdx = ifacesBody.indexOf("connectivity == null ? null : connectivity.getAllNetworks()");
        assertTrue("getInterfaces must guard null connectivity before getAllNetworks", allNetworksGuardIdx >= 0);
        assertTrue("getInterfaces must guard null array returned by getAllNetworks",
                ifacesBody.contains("if (networks != null)"));
    }

    private static String readProxyPlatformSource() throws Exception {
        Path rel = Path.of("app/src/main/java/cn/xianhua/pocketkit/proxy/ProxyPlatform.java");
        Path file = Files.isRegularFile(rel)
                ? rel : Path.of("src/main/java/cn/xianhua/pocketkit/proxy/ProxyPlatform.java");
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
    }
}
