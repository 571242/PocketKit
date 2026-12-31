package cn.xianhua.pocketkit.media;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public class BatchQueueRunnerTest {

    @Test
    public void continuesPastSingleItemFailureAndReportsProgress() {
        List<String> items = Arrays.asList("good1.mp4", "corrupt.mp4", "good2.mp4");
        List<Float> progressHistory = new CopyOnWriteArrayList<>();

        BatchQueueRunner.Snapshot result = BatchQueueRunner.run(
                items,
                items,
                1,
                new Cancel(),
                (item, index, cancel) -> {
                    if ("corrupt.mp4".equals(item)) {
                        throw new IOException("容器头损坏");
                    }
                    return "Music/PocketKit/" + item + ".m4a";
                },
                snapshot -> progressHistory.add(snapshot.overallProgress));

        assertEquals(3, result.total);
        assertEquals(2, result.succeeded);
        assertEquals(1, result.failed);
        assertEquals(0, result.cancelled);
        assertEquals(1.0f, result.overallProgress, 0.001f);
        assertEquals(BatchQueueRunner.ItemState.SUCCEEDED, result.items.get(0).state);
        assertEquals(BatchQueueRunner.ItemState.FAILED, result.items.get(1).state);
        assertTrue(result.items.get(1).detail.contains("容器头损坏"));
        assertEquals(BatchQueueRunner.ItemState.SUCCEEDED, result.items.get(2).state);
        assertTrue(progressHistory.size() >= 3);
        assertTrue(result.formatSummary("批量提取").contains("完成 2/3，失败 1"));
    }

    @Test
    public void respectsBoundedConcurrencyForAudioJobs() {
        assertEquals(2, BatchQueueRunner.recommendedConcurrency(true));
        assertEquals(1, BatchQueueRunner.recommendedConcurrency(false));

        List<String> items = Arrays.asList("a", "b", "c", "d");
        AtomicInteger active = new AtomicInteger(0);
        AtomicInteger maxObserved = new AtomicInteger(0);
        CountDownLatch twoRunning = new CountDownLatch(2);

        BatchQueueRunner.Snapshot result = BatchQueueRunner.run(
                items,
                items,
                2,
                new Cancel(),
                (item, index, cancel) -> {
                    int now = active.incrementAndGet();
                    maxObserved.accumulateAndGet(now, Math::max);
                    if (index < 2) {
                        twoRunning.countDown();
                        twoRunning.await(2, TimeUnit.SECONDS);
                    }
                    Thread.sleep(20);
                    active.decrementAndGet();
                    return "ok";
                },
                null);

        assertEquals(4, result.succeeded);
        assertEquals(2, maxObserved.get());
    }

    @Test
    public void cooperativeCancellationStopsActiveAndCancelsRemainingItems() {
        List<String> items = Arrays.asList("f1", "f2", "f3", "f4");
        Cancel cancel = new Cancel();

        BatchQueueRunner.Snapshot result = BatchQueueRunner.run(
                items,
                items,
                1,
                cancel,
                (item, index, token) -> {
                    if (index == 0) {
                        return "done-0";
                    }
                    if (index == 1) {
                        cancel.cancel();
                        token.check();
                    }
                    return "unexpected";
                },
                null);

        assertEquals(4, result.total);
        assertEquals(1, result.succeeded);
        assertEquals(0, result.failed);
        assertEquals(3, result.cancelled);
        assertEquals(BatchQueueRunner.ItemState.SUCCEEDED, result.items.get(0).state);
        assertEquals(BatchQueueRunner.ItemState.CANCELLED, result.items.get(1).state);
        assertEquals(BatchQueueRunner.ItemState.CANCELLED, result.items.get(2).state);
        assertEquals(BatchQueueRunner.ItemState.CANCELLED, result.items.get(3).state);
    }
}
