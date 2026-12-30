package cn.xianhua.pocketkit;

import android.annotation.TargetApi;
import android.app.Activity;
import android.app.Dialog;
import android.os.Build;
import android.view.KeyEvent;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * Shared pure-Java bridge for Android 13+ (API 33+) predictive back dispatch
 * ({@link OnBackInvokedDispatcher}) with clean API 26–32 fallbacks.
 */
public final class PredictiveBackBridge {

    /**
     * Back-interception callback for dialogs.
     * Return {@code true} if the back event was consumed, or {@code false} to allow dismissal.
     */
    @FunctionalInterface
    public interface BackInterceptor {
        boolean onBack();
    }

    /** Idempotent handle for unregistering an active back callback. */
    @FunctionalInterface
    public interface Handle {
        Handle NOOP = () -> {};

        void unregister();
    }

    private PredictiveBackBridge() {}

    /**
     * Registers an {@link OnBackInvokedCallback} on {@code activity} when running on API 33+.
     * Returns {@link Handle#NOOP} on API 26–32 or when arguments are null.
     */
    public static Handle register(Activity activity, Runnable onBack) {
        if (activity == null || onBack == null || Build.VERSION.SDK_INT < 33) {
            return Handle.NOOP;
        }
        return Api33.register(activity, onBack);
    }

    /**
     * Synchronizes dynamic API 33+ back interception for an {@link Activity}.
     * Registers when {@code shouldIntercept} is true and no callback is currently active;
     * unregisters when {@code shouldIntercept} is false so the platform can play native
     * predictive back exit previews.
     */
    public static Handle sync(Activity activity, Handle current, boolean shouldIntercept, Runnable onBack) {
        return sync(Build.VERSION.SDK_INT >= 33, current, shouldIntercept, () -> register(activity, onBack));
    }

    /** Package-private testable state-transition core for {@link #sync}. */
    static Handle sync(boolean api33OrHigher, Handle current, boolean shouldIntercept, Supplier<Handle> registrar) {
        if (!api33OrHigher) {
            return Handle.NOOP;
        }
        if (shouldIntercept) {
            if (current != null && current != Handle.NOOP) {
                return current;
            }
            if (registrar == null) {
                return Handle.NOOP;
            }
            Handle registered = registrar.get();
            return registered == null ? Handle.NOOP : registered;
        }
        return unregister(current);
    }

    /** Null-safe unregister helper that always returns {@link Handle#NOOP}. */
    public static Handle unregister(Handle handle) {
        if (handle != null && handle != Handle.NOOP) {
            handle.unregister();
        }
        return Handle.NOOP;
    }

    /**
     * Wires a dialog back interceptor across both API 33+ ({@link OnBackInvokedDispatcher})
     * and API 26–32 ({@link Dialog#setOnKeyListener} for {@link KeyEvent#KEYCODE_BACK}).
     * Callers must invoke {@link Handle#unregister()} from the dialog's dismiss listener.
     */
    public static Handle attachDialog(Dialog dialog, BackInterceptor onBack) {
        if (dialog == null || onBack == null) {
            return Handle.NOOP;
        }
        if (Build.VERSION.SDK_INT >= 33) {
            return Api33.register(dialog, () -> {
                if (!onBack.onBack() && dialog.isShowing()) {
                    dialog.dismiss();
                }
            });
        }
        dialog.setOnKeyListener((d, keyCode, event) ->
                keyCode == KeyEvent.KEYCODE_BACK
                        && event != null
                        && event.getAction() == KeyEvent.ACTION_UP
                        && onBack.onBack());
        return Handle.NOOP;
    }

    @TargetApi(33)
    private static final class Api33 {
        static Handle register(Activity activity, Runnable onBack) {
            return registerOnDispatcher(activity.getOnBackInvokedDispatcher(), onBack);
        }

        static Handle register(Dialog dialog, Runnable onBack) {
            return registerOnDispatcher(dialog.getOnBackInvokedDispatcher(), onBack);
        }

        private static Handle registerOnDispatcher(OnBackInvokedDispatcher dispatcher, Runnable onBack) {
            if (dispatcher == null) {
                return Handle.NOOP;
            }
            OnBackInvokedCallback callback = onBack::run;
            dispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback);
            AtomicBoolean unregistered = new AtomicBoolean(false);
            return () -> {
                if (unregistered.compareAndSet(false, true)) {
                    dispatcher.unregisterOnBackInvokedCallback(callback);
                }
            };
        }
    }
}
