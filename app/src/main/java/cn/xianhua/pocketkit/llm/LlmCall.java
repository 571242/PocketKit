package cn.xianhua.pocketkit.llm;

import java.net.HttpURLConnection;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Cancellation handle for an active {@link OpenAiClient} streaming call.
 *
 * <p>{@link #cancel()} is idempotent and safe to invoke from any thread (including the Android
 * main thread): it sets an atomic cancellation flag and disconnects the active
 * {@link HttpURLConnection} from a short-lived daemon thread to unblock pending stream reads.
 */
public final class LlmCall {

    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    private final AtomicReference<HttpURLConnection> connectionRef = new AtomicReference<>();

    public LlmCall() {
    }

    public boolean isCancelled() {
        return cancelled.get();
    }

    /**
     * Marks this call as cancelled and triggers {@link HttpURLConnection#disconnect()} on a
     * background daemon thread if a connection is currently active.
     */
    public void cancel() {
        if (!cancelled.compareAndSet(false, true)) {
            return;
        }
        HttpURLConnection connection = connectionRef.getAndSet(null);
        if (connection != null) {
            disconnectAsync(connection);
        }
    }

    void attachConnection(HttpURLConnection connection) {
        if (connection == null) {
            return;
        }
        connectionRef.set(connection);
        if (cancelled.get()) {
            HttpURLConnection active = connectionRef.getAndSet(null);
            if (active != null) {
                disconnectQuietly(active);
            }
        }
    }

    void clearConnection(HttpURLConnection connection) {
        connectionRef.compareAndSet(connection, null);
    }

    private static void disconnectAsync(HttpURLConnection connection) {
        Thread thread = new Thread(() -> disconnectQuietly(connection), "pocketkit-llm-cancel");
        thread.setDaemon(true);
        thread.start();
    }

    private static void disconnectQuietly(HttpURLConnection connection) {
        try {
            connection.disconnect();
        } catch (Throwable ignored) {
            // Best-effort abort for HttpURLConnection.
        }
    }
}
