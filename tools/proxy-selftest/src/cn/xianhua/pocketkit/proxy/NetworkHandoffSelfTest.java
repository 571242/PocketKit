package cn.xianhua.pocketkit.proxy;

import java.util.Arrays;
import java.util.List;

/**
 * Pure-Java regression self-test for {@link NetworkHandoffCoordinator}.
 *
 * <p>Covers:
 * <ul>
 *   <li>Pre-TUN binding replay without duplicate {@code resetNetwork()}</li>
 *   <li>Early-return readiness recovery without poisoning committed state</li>
 *   <li>Deterministic dual-network ranking and ranked candidate list ordering</li>
 *   <li>Stale candidate eviction and unready top-candidate fallback</li>
 *   <li>Repeated capability updates, topology switch detection, loss fallback, and reset</li>
 * </ul>
 */
public final class NetworkHandoffSelfTest {
    private static int checks = 0;

    public static void main(String[] args) {
        preTunBindingReplay();
        postTunColdStartWithoutPreCommit();
        earlyReturnRecovery();
        dualNetworkRanking();
        rankedCandidateOrdering();
        staleEvictionAndUnreadyTopCandidateFallback();
        repeatedCapabilityUpdates();
        lossFallbackAndReset();
        System.out.println("NetworkHandoff self-test passed (" + checks + " checks)");
    }

    /**
     * Simulates cold VPN start: startDefaultInterfaceMonitor() commits Wi-Fi before openTun()
     * finishes builder.establish(). onTunEstablished() must replay setUnderlyingNetworks() for
     * the committed network without triggering resetNetwork().
     */
    private static void preTunBindingReplay() {
        NetworkHandoffCoordinator c = new NetworkHandoffCoordinator();
        long wifi = 1001L;

        c.seedCandidate(wifi, false, true);
        check(c.selectBestCandidate() == wifi, "cold start selects seeded Wi-Fi");

        NetworkHandoffCoordinator.CommitResult initial = c.commitReady(wifi, "wlan0", 12, false, true);
        check(initial.applied, "initial pre-TUN commit applies");
        check(!initial.triggerReset, "initial pre-TUN commit does not fire resetNetwork()");
        check(initial.netHandle == wifi, "initial commit reports Wi-Fi handle");
        check(c.hasPendingTunRebind(), "pre-TUN commit marks pendingTunRebind");
        check(!c.isTunEstablished(), "TUN is not yet established before openTun()");

        long rebind = c.onTunEstablished();
        check(rebind == wifi, "onTunEstablished() replays committed Wi-Fi handle");
        check(c.isTunEstablished(), "TUN marked established");
        check(!c.hasPendingTunRebind(), "pendingTunRebind cleared after replay");

        // Same-signature refresh after TUN establish must be a no-op (no duplicate resetNetwork).
        NetworkHandoffCoordinator.CommitResult duplicate = c.commitReady(wifi, "wlan0", 12, false, true);
        check(!duplicate.applied && !duplicate.triggerReset,
                "same-signature post-TUN commit is a no-op");
    }

    /**
     * Simulates openTun() completing before any physical network is committed: onTunEstablished()
     * returns NO_NETWORK, and the first post-TUN commit binds directly without triggering reset.
     */
    private static void postTunColdStartWithoutPreCommit() {
        NetworkHandoffCoordinator c = new NetworkHandoffCoordinator();
        long cell = 2002L;

        check(c.onTunEstablished() == NetworkHandoffCoordinator.NO_NETWORK,
                "onTunEstablished() with no committed network returns NO_NETWORK");
        check(c.isTunEstablished(), "TUN marked established even with no initial network");

        c.onAvailable(cell, true, true);
        NetworkHandoffCoordinator.CommitResult first = c.commitReady(cell, "rmnet0", 8, true, true);
        check(first.applied, "first post-TUN commit applies");
        check(!first.triggerReset, "first post-TUN commit does not trigger resetNetwork()");
        check(!c.hasPendingTunRebind(), "post-TUN commit does not mark pendingTunRebind");
    }

    /**
     * Simulates ProxyPlatform.refreshDefault() returning early because LinkProperties,
     * NetworkCapabilities, or NetworkInterface.getByName() was not yet ready. Committed state must
     * remain untouched so subsequent onCapabilitiesChanged() / onLinkPropertiesChanged() retry.
     */
    private static void earlyReturnRecovery() {
        NetworkHandoffCoordinator c = new NetworkHandoffCoordinator();
        long wifi = 1001L;
        long cell = 2002L;

        // 1. Initial network not ready yet (commitReady not called).
        c.onAvailable(wifi, false, true);
        check(c.selectBestCandidate() == wifi, "selects Wi-Fi while waiting for LinkProperties");
        check(!c.hasReportedDefault(), "early return leaves hasReportedDefault=false");
        check(c.committedNetHandle() == NetworkHandoffCoordinator.NO_NETWORK,
                "early return leaves committedNetHandle unset");

        // Subsequent capability & link callbacks must still trigger refresh retries.
        check(c.onCapabilitiesChanged(wifi, false, true),
                "onCapabilitiesChanged retries when initial commit returned early");
        check(c.onLinkPropertiesChanged(wifi),
                "onLinkPropertiesChanged retries when initial commit returned early");

        NetworkHandoffCoordinator.CommitResult wifiCommit = c.commitReady(wifi, "wlan0", 12, false, true);
        check(wifiCommit.applied && !wifiCommit.triggerReset, "Wi-Fi commits once ready");
        c.onTunEstablished();

        // 2. Weak Wi-Fi loses validation while validated cellular becomes available,
        //    but cellular's LinkProperties / NetworkInterface is temporarily unavailable.
        check(c.onCapabilitiesChanged(wifi, false, false),
                "Wi-Fi losing validation schedules refresh");
        c.onAvailable(cell, true, true);
        check(c.selectBestCandidate() == cell,
                "selectBestCandidate picks validated cellular over unvalidated Wi-Fi");
        // Simulated early return: refreshDefault() exits before commitReady(cell, ...).
        check(c.committedNetHandle() == wifi,
                "early return during handoff keeps committed handle on Wi-Fi");
        check(c.committedValidated(),
                "early return keeps committedValidated untouched");
        check("wlan0".equals(c.committedIfName()) && c.committedIfIndex() == 12,
                "early return keeps committed interface signature untouched");

        // Both callbacks must still schedule retries until cellular actually commits.
        check(c.onCapabilitiesChanged(cell, true, true),
                "onCapabilitiesChanged on pending cellular triggers retry");
        check(c.onCapabilitiesChanged(wifi, false, false),
                "onCapabilitiesChanged on stale Wi-Fi still triggers retry while cellular is better");
        check(c.onLinkPropertiesChanged(cell),
                "onLinkPropertiesChanged on cellular triggers retry");

        NetworkHandoffCoordinator.CommitResult handoff = c.commitReady(cell, "rmnet0", 9, true, true);
        check(handoff.applied && handoff.triggerReset,
                "cellular handoff commits atomically and triggers resetNetwork()");
        check(c.committedNetHandle() == cell && "rmnet0".equals(c.committedIfName()) && c.committedIfIndex() == 9,
                "committed state updated atomically to cellular");
    }

    /**
     * Verifies deterministic ranking:
     * 1. Validated beats unvalidated (even metered cellular over unmetered weak Wi-Fi).
     * 2. Unmetered beats metered on equal validation.
     * 3. Active/committed network stays sticky on equal (validated, metered) ties.
     */
    private static void dualNetworkRanking() {
        NetworkHandoffCoordinator c = new NetworkHandoffCoordinator();
        long wifi = 1001L;
        long cell = 2002L;
        long wifi2 = 1003L;

        // Validated metered cellular beats unvalidated unmetered Wi-Fi.
        c.onAvailable(wifi, false, false);
        c.onAvailable(cell, true, true);
        check(c.selectBestCandidate() == cell,
                "validated metered cellular beats unvalidated unmetered Wi-Fi");

        // Once Wi-Fi becomes validated, unmetered Wi-Fi beats metered cellular.
        check(c.onCapabilitiesChanged(wifi, false, true),
                "Wi-Fi validation upgrade triggers refresh");
        check(c.selectBestCandidate() == wifi,
                "validated unmetered Wi-Fi beats validated metered cellular");

        // Both unvalidated: unmetered Wi-Fi beats metered cellular.
        c.onCapabilitiesChanged(wifi, false, false);
        c.onCapabilitiesChanged(cell, true, false);
        check(c.selectBestCandidate() == wifi,
                "unvalidated unmetered Wi-Fi beats unvalidated metered cellular");

        // Sticky active network on ties: commit wifi2 (validated, unmetered), then add wifi (same rank).
        c.reset();
        c.onAvailable(wifi, false, true);
        c.onAvailable(wifi2, false, true);
        // Deterministic insertion order picks wifi first when nothing is committed.
        check(c.selectBestCandidate() == wifi, "insertion order breaks tie when none committed");

        // Commit wifi2 explicitly; now wifi2 must stay sticky even though wifi was inserted earlier.
        NetworkHandoffCoordinator.CommitResult commitWifi2 = c.commitReady(wifi2, "wlan1", 15, false, true);
        check(commitWifi2.applied, "wifi2 commits cleanly");
        check(c.selectBestCandidate() == wifi2,
                "active committed network stays sticky over earlier equal-rank candidate");
    }

    /**
     * Verifies deterministic {@link NetworkHandoffCoordinator#rankCandidates()} ordering across
     * validated, unmetered, sticky active, and insertion-order tie-breakers.
     */
    private static void rankedCandidateOrdering() {
        NetworkHandoffCoordinator c = new NetworkHandoffCoordinator();
        check(c.rankCandidates().isEmpty(), "empty coordinator returns empty ranked list");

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
        check(Arrays.asList(valWifiA, valWifiB, valCell, unvalWifi, unvalCell).equals(ranked),
                "rankCandidates orders validated > unmetered > insertion order");
        check(ranked.get(0) == c.selectBestCandidate(),
                "rankCandidates head matches selectBestCandidate");

        // Commit valWifiB so sticky active tie-breaker promotes it ahead of earlier valWifiA.
        NetworkHandoffCoordinator.CommitResult commitB = c.commitReady(valWifiB, "wlan1", 15, false, true);
        check(commitB.applied, "valWifiB commits cleanly");
        check(Arrays.asList(valWifiB, valWifiA, valCell, unvalWifi, unvalCell).equals(c.rankCandidates()),
                "rankCandidates promotes sticky active candidate ahead of equal-rank peers");
        check(c.rankCandidates().get(0) == c.selectBestCandidate(),
                "rankCandidates head matches selectBestCandidate after sticky commit");
    }

    /**
     * Verifies stale candidate eviction and unready top-candidate fallback to the next ranked
     * physical network (e.g. Cellular) while preserving later promotion once Wi-Fi becomes ready.
     */
    private static void staleEvictionAndUnreadyTopCandidateFallback() {
        NetworkHandoffCoordinator c = new NetworkHandoffCoordinator();
        long wifi = 1001L;
        long cell = 2002L;

        // 1. Both Wi-Fi and Cellular tracked; Wi-Fi is top-ranked but lacks LinkProperties.
        c.onAvailable(wifi, false, true);
        c.onAvailable(cell, true, true);
        List<Long> ranked = c.rankCandidates();
        check(Arrays.asList(wifi, cell).equals(ranked), "ranked list puts Wi-Fi before Cellular");

        // Simulated fallback: skip unready wifi (index 0) and commit ready cell (index 1).
        NetworkHandoffCoordinator.CommitResult cellFallback = c.commitReady(cell, "rmnet0", 9, true, true);
        check(cellFallback.applied && !cellFallback.triggerReset,
                "initial fallback to Cellular commits without spurious reset");
        check(c.committedNetHandle() == cell, "committed handle is Cellular during Wi-Fi unready window");
        check(c.candidateCount() == 2, "unready Wi-Fi stays tracked for onLinkPropertiesChanged retry");
        check(c.onLinkPropertiesChanged(wifi), "onLinkPropertiesChanged on Wi-Fi triggers refresh retry");

        // Once Wi-Fi becomes ready, ranked order still prefers unmetered Wi-Fi over metered Cellular.
        check(Arrays.asList(wifi, cell).equals(c.rankCandidates()),
                "unmetered Wi-Fi remains ranked above metered Cellular");
        NetworkHandoffCoordinator.CommitResult wifiPromote = c.commitReady(wifi, "wlan0", 12, false, true);
        check(wifiPromote.applied && wifiPromote.triggerReset,
                "promoting ready Wi-Fi switches cleanly and triggers resetNetwork()");

        // 2. Stale Wi-Fi eviction (getNetworkCapabilities(wifi) == null): removeCandidate evicts Wi-Fi
        //    so Cellular becomes rank 0 and takes over cleanly.
        check(c.removeCandidate(wifi), "evicting stale Wi-Fi reports state change");
        check(Arrays.asList(cell).equals(c.rankCandidates()),
                "only Cellular remains in ranked candidates after stale Wi-Fi eviction");
        NetworkHandoffCoordinator.CommitResult cellTakeover = c.commitReady(cell, "rmnet0", 9, true, true);
        check(cellTakeover.applied && cellTakeover.triggerReset,
                "evicted Wi-Fi falls back to Cellular with resetNetwork()");
    }

    /**
     * Verifies repeated capability updates on the committed network (e.g. RSSI fluctuations) are
     * suppressed, while genuine validation/metered changes and superior candidate upgrades fire.
     */
    private static void repeatedCapabilityUpdates() {
        NetworkHandoffCoordinator c = new NetworkHandoffCoordinator();
        long wifi = 1001L;
        long cell = 2002L;

        c.onAvailable(wifi, false, true);
        c.commitReady(wifi, "wlan0", 12, false, true);
        c.onTunEstablished();

        // Repeated identical updates on committed best network must not churn refreshDefault().
        check(!c.onCapabilitiesChanged(wifi, false, true),
                "repeated identical capabilities on committed network are suppressed");
        check(!c.onCapabilitiesChanged(wifi, false, true),
                "second repeated identical capability update is also suppressed");

        // Background inferior candidate: first observation may report change, subsequent identical RSSI updates suppressed.
        c.onAvailable(cell, true, false);
        check(!c.onCapabilitiesChanged(cell, true, false),
                "repeated identical capability update on inferior candidate is suppressed");

        // Same-network validation flip schedules refresh, updates signature, but does NOT reset sockets.
        check(c.onCapabilitiesChanged(wifi, false, false),
                "validation drop on committed network schedules refresh");
        NetworkHandoffCoordinator.CommitResult sameNetFlip = c.commitReady(wifi, "wlan0", 12, false, false);
        check(sameNetFlip.applied, "same-network validation flip updates committed signature");
        check(!sameNetFlip.triggerReset,
                "same-network capability flip does not falsely trigger resetNetwork()");
        check(!c.committedValidated(), "committedValidated reflects updated state");

        // Now cellular becomes validated -> must schedule refresh and switch with triggerReset=true.
        check(c.onCapabilitiesChanged(cell, true, true),
                "inferior candidate becoming validated schedules refresh");
        check(c.selectBestCandidate() == cell, "validated cellular becomes best candidate");
        NetworkHandoffCoordinator.CommitResult switchToCell = c.commitReady(cell, "rmnet0", 9, true, true);
        check(switchToCell.applied && switchToCell.triggerReset,
                "switching from Wi-Fi to cellular triggers resetNetwork()");
    }

    /** Verifies onLost fallback, empty default commit, offline recovery, and full reset(). */
    private static void lossFallbackAndReset() {
        NetworkHandoffCoordinator c = new NetworkHandoffCoordinator();
        long wifi = 1001L;
        long cell = 2002L;

        c.onAvailable(wifi, false, true);
        c.onAvailable(cell, true, true);
        c.commitReady(wifi, "wlan0", 12, false, true);
        c.onTunEstablished();

        check(c.onLost(wifi), "losing tracked Wi-Fi requests refresh");
        check(c.selectBestCandidate() == cell, "falls back to cellular after Wi-Fi loss");
        NetworkHandoffCoordinator.CommitResult fallback = c.commitReady(cell, "rmnet0", 9, true, true);
        check(fallback.applied && fallback.triggerReset, "fallback to cellular triggers resetNetwork()");

        check(c.onLost(cell), "losing last candidate requests refresh");
        check(c.selectBestCandidate() == NetworkHandoffCoordinator.NO_NETWORK,
                "no candidates remain after cellular loss");
        NetworkHandoffCoordinator.CommitResult noNet = c.commitNoNetwork();
        check(noNet.applied && !noNet.triggerReset && noNet.netHandle == NetworkHandoffCoordinator.NO_NETWORK,
                "commitNoNetwork clears default interface once");
        check(!c.commitNoNetwork().applied, "repeated commitNoNetwork is a no-op");

        // Offline -> online recovery commits new network and triggers resetNetwork().
        c.onAvailable(wifi, false, true);
        NetworkHandoffCoordinator.CommitResult recovered = c.commitReady(wifi, "wlan0", 12, false, true);
        check(recovered.applied && recovered.triggerReset,
                "recovering from no-network triggers resetNetwork()");

        // Full reset on closeDefaultInterfaceMonitor().
        c.reset();
        check(!c.hasReportedDefault()
                && c.committedNetHandle() == NetworkHandoffCoordinator.NO_NETWORK
                && c.committedIfName().isEmpty()
                && c.committedIfIndex() == -1
                && !c.isTunEstablished()
                && !c.hasPendingTunRebind()
                && c.candidateCount() == 0,
                "reset() clears all coordinator state");
    }

    private static void check(boolean condition, String label) {
        if (!condition) {
            throw new AssertionError("FAILED: " + label);
        }
        checks++;
    }
}
