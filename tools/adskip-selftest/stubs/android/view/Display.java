package android.view;

import android.util.DisplayMetrics;

public class Display {
    private final int width;
    private final int height;

    public Display(int width, int height) {
        this.width = width;
        this.height = height;
    }

    public void getRealMetrics(DisplayMetrics outMetrics) {
        outMetrics.widthPixels = width;
        outMetrics.heightPixels = height;
    }
}
