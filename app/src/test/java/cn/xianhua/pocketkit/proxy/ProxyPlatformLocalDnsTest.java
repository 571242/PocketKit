package cn.xianhua.pocketkit.proxy;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import cn.xianhua.pocketkit.proxy.ProxyPlatform.RawDnsCallback;
import cn.xianhua.pocketkit.proxy.ProxyPlatform.RawDnsExchangeContext;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;

/**
 * Pure-Java 17 JUnit 4 tests for {@link ProxyPlatform#executeRawDnsExchange}, verifying
 * synchronous latch waiting, single-writer exclusion, cancellation, duplicate callback
 * suppression, timeout fallback, interruption handling, and synchronous launcher failure.
 */
public final class ProxyPlatformLocalDnsTest {

    private static final int DNS_RCODE_SERVFAIL = 2;
    private static final int DNS_RCODE_NXDOMAIN = 3;

    private static final class RecordingContext implements RawDnsExchangeContext {
        final AtomicReference<Runnable> cancelHook = new AtomicReference<>();
        final List<String> events = Collections.synchronizedList(new ArrayList<>());
        final AtomicReference<byte[]> lastRawAnswer = new AtomicReference<>();
        final AtomicInteger writeCount = new AtomicInteger(0);
        Runnable onRawSuccessHook;

        @Override
        public void onCancel(Runnable cancelAction) {
            cancelHook.set(cancelAction);
        }

        @Override
        public void rawSuccess(byte[] answer) {
            if (onRawSuccessHook != null) {
                onRawSuccessHook.run();
            }
            lastRawAnswer.set(answer);
            writeCount.incrementAndGet();
            events.add("rawSuccess:" + answer.length);
        }

        @Override
        public void errnoCode(int errno) {
            writeCount.incrementAndGet();
            events.add("errnoCode:" + errno);
        }

        @Override
        public void errorCode(int rcode) {
            writeCount.incrementAndGet();
            events.add("errorCode:" + rcode);
        }
    }

    @Test
    public void asyncOnAnswerBlocksUntilRawSuccessCompletes() throws Exception {
        RecordingContext ctx = new RecordingContext();
        AtomicInteger cancelCount = new AtomicInteger();
        byte[] dnsReply = new byte[]{0x12, 0x34, (byte) 0x81, (byte) 0x80};
        AtomicBoolean rawSuccessFinishedBeforeReturn = new AtomicBoolean(false);

        ctx.onRawSuccessHook = () -> {
            try {
                Thread.sleep(40L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            rawSuccessFinishedBeforeReturn.set(true);
        };

        ProxyPlatform.executeRawDnsExchange(
                ctx,
                cancelCount::incrementAndGet,
                callback -> {
                    Thread worker = new Thread(() -> {
                        try {
                            Thread.sleep(25L);
                        } catch (InterruptedException ignored) {
                            Thread.currentThread().interrupt();
                        }
                        callback.onAnswer(dnsReply, 0);
                    }, "test-dns-answer");
                    worker.start();
                },
                2_000L);

        assertTrue("exchange must not return before rawSuccess finishes", rawSuccessFinishedBeforeReturn.get());
        assertArrayEquals(dnsReply, ctx.lastRawAnswer.get());
        assertEquals(Collections.singletonList("rawSuccess:4"), ctx.events);
        assertEquals(0, cancelCount.get());
    }

    @Test
    public void emptyOrNullAnswerFallsBackToRcodeOrServfail() throws Exception {
        RecordingContext nonZeroRcodeCtx = new RecordingContext();
        ProxyPlatform.executeRawDnsExchange(
                nonZeroRcodeCtx,
                () -> { },
                callback -> new Thread(() -> callback.onAnswer(new byte[0], DNS_RCODE_NXDOMAIN)).start(),
                2_000L);
        assertEquals(Collections.singletonList("errorCode:" + DNS_RCODE_NXDOMAIN), nonZeroRcodeCtx.events);

        RecordingContext zeroRcodeCtx = new RecordingContext();
        ProxyPlatform.executeRawDnsExchange(
                zeroRcodeCtx,
                () -> { },
                callback -> new Thread(() -> callback.onAnswer(null, 0)).start(),
                2_000L);
        assertEquals(Collections.singletonList("errorCode:" + DNS_RCODE_SERVFAIL), zeroRcodeCtx.events);
    }

    @Test
    public void asyncOnErrnoAndOnErrorMapCorrectly() throws Exception {
        RecordingContext errnoCtx = new RecordingContext();
        ProxyPlatform.executeRawDnsExchange(
                errnoCtx,
                () -> { },
                callback -> new Thread(() -> callback.onErrno(111)).start(),
                2_000L);
        assertEquals(Collections.singletonList("errnoCode:111"), errnoCtx.events);

        RecordingContext errorCtx = new RecordingContext();
        ProxyPlatform.executeRawDnsExchange(
                errorCtx,
                () -> { },
                callback -> new Thread(callback::onError).start(),
                2_000L);
        assertEquals(Collections.singletonList("errorCode:" + DNS_RCODE_SERVFAIL), errorCtx.events);
    }

    @Test
    public void onCancelCancelsSignalUnblocksExchangeAndSuppressesLateCallbacks() throws Exception {
        RecordingContext ctx = new RecordingContext();
        AtomicInteger cancelCount = new AtomicInteger();
        AtomicReference<RawDnsCallback> capturedCallback = new AtomicReference<>();
        CountDownLatch launched = new CountDownLatch(1);
        AtomicReference<Throwable> workerFailure = new AtomicReference<>();

        Thread exchangeThread = new Thread(() -> {
            try {
                ProxyPlatform.executeRawDnsExchange(
                        ctx,
                        cancelCount::incrementAndGet,
                        callback -> {
                            capturedCallback.set(callback);
                            launched.countDown();
                        },
                        5_000L);
            } catch (Throwable t) {
                workerFailure.set(t);
            }
        }, "test-exchange-cancel");
        exchangeThread.start();

        assertTrue("launcher must run", launched.await(2, TimeUnit.SECONDS));
        Runnable cancelHook = ctx.cancelHook.get();
        assertNotNull("onCancel must be registered before launch", cancelHook);

        cancelHook.run();
        exchangeThread.join(2_000L);
        assertFalse("exchange thread must unblock promptly on cancel", exchangeThread.isAlive());
        assertEquals(null, workerFailure.get());
        assertEquals(1, cancelCount.get());
        assertTrue("cancel must not write to ExchangeContext", ctx.events.isEmpty());

        // Late callbacks after cancel must be completely suppressed.
        capturedCallback.get().onAnswer(new byte[]{1, 2, 3}, 0);
        capturedCallback.get().onErrno(11);
        capturedCallback.get().onError();
        assertEquals(0, ctx.writeCount.get());
        assertTrue(ctx.events.isEmpty());
    }

    @Test
    public void onCancelDoesNotUnblockEarlyWhileCallbackIsWriting() throws Exception {
        RecordingContext ctx = new RecordingContext();
        AtomicInteger cancelCount = new AtomicInteger();
        CountDownLatch enteredRawSuccess = new CountDownLatch(1);
        CountDownLatch releaseRawSuccess = new CountDownLatch(1);
        CountDownLatch exchangeReturned = new CountDownLatch(1);
        AtomicReference<Throwable> workerFailure = new AtomicReference<>();

        ctx.onRawSuccessHook = () -> {
            enteredRawSuccess.countDown();
            try {
                releaseRawSuccess.await(2, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        };

        Thread exchangeThread = new Thread(() -> {
            try {
                ProxyPlatform.executeRawDnsExchange(
                        ctx,
                        cancelCount::incrementAndGet,
                        callback -> new Thread(() -> callback.onAnswer(new byte[]{9, 8}, 0)).start(),
                        5_000L);
            } catch (Throwable t) {
                workerFailure.set(t);
            } finally {
                exchangeReturned.countDown();
            }
        }, "test-cancel-race");
        exchangeThread.start();

        assertTrue("callback should enter rawSuccess", enteredRawSuccess.await(2, TimeUnit.SECONDS));
        ctx.cancelHook.get().run();

        // Because callback already claimed completion, onCancel must NOT count down the latch early.
        assertFalse("exchange must stay blocked while rawSuccess is still running",
                exchangeReturned.await(80, TimeUnit.MILLISECONDS));
        assertEquals("cancel signal should not fire after callback claimed completion", 0, cancelCount.get());

        releaseRawSuccess.countDown();
        assertTrue("exchange must return once rawSuccess completes",
                exchangeReturned.await(2, TimeUnit.SECONDS));
        assertEquals(null, workerFailure.get());
        assertEquals(Collections.singletonList("rawSuccess:2"), ctx.events);
    }

    @Test
    public void duplicateCallbacksOnlyWriteOnce() throws Exception {
        RecordingContext ctx = new RecordingContext();
        byte[] firstReply = new byte[]{0x01, 0x02};
        byte[] secondReply = new byte[]{0x03, 0x04, 0x05};

        ProxyPlatform.executeRawDnsExchange(
                ctx,
                () -> { },
                callback -> new Thread(() -> {
                    callback.onAnswer(firstReply, 0);
                    callback.onAnswer(secondReply, 0);
                    callback.onErrno(104);
                    callback.onError();
                }).start(),
                2_000L);

        assertEquals(1, ctx.writeCount.get());
        assertArrayEquals(firstReply, ctx.lastRawAnswer.get());
        assertEquals(Collections.singletonList("rawSuccess:2"), ctx.events);
    }

    @Test
    public void timeoutCancelsSignalAndReturnsServfail() throws Exception {
        RecordingContext ctx = new RecordingContext();
        AtomicInteger cancelCount = new AtomicInteger();
        AtomicReference<RawDnsCallback> droppedCallback = new AtomicReference<>();

        long startNs = System.nanoTime();
        ProxyPlatform.executeRawDnsExchange(
                ctx,
                cancelCount::incrementAndGet,
                droppedCallback::set,
                60L);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs);

        assertTrue("exchange should wait until timeout elapses", elapsedMs >= 40L);
        assertEquals(1, cancelCount.get());
        assertEquals(Collections.singletonList("errorCode:" + DNS_RCODE_SERVFAIL), ctx.events);

        // Late callback after timeout must be suppressed.
        droppedCallback.get().onAnswer(new byte[]{7, 7}, 0);
        assertEquals(1, ctx.writeCount.get());
    }

    @Test
    public void timeoutWaitsForInProgressCallbackInsteadOfWritingServfail() throws Exception {
        RecordingContext ctx = new RecordingContext();
        AtomicInteger cancelCount = new AtomicInteger();
        CountDownLatch enteredRawSuccess = new CountDownLatch(1);
        CountDownLatch releaseRawSuccess = new CountDownLatch(1);
        CountDownLatch exchangeReturned = new CountDownLatch(1);

        ctx.onRawSuccessHook = () -> {
            enteredRawSuccess.countDown();
            try {
                releaseRawSuccess.await(2, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        };

        Thread exchangeThread = new Thread(() -> {
            try {
                ProxyPlatform.executeRawDnsExchange(
                        ctx,
                        cancelCount::incrementAndGet,
                        callback -> new Thread(() -> callback.onAnswer(new byte[]{5, 6}, 0)).start(),
                        40L);
            } catch (Exception ignored) {
            } finally {
                exchangeReturned.countDown();
            }
        }, "test-timeout-race");
        exchangeThread.start();

        assertTrue("callback should enter rawSuccess before timeout",
                enteredRawSuccess.await(2, TimeUnit.SECONDS));
        // Let the 40ms timeout expire while rawSuccess is still blocked.
        assertFalse("exchange must wait for in-progress rawSuccess even after timeout expires",
                exchangeReturned.await(100, TimeUnit.MILLISECONDS));

        releaseRawSuccess.countDown();
        assertTrue("exchange must return after rawSuccess finishes",
                exchangeReturned.await(2, TimeUnit.SECONDS));
        assertEquals(0, cancelCount.get());
        assertEquals(1, ctx.writeCount.get());
        assertEquals(Collections.singletonList("rawSuccess:2"), ctx.events);
    }

    @Test
    public void threadInterruptionRestoresInterruptFlagCancelsSignalAndReturnsServfail() throws Exception {
        RecordingContext ctx = new RecordingContext();
        AtomicInteger cancelCount = new AtomicInteger();
        CountDownLatch launched = new CountDownLatch(1);
        AtomicBoolean interruptFlagPreserved = new AtomicBoolean(false);
        AtomicReference<Throwable> workerFailure = new AtomicReference<>();

        Thread exchangeThread = new Thread(() -> {
            try {
                ProxyPlatform.executeRawDnsExchange(
                        ctx,
                        cancelCount::incrementAndGet,
                        callback -> launched.countDown(),
                        5_000L);
                interruptFlagPreserved.set(Thread.currentThread().isInterrupted());
            } catch (Throwable t) {
                workerFailure.set(t);
            }
        }, "test-interrupt");
        exchangeThread.start();

        assertTrue("launcher must run", launched.await(2, TimeUnit.SECONDS));
        exchangeThread.interrupt();
        exchangeThread.join(2_000L);

        assertFalse("exchange thread must exit promptly after interruption", exchangeThread.isAlive());
        assertEquals(null, workerFailure.get());
        assertTrue("interrupt flag must be restored", interruptFlagPreserved.get());
        assertEquals(1, cancelCount.get());
        assertEquals(Collections.singletonList("errorCode:" + DNS_RCODE_SERVFAIL), ctx.events);
    }

    @Test
    public void synchronousLauncherFailureCancelsSignalAndRethrows() {
        RecordingContext ctx = new RecordingContext();
        AtomicInteger cancelCount = new AtomicInteger();
        IOException expected = new IOException("rawQuery failed");

        try {
            ProxyPlatform.executeRawDnsExchange(
                    ctx,
                    cancelCount::incrementAndGet,
                    callback -> {
                        throw expected;
                    },
                    2_000L);
            fail("Expected IOException to be rethrown");
        } catch (Exception actual) {
            assertSame(expected, actual);
        }

        assertEquals(1, cancelCount.get());
        assertTrue("synchronous throw must not write to ExchangeContext", ctx.events.isEmpty());
    }

    @Test
    public void proxyPlatformWiresRawExchangeThroughHelperAndPreservesLookup() throws Exception {
        Path rel = Path.of("app/src/main/java/cn/xianhua/pocketkit/proxy/ProxyPlatform.java");
        Path file = Files.isRegularFile(rel)
                ? rel : Path.of("src/main/java/cn/xianhua/pocketkit/proxy/ProxyPlatform.java");
        String source = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);

        assertEquals(10_000L, ProxyPlatform.LOCAL_DNS_EXCHANGE_TIMEOUT_MS);
        int exchangeStart = source.indexOf("public void exchange(ExchangeContext ctx, byte[] message)");
        int lookupStart = source.indexOf("public void lookup(ExchangeContext ctx, String networkType, String domain)");
        assertTrue("exchange and lookup must exist", exchangeStart >= 0 && lookupStart > exchangeStart);

        String exchangeBody = source.substring(exchangeStart, lookupStart);
        assertTrue("exchange must delegate to executeRawDnsExchange",
                exchangeBody.contains("executeRawDnsExchange("));
        assertTrue("exchange must pass LOCAL_DNS_EXCHANGE_TIMEOUT_MS",
                exchangeBody.contains("LOCAL_DNS_EXCHANGE_TIMEOUT_MS"));

        int helperStart = source.indexOf("static void executeRawDnsExchange(");
        assertTrue("executeRawDnsExchange helper must exist", helperStart >= 0 && helperStart < exchangeStart);
        String helperBody = source.substring(helperStart, exchangeStart);
        int onCancelIdx = helperBody.indexOf("ctx.onCancel(");
        int launchIdx = helperBody.indexOf("launcher.launch(");
        assertTrue("ctx.onCancel must be registered before launcher.launch",
                onCancelIdx >= 0 && launchIdx > onCancelIdx);
    }
}
