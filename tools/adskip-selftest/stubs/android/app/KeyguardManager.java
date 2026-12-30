package android.app;

public class KeyguardManager {
    private volatile boolean locked;

    public boolean isKeyguardLocked() {
        return locked;
    }

    public void setLocked(boolean locked) {
        this.locked = locked;
    }
}
