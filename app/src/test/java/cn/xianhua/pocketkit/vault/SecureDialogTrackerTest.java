package cn.xianhua.pocketkit.vault;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Host JVM JUnit 4 tests for {@link SecureDialogTracker}.
 */
public class SecureDialogTrackerTest {

    private static final class FakeDialog implements SecureDialogTracker.ManagedDialog {
        private final String name;
        private final List<String> events;
        private boolean showing;
        private int secureFlagCount;
        private int dismissCalls;
        private Runnable onDismissCallback;
        private boolean throwOnDismiss;
        private boolean throwOnShow;

        FakeDialog(String name, List<String> events) {
            this.name = name;
            this.events = events;
        }

        @Override
        public void applySecureFlag() {
            secureFlagCount++;
            events.add(name + ":secure");
        }

        @Override
        public void setOnDismissCallback(Runnable onDismiss) {
            this.onDismissCallback = onDismiss;
        }

        @Override
        public void show() {
            if (throwOnShow) {
                throw new IllegalStateException("window token invalid");
            }
            showing = true;
            events.add(name + ":show");
        }

        @Override
        public boolean isShowing() {
            return showing;
        }

        @Override
        public void dismiss() {
            dismissCalls++;
            events.add(name + ":dismiss");
            if (throwOnDismiss) {
                showing = false;
                throw new IllegalArgumentException("View not attached to window manager");
            }
            if (showing) {
                showing = false;
                if (onDismissCallback != null) {
                    onDismissCallback.run();
                }
            }
        }

        void userDismiss() {
            dismiss();
        }
    }

    @Test
    public void appliesSecureFlagBeforeAndAfterShow() {
        SecureDialogTracker tracker = new SecureDialogTracker();
        List<String> events = new ArrayList<>();
        FakeDialog dialog = new FakeDialog("entry", events);

        tracker.showManaged(dialog, null);

        assertEquals(1, tracker.activeCount());
        assertEquals(2, dialog.secureFlagCount);
        assertEquals(Arrays.asList("entry:secure", "entry:show", "entry:secure"), events);
    }

    @Test
    public void tracksNestedDialogsDismissesAllIdempotentlyAndPreservesCallbacks() {
        SecureDialogTracker tracker = new SecureDialogTracker();
        List<String> events = new ArrayList<>();
        FakeDialog parent = new FakeDialog("parent", events);
        FakeDialog child = new FakeDialog("child", events);

        AtomicInteger parentDismissed = new AtomicInteger();
        AtomicInteger childDismissed = new AtomicInteger();

        tracker.showManaged(parent, () -> {
            parentDismissed.incrementAndGet();
            events.add("parent:callback");
        });
        tracker.showManaged(child, () -> {
            childDismissed.incrementAndGet();
            events.add("child:callback");
        });

        assertEquals(2, tracker.activeCount());
        assertTrue(parent.isShowing());
        assertTrue(child.isShowing());

        tracker.dismissAll();

        assertEquals(0, tracker.activeCount());
        assertFalse(parent.isShowing());
        assertFalse(child.isShowing());
        assertEquals(1, parent.dismissCalls);
        assertEquals(1, child.dismissCalls);
        assertEquals(1, parentDismissed.get());
        assertEquals(1, childDismissed.get());
        // Child (top-most) dismissed before parent.
        assertTrue(events.indexOf("child:dismiss") < events.indexOf("parent:dismiss"));

        // Second dismissAll() must be a no-op (idempotent).
        tracker.dismissAll();
        assertEquals(0, tracker.activeCount());
        assertEquals(1, parent.dismissCalls);
        assertEquals(1, child.dismissCalls);
        assertEquals(1, parentDismissed.get());
        assertEquals(1, childDismissed.get());
    }

    @Test
    public void userDismissUntracksDialogAndRunsCallerCallback() {
        SecureDialogTracker tracker = new SecureDialogTracker();
        List<String> events = new ArrayList<>();
        FakeDialog manualTotpDialog = new FakeDialog("manual", events);
        AtomicInteger clearedSecrets = new AtomicInteger();

        tracker.showManaged(manualTotpDialog, clearedSecrets::incrementAndGet);
        assertEquals(1, tracker.activeCount());

        manualTotpDialog.userDismiss();

        assertEquals(0, tracker.activeCount());
        assertEquals(1, clearedSecrets.get());

        // Subsequent dismissAll() must not re-invoke callback or dismiss again.
        tracker.dismissAll();
        assertEquals(1, manualTotpDialog.dismissCalls);
        assertEquals(1, clearedSecrets.get());
    }

    @Test
    public void dismissAllContinuesWhenOneDialogThrowsOnDismiss() {
        SecureDialogTracker tracker = new SecureDialogTracker();
        List<String> events = new ArrayList<>();
        FakeDialog first = new FakeDialog("first", events);
        FakeDialog second = new FakeDialog("second", events);
        second.throwOnDismiss = true;

        AtomicInteger firstCallbackCount = new AtomicInteger();
        tracker.showManaged(first, firstCallbackCount::incrementAndGet);
        tracker.showManaged(second, null);

        tracker.dismissAll();

        assertEquals(0, tracker.activeCount());
        assertFalse(first.isShowing());
        assertEquals(1, first.dismissCalls);
        assertEquals(1, second.dismissCalls);
        assertEquals(1, firstCallbackCount.get());
    }

    @Test
    public void failedShowDoesNotLeakTrackedReference() {
        SecureDialogTracker tracker = new SecureDialogTracker();
        FakeDialog broken = new FakeDialog("broken", new ArrayList<>());
        broken.throwOnShow = true;

        try {
            tracker.showManaged(broken, null);
            fail("Expected IllegalStateException from show()");
        } catch (IllegalStateException expected) {
            // expected
        }
        assertEquals(0, tracker.activeCount());
    }
}
