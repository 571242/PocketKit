package android.view.accessibility;

public class AccessibilityWindowInfo {
    public static final int TYPE_APPLICATION = 1;

    private final int type;
    private final AccessibilityNodeInfo root;

    public AccessibilityWindowInfo(int type, AccessibilityNodeInfo root) {
        this.type = type;
        this.root = root;
    }

    public int getType() {
        return type;
    }

    public AccessibilityNodeInfo getRoot() {
        return root == null ? null : root.copyObtained();
    }
}
