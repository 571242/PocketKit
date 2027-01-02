package cn.xianhua.pocketkit.vault;

import cn.xianhua.pocketkit.llm.LlmProfile;
import cn.xianhua.pocketkit.llm.VaultLlmProfileStore;
import cn.xianhua.pocketkit.totp.TotpAccount;
import cn.xianhua.pocketkit.totp.TotpGenerator;
import cn.xianhua.pocketkit.totp.TotpSessionState;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Host JVM tests for {@link VaultSessionManager}, canonical {@link VaultStore} locking,
 * duplicate creation guards, serialized multi-caller mutations, listener broadcasts,
 * app-level grace-period tracking, and complete secret zeroization on lock.
 */
public class VaultSessionManagerTest {

    @Rule
    public final TemporaryFolder tempFolder = new TemporaryFolder();

    private static final class FakeScheduler implements VaultSessionManager.DelayScheduler {
        private Runnable pendingTask;
        private long lastDelayMs = -1L;
        private boolean cancelled;

        @Override
        public VaultSessionManager.Cancellable schedule(Runnable task, long delayMs) {
            this.pendingTask = task;
            this.lastDelayMs = delayMs;
            this.cancelled = false;
            return () -> {
                if (this.pendingTask == task) {
                    this.pendingTask = null;
                    this.cancelled = true;
                }
            };
        }

        boolean hasPendingTask() {
            return pendingTask != null;
        }

        long getLastDelayMs() {
            return lastDelayMs;
        }

        void fire() {
            Runnable task = pendingTask;
            pendingTask = null;
            if (task != null) {
                task.run();
            }
        }
    }

    private VaultStore newFastStore(File dir) {
        return new VaultStore(
                VaultFileBackend.jvmAtomic(new File(dir, VaultStore.DEFAULT_FILE_NAME)),
                true,
                Pkv1Header.MIN_MEMORY_KIB,
                Pkv1Header.MIN_ITERATIONS,
                Pkv1Header.MIN_PARALLELISM);
    }

    @Test
    public void canonicalStoreAndManagerShareSingleInstancePerCanonicalPath() throws Exception {
        File dir = tempFolder.newFolder("canonical-vault");
        File aliasDir = new File(dir, "." + File.separator);

        VaultStore store1 = VaultStore.forDirectory(dir);
        VaultStore store2 = VaultStore.forDirectory(aliasDir);
        assertSame("VaultStore.forDirectory must return canonical instance per path", store1, store2);

        VaultSessionManager mgr1 = VaultSessionManager.forDirectory(dir);
        VaultSessionManager mgr2 = VaultSessionManager.forDirectory(aliasDir);
        assertSame("VaultSessionManager.forDirectory must return canonical instance per path", mgr1, mgr2);
        assertSame("VaultSessionManager must own the canonical VaultStore", store1, mgr1.getStore());
    }

    @Test
    public void vaultStoreCreateRejectsOverwriteWithoutModifyingDisk() throws Exception {
        File dir = tempFolder.newFolder("create-guard");
        VaultStore store = newFastStore(dir);
        char[] pw1 = "FirstPassword!2026".toCharArray();
        char[] pw2 = "SecondPassword!2026".toCharArray();

        VaultEntry original = VaultEntry.newSecureNote("Original Note").id("orig-1").notes("Keep me").build();
        VaultDocument created = store.create(VaultDocument.of(Collections.singletonList(original)), pw1);
        byte[] bytesBefore = Files.readAllBytes(store.getVaultFile().toPath());

        // Second create on same store must fail with VAULT_ALREADY_EXISTS and leave disk untouched.
        try {
            store.create(VaultDocument.createEmpty(), pw2);
            fail("VaultStore.create must fail when vault already exists");
        } catch (VaultException ex) {
            assertEquals(VaultException.ErrorCode.VAULT_ALREADY_EXISTS, ex.getErrorCode());
        }

        // Second create on a separate VaultStore targeting the same file must also fail.
        VaultStore secondHandle = newFastStore(dir);
        try {
            secondHandle.create(VaultDocument.createEmpty(), pw2);
            fail("VaultStore.create on another handle must also fail when vault already exists");
        } catch (VaultException ex) {
            assertEquals(VaultException.ErrorCode.VAULT_ALREADY_EXISTS, ex.getErrorCode());
        }

        assertArrayEquals("Disk bytes must remain byte-for-byte unchanged after rejected create",
                bytesBefore, Files.readAllBytes(store.getVaultFile().toPath()));
        assertEquals(created, store.unlock(pw1));

        VaultKeyDerivation.wipe(pw1);
        VaultKeyDerivation.wipe(pw2);
    }

    @Test
    public void concurrentVaultCreationRaceAllowsExactlyOneWinner() throws Exception {
        File dir = tempFolder.newFolder("create-race");
        VaultStore store = newFastStore(dir);
        FakeScheduler scheduler = new FakeScheduler();
        AtomicLong clockMs = new AtomicLong(1_000L);
        VaultSessionManager manager = VaultSessionManager.createForTesting(store, scheduler, clockMs::get);

        int callers = 4;
        ExecutorService pool = Executors.newFixedThreadPool(callers);
        CountDownLatch ready = new CountDownLatch(callers);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger successes = new AtomicInteger(0);
        AtomicInteger alreadyExistsFailures = new AtomicInteger(0);

        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < callers; i++) {
            final int idx = i;
            futures.add(pool.submit(() -> {
                char[] pw = ("RacePassword-" + idx).toCharArray();
                VaultEntry entry = VaultEntry.newSecureNote("Winner-" + idx).id("note-" + idx).build();
                ready.countDown();
                try {
                    start.await(5, TimeUnit.SECONDS);
                    manager.createAndUnlock(VaultDocument.of(Collections.singletonList(entry)), pw);
                    successes.incrementAndGet();
                } catch (VaultException ex) {
                    if (ex.getErrorCode() == VaultException.ErrorCode.VAULT_ALREADY_EXISTS) {
                        alreadyExistsFailures.incrementAndGet();
                    } else {
                        throw new RuntimeException(ex);
                    }
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                } finally {
                    VaultKeyDerivation.wipe(pw);
                }
            }));
        }

        assertTrue(ready.await(5, TimeUnit.SECONDS));
        start.countDown();
        for (Future<?> f : futures) {
            f.get(15, TimeUnit.SECONDS);
        }
        pool.shutdownNow();

        assertEquals("Exactly one creator must succeed", 1, successes.get());
        assertEquals("All other concurrent creators must fail with VAULT_ALREADY_EXISTS",
                callers - 1, alreadyExistsFailures.get());
        assertTrue(manager.isUnlocked());
        assertEquals(1, manager.getDocument().getActiveEntries().size());
        manager.lock();
    }

    @Test
    public void serializedMultiCallerMutationsPreserveAllTotpAndLlmEntriesAndNotifyListeners() throws Exception {
        File dir = tempFolder.newFolder("multi-caller-mutations");
        VaultStore store = newFastStore(dir);
        FakeScheduler scheduler = new FakeScheduler();
        AtomicLong clockMs = new AtomicLong(10_000L);
        VaultSessionManager manager = VaultSessionManager.createForTesting(store, scheduler, clockMs::get);

        char[] password = "SharedSessionPassword!2026".toCharArray();
        VaultSession session = manager.createAndUnlock(VaultDocument.createEmpty(), password);
        VaultKeyDerivation.wipe(password);

        // Attach LLM profile store and a TOTP-style listener to the same VaultSessionManager.
        VaultLlmProfileStore llmStore = VaultLlmProfileStore.open(manager);
        List<VaultDocument> totpObservedDocs = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger totpLockCount = new AtomicInteger(0);
        VaultSessionManager.SessionListener totpListener = new VaultSessionManager.SessionListener() {
            @Override
            public void onDocumentUpdated(VaultDocument document) {
                totpObservedDocs.add(document);
            }

            @Override
            public void onVaultLocked(VaultSessionManager.LockReason reason) {
                totpLockCount.incrementAndGet();
            }
        };
        manager.addListener(totpListener);

        // Concurrently mutate from TOTP caller and LLM caller against the same VaultSessionManager.
        int perCallerWrites = 4;
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);

        Future<?> totpWriter = pool.submit(() -> {
            try {
                start.await(5, TimeUnit.SECONDS);
                for (int i = 0; i < perCallerWrites; i++) {
                    VaultEntry totpEntry = TotpAccount.toVaultEntry(
                            "totp-" + i,
                            "Service-" + i,
                            "user" + i + "@example.com",
                            "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ",
                            6,
                            30,
                            TotpGenerator.Algorithm.SHA1);
                    manager.upsertEntry(totpEntry);
                }
            } catch (Exception ex) {
                throw new RuntimeException(ex);
            }
        });

        Future<?> llmWriter = pool.submit(() -> {
            try {
                start.await(5, TimeUnit.SECONDS);
                for (int i = 0; i < perCallerWrites; i++) {
                    LlmProfile profile = LlmProfile.builder("Model-" + i)
                            .id("llm-" + i)
                            .provider("openai")
                            .baseUrl("https://api.openai.com/v1")
                            .model("gpt-4.1")
                            .apiKey("sk-concurrent-secret-" + i)
                            .build();
                    llmStore.saveProfile(profile);
                }
            } catch (Exception ex) {
                throw new RuntimeException(ex);
            }
        });

        start.countDown();
        totpWriter.get(30, TimeUnit.SECONDS);
        llmWriter.get(30, TimeUnit.SECONDS);
        pool.shutdownNow();

        // Single authoritative document must contain all 4 TOTP entries AND all 4 LLM profiles.
        VaultDocument liveDoc = manager.getDocument();
        assertSame(session, manager.getActiveSession());
        assertEquals(perCallerWrites * 2, liveDoc.getActiveEntries().size());
        assertEquals(perCallerWrites, llmStore.listProfiles().size());
        assertEquals(perCallerWrites * 2, totpObservedDocs.size());

        // Persisted vault on disk must match the in-memory authoritative document.
        char[] verifyPw = "SharedSessionPassword!2026".toCharArray();
        VaultDocument diskDoc = store.unlock(verifyPw);
        VaultKeyDerivation.wipe(verifyPw);
        assertEquals(liveDoc.getEntries(), diskDoc.getEntries());

        // Detaching LLM store view does NOT lock the shared session.
        llmStore.close();
        assertTrue("Closing manager-backed VaultLlmProfileStore view must not lock shared manager",
                manager.isUnlocked());
        assertEquals(0, totpLockCount.get());

        // Unregistering TOTP listener stops further notifications.
        manager.removeListener(totpListener);
        manager.lock();
        assertEquals("Removed listener must not be notified after removal", 0, totpLockCount.get());
    }

    @Test
    public void backupImportAndMergeThroughManagerUpdatesAuthoritativeDocumentAndNotifies() throws Exception {
        File dirA = tempFolder.newFolder("mgr-backup-a");
        File dirB = tempFolder.newFolder("mgr-backup-b");
        VaultStore storeA = newFastStore(dirA);
        VaultStore storeB = newFastStore(dirB);
        char[] password = "BackupMergeMaster!2026".toCharArray();

        // Create remote backup on storeB with an LLM profile.
        LlmProfile remoteProfile = LlmProfile.builder("Remote LLM")
                .id("llm-remote")
                .provider("anthropic")
                .baseUrl("https://api.anthropic.com/v1")
                .model("claude-sonnet-4-20250514")
                .apiKey("sk-ant-remote-secret-999")
                .build();
        try (VaultLlmProfileStore remoteLlm = VaultLlmProfileStore.createAndUnlock(storeB, password)) {
            remoteLlm.saveProfile(remoteProfile);
        }
        byte[] backupBytes = storeB.exportBackupBytes(password);

        // Open manager on storeA with a local TOTP entry.
        VaultSessionManager managerA = VaultSessionManager.createForTesting(
                storeA, new FakeScheduler(), () -> 1_000L);
        VaultEntry localTotp = TotpAccount.toVaultEntry(
                "totp-local", "GitHub", "alice@example.com",
                "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ", 6, 30, TotpGenerator.Algorithm.SHA1);
        managerA.createAndUnlock(VaultDocument.of(Collections.singletonList(localTotp)), password);
        VaultKeyDerivation.wipe(password);

        VaultLlmProfileStore localLlm = VaultLlmProfileStore.open(managerA);
        assertEquals(0, localLlm.listProfiles().size());

        AtomicReference<VaultDocument> notifiedDoc = new AtomicReference<>();
        managerA.addListener(new VaultSessionManager.SessionListener() {
            @Override
            public void onDocumentUpdated(VaultDocument document) {
                notifiedDoc.set(document);
            }

            @Override
            public void onVaultLocked(VaultSessionManager.LockReason reason) {
                // no-op
            }
        });

        VaultDocument merged = managerA.importAndMergeBackupBytes(backupBytes);
        assertEquals(2, merged.getActiveEntries().size());
        assertSame(merged, notifiedDoc.get());
        assertEquals(1, localLlm.listProfiles().size());
        assertEquals("sk-ant-remote-secret-999", localLlm.findProfileById("llm-remote").getApiKey());

        managerA.lock();
    }

    @Test
    public void activitySwitchingKeepsSessionUnlockedWhileAppBackgroundTimeoutZeroizesAllSecrets() throws Exception {
        File dir = tempFolder.newFolder("grace-period");
        VaultStore store = newFastStore(dir);
        FakeScheduler scheduler = new FakeScheduler();
        AtomicLong clockMs = new AtomicLong(1_000L);
        VaultSessionManager manager = VaultSessionManager.createForTesting(store, scheduler, clockMs::get);
        manager.setGracePeriodMs(VaultSessionManager.GRACE_30_SECONDS_MS);

        char[] pw = "GracePeriodMaster!2026".toCharArray();
        VaultSession session = manager.createAndUnlock(VaultDocument.createEmpty(), pw);
        VaultKeyDerivation.wipe(pw);

        char[] heldPasswordBuf = session.internalPasswordBufferForTest();
        assertNotNull(heldPasswordBuf);

        // Save both a TOTP account and an LLM profile.
        VaultEntry totpEntry = TotpAccount.toVaultEntry(
                "totp-1", "GitHub", "alice@example.com",
                "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ", 6, 30, TotpGenerator.Algorithm.SHA1);
        manager.upsertEntry(totpEntry);

        VaultLlmProfileStore llmStore = VaultLlmProfileStore.open(manager);
        LlmProfile savedProfile = llmStore.saveProfile(LlmProfile.builder("Prod")
                .id("llm-prod")
                .provider("openai")
                .baseUrl("https://api.openai.com/v1")
                .model("gpt-4.1")
                .apiKey("sk-prod-grace-secret-12345")
                .build());

        List<TotpAccount> cachedTotpAccounts = new ArrayList<>();
        TotpAccount cachedTotp = TotpAccount.fromVaultEntry(totpEntry);
        cachedTotpAccounts.add(cachedTotp);

        AtomicReference<VaultSessionManager.LockReason> lockReasonRef = new AtomicReference<>();
        manager.addListener(new VaultSessionManager.SessionListener() {
            @Override
            public void onDocumentUpdated(VaultDocument document) {
                // no-op
            }

            @Override
            public void onVaultLocked(VaultSessionManager.LockReason reason) {
                lockReasonRef.set(reason);
                TotpSessionState.wipeAccounts(cachedTotpAccounts);
                cachedTotpAccounts.clear();
            }
        });

        // Simulate Activity A -> Activity B navigation within PocketKit:
        // A starts, B starts, A stops -> still 1 foreground activity, must NOT background or lock.
        Object activityA = new Object();
        Object activityB = new Object();
        assertFalse(manager.onForegroundActivityStarted(activityA));
        assertFalse(manager.onForegroundActivityStarted(activityB));
        assertFalse(manager.onForegroundActivityStopped(activityA, false));
        assertTrue("Switching between PocketKit activities must keep session unlocked", manager.isUnlocked());
        assertFalse("Timer must not be armed while another PocketKit activity is started", scheduler.hasPendingTask());

        // Configuration change on Activity B must also NOT background or lock, and Android
        // recreates the Activity as a distinct instance (activityB2).
        assertFalse(manager.onForegroundActivityStopped(activityB, true));
        assertTrue(manager.isUnlocked());
        assertFalse(scheduler.hasPendingTask());

        Object activityB2 = new Object();
        assertFalse(manager.onForegroundActivityStarted(activityB2));
        assertTrue(manager.isUnlocked());
        assertFalse(scheduler.hasPendingTask());

        // Now user leaves the app (recreated Activity B2 stops without config change).
        clockMs.set(10_000L);
        assertFalse(manager.onForegroundActivityStopped(activityB2, false));
        assertTrue("Session remains unlocked during 30s grace window", manager.isUnlocked());
        assertTrue("Background timeout task must be scheduled", scheduler.hasPendingTask());
        assertEquals(VaultSessionManager.GRACE_30_SECONDS_MS, scheduler.getLastDelayMs());

        // User returns before timeout (t=39_999ms < 40_000ms): stays unlocked and cancels timer.
        clockMs.set(39_999L);
        assertFalse(manager.onForegroundActivityStarted(activityB2));
        assertTrue(manager.isUnlocked());
        assertFalse(scheduler.hasPendingTask());

        // User leaves app again at t=50_000ms and timer fires at t=80_000ms -> locks and zeroizes!
        clockMs.set(50_000L);
        assertFalse(manager.onForegroundActivityStopped(activityB2, false));
        assertTrue(scheduler.hasPendingTask());

        clockMs.set(80_000L);
        scheduler.fire();

        assertFalse("Session must be locked after background timeout", manager.isUnlocked());
        assertNull(manager.getActiveSession());
        assertTrue(session.isLocked());
        assertTrue(llmStore.isLocked());
        assertEquals(VaultSessionManager.LockReason.BACKGROUND_TIMEOUT, lockReasonRef.get());

        // Verify complete zeroization of master password, LLM API key, and TOTP secret buffers.
        assertArrayEquals("Master password buffer must be zeroized on timeout",
                new char[heldPasswordBuf.length], heldPasswordBuf);
        assertTrue("LLM profile must be wiped on timeout", savedProfile.isWiped());
        assertEquals("", savedProfile.getApiKey());
        assertArrayEquals(new char[0], savedProfile.copyApiKeyChars());
        assertTrue("TOTP account must be wiped on timeout", cachedTotp.isWiped());
        try {
            cachedTotp.generateCode(59L);
            fail("Wiped TotpAccount must refuse code generation");
        } catch (IllegalStateException expected) {
            // expected
        }
    }

    @Test
    public void immediateGracePeriodLocksImmediatelyOnAppBackground() throws Exception {
        File dir = tempFolder.newFolder("grace-immediate");
        VaultStore store = newFastStore(dir);
        FakeScheduler scheduler = new FakeScheduler();
        AtomicLong clockMs = new AtomicLong(1_000L);
        VaultSessionManager manager = VaultSessionManager.createForTesting(store, scheduler, clockMs::get);
        manager.setGracePeriodMs(VaultSessionManager.GRACE_IMMEDIATE_MS);

        char[] pw = "ImmediateLock!2026".toCharArray();
        VaultSession session = manager.createAndUnlock(VaultDocument.createEmpty(), pw);
        VaultKeyDerivation.wipe(pw);
        char[] heldBuf = session.internalPasswordBufferForTest();

        AtomicReference<VaultSessionManager.LockReason> reasonRef = new AtomicReference<>();
        manager.addListener(new VaultSessionManager.SessionListener() {
            @Override
            public void onDocumentUpdated(VaultDocument document) {
                // no-op
            }

            @Override
            public void onVaultLocked(VaultSessionManager.LockReason reason) {
                reasonRef.set(reason);
            }
        });

        Object activity = new Object();
        manager.onForegroundActivityStarted(activity);
        assertTrue(manager.onForegroundActivityStopped(activity, false));
        assertFalse(manager.isUnlocked());
        assertEquals(VaultSessionManager.LockReason.BACKGROUND_IMMEDIATE, reasonRef.get());
        assertArrayEquals(new char[heldBuf.length], heldBuf);
    }

    @Test
    public void configurationChangeWithRecreatedActivityTokenTriggersGracePeriodAutoLock() throws Exception {
        File dir = tempFolder.newFolder("config-change-grace");
        VaultStore store = newFastStore(dir);
        FakeScheduler scheduler = new FakeScheduler();
        AtomicLong clockMs = new AtomicLong(5_000L);
        VaultSessionManager manager = VaultSessionManager.createForTesting(store, scheduler, clockMs::get);
        manager.setGracePeriodMs(VaultSessionManager.GRACE_15_SECONDS_MS);

        char[] pw = "RotateGrace!2026".toCharArray();
        VaultSession session = manager.createAndUnlock(VaultDocument.createEmpty(), pw);
        VaultKeyDerivation.wipe(pw);

        AtomicReference<VaultSessionManager.LockReason> reasonRef = new AtomicReference<>();
        manager.addListener(new VaultSessionManager.SessionListener() {
            @Override
            public void onDocumentUpdated(VaultDocument document) {
                // no-op
            }

            @Override
            public void onVaultLocked(VaultSessionManager.LockReason reason) {
                reasonRef.set(reason);
            }
        });

        Object activityB = new Object();
        assertFalse(manager.onForegroundActivityStarted(activityB));

        // Rotate / dark-mode toggle: activityB stops with changingConfigurations=true,
        // Android creates a distinct activityB2 instance.
        assertFalse(manager.onForegroundActivityStopped(activityB, true));
        assertTrue("Vault must remain unlocked across configuration change", manager.isUnlocked());
        assertFalse("Grace timer must not arm during configuration change", scheduler.hasPendingTask());

        Object activityB2 = new Object();
        assertFalse(manager.onForegroundActivityStarted(activityB2));

        // User backgrounds the app: activityB2 stops with changingConfigurations=false.
        // Stale activityB token must NOT block background detection.
        clockMs.set(10_000L);
        assertFalse(manager.onForegroundActivityStopped(activityB2, false));
        assertTrue("Background timeout task must be scheduled after rotated activity stops",
                scheduler.hasPendingTask());
        assertEquals(VaultSessionManager.GRACE_15_SECONDS_MS, scheduler.getLastDelayMs());

        clockMs.set(25_000L);
        scheduler.fire();
        assertFalse("Vault must lock after grace period expires", manager.isUnlocked());
        assertTrue(session.isLocked());
        assertEquals(VaultSessionManager.LockReason.BACKGROUND_TIMEOUT, reasonRef.get());
    }

    @Test
    public void configurationChangeWithRecreatedActivityTokenTriggersImmediateLock() throws Exception {
        File dir = tempFolder.newFolder("config-change-immediate");
        VaultStore store = newFastStore(dir);
        FakeScheduler scheduler = new FakeScheduler();
        AtomicLong clockMs = new AtomicLong(1_000L);
        VaultSessionManager manager = VaultSessionManager.createForTesting(store, scheduler, clockMs::get);
        manager.setGracePeriodMs(VaultSessionManager.GRACE_IMMEDIATE_MS);

        char[] pw = "RotateImmediate!2026".toCharArray();
        VaultSession session = manager.createAndUnlock(VaultDocument.createEmpty(), pw);
        VaultKeyDerivation.wipe(pw);
        char[] heldBuf = session.internalPasswordBufferForTest();

        AtomicReference<VaultSessionManager.LockReason> reasonRef = new AtomicReference<>();
        manager.addListener(new VaultSessionManager.SessionListener() {
            @Override
            public void onDocumentUpdated(VaultDocument document) {
                // no-op
            }

            @Override
            public void onVaultLocked(VaultSessionManager.LockReason reason) {
                reasonRef.set(reason);
            }
        });

        Object activityB = new Object();
        assertFalse(manager.onForegroundActivityStarted(activityB));

        // Configuration change: stays unlocked and does not lock immediately.
        assertFalse(manager.onForegroundActivityStopped(activityB, true));
        assertTrue("Vault must remain unlocked during configuration change", manager.isUnlocked());
        assertNull(reasonRef.get());

        // Recreated activity starts and later stops when user presses Home.
        Object activityB2 = new Object();
        assertFalse(manager.onForegroundActivityStarted(activityB2));
        assertTrue("Immediate lock must trigger when recreated activity backgrounds",
                manager.onForegroundActivityStopped(activityB2, false));
        assertFalse(manager.isUnlocked());
        assertEquals(VaultSessionManager.LockReason.BACKGROUND_IMMEDIATE, reasonRef.get());
        assertArrayEquals(new char[heldBuf.length], heldBuf);
    }

    @Test
    public void onForegroundActivityDestroyedRemovesStaleTokenWithoutTriggeringBackgroundLock() throws Exception {
        File dir = tempFolder.newFolder("destroy-fallback");
        VaultStore store = newFastStore(dir);
        FakeScheduler scheduler = new FakeScheduler();
        AtomicLong clockMs = new AtomicLong(1_000L);
        VaultSessionManager manager = VaultSessionManager.createForTesting(store, scheduler, clockMs::get);
        manager.setGracePeriodMs(VaultSessionManager.GRACE_IMMEDIATE_MS);

        char[] pw = "DestroyFallback!2026".toCharArray();
        manager.createAndUnlock(VaultDocument.createEmpty(), pw);
        VaultKeyDerivation.wipe(pw);

        Object staleActivity = new Object();
        Object activeActivity = new Object();
        manager.onForegroundActivityStarted(staleActivity);
        manager.onForegroundActivityDestroyed(staleActivity);

        assertTrue("Destroying an activity token must not trigger background lock", manager.isUnlocked());
        assertFalse(scheduler.hasPendingTask());

        manager.onForegroundActivityStarted(activeActivity);
        assertTrue("Stopping the remaining active activity must now trigger immediate background lock",
                manager.onForegroundActivityStopped(activeActivity, false));
        assertFalse(manager.isUnlocked());
    }

    @Test
    public void externalFlowLeasePreventsImmediateLockAndAllowsOnActivityResultBeforeOnStart() throws Exception {
        File dir = tempFolder.newFolder("external-flow-active");
        VaultStore store = newFastStore(dir);
        FakeScheduler scheduler = new FakeScheduler();
        AtomicLong clockMs = new AtomicLong(5_000L);
        VaultSessionManager manager = VaultSessionManager.createForTesting(store, scheduler, clockMs::get);
        manager.setGracePeriodMs(VaultSessionManager.GRACE_IMMEDIATE_MS);

        char[] pw = "ExternalFlow!2026".toCharArray();
        manager.createAndUnlock(VaultDocument.createEmpty(), pw);
        VaultKeyDerivation.wipe(pw);

        Object totpActivity = new Object();
        manager.onForegroundActivityStarted(totpActivity);

        // Arm lease before launching ACTION_OPEN_DOCUMENT.
        manager.beginExternalFlow(totpActivity, VaultSessionManager.EXTERNAL_FLOW_MAX_DURATION_MS);
        assertFalse("External-flow lease must prevent immediate lock on stop",
                manager.onForegroundActivityStopped(totpActivity, false));
        assertTrue("Session must remain unlocked while picker is open within safety cap",
                manager.isUnlocked());
        assertTrue("Bounded safety timeout must be scheduled", scheduler.hasPendingTask());
        assertEquals(VaultSessionManager.EXTERNAL_FLOW_MAX_DURATION_MS, scheduler.getLastDelayMs());

        // Simulate Android delivering onActivityResult before onStart at t=15_000ms (< 60_000ms).
        clockMs.set(15_000L);
        manager.endExternalFlow(totpActivity);
        assertFalse("Returning within bounded cap must not time out", manager.checkTimeoutOnForeground());
        assertTrue(manager.isUnlocked());
        assertFalse(scheduler.hasPendingTask());

        // Subsequent onStart keeps session unlocked.
        assertFalse(manager.onForegroundActivityStarted(totpActivity));
        assertTrue(manager.isUnlocked());
        manager.lock();
    }

    @Test
    public void externalFlowLeaseExpiresAndZeroizesAtBoundedCapWhenAbandoned() throws Exception {
        File dir = tempFolder.newFolder("external-flow-abandoned");
        VaultStore store = newFastStore(dir);
        FakeScheduler scheduler = new FakeScheduler();
        AtomicLong clockMs = new AtomicLong(10_000L);
        VaultSessionManager manager = VaultSessionManager.createForTesting(store, scheduler, clockMs::get);
        manager.setGracePeriodMs(VaultSessionManager.GRACE_IMMEDIATE_MS);

        char[] pw = "AbandonedFlow!2026".toCharArray();
        VaultSession session = manager.createAndUnlock(VaultDocument.createEmpty(), pw);
        VaultKeyDerivation.wipe(pw);
        char[] heldBuf = session.internalPasswordBufferForTest();

        AtomicReference<VaultSessionManager.LockReason> reasonRef = new AtomicReference<>();
        manager.addListener(new VaultSessionManager.SessionListener() {
            @Override
            public void onDocumentUpdated(VaultDocument document) {
                // no-op
            }

            @Override
            public void onVaultLocked(VaultSessionManager.LockReason reason) {
                reasonRef.set(reason);
            }
        });

        Object activity = new Object();
        manager.onForegroundActivityStarted(activity);

        // Requesting a duration above the hard upper bound must be clamped to EXTERNAL_FLOW_MAX_DURATION_MS.
        manager.beginExternalFlow(activity, 999_999L);
        assertFalse(manager.onForegroundActivityStopped(activity, false));
        assertTrue(manager.isUnlocked());
        assertTrue(scheduler.hasPendingTask());
        assertEquals(VaultSessionManager.EXTERNAL_FLOW_MAX_DURATION_MS, scheduler.getLastDelayMs());

        // User abandons the picker and the bounded safety timer fires.
        clockMs.set(10_000L + VaultSessionManager.EXTERNAL_FLOW_MAX_DURATION_MS);
        scheduler.fire();

        assertFalse("Abandoned external flow must lock at bounded cap", manager.isUnlocked());
        assertTrue(session.isLocked());
        assertEquals(VaultSessionManager.LockReason.BACKGROUND_TIMEOUT, reasonRef.get());
        assertArrayEquals("Master password buffer must be zeroized on lease expiry",
                new char[heldBuf.length], heldBuf);
    }

    @Test
    public void externalFlowLeaseIsSingleUseAndClearedOnForegroundReturn() throws Exception {
        File dir = tempFolder.newFolder("external-flow-single-use");
        VaultStore store = newFastStore(dir);
        FakeScheduler scheduler = new FakeScheduler();
        AtomicLong clockMs = new AtomicLong(2_000L);
        VaultSessionManager manager = VaultSessionManager.createForTesting(store, scheduler, clockMs::get);
        manager.setGracePeriodMs(VaultSessionManager.GRACE_IMMEDIATE_MS);

        char[] pw = "SingleUseLease!2026".toCharArray();
        manager.createAndUnlock(VaultDocument.createEmpty(), pw);
        VaultKeyDerivation.wipe(pw);

        AtomicReference<VaultSessionManager.LockReason> reasonRef = new AtomicReference<>();
        manager.addListener(new VaultSessionManager.SessionListener() {
            @Override
            public void onDocumentUpdated(VaultDocument document) {
                // no-op
            }

            @Override
            public void onVaultLocked(VaultSessionManager.LockReason reason) {
                reasonRef.set(reason);
            }
        });

        Object activity = new Object();
        manager.onForegroundActivityStarted(activity);

        // First background transition uses the lease.
        manager.beginExternalFlow(activity);
        assertFalse(manager.onForegroundActivityStopped(activity, false));
        assertTrue(manager.isUnlocked());

        // Return to foreground within safety cap consumes/clears the lease.
        clockMs.set(5_000L);
        assertFalse(manager.onForegroundActivityStarted(activity));
        assertTrue(manager.isUnlocked());

        // Next background transition (e.g. pressing Home) must lock immediately.
        clockMs.set(6_000L);
        assertTrue("Second background transition without re-arming lease must lock immediately",
                manager.onForegroundActivityStopped(activity, false));
        assertFalse(manager.isUnlocked());
        assertEquals(VaultSessionManager.LockReason.BACKGROUND_IMMEDIATE, reasonRef.get());
    }

    @Test
    public void externalFlowDeepSleepExpiryLocksInCheckTimeoutOnForeground() throws Exception {
        File dir = tempFolder.newFolder("external-flow-deep-sleep");
        VaultStore store = newFastStore(dir);
        FakeScheduler scheduler = new FakeScheduler();
        AtomicLong clockMs = new AtomicLong(1_000L);
        VaultSessionManager manager = VaultSessionManager.createForTesting(store, scheduler, clockMs::get);
        manager.setGracePeriodMs(VaultSessionManager.GRACE_IMMEDIATE_MS);

        char[] pw = "DeepSleepLease!2026".toCharArray();
        VaultSession session = manager.createAndUnlock(VaultDocument.createEmpty(), pw);
        VaultKeyDerivation.wipe(pw);

        AtomicReference<VaultSessionManager.LockReason> reasonRef = new AtomicReference<>();
        manager.addListener(new VaultSessionManager.SessionListener() {
            @Override
            public void onDocumentUpdated(VaultDocument document) {
                // no-op
            }

            @Override
            public void onVaultLocked(VaultSessionManager.LockReason reason) {
                reasonRef.set(reason);
            }
        });

        Object activity = new Object();
        manager.onForegroundActivityStarted(activity);
        manager.beginExternalFlow(activity, 30_000L);
        assertFalse(manager.onForegroundActivityStopped(activity, false));
        assertTrue(manager.isUnlocked());

        // Device enters deep sleep so scheduled Runnable never fires, but elapsedRealtime advances past 30s.
        clockMs.set(31_000L);
        manager.endExternalFlow(activity);
        assertTrue("checkTimeoutOnForeground must lock when elapsed time exceeds bounded lease cap",
                manager.checkTimeoutOnForeground());
        assertFalse(manager.isUnlocked());
        assertTrue(session.isLocked());
        assertEquals(VaultSessionManager.LockReason.BACKGROUND_TIMEOUT, reasonRef.get());
    }

    @Test
    public void externalFlowLeaseIsScopedToArmedActivityToken() throws Exception {
        File dir = tempFolder.newFolder("external-flow-scoped");
        VaultStore store = newFastStore(dir);
        FakeScheduler scheduler = new FakeScheduler();
        AtomicLong clockMs = new AtomicLong(1_000L);
        VaultSessionManager manager = VaultSessionManager.createForTesting(store, scheduler, clockMs::get);
        manager.setGracePeriodMs(VaultSessionManager.GRACE_IMMEDIATE_MS);

        char[] pw = "ScopedLease!2026".toCharArray();
        manager.createAndUnlock(VaultDocument.createEmpty(), pw);
        VaultKeyDerivation.wipe(pw);

        Object activityA = new Object();
        Object activityB = new Object();
        manager.onForegroundActivityStarted(activityB);
        // Arm lease for activityA, but activityB is the one stopping.
        manager.beginExternalFlow(activityA);
        assertTrue("Stopping an unleased activity must still lock immediately",
                manager.onForegroundActivityStopped(activityB, false));
        assertFalse(manager.isUnlocked());
    }
}
