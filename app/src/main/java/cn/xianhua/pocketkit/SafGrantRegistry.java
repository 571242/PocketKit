package cn.xianhua.pocketkit;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Centralized coordinator for Storage Access Framework (SAF) persisted URI permission releases.
 *
 * <p>PocketKit shares persisted SAF tree grants across multiple tools (ManagerActivity bookmarks
 * and panes, LanShareActivity receiver directory, ArchiveActivity output directory,
 * FileToolsActivity picked tree, and StorageCleanTool) as well as active runtime sessions
 * (LanSession uploads, FileToolsActivity scans, ArchiveActivity jobs, and StorageCleanTool scans).
 * All persisted grant revocations must route through this registry so switching folders in one tool
 * never breaks another tool or an in-flight session.
 *
 * <p>The reference-evaluation core ({@link #shouldRelease}, {@link #uriReferencesGrant},
 * {@link #managerPrefsName}, and {@link Coordinator}) is pure Java so JUnit 4 unit tests run
 * directly on the host JVM without Robolectric.
 */
public final class SafGrantRegistry {

    /** Sentinel returned when no runtime lease was acquired (e.g. null or non-content URI). */
    public static final long NO_LEASE = 0L;

    /** Process-wide tool slots for tools that hold a current SAF tree URI in memory. */
    public static final String SLOT_ARCHIVE = "archive_output";
    public static final String SLOT_FILE_TOOLS = "file_tools_tree";
    public static final String SLOT_STORAGE_CLEAN = "storage_clean_tree";

    /** SharedPreferences names and keys inspected for persisted SAF URI holders. */
    public static final String PREFS_LAN_SHARE = "lan_share_ui";
    public static final String KEY_LAN_RECEIVER = "receiver";
    public static final String KEY_BOOKMARKS = "bookmarks";
    public static final String KEY_PANE_0 = "pane0";
    public static final String KEY_PANE_1 = "pane1";

    private static final String MANAGER_ACTIVITY_CLASS = "cn.xianhua.pocketkit.ManagerActivity";
    private static final int RELEASE_FLAGS =
            Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;

    private static final Coordinator DEFAULT = new Coordinator();

    private SafGrantRegistry() {}

    /** Outcome of a coordinated release request. */
    public enum ReleaseOutcome {
        RELEASED,
        DEFERRED,
        RETAINED
    }

    /** Immutable snapshot of persisted SharedPreferences holders. */
    public static final class PersistedSnapshot {
        public final String bookmarksJson;
        public final String pane0;
        public final String pane1;
        public final String lanShareReceiver;
        public final boolean unreadable;

        public PersistedSnapshot(
                String bookmarksJson,
                String pane0,
                String pane1,
                String lanShareReceiver,
                boolean unreadable) {
            this.bookmarksJson = bookmarksJson;
            this.pane0 = pane0;
            this.pane1 = pane1;
            this.lanShareReceiver = lanShareReceiver;
            this.unreadable = unreadable;
        }

        public static PersistedSnapshot of(
                String bookmarksJson, String pane0, String pane1, String lanShareReceiver) {
            return new PersistedSnapshot(bookmarksJson, pane0, pane1, lanShareReceiver, false);
        }

        public static PersistedSnapshot unreadable() {
            return new PersistedSnapshot("", "", "", "", true);
        }
    }

    /** Pure-Java abstraction for reading persisted preference holders. */
    public interface HolderSource {
        PersistedSnapshot read();
    }

    /** Pure-Java abstraction for revoking a persisted SAF URI permission. */
    public interface Revoker {
        void revoke(String uri);
    }

    /**
     * Resolves the SharedPreferences name used by {@code ManagerActivity.getPreferences(0)},
     * matching {@code Activity.getLocalClassName()} across release ({@code cn.xianhua.pocketkit})
     * and debug ({@code cn.xianhua.pocketkit.debug}) application IDs.
     */
    public static String managerPrefsName(String packageName) {
        if (packageName != null && !packageName.isEmpty()) {
            String prefix = packageName + ".";
            if (MANAGER_ACTIVITY_CLASS.startsWith(prefix)
                    && MANAGER_ACTIVITY_CLASS.length() > prefix.length()) {
                return MANAGER_ACTIVITY_CLASS.substring(prefix.length());
            }
        }
        return MANAGER_ACTIVITY_CLASS;
    }

    /**
     * Returns true if {@code candidateUri} equals {@code grantUri} or is a child document URI
     * under {@code grantUri} (separated by {@code '/'}).
     */
    public static boolean uriReferencesGrant(String candidateUri, String grantUri) {
        if (candidateUri == null || candidateUri.isEmpty()
                || grantUri == null || grantUri.isEmpty()) {
            return false;
        }
        return grantUri.equals(candidateUri) || candidateUri.startsWith(grantUri + "/");
    }

    /**
     * Pure-Java decision helper: returns true only when {@code candidateUri} is a
     * {@code content://} URI that is not referenced by any bookmark, saved ManagerActivity pane,
     * LanShareActivity receiver preference, tool slot, or active runtime lease.
     *
     * <p>Fails closed (returns {@code false}) if {@code snapshot} is null/unreadable or any
     * preference JSON is malformed.
     */
    public static boolean shouldRelease(
            String candidateUri,
            PersistedSnapshot snapshot,
            Collection<String> toolSlotUris,
            Collection<String> activeLeaseUris) {
        if (candidateUri == null || !candidateUri.startsWith("content://")) {
            return false;
        }
        if (snapshot == null || snapshot.unreadable) {
            return false;
        }
        if (bookmarksReferenceGrant(snapshot.bookmarksJson, candidateUri)) {
            return false;
        }
        if (paneReferencesGrant(snapshot.pane0, candidateUri)
                || paneReferencesGrant(snapshot.pane1, candidateUri)) {
            return false;
        }
        if (uriReferencesGrant(snapshot.lanShareReceiver, candidateUri)) {
            return false;
        }
        if (anyReferencesGrant(toolSlotUris, candidateUri)) {
            return false;
        }
        if (anyReferencesGrant(activeLeaseUris, candidateUri)) {
            return false;
        }
        return true;
    }

    /**
     * Pure-Java helper matching {@code BookmarkHistoryManager.shouldReleaseBookmarkGrant} for
     * bookmarks plus an arbitrary list of saved pane strings.
     */
    public static boolean shouldReleaseForBookmarksAndPanes(
            String candidateUri, String bookmarksJson, String... savedPanes) {
        if (candidateUri == null || !candidateUri.startsWith("content://")) {
            return false;
        }
        if (bookmarksReferenceGrant(bookmarksJson, candidateUri)) {
            return false;
        }
        if (savedPanes != null) {
            for (String savedPane : savedPanes) {
                if (paneReferencesGrant(savedPane, candidateUri)) {
                    return false;
                }
            }
        }
        return true;
    }

    static boolean bookmarksReferenceGrant(String bookmarksJson, String grantUri) {
        if (bookmarksJson == null || bookmarksJson.isEmpty()) {
            return false;
        }
        try {
            JSONArray arr = new JSONArray(bookmarksJson);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject obj = arr.optJSONObject(i);
                if (obj != null && uriReferencesGrant(obj.optString("uri", ""), grantUri)) {
                    return true;
                }
            }
            return false;
        } catch (Exception ignored) {
            // Fail closed on malformed JSON so we never revoke a live bookmark grant.
            return true;
        }
    }

    static boolean paneReferencesGrant(String savedPane, String grantUri) {
        if (savedPane == null || savedPane.isEmpty()) {
            return false;
        }
        if (savedPane.startsWith("[")) {
            try {
                JSONArray chain = new JSONArray(savedPane);
                for (int i = 0; i < chain.length(); i++) {
                    if (uriReferencesGrant(chain.optString(i, ""), grantUri)) {
                        return true;
                    }
                }
                return false;
            } catch (Exception ignored) {
                // Fail closed on malformed JSON so we never revoke a live pane grant.
                return true;
            }
        }
        return uriReferencesGrant(savedPane, grantUri);
    }

    static boolean anyReferencesGrant(Collection<String> uris, String grantUri) {
        if (uris == null || uris.isEmpty()) {
            return false;
        }
        for (String uri : uris) {
            if (uriReferencesGrant(uri, grantUri)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Thread-safe, pure-Java coordinator managing tool slots, active runtime leases, and deferred
     * releases. Instantiable directly in unit tests without Android dependencies.
     */
    public static final class Coordinator {
        private final Object lock = new Object();
        private final Map<String, String> toolSlots = new LinkedHashMap<>();
        private final Map<Long, String> activeLeases = new LinkedHashMap<>();
        private final Set<String> deferredReleases = new LinkedHashSet<>();
        private long nextLeaseId = 1L;

        public void setToolSlot(String slot, String uri) {
            if (slot == null || slot.isEmpty()) {
                return;
            }
            synchronized (lock) {
                if (uri == null || uri.isEmpty()) {
                    toolSlots.remove(slot);
                } else {
                    toolSlots.put(slot, uri);
                }
            }
        }

        public void clearToolSlot(String slot) {
            if (slot == null || slot.isEmpty()) {
                return;
            }
            synchronized (lock) {
                toolSlots.remove(slot);
            }
        }

        public long acquireLease(String uri) {
            if (uri == null || !uri.startsWith("content://")) {
                return NO_LEASE;
            }
            synchronized (lock) {
                long id = nextLeaseId++;
                activeLeases.put(id, uri);
                return id;
            }
        }

        /**
         * Releases {@code candidateUri} if no persisted holder, tool slot, or active lease
         * references it. If an active runtime lease still references {@code candidateUri}, queues
         * it for deferred release when the lease ends.
         */
        public ReleaseOutcome releaseOrDefer(
                String candidateUri, HolderSource holders, Revoker revoker) {
            if (candidateUri == null || !candidateUri.startsWith("content://")) {
                return ReleaseOutcome.RETAINED;
            }
            PersistedSnapshot snapshot = holders == null ? PersistedSnapshot.unreadable() : holders.read();
            boolean shouldRevoke = false;
            synchronized (lock) {
                if (anyReferencesGrant(activeLeases.values(), candidateUri)) {
                    deferredReleases.add(candidateUri);
                    return ReleaseOutcome.DEFERRED;
                }
                if (shouldRelease(candidateUri, snapshot, toolSlots.values(), activeLeases.values())) {
                    deferredReleases.remove(candidateUri);
                    shouldRevoke = true;
                }
            }
            if (shouldRevoke) {
                if (revoker != null) {
                    revoker.revoke(candidateUri);
                }
                return ReleaseOutcome.RELEASED;
            }
            return ReleaseOutcome.RETAINED;
        }

        /**
         * Releases a previously acquired runtime lease and drains any deferred releases whose URIs
         * are no longer referenced by any active lease, tool slot, or persisted holder.
         *
         * @return number of deferred URIs revoked
         */
        public int releaseLease(long leaseId, HolderSource holders, Revoker revoker) {
            List<String> candidates;
            synchronized (lock) {
                if (leaseId != NO_LEASE) {
                    activeLeases.remove(leaseId);
                }
                if (deferredReleases.isEmpty()) {
                    return 0;
                }
                candidates = new ArrayList<>(deferredReleases);
            }
            PersistedSnapshot snapshot = holders == null ? PersistedSnapshot.unreadable() : holders.read();
            List<String> toRevoke = new ArrayList<>();
            synchronized (lock) {
                for (String candidate : candidates) {
                    if (!deferredReleases.contains(candidate)) {
                        continue;
                    }
                    if (anyReferencesGrant(activeLeases.values(), candidate)) {
                        continue;
                    }
                    deferredReleases.remove(candidate);
                    if (shouldRelease(candidate, snapshot, toolSlots.values(), activeLeases.values())) {
                        toRevoke.add(candidate);
                    }
                }
            }
            if (revoker != null) {
                for (String uri : toRevoke) {
                    revoker.revoke(uri);
                }
            }
            return toRevoke.size();
        }

        public int deferredCount() {
            synchronized (lock) {
                return deferredReleases.size();
            }
        }

        public int activeLeaseCount() {
            synchronized (lock) {
                return activeLeases.size();
            }
        }
    }

    // ------------------------------------------------------------ Android static facade

    public static void setToolSlot(String slot, Uri uri) {
        DEFAULT.setToolSlot(slot, uri == null ? null : uri.toString());
    }

    public static void clearToolSlot(String slot) {
        DEFAULT.clearToolSlot(slot);
    }

    public static long acquireLease(Uri uri) {
        return uri == null ? NO_LEASE : DEFAULT.acquireLease(uri.toString());
    }

    public static int releaseLease(long leaseId, Context context) {
        return DEFAULT.releaseLease(
                leaseId,
                () -> readPersistedSnapshot(context),
                uri -> revokePersistedPermission(context, uri));
    }

    public static ReleaseOutcome releaseOrDefer(Context context, Uri uri) {
        return uri == null ? ReleaseOutcome.RETAINED : releaseOrDefer(context, uri.toString());
    }

    public static ReleaseOutcome releaseOrDefer(Context context, String uriString) {
        return DEFAULT.releaseOrDefer(
                uriString,
                () -> readPersistedSnapshot(context),
                uri -> revokePersistedPermission(context, uri));
    }

    private static PersistedSnapshot readPersistedSnapshot(Context context) {
        if (context == null) {
            return PersistedSnapshot.unreadable();
        }
        try {
            Context app = context.getApplicationContext();
            Context prefsContext = app != null ? app : context;
            SharedPreferences managerPrefs = prefsContext.getSharedPreferences(
                    managerPrefsName(prefsContext.getPackageName()), Context.MODE_PRIVATE);
            String bookmarks = managerPrefs.getString(KEY_BOOKMARKS, "");
            String pane0 = managerPrefs.getString(KEY_PANE_0, "");
            String pane1 = managerPrefs.getString(KEY_PANE_1, "");
            SharedPreferences lanPrefs = prefsContext.getSharedPreferences(
                    PREFS_LAN_SHARE, Context.MODE_PRIVATE);
            String lanReceiver = lanPrefs.getString(KEY_LAN_RECEIVER, "");
            return PersistedSnapshot.of(bookmarks, pane0, pane1, lanReceiver);
        } catch (RuntimeException ignored) {
            // Fail closed if SharedPreferences cannot be read or contains unexpected types.
            return PersistedSnapshot.unreadable();
        }
    }

    private static void revokePersistedPermission(Context context, String uriString) {
        if (context == null || uriString == null || !uriString.startsWith("content://")) {
            return;
        }
        try {
            context.getContentResolver().releasePersistableUriPermission(
                    Uri.parse(uriString), RELEASE_FLAGS);
        } catch (SecurityException | IllegalArgumentException ignored) {
            // Grant may already be transient or released.
        }
    }
}
