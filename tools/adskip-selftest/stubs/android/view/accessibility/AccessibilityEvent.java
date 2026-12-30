package android.view.accessibility;

public class AccessibilityEvent {
    public static final int TYPE_WINDOW_STATE_CHANGED = 32;
    public static final int TYPE_WINDOW_CONTENT_CHANGED = 2048;

    private int eventType;
    private CharSequence packageName;
    private CharSequence className;
    private boolean recycled;

    public AccessibilityEvent(int eventType, CharSequence packageName, CharSequence className) {
        this.eventType = eventType;
        this.packageName = packageName;
        this.className = className;
    }

    public int getEventType() {
        checkNotRecycled();
        return eventType;
    }

    public CharSequence getPackageName() {
        checkNotRecycled();
        return packageName;
    }

    public CharSequence getClassName() {
        checkNotRecycled();
        return className;
    }

    public void mutateAndRecycle() {
        this.eventType = -1;
        this.packageName = "RECYCLED_EVENT";
        this.className = "RECYCLED_CLASS";
        this.recycled = true;
    }

    private void checkNotRecycled() {
        if (recycled) throw new IllegalStateException("AccessibilityEvent accessed after recycle/return!");
    }
}
