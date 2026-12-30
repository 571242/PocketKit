package android.os;

import java.util.Comparator;
import java.util.PriorityQueue;
import java.util.concurrent.CountDownLatch;

public class Looper {
    private static volatile Looper mainLooper;
    private static final ThreadLocal<Looper> THREAD_LOCAL = new ThreadLocal<>();

    private final Thread thread;
    private final Object lock = new Object();
    private final PriorityQueue<Task> queue = new PriorityQueue<>(Comparator.comparingLong((Task t) -> t.when).thenComparingLong(t -> t.seq));
    private long seqCounter;
    private boolean quitting;
    private boolean quitSafely;

    private Looper(Thread thread) {
        this.thread = thread;
    }

    public static void prepare() {
        if (THREAD_LOCAL.get() != null) throw new RuntimeException("Only one Looper may be created per thread");
        THREAD_LOCAL.set(new Looper(Thread.currentThread()));
    }

    public static synchronized void prepareMainLooper() {
        if (mainLooper != null) return;
        Looper looper = new Looper(Thread.currentThread());
        THREAD_LOCAL.set(looper);
        mainLooper = looper;
    }

    public static synchronized void initMainLooperOnThread(Thread t, Looper looper) {
        mainLooper = looper;
    }

    public static Looper getMainLooper() {
        return mainLooper;
    }

    public static Looper myLooper() {
        return THREAD_LOCAL.get();
    }

    public Thread getThread() {
        return thread;
    }

    public boolean isCurrentThread() {
        return Thread.currentThread() == thread;
    }

    boolean enqueue(Runnable r, long uptimeMillis) {
        synchronized (lock) {
            if (quitting) return false;
            queue.add(new Task(r, uptimeMillis, ++seqCounter));
            lock.notifyAll();
            return true;
        }
    }

    void removeCallbacks(Runnable r) {
        synchronized (lock) {
            queue.removeIf(t -> t.runnable == r);
        }
    }

    void removeCallbacksAndMessages(Object token) {
        synchronized (lock) {
            if (token == null) queue.clear();
        }
    }

    public void quit() {
        synchronized (lock) {
            quitting = true;
            quitSafely = false;
            queue.clear();
            lock.notifyAll();
        }
    }

    public void quitSafely() {
        synchronized (lock) {
            quitting = true;
            quitSafely = true;
            long now = SystemClock.uptimeMillis();
            queue.removeIf(t -> t.when > now);
            lock.notifyAll();
        }
    }

    public static void loop() {
        Looper me = myLooper();
        if (me == null) throw new RuntimeException("No Looper; Looper.prepare() wasn't called on this thread.");
        for (;;) {
            Task next;
            synchronized (me.lock) {
                for (;;) {
                    if (me.quitting && (!me.quitSafely || me.queue.isEmpty())) {
                        return;
                    }
                    Task head = me.queue.peek();
                    if (head == null) {
                        try { me.lock.wait(); } catch (InterruptedException ignored) {}
                        continue;
                    }
                    long now = SystemClock.uptimeMillis();
                    long waitMs = head.when - now;
                    if (waitMs <= 0) {
                        next = me.queue.poll();
                        break;
                    }
                    try { me.lock.wait(waitMs); } catch (InterruptedException ignored) {}
                }
            }
            if (next != null) {
                next.runnable.run();
            }
        }
    }

    public static Looper startDedicatedMainLooper() throws InterruptedException {
        CountDownLatch ready = new CountDownLatch(1);
        final Looper[] holder = new Looper[1];
        Thread t = new Thread(() -> {
            prepare();
            holder[0] = myLooper();
            mainLooper = holder[0];
            ready.countDown();
            loop();
        }, "Test-MainLooper");
        t.setDaemon(true);
        t.start();
        ready.await();
        return holder[0];
    }

    private static final class Task {
        final Runnable runnable;
        final long when;
        final long seq;
        Task(Runnable runnable, long when, long seq) {
            this.runnable = runnable;
            this.when = when;
            this.seq = seq;
        }
    }
}
