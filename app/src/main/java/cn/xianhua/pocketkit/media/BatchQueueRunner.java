package cn.xianhua.pocketkit.media;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Pure-Java bounded-concurrency batch queue runner for offline media jobs.
 *
 * <p>Supports serial execution ({@code concurrency = 1}, used for video encode) or bounded
 * concurrency ({@code up to 2}, used for lightweight audio jobs), exposing live per-item status,
 * overall progress, partial-failure continuation, and cooperative cancellation.
 */
public final class BatchQueueRunner {

    public static final int MAX_AUDIO_CONCURRENCY = 2;
    public static final int VIDEO_CONCURRENCY = 1;

    public enum ItemState {
        PENDING,
        RUNNING,
        SUCCEEDED,
        FAILED,
        CANCELLED
    }

    public static final class ItemStatus {
        public final int index;
        public final String label;
        public final ItemState state;
        public final String detail;

        public ItemStatus(int index, String label, ItemState state, String detail) {
            this.index = index;
            this.label = label;
            this.state = state;
            this.detail = detail == null ? "" : detail;
        }
    }

    public static final class Snapshot {
        public final int total;
        public final int succeeded;
        public final int failed;
        public final int cancelled;
        public final int running;
        public final float overallProgress;
        public final List<ItemStatus> items;

        public Snapshot(int total,
                        int succeeded,
                        int failed,
                        int cancelled,
                        int running,
                        List<ItemStatus> items) {
            this.total = total;
            this.succeeded = succeeded;
            this.failed = failed;
            this.cancelled = cancelled;
            this.running = running;
            int done = succeeded + failed + cancelled;
            this.overallProgress = total <= 0 ? 1.0f : Math.min(1.0f, done / (float) total);
            this.items = Collections.unmodifiableList(items);
        }

        public int completedCount() {
            return succeeded + failed + cancelled;
        }

        public String formatSummary(String title) {
            StringBuilder sb = new StringBuilder();
            sb.append(title)
                    .append("：完成 ").append(succeeded).append('/').append(total);
            if (failed > 0) {
                sb.append("，失败 ").append(failed);
            }
            if (cancelled > 0) {
                sb.append("，取消 ").append(cancelled);
            }
            sb.append("（").append(Math.round(overallProgress * 100f)).append("%）");
            for (ItemStatus item : items) {
                sb.append('\n').append(stateIcon(item.state)).append(' ').append(item.label);
                if (!item.detail.isEmpty()) {
                    sb.append(" — ").append(item.detail);
                }
            }
            return sb.toString();
        }

        private static String stateIcon(ItemState state) {
            switch (state) {
                case SUCCEEDED: return "[完成]";
                case FAILED: return "[失败]";
                case CANCELLED: return "[取消]";
                case RUNNING: return "[处理中]";
                default: return "[等待]";
            }
        }
    }

    public interface ItemProcessor<T> {
        /** Processes one item and returns a short output description (e.g. saved path/mode). */
        String process(T item, int index, Cancel cancel) throws Exception;
    }

    public interface ProgressListener {
        void onProgress(Snapshot snapshot);
    }

    private BatchQueueRunner() {
    }

    /** Recommended concurrency: 1 for video encoding, up to 2 for lightweight audio jobs. */
    public static int recommendedConcurrency(boolean audioOnly) {
        return audioOnly ? MAX_AUDIO_CONCURRENCY : VIDEO_CONCURRENCY;
    }

    /**
     * Executes all items with bounded concurrency, continuing past individual item failures and
     * stopping promptly when {@code cancel} is triggered.
     */
    public static <T> Snapshot run(List<T> items,
                                   List<String> labels,
                                   int requestedConcurrency,
                                   Cancel cancel,
                                   ItemProcessor<T> processor,
                                   ProgressListener listener) {
        if (items == null || items.isEmpty()) {
            Snapshot empty = new Snapshot(0, 0, 0, 0, 0, Collections.emptyList());
            if (listener != null) {
                listener.onProgress(empty);
            }
            return empty;
        }
        int total = items.size();
        int concurrency = Math.max(1, Math.min(MAX_AUDIO_CONCURRENCY, Math.min(requestedConcurrency, total)));
        Cancel token = cancel == null ? new Cancel() : cancel;

        ItemState[] states = new ItemState[total];
        String[] details = new String[total];
        String[] safeLabels = new String[total];
        for (int i = 0; i < total; i++) {
            states[i] = ItemState.PENDING;
            details[i] = "";
            safeLabels[i] = (labels != null && i < labels.size() && labels.get(i) != null)
                    ? labels.get(i)
                    : ("文件 #" + (i + 1));
        }

        Object lock = new Object();
        emitSnapshot(lock, safeLabels, states, details, listener);

        AtomicInteger nextIndex = new AtomicInteger(0);
        ExecutorService pool = Executors.newFixedThreadPool(concurrency);
        CountDownLatch latch = new CountDownLatch(concurrency);

        try {
            for (int w = 0; w < concurrency; w++) {
                pool.execute(() -> {
                    try {
                        while (true) {
                            int idx = nextIndex.getAndIncrement();
                            if (idx >= total) {
                                break;
                            }
                            if (token.isCancelled()) {
                                synchronized (lock) {
                                    states[idx] = ItemState.CANCELLED;
                                    details[idx] = "已取消";
                                }
                                emitSnapshot(lock, safeLabels, states, details, listener);
                                continue;
                            }
                            synchronized (lock) {
                                states[idx] = ItemState.RUNNING;
                                details[idx] = "处理中…";
                            }
                            emitSnapshot(lock, safeLabels, states, details, listener);

                            try {
                                String outDetail = processor.process(items.get(idx), idx, token);
                                synchronized (lock) {
                                    states[idx] = ItemState.SUCCEEDED;
                                    details[idx] = outDetail == null ? "已完成" : outDetail;
                                }
                            } catch (Cancel.Stop stopped) {
                                synchronized (lock) {
                                    states[idx] = ItemState.CANCELLED;
                                    details[idx] = "已取消";
                                }
                            } catch (Exception ex) {
                                String msg = ex.getMessage();
                                if (msg == null || msg.trim().isEmpty()) {
                                    msg = ex.getClass().getSimpleName();
                                }
                                synchronized (lock) {
                                    states[idx] = ItemState.FAILED;
                                    details[idx] = msg;
                                }
                            }
                            emitSnapshot(lock, safeLabels, states, details, listener);
                        }
                    } finally {
                        latch.countDown();
                    }
                });
            }
            try {
                latch.await();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                token.cancel();
            }
        } finally {
            pool.shutdownNow();
        }

        // Mark any untouched PENDING items (e.g. if interrupted) as CANCELLED.
        synchronized (lock) {
            for (int i = 0; i < total; i++) {
                if (states[i] == ItemState.PENDING) {
                    states[i] = ItemState.CANCELLED;
                    details[i] = "已取消";
                }
            }
        }
        Snapshot finalSnapshot = buildSnapshot(lock, safeLabels, states, details);
        if (listener != null) {
            listener.onProgress(finalSnapshot);
        }
        return finalSnapshot;
    }

    private static void emitSnapshot(Object lock,
                                     String[] labels,
                                     ItemState[] states,
                                     String[] details,
                                     ProgressListener listener) {
        if (listener == null) {
            return;
        }
        listener.onProgress(buildSnapshot(lock, labels, states, details));
    }

    private static Snapshot buildSnapshot(Object lock,
                                          String[] labels,
                                          ItemState[] states,
                                          String[] details) {
        synchronized (lock) {
            int total = labels.length;
            int succeeded = 0;
            int failed = 0;
            int cancelled = 0;
            int running = 0;
            List<ItemStatus> list = new ArrayList<>(total);
            for (int i = 0; i < total; i++) {
                ItemState s = states[i];
                switch (s) {
                    case SUCCEEDED: succeeded++; break;
                    case FAILED: failed++; break;
                    case CANCELLED: cancelled++; break;
                    case RUNNING: running++; break;
                    default: break;
                }
                list.add(new ItemStatus(i, labels[i], s, details[i]));
            }
            return new Snapshot(total, succeeded, failed, cancelled, running, list);
        }
    }
}
