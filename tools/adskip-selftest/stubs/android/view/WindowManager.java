package android.view;

public class WindowManager {
    private final Display display;

    public WindowManager(int width, int height) {
        this.display = new Display(width, height);
    }

    public Display getDefaultDisplay() {
        return display;
    }
}
