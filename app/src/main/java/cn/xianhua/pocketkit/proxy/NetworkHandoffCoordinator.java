package cn.xianhua.pocketkit.proxy;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Pure-Java physical network handoff coordinator for {@link ProxyPlatform}.
 *
 * <p>Tracks physical network candidates from {@code ConnectivityManager.NetworkCallback} events,
 * ranks candidates deterministically (validated &gt; unmetered &gt; sticky active &gt; insertion
 * order), commits interface state atomically only after readiness checks succeed, and tracks
 * pre-TUN underlying-network bindings for replay once {@code VpnService.Builder.establish()}
 * returns a TUN descriptor.
 *
 * <p>Must remain free of Android and {@code io.nekohasekai.libbox} imports so it can be verified
 * directly on a desktop JDK 17 runtime.
 */
public final class NetworkHandoffCoordinator {
    public static final long NO_NETWORK = -1L;

    /** Immutable snapshot of a tracked physical network candidate. */
    public static final class Candidate {
        public final long netHandle;
        public final boolean metered;
        public final boolean validated;

        Candidate(long netHandle, boolean metered, boolean validated) {
            this.netHandle = netHandle;
            this.metered = metered;
            this.validated = validated;
        }
    }

    /** Result of attempting an atomic default-interface commit. */
    public static final class CommitResult {
        public static final CommitResult NO_CHANGE = new CommitResult(false, false, NO_NETWORK);

        public final boolean applied;
        public final boolean triggerReset;
        public final long netHandle;

        CommitResult(boolean applied, boolean triggerReset, long netHandle) {
            this.applied = applied;
            this.triggerReset = triggerReset;
            this.netHandle = netHandle;
        }
    }

    private final Map<Long, Candidate> candidates = new LinkedHashMap<>();

    private boolean hasReportedDefault;
    private long committedNetHandle = NO_NETWORK;
    private String committedIfName = "";
    private int committedIfIndex = -1;
    private boolean committedMetered;
    private boolean committedValidated;
    private boolean tunEstablished;
    private boolean pendingTunRebind;

    /** Records a newly available physical network candidate. */
    public void onAvailable(long netHandle, boolean metered, boolean validated) {
        if (netHandle == NO_NETWORK) return;
        candidates.put(netHandle, new Candidate(netHandle, metered, validated));
    }

    /**
     * Seeds or refreshes a physical network candidate (e.g. from {@code getActiveNetwork()} on
     * cold start before the first asynchronous {@code onAvailable} callback arrives).
     */
    public void seedCandidate(long netHandle, boolean metered, boolean validated) {
        if (netHandle == NO_NETWORK) return;
        candidates.put(netHandle, new Candidate(netHandle, metered, validated));
    }

    /** Updates cached capabilities for an already-tracked candidate without altering order. */
    public void updateCandidateCapabilities(long netHandle, boolean metered, boolean validated) {
        if (netHandle == NO_NETWORK) return;
        Candidate existing = candidates.get(netHandle);
        if (existing == null || existing.metered != metered || existing.validated != validated) {
            candidates.put(netHandle, new Candidate(netHandle, metered, validated));
        }
    }

    /**
     * Handles an {@code onCapabilitiesChanged} callback for a usable physical network.
     *
     * @return {@code true} if the platform should schedule a debounced {@code refreshDefault()},
     *     or {@code false} if the update is a redundant no-op on the current state.
     */
    public boolean onCapabilitiesChanged(long netHandle, boolean metered, boolean validated) {
        if (netHandle == NO_NETWORK) return false;
        Candidate previous = candidates.get(netHandle);
        candidates.put(netHandle, new Candidate(netHandle, metered, validated));

        if (!hasReportedDefault) {
            return true;
        }
        long best = selectBestCandidate();
        if (best != committedNetHandle) {
            return true;
        }
        if (netHandle == committedNetHandle) {
            return metered != committedMetered || validated != committedValidated;
        }
        // Non-committed candidate while committed network remains best:
        // ignore repeated identical capability updates (e.g. RSSI signal wiggles).
        return previous == null || previous.metered != metered || previous.validated != validated;
    }

    /**
     * Handles an {@code onLinkPropertiesChanged} callback. Always requests a refresh so any
     * candidate whose earlier readiness check returned early can retry once link properties arrive.
     */
    public boolean onLinkPropertiesChanged(long netHandle) {
        return netHandle != NO_NETWORK;
    }

    /**
     * Removes a lost physical network candidate.
     *
     * @return {@code true} if the removed network was tracked or was the committed network.
     */
    public boolean onLost(long netHandle) {
        if (netHandle == NO_NETWORK) return false;
        Candidate removed = candidates.remove(netHandle);
        return removed != null || (hasReportedDefault && committedNetHandle == netHandle);
    }

    /** Removes a candidate that is no longer usable (e.g. lost INTERNET or NOT_VPN capability). */
    public boolean removeCandidate(long netHandle) {
        if (netHandle == NO_NETWORK) return false;
        Candidate removed = candidates.remove(netHandle);
        return removed != null || (hasReportedDefault && committedNetHandle == netHandle);
    }

    /**
     * Deterministically selects the best physical network handle from tracked candidates:
     * <ol>
     *   <li>Validated networks beat unvalidated networks.</li>
     *   <li>On equal validation, unmetered links beat metered links.</li>
     *   <li>On equal validation and metering, the currently committed network is sticky.</li>
     *   <li>Remaining ties preserve deterministic insertion order.</li>
     * </ol>
     */
    public long selectBestCandidate() {
        Candidate best = null;
        for (Candidate candidate : candidates.values()) {
            if (best == null || compareCandidates(candidate, best) < 0) {
                best = candidate;
            }
        }
        return best == null ? NO_NETWORK : best.netHandle;
    }

    /**
     * Returns all tracked physical network handles ordered deterministically by the same priority
     * rules as {@link #selectBestCandidate()} (validated &gt; unmetered &gt; sticky active &gt;
     * insertion order).
     */
    public List<Long> rankCandidates() {
        if (candidates.isEmpty()) {
            return Collections.emptyList();
        }
        List<Candidate> ordered = new ArrayList<>(candidates.values());
        ordered.sort(this::compareCandidates);
        List<Long> handles = new ArrayList<>(ordered.size());
        for (Candidate candidate : ordered) {
            handles.add(candidate.netHandle);
        }
        return Collections.unmodifiableList(handles);
    }

    private int compareCandidates(Candidate a, Candidate b) {
        if (a.validated != b.validated) {
            return a.validated ? -1 : 1;
        }
        if (a.metered != b.metered) {
            return a.metered ? 1 : -1;
        }
        boolean aIsActive = isStickyActive(a);
        boolean bIsActive = isStickyActive(b);
        if (aIsActive != bIsActive) {
            return aIsActive ? -1 : 1;
        }
        return 0;
    }

    private boolean isStickyActive(Candidate candidate) {
        return hasReportedDefault
                && committedNetHandle != NO_NETWORK
                && candidate.netHandle == committedNetHandle;
    }

    /**
     * Atomically commits a ready physical network once {@code LinkProperties},
     * {@code NetworkCapabilities}, and {@code NetworkInterface.getByName()} have all succeeded.
     */
    public CommitResult commitReady(
            long netHandle, String ifName, int ifIndex, boolean metered, boolean validated) {
        if (netHandle == NO_NETWORK || ifName == null || ifName.isEmpty() || ifIndex < 0) {
            return CommitResult.NO_CHANGE;
        }
        candidates.put(netHandle, new Candidate(netHandle, metered, validated));

        boolean sameSignature = hasReportedDefault
                && committedNetHandle == netHandle
                && committedIfIndex == ifIndex
                && committedMetered == metered
                && committedValidated == validated
                && ifName.equals(committedIfName);
        if (sameSignature) {
            return CommitResult.NO_CHANGE;
        }

        boolean realTopologySwitch = hasReportedDefault
                && (committedNetHandle != netHandle
                        || !ifName.equals(committedIfName)
                        || committedIfIndex != ifIndex);

        hasReportedDefault = true;
        committedNetHandle = netHandle;
        committedIfName = ifName;
        committedIfIndex = ifIndex;
        committedMetered = metered;
        committedValidated = validated;
        pendingTunRebind = !tunEstablished;

        return new CommitResult(true, realTopologySwitch, netHandle);
    }

    /** Atomically commits the "no physical network available" state. */
    public CommitResult commitNoNetwork() {
        if (hasReportedDefault
                && committedNetHandle == NO_NETWORK
                && committedIfName.isEmpty()
                && committedIfIndex == -1) {
            return CommitResult.NO_CHANGE;
        }
        hasReportedDefault = true;
        committedNetHandle = NO_NETWORK;
        committedIfName = "";
        committedIfIndex = -1;
        committedMetered = false;
        committedValidated = false;
        pendingTunRebind = false;
        return new CommitResult(true, false, NO_NETWORK);
    }

    /**
     * Marks the VPN TUN interface as established and returns the committed physical network handle
     * that must be re-applied via {@code VpnService.setUnderlyingNetworks()} (without firing a
     * duplicate {@code resetNetwork()}), or {@link #NO_NETWORK} if no physical network is committed.
     */
    public long onTunEstablished() {
        tunEstablished = true;
        pendingTunRebind = false;
        if (hasReportedDefault && committedNetHandle != NO_NETWORK) {
            return committedNetHandle;
        }
        return NO_NETWORK;
    }

    /** Clears all candidates and committed state when the interface monitor is closed. */
    public void reset() {
        candidates.clear();
        hasReportedDefault = false;
        committedNetHandle = NO_NETWORK;
        committedIfName = "";
        committedIfIndex = -1;
        committedMetered = false;
        committedValidated = false;
        tunEstablished = false;
        pendingTunRebind = false;
    }

    public boolean hasReportedDefault() { return hasReportedDefault; }
    public long committedNetHandle() { return committedNetHandle; }
    public String committedIfName() { return committedIfName; }
    public int committedIfIndex() { return committedIfIndex; }
    public boolean committedMetered() { return committedMetered; }
    public boolean committedValidated() { return committedValidated; }
    public boolean isTunEstablished() { return tunEstablished; }
    public boolean hasPendingTunRebind() { return pendingTunRebind; }
    public int candidateCount() { return candidates.size(); }
}
