package android.accessibilityservice;

import android.content.Context;
import android.os.Handler;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import java.util.Collections;
import java.util.List;

public class AccessibilityService extends Context {
    public static abstract class GestureResultCallback {
        public void onCompleted(GestureDescription gestureDescription) {}
        public void onCancelled(GestureDescription gestureDescription) {}
    }

    public AccessibilityNodeInfo getRootInActiveWindow() {
        return null;
    }

    public List<AccessibilityWindowInfo> getWindows() {
        return Collections.emptyList();
    }

    public boolean dispatchGesture(GestureDescription gesture, GestureResultCallback callback, Handler handler) {
        return false;
    }
}
