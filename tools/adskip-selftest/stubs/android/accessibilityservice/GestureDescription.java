package android.accessibilityservice;

import android.graphics.Path;

public class GestureDescription {
    public static final class StrokeDescription {
        public final Path path;
        public final long startTime;
        public final long duration;

        public StrokeDescription(Path path, long startTime, long duration) {
            this.path = path;
            this.startTime = startTime;
            this.duration = duration;
        }
    }

    public static final class Builder {
        public Builder addStroke(StrokeDescription stroke) {
            return this;
        }

        public GestureDescription build() {
            return new GestureDescription();
        }
    }
}
