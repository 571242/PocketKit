package android.os;

public class Handler {
    private final Looper looper;

    public Handler(Looper looper) {
        if (looper == null) throw new NullPointerException("looper == null");
        this.looper = looper;
    }

    public Looper getLooper() {
        return looper;
    }

    public boolean post(Runnable r) {
        return postDelayed(r, 0L);
    }

    public boolean postDelayed(Runnable r, long delayMillis) {
        return looper.enqueue(r, SystemClock.uptimeMillis() + Math.max(0L, delayMillis));
    }

    public void removeCallbacks(Runnable r) {
        looper.removeCallbacks(r);
    }

    public void removeCallbacksAndMessages(Object token) {
        looper.removeCallbacksAndMessages(token);
    }
}
