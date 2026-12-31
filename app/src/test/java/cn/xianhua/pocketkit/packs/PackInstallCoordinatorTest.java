package cn.xianhua.pocketkit.packs;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** Pure JVM unit tests for PackInstallCoordinator single install, batch state tracking, error recovery, and uninstall. */
public final class PackInstallCoordinatorTest {
    private Path tempRoot;
    private PackStore store;
    private PackInstallCoordinator coordinator;

    @Before
    public void setUp() throws Exception {
        tempRoot = Files.createTempDirectory("pocketkit-packcoord-test-");
        store = new PackStore(tempRoot.resolve(PackStore.DIR_NAME));
    }

    @After
    public void tearDown() throws Exception {
        if (coordinator != null) coordinator.shutdown();
        if (tempRoot != null && Files.exists(tempRoot)) {
            List<Path> entries = new ArrayList<>();
            try (Stream<Path> walk = Files.walk(tempRoot)) {
                walk.sorted(Comparator.reverseOrder()).forEach(entries::add);
            }
            for (Path p : entries) Files.deleteIfExists(p);
        }
    }

    @Test
    public void singleInstallRunsOffCallerThreadAndTransitionsToInstalled() throws Exception {
        byte[] payload = "single-pack-data-payload".getBytes(StandardCharsets.UTF_8);
        PackCatalog.PackSpec spec = specFor("pack-010", "010", payload);
        long callerThreadId = Thread.currentThread().getId();
        AtomicBoolean ranOnWorkerThread = new AtomicBoolean(false);
        CountDownLatch done = new CountDownLatch(1);
        List<PackInstallCoordinator.Status> seenStatuses = new CopyOnWriteArrayList<>();

        coordinator = new PackInstallCoordinator(store, s -> {
            ranOnWorkerThread.set(Thread.currentThread().getId() != callerThreadId);
            return () -> new ByteArrayInputStream(payload);
        });
        coordinator.addListener(new PackInstallCoordinator.Listener() {
            @Override public void onStateChanged(PackInstallCoordinator.PackState state) {
                seenStatuses.add(state.status);
            }
            @Override public void onBatchChanged(PackInstallCoordinator.BatchSummary summary) { }
            @Override public void onCatalogMutated(List<PackStore.InstalledPack> installed) {
                if (installed.size() == 1) done.countDown();
            }
        });

        assertTrue(coordinator.installSingle(spec));
        assertTrue("Install should complete within timeout", done.await(5, TimeUnit.SECONDS));
        assertTrue("Download/install must execute on background worker thread", ranOnWorkerThread.get());
        assertTrue(seenStatuses.contains(PackInstallCoordinator.Status.QUEUED));
        assertTrue(seenStatuses.contains(PackInstallCoordinator.Status.DOWNLOADING));
        assertTrue(seenStatuses.contains(PackInstallCoordinator.Status.INSTALLED));
        assertEquals(PackInstallCoordinator.Status.INSTALLED, coordinator.stateOf(spec).status);
        assertEquals(payload.length, coordinator.stateOf(spec).diskBytes);
    }

    @Test
    public void batchInstallTracksProgressIsolatesErrorsAndSupportsRetryAndUninstall() throws Exception {
        byte[] dataA = "pack-A-content-bytes".getBytes(StandardCharsets.UTF_8);
        byte[] dataB = "pack-B-content-bytes-longer".getBytes(StandardCharsets.UTF_8);
        byte[] dataC = "pack-C-content".getBytes(StandardCharsets.UTF_8);
        PackCatalog.PackSpec specA = specFor("pack-010", "010", dataA);
        PackCatalog.PackSpec specB = specFor("pack-022", "022", dataB);
        PackCatalog.PackSpec specC = specFor("pack-095", "095", dataC);

        AtomicBoolean failB = new AtomicBoolean(true);
        CountDownLatch batchFinished = new CountDownLatch(1);
        AtomicReference<PackInstallCoordinator.BatchSummary> finalSummary = new AtomicReference<>();

        coordinator = new PackInstallCoordinator(store, spec -> {
            if ("pack-022".equals(spec.packId) && failB.get()) {
                throw new IOException("模拟网络超时");
            }
            byte[] bytes = "pack-010".equals(spec.packId) ? dataA
                    : ("pack-022".equals(spec.packId) ? dataB : dataC);
            return () -> new ByteArrayInputStream(bytes);
        });
        coordinator.addListener(new PackInstallCoordinator.Listener() {
            @Override public void onStateChanged(PackInstallCoordinator.PackState state) { }
            @Override public void onBatchChanged(PackInstallCoordinator.BatchSummary summary) {
                if (!summary.active && summary.total == 3) {
                    finalSummary.set(summary);
                    batchFinished.countDown();
                }
            }
            @Override public void onCatalogMutated(List<PackStore.InstalledPack> installed) { }
        });

        int queued = coordinator.installBatch(Arrays.asList(specA, specB, specC));
        assertEquals(3, queued);
        assertTrue("Batch should finish within timeout", batchFinished.await(5, TimeUnit.SECONDS));

        PackInstallCoordinator.BatchSummary summary = finalSummary.get();
        assertEquals(3, summary.total);
        assertEquals(2, summary.completed);
        assertEquals(1, summary.failed);
        assertEquals(0, summary.inProgress);
        assertFalse(summary.active);

        assertEquals(PackInstallCoordinator.Status.INSTALLED, coordinator.stateOf(specA).status);
        assertEquals(PackInstallCoordinator.Status.ERROR, coordinator.stateOf(specB).status);
        assertTrue(coordinator.stateOf(specB).errorMessage.contains("模拟网络超时"));
        assertEquals(PackInstallCoordinator.Status.INSTALLED, coordinator.stateOf(specC).status);
        assertEquals(dataA.length + dataC.length, store.totalDiskBytes());

        // Retry pack B after clearing the simulated error.
        failB.set(false);
        CountDownLatch retryDone = new CountDownLatch(1);
        coordinator.addListener(new PackInstallCoordinator.Listener() {
            @Override public void onStateChanged(PackInstallCoordinator.PackState state) {
                if ("pack-022".equals(state.packId) && state.status == PackInstallCoordinator.Status.INSTALLED) {
                    retryDone.countDown();
                }
            }
            @Override public void onBatchChanged(PackInstallCoordinator.BatchSummary s) { }
            @Override public void onCatalogMutated(List<PackStore.InstalledPack> installed) { }
        });
        assertTrue(coordinator.installSingle(specB));
        assertTrue(retryDone.await(5, TimeUnit.SECONDS));
        assertEquals(dataA.length + dataB.length + dataC.length, store.totalDiskBytes());

        // Uninstall pack A and verify state + disk reclamation.
        CountDownLatch uninstallDone = new CountDownLatch(1);
        coordinator.addListener(new PackInstallCoordinator.Listener() {
            @Override public void onStateChanged(PackInstallCoordinator.PackState state) {
                if ("pack-010".equals(state.packId) && state.status == PackInstallCoordinator.Status.NOT_INSTALLED) {
                    uninstallDone.countDown();
                }
            }
            @Override public void onBatchChanged(PackInstallCoordinator.BatchSummary s) { }
            @Override public void onCatalogMutated(List<PackStore.InstalledPack> installed) { }
        });
        assertTrue(coordinator.uninstall(specA));
        assertTrue(uninstallDone.await(5, TimeUnit.SECONDS));
        assertEquals(0L, store.packDiskBytes("pack-010"));
        assertEquals(dataB.length + dataC.length, store.totalDiskBytes());
    }

    private static PackCatalog.PackSpec specFor(String packId, String toolId, byte[] data) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] digest = md.digest(data);
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) sb.append(String.format(Locale.ROOT, "%02x", b & 0xFF));
        return new PackCatalog.PackSpec(packId, toolId, "Tool " + toolId, "日常效率", "desc", "1.0.0",
                data.length, sb.toString(), "", "");
    }
}
