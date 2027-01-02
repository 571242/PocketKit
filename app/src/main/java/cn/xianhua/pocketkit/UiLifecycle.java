package cn.xianhua.pocketkit;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Shared lifecycle-safe UI callback and external intent launch guard.
 *
 * <p>Prevents teardown crashes ({@code WindowManager.BadTokenException} / view mutations after
 * {@link Activity#finish()} or {@link Activity#onDestroy()}) and missing-handler crashes
 * ({@link ActivityNotFoundException} on restricted Android ROMs).
 */
public final class UiLifecycle {

    private static final String DEFAULT_NO_HANDLER_MESSAGE = "本机没有可以处理该操作的应用。";

    private UiLifecycle() {
    }

    /**
     * Returns {@code true} only when {@code activity} is non-null, not finishing, and not destroyed.
     */
    public static boolean isAlive(Activity activity) {
        return activity != null && !activity.isFinishing() && !activity.isDestroyed();
    }

    /**
     * Runs {@code action} on {@code activity}'s UI thread only when the activity is alive both
     * when scheduled and when the callback actually runs on the main thread.
     *
     * @return {@code true} if the callback was scheduled on the UI thread, {@code false} if dropped.
     */
    public static boolean runIfAlive(Activity activity, Runnable action) {
        if (activity == null || action == null) {
            return false;
        }
        return runIfAlive(
                () -> isAlive(activity),
                activity::runOnUiThread,
                action);
    }

    /**
     * Pure-Java core for {@link #runIfAlive(Activity, Runnable)} to allow deterministic unit tests
     * without an Android runtime.
     */
    static boolean runIfAlive(
            BooleanSupplier aliveCheck,
            Consumer<Runnable> uiPoster,
            Runnable action) {
        if (aliveCheck == null || uiPoster == null || action == null) {
            return false;
        }
        if (!aliveCheck.getAsBoolean()) {
            return false;
        }
        uiPoster.accept(() -> {
            if (aliveCheck.getAsBoolean()) {
                action.run();
            }
        });
        return true;
    }

    /**
     * Launches an external activity for result while catching {@link ActivityNotFoundException}
     * (and {@link SecurityException}). On failure, runs {@code onFailureCleanup} to clear pending
     * callback state and reports a user-readable error to {@code onFailure}.
     *
     * @return {@code true} if the activity launch succeeded, {@code false} otherwise.
     */
    public static boolean startActivityForResultSafe(
            Activity activity,
            Intent intent,
            int requestCode,
            Runnable onFailureCleanup,
            Consumer<Throwable> onFailure) {
        if (activity == null || intent == null) {
            runCleanup(onFailureCleanup);
            deliverError(onFailure, new IllegalStateException(DEFAULT_NO_HANDLER_MESSAGE));
            return false;
        }
        if (!isAlive(activity)) {
            runCleanup(onFailureCleanup);
            return false;
        }
        return startActivityForResultSafe(
                () -> activity.startActivityForResult(intent, requestCode),
                onFailureCleanup,
                onFailure);
    }

    /**
     * Pure-Java core for {@link #startActivityForResultSafe(Activity, Intent, int, Runnable, Consumer)}.
     */
    static boolean startActivityForResultSafe(
            Runnable launcher,
            Runnable onFailureCleanup,
            Consumer<Throwable> onFailure) {
        if (launcher == null) {
            runCleanup(onFailureCleanup);
            deliverError(onFailure, new IllegalStateException(DEFAULT_NO_HANDLER_MESSAGE));
            return false;
        }
        try {
            launcher.run();
            return true;
        } catch (ActivityNotFoundException ex) {
            runCleanup(onFailureCleanup);
            deliverError(onFailure, wrapNoHandlerError(ex));
            return false;
        } catch (SecurityException ex) {
            runCleanup(onFailureCleanup);
            deliverError(onFailure, ex);
            return false;
        }
    }

    static IllegalStateException wrapNoHandlerError(ActivityNotFoundException ex) {
        String detail = ex == null ? null : ex.getMessage();
        if (detail == null || detail.trim().isEmpty()) {
            return new IllegalStateException(DEFAULT_NO_HANDLER_MESSAGE, ex);
        }
        return new IllegalStateException("本机没有可以处理该操作的应用（" + detail.trim() + "）。", ex);
    }

    private static void runCleanup(Runnable onFailureCleanup) {
        if (onFailureCleanup != null) {
            onFailureCleanup.run();
        }
    }

    private static void deliverError(Consumer<Throwable> onFailure, Throwable error) {
        if (onFailure != null && error != null) {
            onFailure.accept(error);
        }
    }
}
