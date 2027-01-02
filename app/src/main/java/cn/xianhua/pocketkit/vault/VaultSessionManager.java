package cn.xianhua.pocketkit.vault;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * Process-wide coordinator that owns one canonical {@link VaultStore} per file path and at most
 * one authoritative unlocked {@link VaultSession}.
 *
 * <p>All vault-backed features (TOTP Authenticator, LLM API profiles, and future password vault
 * screens) share this manager so mutations serialize cleanly against the single live
 * {@link VaultDocument}, document updates and lock events broadcast to all subscribers, and
 * app-level foreground/background grace periods apply consistently across PocketKit activities.
 *
 * <p>All Android framework objects ({@link Handler}, {@link Application.ActivityLifecycleCallbacks})
 * are initialized lazily so host JVM class loading ({@code <clinit>}) never fails against
 * {@code android.jar} stubs.
 */
public final class VaultSessionManager {

    public static final long GRACE_IMMEDIATE_MS = 0L;
    public static final long GRACE_15_SECONDS_MS = 15_000L;
    public static final long GRACE_30_SECONDS_MS = 30_000L;
    public static final long GRACE_60_SECONDS_MS = 60_000L;
    public static final long DEFAULT_GRACE_PERIOD_MS = GRACE_30_SECONDS_MS;
    public static final long EXTERNAL_FLOW_MAX_DURATION_MS = 60_000L;

    public static final String PREFS_NAME = "vault_sync_meta";
    public static final String KEY_GRACE_PERIOD_MS = "grace_period_ms";

    /** Reason why the shared vault session transitioned to locked state. */
    public enum LockReason {
        MANUAL,
        BACKGROUND_IMMEDIATE,
        BACKGROUND_TIMEOUT,
        SESSION_CLOSED
    }

    /** Subscriber interface for live document updates and lock lifecycle notifications. */
    public interface SessionListener {
        void onDocumentUpdated(VaultDocument document);

        void onVaultLocked(LockReason reason);
    }

    interface Cancellable {
        void cancel();
    }

    interface DelayScheduler {
        Cancellable schedule(Runnable task, long delayMs);
    }

    interface Clock {
        long elapsedRealtimeMs();
    }

    private static final Map<String, VaultSessionManager> CANONICAL_MANAGERS = new HashMap<>();
    private static final Map<Application, Boolean> REGISTERED_APPLICATIONS = new WeakHashMap<>();

    private final VaultStore store;
    private final DelayScheduler delayScheduler;
    private final Clock clock;
    private final List<SessionListener> listeners = new ArrayList<>();
    private final Set<Object> startedActivities = Collections.newSetFromMap(new WeakHashMap<>());

    private VaultSession activeSession;
    private long gracePeriodMs = DEFAULT_GRACE_PERIOD_MS;
    private boolean persistedGracePeriodLoaded;
    private long backgroundedAtElapsedMs = -1L;
    private long activeTimeoutDurationMs = -1L;
    private Cancellable pendingTimeoutTask;
    private WeakReference<Object> externalFlowToken;
    private long externalFlowMaxDurationMs;

    private VaultSessionManager(VaultStore store, DelayScheduler delayScheduler, Clock clock) {
        this.store = Objects.requireNonNull(store, "store");
        this.delayScheduler = Objects.requireNonNull(delayScheduler, "delayScheduler");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /**
     * Returns the process-wide {@link VaultSessionManager} for the default local vault
     * ({@code context.getNoBackupFilesDir()/vault/vault.pkv1}) and ensures app-level lifecycle
     * tracking is registered on the {@link Application}.
     */
    public static VaultSessionManager forContext(Context context) {
        return forContext(context, VaultStore.DEFAULT_FILE_NAME);
    }

    /**
     * Returns the process-wide {@link VaultSessionManager} for a named vault under
     * {@code context.getNoBackupFilesDir()/vault/}.
     */
    public static VaultSessionManager forContext(Context context, String fileName) {
        Objects.requireNonNull(context, "context");
        VaultStore canonicalStore = VaultStore.forContext(context, fileName);
        VaultSessionManager manager = getOrCreateCanonical(canonicalStore);
        manager.loadPersistedGracePeriodIfNeeded(context);
        registerApplicationLifecycleIfAvailable(context);
        return manager;
    }

    /**
     * Returns the canonical {@link VaultSessionManager} for a host-JVM directory store.
     */
    public static VaultSessionManager forDirectory(File directory) {
        return forDirectory(directory, VaultStore.DEFAULT_FILE_NAME);
    }

    public static VaultSessionManager forDirectory(File directory, String fileName) {
        Objects.requireNonNull(directory, "directory");
        VaultStore canonicalStore = VaultStore.forDirectory(directory, fileName);
        return getOrCreateCanonical(canonicalStore);
    }

    /** Package-private factory for deterministic host JVM tests. */
    static VaultSessionManager createForTesting(
            VaultStore store,
            DelayScheduler delayScheduler,
            Clock clock) {
        return new VaultSessionManager(store, delayScheduler, clock);
    }

    private static VaultSessionManager getOrCreateCanonical(VaultStore canonicalStore) {
        String key = canonicalStore.getCanonicalPathKey();
        synchronized (CANONICAL_MANAGERS) {
            VaultSessionManager existing = CANONICAL_MANAGERS.get(key);
            if (existing != null) {
                return existing;
            }
            VaultSessionManager created = new VaultSessionManager(
                    canonicalStore,
                    new MainThreadDelayScheduler(),
                    SystemClock::elapsedRealtime);
            CANONICAL_MANAGERS.put(key, created);
            return created;
        }
    }

    private static void registerApplicationLifecycleIfAvailable(Context context) {
        Context appContext = context.getApplicationContext();
        if (!(appContext instanceof Application)) {
            return;
        }
        Application application = (Application) appContext;
        synchronized (REGISTERED_APPLICATIONS) {
            if (Boolean.TRUE.equals(REGISTERED_APPLICATIONS.get(application))) {
                return;
            }
            REGISTERED_APPLICATIONS.put(application, Boolean.TRUE);
        }
        application.registerActivityLifecycleCallbacks(new AppLifecycleCallbacks());
    }

    public VaultStore getStore() {
        return store;
    }

    public boolean vaultExists() {
        return store.exists();
    }

    public synchronized boolean isUnlocked() {
        return activeSession != null && !activeSession.isLocked();
    }

    public synchronized VaultSession getActiveSession() {
        if (activeSession != null && activeSession.isLocked()) {
            activeSession = null;
        }
        return activeSession;
    }

    public VaultSession requireUnlockedSession() throws VaultException {
        VaultSession session = getActiveSession();
        if (session == null) {
            throw new VaultException(VaultException.ErrorCode.AUTHENTICATION_FAILED, "Vault session is locked");
        }
        return session;
    }

    public VaultDocument getDocument() throws VaultException {
        return requireUnlockedSession().getDocument();
    }

    public synchronized long getGracePeriodMs() {
        return gracePeriodMs;
    }

    public synchronized void setGracePeriodMs(long gracePeriodMs) {
        this.gracePeriodMs = Math.max(0L, gracePeriodMs);
    }

    /**
     * Updates the background grace period in memory and persists it to {@link #PREFS_NAME}
     * {@link SharedPreferences} so all vault-backed screens stay synchronized across restarts.
     */
    public void setGracePeriodMs(Context context, long gracePeriodMs) {
        long normalized = Math.max(0L, gracePeriodMs);
        synchronized (this) {
            this.gracePeriodMs = normalized;
            this.persistedGracePeriodLoaded = true;
        }
        if (context == null) {
            return;
        }
        try {
            Context appContext = context.getApplicationContext();
            Context prefContext = appContext != null ? appContext : context;
            SharedPreferences prefs = prefContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            if (prefs != null) {
                prefs.edit().putLong(KEY_GRACE_PERIOD_MS, normalized).apply();
            }
        } catch (RuntimeException ignored) {
            // Keep in-memory setting even if SharedPreferences is unavailable in host-JVM stubs.
        }
    }

    private void loadPersistedGracePeriodIfNeeded(Context context) {
        synchronized (this) {
            if (persistedGracePeriodLoaded) {
                return;
            }
            persistedGracePeriodLoaded = true;
        }
        if (context == null) {
            return;
        }
        try {
            Context appContext = context.getApplicationContext();
            Context prefContext = appContext != null ? appContext : context;
            SharedPreferences prefs = prefContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            if (prefs != null && prefs.contains(KEY_GRACE_PERIOD_MS)) {
                long saved = prefs.getLong(KEY_GRACE_PERIOD_MS, DEFAULT_GRACE_PERIOD_MS);
                synchronized (this) {
                    this.gracePeriodMs = Math.max(0L, saved);
                }
            }
        } catch (RuntimeException ignored) {
            // Guard against stubbed Context in host-JVM tests or unavailable SharedPreferences.
        }
    }

    /**
     * Arms a single-use, bounded external-flow lease using the default safety cap
     * ({@link #EXTERNAL_FLOW_MAX_DURATION_MS}).
     */
    public void beginExternalFlow(Object activityToken) {
        beginExternalFlow(activityToken, EXTERNAL_FLOW_MAX_DURATION_MS);
    }

    /**
     * Arms a single-use, time-bounded external-flow lease for {@code activityToken} before
     * launching an intentional system picker or runtime permission prompt.
     *
     * <p>When {@code activityToken} stops and empties {@code startedActivities}, the manager
     * falls back to a bounded timeout capped at {@link #EXTERNAL_FLOW_MAX_DURATION_MS} instead of
     * locking immediately with {@link LockReason#BACKGROUND_IMMEDIATE}.
     */
    public synchronized void beginExternalFlow(Object activityToken, long maxDurationMs) {
        if (activityToken == null || maxDurationMs <= 0L) {
            return;
        }
        long bounded = Math.min(maxDurationMs, EXTERNAL_FLOW_MAX_DURATION_MS);
        this.externalFlowToken = new WeakReference<>(activityToken);
        this.externalFlowMaxDurationMs = bounded;
    }

    /**
     * Clears an active external-flow lease if it belongs to {@code activityToken} (or
     * unconditionally when {@code activityToken == null}).
     */
    public synchronized void endExternalFlow(Object activityToken) {
        if (externalFlowToken == null) {
            externalFlowMaxDurationMs = 0L;
            return;
        }
        Object current = externalFlowToken.get();
        if (activityToken == null || current == null || current == activityToken) {
            clearExternalFlowLocked();
        }
    }

    public synchronized long getBackgroundedAtElapsedMs() {
        return backgroundedAtElapsedMs;
    }

    /**
     * Creates a brand-new encrypted vault and establishes the single authoritative unlocked
     * {@link VaultSession}. Fails with {@link VaultException.ErrorCode#VAULT_ALREADY_EXISTS}
     * without modifying disk if a vault already exists or a session is already active.
     */
    public VaultSession createAndUnlock(
            VaultDocument initialDocument,
            char[] masterPassword) throws VaultException {
        Objects.requireNonNull(initialDocument, "initialDocument");
        VaultSession created;
        VaultDocument doc;
        List<SessionListener> listenersToNotify;
        synchronized (this) {
            if ((activeSession != null && !activeSession.isLocked()) || store.exists()) {
                throw new VaultException(
                        VaultException.ErrorCode.VAULT_ALREADY_EXISTS,
                        "Local vault file already exists");
            }
            created = VaultSession.createAndUnlock(store, initialDocument, masterPassword);
            attachInternalListeners(created);
            activeSession = created;
            cancelPendingTimeoutLocked();
            backgroundedAtElapsedMs = -1L;
            activeTimeoutDurationMs = -1L;
            clearExternalFlowLocked();
            doc = created.getDocument();
            listenersToNotify = new ArrayList<>(listeners);
        }
        notifyDocumentUpdated(listenersToNotify, doc);
        return created;
    }

    /**
     * Unlocks the local vault and establishes (or reuses, after constant-time password
     * verification) the single authoritative {@link VaultSession}.
     */
    public VaultSession unlock(char[] masterPassword) throws VaultException {
        VaultSession session;
        VaultDocument doc = null;
        List<SessionListener> listenersToNotify = null;
        synchronized (this) {
            if (activeSession != null && !activeSession.isLocked()) {
                if (activeSession.hasMasterPassword()) {
                    if (!activeSession.matchesPassword(masterPassword)) {
                        throw new VaultException(
                                VaultException.ErrorCode.AUTHENTICATION_FAILED,
                                "Master password verification failed");
                    }
                } else {
                    activeSession.attachMasterPassword(masterPassword);
                }
                cancelPendingTimeoutLocked();
                backgroundedAtElapsedMs = -1L;
                activeTimeoutDurationMs = -1L;
                clearExternalFlowLocked();
                return activeSession;
            }
            session = VaultSession.unlock(store, masterPassword);
            attachInternalListeners(session);
            activeSession = session;
            cancelPendingTimeoutLocked();
            backgroundedAtElapsedMs = -1L;
            activeTimeoutDurationMs = -1L;
            clearExternalFlowLocked();
            doc = session.getDocument();
            listenersToNotify = new ArrayList<>(listeners);
        }
        notifyDocumentUpdated(listenersToNotify, doc);
        return session;
    }

    /**
     * Unlocks the local vault using a biometrically unwrapped 32-byte master key and establishes
     * the single authoritative {@link VaultSession}.
     */
    public VaultSession unlockWithMasterKey(byte[] masterKey) throws VaultException {
        VaultSession session;
        VaultDocument doc;
        List<SessionListener> listenersToNotify;
        synchronized (this) {
            if (activeSession != null && !activeSession.isLocked()) {
                cancelPendingTimeoutLocked();
                backgroundedAtElapsedMs = -1L;
                activeTimeoutDurationMs = -1L;
                clearExternalFlowLocked();
                return activeSession;
            }
            session = VaultSession.unlockWithMasterKey(store, masterKey);
            attachInternalListeners(session);
            activeSession = session;
            cancelPendingTimeoutLocked();
            backgroundedAtElapsedMs = -1L;
            activeTimeoutDurationMs = -1L;
            clearExternalFlowLocked();
            doc = session.getDocument();
            listenersToNotify = new ArrayList<>(listeners);
        }
        notifyDocumentUpdated(listenersToNotify, doc);
        return session;
    }

    public boolean hasMasterPassword() {
        VaultSession session = getActiveSession();
        return session != null && session.hasMasterPassword();
    }

    public byte[] copyMasterKey() throws VaultException {
        return requireUnlockedSession().copyMasterKey();
    }

    public char[] copyMasterPassword() throws VaultException {
        return requireUnlockedSession().copyMasterPassword();
    }

    /**
     * Synchronizes the active unlocked session with the encrypted vault file on disk after a
     * coordinator pull, merge, or rollback, broadcasting the updated document to all listeners.
     */
    public VaultDocument reloadFromStore() throws VaultException {
        return requireUnlockedSession().reloadFromStore();
    }

    public void attachMasterPassword(char[] masterPassword) throws VaultException {
        requireUnlockedSession().attachMasterPassword(masterPassword);
    }

    /**
     * Executes an atomic mutation on the authoritative {@link VaultSession}.
     */
    public VaultDocument mutate(VaultSession.DocumentMutator mutator) throws VaultException {
        return requireUnlockedSession().mutate(mutator);
    }

    public VaultDocument save(VaultDocument updated) throws VaultException {
        return requireUnlockedSession().save(updated);
    }

    public VaultDocument upsertEntry(VaultEntry entry) throws VaultException {
        return requireUnlockedSession().upsertEntry(entry);
    }

    public VaultDocument deleteEntry(String entryId, long deletedAtEpochMs) throws VaultException {
        return requireUnlockedSession().deleteEntry(entryId, deletedAtEpochMs);
    }

    public VaultDocument stageSecureNote(
            String title,
            String category,
            String decodedText,
            String sourceFormat) throws VaultException {
        return requireUnlockedSession().stageSecureNote(title, category, decodedText, sourceFormat);
    }

    public VaultDocument confirmExtractCredential(
            String sourceNoteId,
            Set<Integer> selectedLineIndices,
            VaultEntry confirmedCredential,
            SecureNoteLineEditor.PostExtractAction postAction) throws VaultException {
        return requireUnlockedSession().confirmExtractCredential(
                sourceNoteId, selectedLineIndices, confirmedCredential, postAction);
    }

    public VaultSyncEngine.SyncResult sync(VaultSyncTransport transport) throws VaultException {
        return requireUnlockedSession().sync(transport);
    }

    public VaultDocument importBackupBytes(byte[] backupBytes) throws VaultException {
        return requireUnlockedSession().importBackupBytes(backupBytes);
    }

    public VaultDocument importBackup(InputStream in) throws VaultException {
        return requireUnlockedSession().importBackup(in);
    }

    public VaultDocument importAndMergeBackupBytes(byte[] backupBytes) throws VaultException {
        return requireUnlockedSession().importAndMergeBackupBytes(backupBytes);
    }

    public VaultDocument importAndMergeBackup(InputStream in) throws VaultException {
        return requireUnlockedSession().importAndMergeBackup(in);
    }

    public byte[] exportBackupBytes() throws VaultException {
        return requireUnlockedSession().exportBackupBytes();
    }

    public void exportBackup(OutputStream out) throws VaultException {
        requireUnlockedSession().exportBackup(out);
    }

    public VaultDocument changeMasterPassword(char[] newPassword) throws VaultException {
        return requireUnlockedSession().changeMasterPassword(newPassword);
    }

    public VaultDocument changeMasterPassword(char[] currentPassword, char[] newPassword) throws VaultException {
        return requireUnlockedSession().changeMasterPassword(currentPassword, newPassword);
    }

    /**
     * Registers a subscriber for document updates and lock events. Activities MUST unregister
     * their listener in {@code onStop()} or {@code onDestroy()} to avoid leaks.
     */
    public synchronized void addListener(SessionListener listener) {
        Objects.requireNonNull(listener, "listener");
        if (!listeners.contains(listener)) {
            listeners.add(listener);
        }
    }

    /**
     * Unregisters a previously registered subscriber.
     */
    public synchronized void removeListener(SessionListener listener) {
        if (listener != null) {
            listeners.remove(listener);
        }
    }

    /**
     * Locks the active session with {@link LockReason#MANUAL}, zeroizing the master password
     * buffer and notifying all subscribers.
     */
    public void lock() {
        lock(LockReason.MANUAL);
    }

    /**
     * Locks the active session with the specified {@code reason}, zeroizing the master password
     * buffer and notifying all subscribers.
     */
    public void lock(LockReason reason) {
        LockReason effectiveReason = reason != null ? reason : LockReason.MANUAL;
        VaultSession sessionToLock;
        List<SessionListener> listenersToNotify = null;
        synchronized (this) {
            cancelPendingTimeoutLocked();
            backgroundedAtElapsedMs = -1L;
            activeTimeoutDurationMs = -1L;
            clearExternalFlowLocked();
            sessionToLock = activeSession;
            if (sessionToLock != null) {
                activeSession = null;
                listenersToNotify = new ArrayList<>(listeners);
            }
        }
        if (sessionToLock != null) {
            sessionToLock.lock();
            notifyVaultLocked(listenersToNotify, effectiveReason);
        }
    }

    /**
     * Records that a PocketKit activity entered the started (foreground) state.
     * Cancels any pending background lock timer and checks whether the background grace period
     * already expired (e.g. across device deep sleep).
     *
     * @return {@code true} if the session timed out and was locked.
     */
    public boolean onForegroundActivityStarted(Object activityToken) {
        if (activityToken != null) {
            synchronized (this) {
                startedActivities.add(activityToken);
                clearExternalFlowLocked();
                cancelPendingTimeoutLocked();
            }
        }
        return checkTimeoutOnForeground();
    }

    /**
     * Records that a PocketKit activity stopped. Switching between PocketKit activities or
     * undergoing a configuration change keeps the shared session intact; only when the last
     * foreground activity stops does the background grace period begin.
     *
     * @return {@code true} if the session was locked immediately (grace period is 0 and no
     *     matching external-flow lease is active).
     */
    public boolean onForegroundActivityStopped(Object activityToken, boolean changingConfigurations) {
        boolean transitionedToBackground = false;
        long leaseDurationMs = 0L;
        synchronized (this) {
            if (activityToken != null) {
                boolean wasPresent = startedActivities.remove(activityToken);
                if (!changingConfigurations && wasPresent && startedActivities.isEmpty()) {
                    transitionedToBackground = true;
                    Object leasedToken = externalFlowToken != null ? externalFlowToken.get() : null;
                    if (leasedToken == activityToken && externalFlowMaxDurationMs > 0L) {
                        leaseDurationMs = externalFlowMaxDurationMs;
                    }
                    clearExternalFlowLocked();
                }
            }
        }
        if (transitionedToBackground) {
            return onAppBackgroundedWithLease(leaseDurationMs);
        }
        return false;
    }

    /**
     * Safety fallback invoked when an Activity is destroyed without a prior matching stop.
     * Removes the destroyed token from {@code startedActivities} without triggering background lock.
     */
    void onForegroundActivityDestroyed(Object activityToken) {
        if (activityToken != null) {
            synchronized (this) {
                startedActivities.remove(activityToken);
            }
        }
    }

    /**
     * Handles the entire app entering the background.
     *
     * @return {@code true} if the session was locked immediately.
     */
    public boolean onAppBackgrounded() {
        synchronized (this) {
            clearExternalFlowLocked();
        }
        return onAppBackgroundedWithLease(0L);
    }

    private boolean onAppBackgroundedWithLease(long leaseDurationMs) {
        boolean shouldLockImmediately = false;
        synchronized (this) {
            if (activeSession == null || activeSession.isLocked()) {
                backgroundedAtElapsedMs = -1L;
                activeTimeoutDurationMs = -1L;
                cancelPendingTimeoutLocked();
                return false;
            }
            long effectiveTimeoutMs = leaseDurationMs > 0L
                    ? Math.max(gracePeriodMs, leaseDurationMs)
                    : gracePeriodMs;
            if (effectiveTimeoutMs <= 0L) {
                shouldLockImmediately = true;
            } else {
                backgroundedAtElapsedMs = clock.elapsedRealtimeMs();
                activeTimeoutDurationMs = effectiveTimeoutMs;
                cancelPendingTimeoutLocked();
                final long armedAt = backgroundedAtElapsedMs;
                pendingTimeoutTask = delayScheduler.schedule(() -> {
                    boolean stillDue;
                    synchronized (VaultSessionManager.this) {
                        stillDue = activeSession != null
                                && !activeSession.isLocked()
                                && backgroundedAtElapsedMs == armedAt;
                        if (stillDue) {
                            pendingTimeoutTask = null;
                        }
                    }
                    if (stillDue) {
                        lock(LockReason.BACKGROUND_TIMEOUT);
                    }
                }, effectiveTimeoutMs);
            }
        }
        if (shouldLockImmediately) {
            lock(LockReason.BACKGROUND_IMMEDIATE);
            return true;
        }
        return false;
    }

    /**
     * Verifies whether the background grace period expired while the app was backgrounded
     * (including across device deep sleep).
     *
     * @return {@code true} if the session timed out and was locked.
     */
    public boolean checkTimeoutOnForeground() {
        boolean timedOut = false;
        synchronized (this) {
            cancelPendingTimeoutLocked();
            if (activeSession == null || activeSession.isLocked()) {
                backgroundedAtElapsedMs = -1L;
                activeTimeoutDurationMs = -1L;
                return false;
            }
            if (backgroundedAtElapsedMs < 0L) {
                activeTimeoutDurationMs = -1L;
                return false;
            }
            long effectiveTimeoutMs = activeTimeoutDurationMs >= 0L
                    ? activeTimeoutDurationMs
                    : gracePeriodMs;
            long elapsed = clock.elapsedRealtimeMs() - backgroundedAtElapsedMs;
            if (elapsed < 0L || elapsed >= effectiveTimeoutMs) {
                timedOut = true;
            } else {
                backgroundedAtElapsedMs = -1L;
                activeTimeoutDurationMs = -1L;
            }
        }
        if (timedOut) {
            lock(LockReason.BACKGROUND_TIMEOUT);
            return true;
        }
        return false;
    }

    private void attachInternalListeners(VaultSession session) {
        session.addDocumentListener(doc -> {
            List<SessionListener> listenersToNotify;
            synchronized (VaultSessionManager.this) {
                if (activeSession != session) {
                    return;
                }
                listenersToNotify = new ArrayList<>(listeners);
            }
            notifyDocumentUpdated(listenersToNotify, doc);
        });
        session.addLockListener(() -> {
            List<SessionListener> listenersToNotify = null;
            synchronized (VaultSessionManager.this) {
                if (activeSession == session) {
                    activeSession = null;
                    cancelPendingTimeoutLocked();
                    backgroundedAtElapsedMs = -1L;
                    activeTimeoutDurationMs = -1L;
                    clearExternalFlowLocked();
                    listenersToNotify = new ArrayList<>(listeners);
                }
            }
            if (listenersToNotify != null) {
                notifyVaultLocked(listenersToNotify, LockReason.SESSION_CLOSED);
            }
        });
    }

    private void cancelPendingTimeoutLocked() {
        if (pendingTimeoutTask != null) {
            pendingTimeoutTask.cancel();
            pendingTimeoutTask = null;
        }
    }

    private void clearExternalFlowLocked() {
        externalFlowToken = null;
        externalFlowMaxDurationMs = 0L;
    }

    private static void notifyDocumentUpdated(List<SessionListener> listenersToNotify, VaultDocument doc) {
        if (listenersToNotify == null || listenersToNotify.isEmpty() || doc == null) {
            return;
        }
        for (SessionListener listener : listenersToNotify) {
            try {
                listener.onDocumentUpdated(doc);
            } catch (RuntimeException ignored) {
                // Never allow a faulty listener to disrupt vault operations or other subscribers.
            }
        }
    }

    private static void notifyVaultLocked(List<SessionListener> listenersToNotify, LockReason reason) {
        if (listenersToNotify == null || listenersToNotify.isEmpty()) {
            return;
        }
        for (SessionListener listener : listenersToNotify) {
            try {
                listener.onVaultLocked(reason);
            } catch (RuntimeException ignored) {
                // Never allow a faulty listener to prevent secret zeroization in other subscribers.
            }
        }
    }

    private static List<VaultSessionManager> snapshotCanonicalManagers() {
        synchronized (CANONICAL_MANAGERS) {
            return new ArrayList<>(CANONICAL_MANAGERS.values());
        }
    }

    private static final class AppLifecycleCallbacks implements Application.ActivityLifecycleCallbacks {
        @Override
        public void onActivityCreated(Activity activity, Bundle savedInstanceState) {
            // No-op.
        }

        @Override
        public void onActivityStarted(Activity activity) {
            for (VaultSessionManager manager : snapshotCanonicalManagers()) {
                manager.onForegroundActivityStarted(activity);
            }
        }

        @Override
        public void onActivityResumed(Activity activity) {
            // No-op.
        }

        @Override
        public void onActivityPaused(Activity activity) {
            // No-op.
        }

        @Override
        public void onActivityStopped(Activity activity) {
            boolean changingConfig = activity != null && activity.isChangingConfigurations();
            for (VaultSessionManager manager : snapshotCanonicalManagers()) {
                manager.onForegroundActivityStopped(activity, changingConfig);
            }
        }

        @Override
        public void onActivitySaveInstanceState(Activity activity, Bundle outState) {
            // No-op.
        }

        @Override
        public void onActivityDestroyed(Activity activity) {
            for (VaultSessionManager manager : snapshotCanonicalManagers()) {
                manager.onForegroundActivityDestroyed(activity);
            }
        }
    }

    private static final class MainThreadDelayScheduler implements DelayScheduler {
        private volatile Handler handler;

        @Override
        public Cancellable schedule(Runnable task, long delayMs) {
            Handler h = ensureHandler();
            h.postDelayed(task, Math.max(0L, delayMs));
            return () -> h.removeCallbacks(task);
        }

        private Handler ensureHandler() {
            Handler current = handler;
            if (current == null) {
                synchronized (this) {
                    current = handler;
                    if (current == null) {
                        current = new Handler(Looper.getMainLooper());
                        handler = current;
                    }
                }
            }
            return current;
        }
    }
}
