package android.view.accessibility;

import android.graphics.Rect;
import android.os.Looper;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

public class AccessibilityNodeInfo {
    public static final int ACTION_CLICK = 16;

    public static final AtomicInteger LIVE_NODES = new AtomicInteger();
    public static final AtomicInteger TOTAL_OBTAINED = new AtomicInteger();
    public static final AtomicInteger TOTAL_RECYCLED = new AtomicInteger();
    public static final AtomicInteger MAIN_THREAD_IPC_CALLS = new AtomicInteger();
    public static volatile long ipcDelayNanos = 0L;
    public static volatile Runnable onNodeVisit = null;

    private final String packageName;
    private final String viewId;
    private final CharSequence text;
    private final CharSequence contentDescription;
    private final Rect bounds;
    private final boolean visibleToUser;
    private final boolean enabled;
    private final boolean clickable;
    private final boolean password;
    private final boolean editable;
    private final boolean acceptClick;
    private final List<AccessibilityNodeInfo> children;
    private AccessibilityNodeInfo parent;
    private boolean recycled;

    public static void resetCounters() {
        LIVE_NODES.set(0);
        TOTAL_OBTAINED.set(0);
        TOTAL_RECYCLED.set(0);
        MAIN_THREAD_IPC_CALLS.set(0);
        ipcDelayNanos = 0L;
        onNodeVisit = null;
    }

    public AccessibilityNodeInfo(
            String packageName,
            String viewId,
            CharSequence text,
            CharSequence contentDescription,
            Rect bounds,
            boolean visibleToUser,
            boolean enabled,
            boolean clickable,
            boolean password,
            boolean editable,
            boolean acceptClick) {
        this.packageName = packageName;
        this.viewId = viewId;
        this.text = text;
        this.contentDescription = contentDescription;
        this.bounds = new Rect(bounds.left, bounds.top, bounds.right, bounds.bottom);
        this.visibleToUser = visibleToUser;
        this.enabled = enabled;
        this.clickable = clickable;
        this.password = password;
        this.editable = editable;
        this.acceptClick = acceptClick;
        this.children = new ArrayList<>();
    }

    private AccessibilityNodeInfo(AccessibilityNodeInfo template, boolean countAsObtained) {
        this.packageName = template.packageName;
        this.viewId = template.viewId;
        this.text = template.text;
        this.contentDescription = template.contentDescription;
        this.bounds = new Rect(template.bounds.left, template.bounds.top, template.bounds.right, template.bounds.bottom);
        this.visibleToUser = template.visibleToUser;
        this.enabled = template.enabled;
        this.clickable = template.clickable;
        this.password = template.password;
        this.editable = template.editable;
        this.acceptClick = template.acceptClick;
        this.children = template.children;
        this.parent = template.parent;
        if (countAsObtained) {
            LIVE_NODES.incrementAndGet();
            TOTAL_OBTAINED.incrementAndGet();
        }
    }

    public void addChild(AccessibilityNodeInfo child) {
        child.parent = this;
        children.add(child);
    }

    public AccessibilityNodeInfo copyObtained() {
        return new AccessibilityNodeInfo(this, true);
    }

    public static AccessibilityNodeInfo obtain(AccessibilityNodeInfo info) {
        if (info == null) return null;
        return new AccessibilityNodeInfo(info, true);
    }

    private static void recordIpc() {
        if (Looper.myLooper() != null && Looper.myLooper() == Looper.getMainLooper()) {
            MAIN_THREAD_IPC_CALLS.incrementAndGet();
        }
        long delay = ipcDelayNanos;
        if (delay > 0L) {
            long end = System.nanoTime() + delay;
            while (System.nanoTime() < end) {
                // simulate synchronous Binder IPC latency
            }
        }
    }

    public boolean isVisibleToUser() {
        recordIpc();
        Runnable hook = onNodeVisit;
        if (hook != null) hook.run();
        return visibleToUser;
    }

    public boolean isEnabled() { return enabled; }
    public boolean isClickable() { return clickable; }
    public boolean isPassword() { return password; }
    public boolean isEditable() { return editable; }
    public CharSequence getPackageName() { return packageName; }
    public String getViewIdResourceName() { return viewId; }
    public CharSequence getText() { return text; }
    public CharSequence getContentDescription() { return contentDescription; }
    public void getBoundsInScreen(Rect outBounds) { outBounds.set(bounds); }

    public int getChildCount() {
        return children.size();
    }

    public AccessibilityNodeInfo getChild(int index) {
        recordIpc();
        return children.get(index).copyObtained();
    }

    public AccessibilityNodeInfo getParent() {
        recordIpc();
        return parent == null ? null : parent.copyObtained();
    }

    public boolean refresh() {
        recordIpc();
        return true;
    }

    public boolean performAction(int action) {
        recordIpc();
        return action == ACTION_CLICK && acceptClick;
    }

    public void recycle() {
        if (recycled) throw new IllegalStateException("AccessibilityNodeInfo double-recycled!");
        recycled = true;
        LIVE_NODES.decrementAndGet();
        TOTAL_RECYCLED.incrementAndGet();
    }
}
