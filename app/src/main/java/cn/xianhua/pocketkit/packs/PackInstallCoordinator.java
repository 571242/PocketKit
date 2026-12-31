package cn.xianhua.pocketkit.packs;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 扩展工具包安装与卸载协调器（纯 Java 17，无 Android UI 依赖）。
 *
 * <p>使用有界后台线程池执行单包安装、多包批量安装和一键卸载，维护逐行状态、进度与批量统计。
 */
public final class PackInstallCoordinator {
    public interface PackDownloader {
        PackStore.PackSource open(PackCatalog.PackSpec spec) throws IOException;
    }

    public enum Status {
        NOT_INSTALLED,
        QUEUED,
        DOWNLOADING,
        VERIFYING,
        INSTALLED,
        ERROR,
        UNINSTALLING
    }

    public static final class PackState {
        public final String packId;
        public final Status status;
        public final long bytesDownloaded;
        public final long totalBytes;
        public final int progressPercent;
        public final String errorMessage;
        public final String installedVersion;
        public final long diskBytes;

        public PackState(String packId, Status status, long bytesDownloaded, long totalBytes,
                         int progressPercent, String errorMessage, String installedVersion, long diskBytes) {
            this.packId = packId;
            this.status = status;
            this.bytesDownloaded = bytesDownloaded;
            this.totalBytes = totalBytes;
            this.progressPercent = progressPercent;
            this.errorMessage = errorMessage == null ? "" : errorMessage;
            this.installedVersion = installedVersion == null ? "" : installedVersion;
            this.diskBytes = diskBytes;
        }

        public boolean isBusy() {
            return status == Status.QUEUED
                    || status == Status.DOWNLOADING
                    || status == Status.VERIFYING
                    || status == Status.UNINSTALLING;
        }
    }

    public static final class BatchSummary {
        public final int total;
        public final int completed;
        public final int failed;
        public final int inProgress;
        public final boolean active;

        public BatchSummary(int total, int completed, int failed, int inProgress, boolean active) {
            this.total = total;
            this.completed = completed;
            this.failed = failed;
            this.inProgress = inProgress;
            this.active = active;
        }
    }

    public interface Listener {
        void onStateChanged(PackState state);
        void onBatchChanged(BatchSummary summary);
        void onCatalogMutated(List<PackStore.InstalledPack> installed);
    }

    private final PackStore store;
    private final PackDownloader downloader;
    private final ExecutorService executor;
    private final Map<String, PackState> states = new ConcurrentHashMap<>();
    private final List<Listener> listeners = new CopyOnWriteArrayList<>();

    private final Object batchLock = new Object();
    private final Set<String> batchPackIds = new HashSet<>();
    private int batchTotal;
    private int batchCompleted;
    private int batchFailed;

    public PackInstallCoordinator(PackStore store, PackDownloader downloader) {
        this(store, downloader, createBoundedExecutor());
    }

    PackInstallCoordinator(PackStore store, PackDownloader downloader, ExecutorService executor) {
        if (store == null || downloader == null || executor == null) {
            throw new IllegalArgumentException("store, downloader, and executor must not be null");
        }
        this.store = store;
        this.downloader = downloader;
        this.executor = executor;
    }

    private static ExecutorService createBoundedExecutor() {
        AtomicInteger seq = new AtomicInteger(1);
        ThreadFactory factory = r -> {
            Thread t = new Thread(r, "pocketkit-pack-" + seq.getAndIncrement());
            t.setDaemon(true);
            return t;
        };
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                2, 2, 30L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(64),
                factory);
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    public PackStore store() {
        return store;
    }

    public void addListener(Listener listener) {
        if (listener != null) listeners.add(listener);
    }

    public void removeListener(Listener listener) {
        if (listener != null) listeners.remove(listener);
    }

    /** 在后台线程从磁盘刷新所有扩展包的已安装状态与字节占用。 */
    public void refreshFromDiskAsync(List<PackCatalog.PackSpec> specs, Runnable onDone) {
        executor.execute(() -> {
            refreshFromDiskSync(specs);
            if (onDone != null) onDone.run();
        });
    }

    public void refreshFromDiskSync(List<PackCatalog.PackSpec> specs) {
        List<PackStore.InstalledPack> installedList = store.listInstalled();
        Map<String, PackStore.InstalledPack> byId = new ConcurrentHashMap<>();
        for (PackStore.InstalledPack p : installedList) {
            byId.put(p.packId, p);
        }
        for (PackCatalog.PackSpec spec : specs) {
            PackState existing = states.get(spec.packId);
            if (existing != null && existing.isBusy()) continue;
            PackStore.InstalledPack installed = byId.get(spec.packId);
            if (installed != null) {
                long diskBytes = store.packDiskBytes(spec.packId);
                updateState(new PackState(spec.packId, Status.INSTALLED, installed.bytes, installed.bytes,
                        100, "", installed.version, diskBytes));
            } else if (existing == null || existing.status != Status.ERROR) {
                updateState(new PackState(spec.packId, Status.NOT_INSTALLED, 0L, spec.expectedBytes,
                        0, "", "", 0L));
            }
        }
    }

    public PackState stateOf(PackCatalog.PackSpec spec) {
        PackState existing = states.get(spec.packId);
        if (existing != null) return existing;
        return new PackState(spec.packId, Status.NOT_INSTALLED, 0L, spec.expectedBytes, 0, "", "", 0L);
    }

    public BatchSummary batchSummary() {
        synchronized (batchLock) {
            int inProgress = Math.max(0, batchTotal - batchCompleted - batchFailed);
            boolean active = batchTotal > 0 && inProgress > 0;
            return new BatchSummary(batchTotal, batchCompleted, batchFailed, inProgress, active);
        }
    }

    /** 单包一键静默安装。 */
    public boolean installSingle(PackCatalog.PackSpec spec) {
        if (spec == null) return false;
        PackState current = states.get(spec.packId);
        if (current != null && (current.isBusy() || current.status == Status.INSTALLED)) {
            return false;
        }
        updateState(new PackState(spec.packId, Status.QUEUED, 0L, spec.expectedBytes, 0, "", "", 0L));
        executor.execute(() -> runInstallTask(spec, false));
        return true;
    }

    /** 多包批量安装：跳过已安装或进行中的包，单个失败不影响其余包继续执行。 */
    public int installBatch(List<PackCatalog.PackSpec> specs) {
        if (specs == null || specs.isEmpty()) return 0;
        List<PackCatalog.PackSpec> toRun = new ArrayList<>();
        synchronized (batchLock) {
            for (PackCatalog.PackSpec spec : specs) {
                if (spec == null) continue;
                PackState current = states.get(spec.packId);
                if (current != null && (current.isBusy() || current.status == Status.INSTALLED)) {
                    continue;
                }
                toRun.add(spec);
            }
            if (toRun.isEmpty()) return 0;
            if (batchTotal == batchCompleted + batchFailed) {
                batchPackIds.clear();
                batchTotal = 0;
                batchCompleted = 0;
                batchFailed = 0;
            }
            for (PackCatalog.PackSpec spec : toRun) {
                if (batchPackIds.add(spec.packId)) {
                    batchTotal++;
                }
                updateState(new PackState(spec.packId, Status.QUEUED, 0L, spec.expectedBytes, 0, "", "", 0L));
            }
        }
        notifyBatchChanged();
        for (PackCatalog.PackSpec spec : toRun) {
            executor.execute(() -> runInstallTask(spec, true));
        }
        return toRun.size();
    }

    /** 一键卸载扩展包并回收全部磁盘空间。 */
    public boolean uninstall(PackCatalog.PackSpec spec) {
        if (spec == null) return false;
        PackState current = states.get(spec.packId);
        if (current != null && current.isBusy()) {
            return false;
        }
        updateState(new PackState(spec.packId, Status.UNINSTALLING, 0L, spec.expectedBytes, 0, "",
                current == null ? "" : current.installedVersion,
                current == null ? 0L : current.diskBytes));
        executor.execute(() -> {
            try {
                store.uninstall(spec.packId);
                updateState(new PackState(spec.packId, Status.NOT_INSTALLED, 0L, spec.expectedBytes, 0, "", "", 0L));
                notifyCatalogMutated();
            } catch (Exception error) {
                String msg = safeMessage(error, "卸载失败，请重试");
                long diskBytes = store.packDiskBytes(spec.packId);
                updateState(new PackState(spec.packId, Status.ERROR, 0L, spec.expectedBytes, 0, msg, "", diskBytes));
            }
        });
        return true;
    }

    public void shutdown() {
        executor.shutdownNow();
    }

    private void runInstallTask(PackCatalog.PackSpec spec, boolean partOfBatch) {
        try {
            updateState(new PackState(spec.packId, Status.DOWNLOADING, 0L, spec.expectedBytes, 0, "", "", 0L));
            PackStore.PackSource source = downloader.open(spec);
            final int[] lastPercent = {-1};
            PackStore.InstalledPack installed = store.install(spec, source, (read, total) -> {
                int pct = total > 0 ? (int) Math.min(99L, (read * 100L) / total) : 0;
                if (pct != lastPercent[0]) {
                    lastPercent[0] = pct;
                    Status phase = (read >= total && total > 0) ? Status.VERIFYING : Status.DOWNLOADING;
                    updateState(new PackState(spec.packId, phase, read, total, pct, "", "", 0L));
                }
            });
            long diskBytes = store.packDiskBytes(spec.packId);
            updateState(new PackState(spec.packId, Status.INSTALLED, installed.bytes, installed.bytes,
                    100, "", installed.version, diskBytes));
            if (partOfBatch) {
                synchronized (batchLock) {
                    if (batchPackIds.contains(spec.packId)) {
                        batchCompleted++;
                    }
                }
                notifyBatchChanged();
            }
            notifyCatalogMutated();
        } catch (Exception error) {
            String msg = safeMessage(error, "下载或校验失败，请重试");
            long diskBytes = store.packDiskBytes(spec.packId);
            updateState(new PackState(spec.packId, Status.ERROR, 0L, spec.expectedBytes, 0, msg, "", diskBytes));
            if (partOfBatch) {
                synchronized (batchLock) {
                    if (batchPackIds.contains(spec.packId)) {
                        batchFailed++;
                    }
                }
                notifyBatchChanged();
            }
        }
    }

    private void updateState(PackState next) {
        states.put(next.packId, next);
        for (Listener listener : listeners) {
            listener.onStateChanged(next);
        }
    }

    private void notifyBatchChanged() {
        BatchSummary summary = batchSummary();
        for (Listener listener : listeners) {
            listener.onBatchChanged(summary);
        }
    }

    private void notifyCatalogMutated() {
        List<PackStore.InstalledPack> installed = store.listInstalled();
        for (Listener listener : listeners) {
            listener.onCatalogMutated(installed);
        }
    }

    private static String safeMessage(Throwable error, String fallback) {
        String msg = error == null ? null : error.getMessage();
        return (msg == null || msg.trim().isEmpty()) ? fallback : msg.trim();
    }
}
