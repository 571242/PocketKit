package cn.xianhua.pocketkit.automation;

public final class AutomationRuntime {
    private static volatile boolean active;

    public static boolean isActive() {
        return active;
    }

    public static void setActive(boolean value) {
        active = value;
    }
}
