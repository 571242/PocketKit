package cn.xianhua.pocketkit.vault;

import android.app.AlertDialog;
import android.content.DialogInterface;
import android.view.Window;
import android.view.WindowManager;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Tracks active {@link AlertDialog} instances for a single Activity, enforces
 * {@link WindowManager.LayoutParams#FLAG_SECURE} before and after {@code show()},
 * chains optional caller dismiss callbacks without overwriting them, and safely
 * dismisses all open dialogs on vault lock or Activity teardown.
 */
public final class SecureDialogTracker {

    /**
     * Minimal abstraction over a dialog instance so tracking, {@code FLAG_SECURE} enforcement,
     * nested dialog dismissal, and dismiss-callback chaining can be tested deterministically
     * on the host JVM without Android runtime stubs.
     */
    interface ManagedDialog {
        void applySecureFlag();

        void setOnDismissCallback(Runnable onDismiss);

        void show();

        boolean isShowing();

        void dismiss();
    }

    private final Set<ManagedDialog> activeDialogs = new LinkedHashSet<>();

    /**
     * Applies {@link WindowManager.LayoutParams#FLAG_SECURE}, tracks {@code dialog}, and shows it.
     */
    public void show(AlertDialog dialog) {
        show(dialog, null);
    }

    /**
     * Applies {@link WindowManager.LayoutParams#FLAG_SECURE}, tracks {@code dialog}, chains
     * {@code onDismiss} with internal untracking, and shows {@code dialog}.
     */
    public void show(AlertDialog dialog, DialogInterface.OnDismissListener onDismiss) {
        if (dialog == null) {
            return;
        }
        ManagedDialog managed = new AlertDialogAdapter(dialog);
        Runnable callback = onDismiss == null ? null : () -> onDismiss.onDismiss(dialog);
        showManaged(managed, callback);
    }

    /** Package-private entry point for deterministic host-JVM unit tests. */
    void showManaged(ManagedDialog dialog, Runnable onDismiss) {
        if (dialog == null) {
            return;
        }
        dialog.setOnDismissCallback(() -> {
            activeDialogs.remove(dialog);
            if (onDismiss != null) {
                onDismiss.run();
            }
        });
        dialog.applySecureFlag();
        activeDialogs.add(dialog);
        try {
            dialog.show();
            dialog.applySecureFlag();
        } catch (RuntimeException ex) {
            activeDialogs.remove(dialog);
            throw ex;
        }
    }

    /**
     * Safely dismisses all currently tracked dialogs in LIFO order.
     * Idempotent and resilient to re-entrant dismiss callbacks or detached windows.
     */
    public void dismissAll() {
        List<ManagedDialog> snapshot = new ArrayList<>(activeDialogs);
        activeDialogs.clear();
        for (int i = snapshot.size() - 1; i >= 0; i--) {
            ManagedDialog dialog = snapshot.get(i);
            try {
                if (dialog.isShowing()) {
                    dialog.dismiss();
                }
            } catch (RuntimeException ignored) {
                // Dialog window may already be detached during teardown.
            }
        }
    }

    /** Returns the number of currently tracked dialogs. */
    public int activeCount() {
        return activeDialogs.size();
    }

    private static final class AlertDialogAdapter implements ManagedDialog {
        private final AlertDialog dialog;

        AlertDialogAdapter(AlertDialog dialog) {
            this.dialog = dialog;
        }

        @Override
        public void applySecureFlag() {
            Window window = dialog.getWindow();
            if (window != null) {
                window.addFlags(WindowManager.LayoutParams.FLAG_SECURE);
            }
        }

        @Override
        public void setOnDismissCallback(Runnable onDismiss) {
            dialog.setOnDismissListener(d -> {
                if (onDismiss != null) {
                    onDismiss.run();
                }
            });
        }

        @Override
        public void show() {
            dialog.show();
        }

        @Override
        public boolean isShowing() {
            return dialog.isShowing();
        }

        @Override
        public void dismiss() {
            dialog.dismiss();
        }
    }
}
