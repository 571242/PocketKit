package cn.xianhua.pocketkit;

import android.app.Notification;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

/**
 * Shared guarded launcher for Android 14-16 ({@code targetSdk 36}) service starts
 * and foreground promotions.
 *
 * <p>Wraps {@link Context#startForegroundService(Intent)}, {@link Context#startService(Intent)},
 * {@link Context#stopService(Intent)}, and {@link Service#startForeground} in
 * {@code try/catch (RuntimeException)} and returns explicit {@link Result} outcomes so
 * background launch restrictions never crash the process.
 */
public final class ServiceStartGuard {

    public static final class Result {
        private static final Result OK = new Result(true, null);

        private final boolean succeeded;
        private final RuntimeException error;

        private Result(boolean succeeded, RuntimeException error) {
            this.succeeded = succeeded;
            this.error = error;
        }

        public static Result ok() {
            return OK;
        }

        public static Result blocked(RuntimeException error) {
            return new Result(false, error);
        }

        public boolean succeeded() {
            return succeeded;
        }

        public boolean isBlocked() {
            return !succeeded;
        }

        public RuntimeException error() {
            return error;
        }

        public String errorMessage() {
            if (error == null) {
                return "";
            }
            String message = error.getMessage();
            if (message != null && !message.isEmpty()) {
                return message;
            }
            return error.getClass().getSimpleName();
        }
    }

    private ServiceStartGuard() {
    }

    /**
     * Executes a service launch or foreground-promotion operation while catching any
     * {@link RuntimeException} (such as {@code ForegroundServiceStartNotAllowedException},
     * {@code IllegalStateException}, or {@code SecurityException}).
     */
    public static Result guard(Runnable operation) {
        if (operation == null) {
            return Result.blocked(new IllegalArgumentException("operation is null"));
        }
        try {
            operation.run();
            return Result.ok();
        } catch (RuntimeException error) {
            return Result.blocked(error);
        }
    }

    public static Result startForegroundService(Context context, Intent intent) {
        if (context == null || intent == null) {
            return Result.blocked(new IllegalArgumentException("context or intent is null"));
        }
        return guard(() -> context.startForegroundService(intent));
    }

    public static Result startService(Context context, Intent intent) {
        if (context == null || intent == null) {
            return Result.blocked(new IllegalArgumentException("context or intent is null"));
        }
        return guard(() -> context.startService(intent));
    }

    public static Result stopService(Context context, Intent intent) {
        if (context == null || intent == null) {
            return Result.blocked(new IllegalArgumentException("context or intent is null"));
        }
        return guard(() -> context.stopService(intent));
    }

    public static Result startForeground(
            Service service,
            int notificationId,
            Notification notification,
            int foregroundServiceType) {
        if (service == null || notification == null) {
            return Result.blocked(new IllegalArgumentException("service or notification is null"));
        }
        return guard(() -> {
            if (Build.VERSION.SDK_INT >= 34) {
                service.startForeground(notificationId, notification, foregroundServiceType);
            } else {
                service.startForeground(notificationId, notification);
            }
        });
    }
}
