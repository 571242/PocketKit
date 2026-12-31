package cn.xianhua.pocketkit.voice;

/** Pluggable PCM processor shared by the local streaming DSP workbench and overlay. */
public interface VoiceProcessor {
    float MIN_PITCH_SEMITONES = -12f;
    float MAX_PITCH_SEMITONES = 12f;
    float MIN_SPEED = 0.25f;
    float MAX_SPEED = 4.0f;

    float[] process(float[] mono, int sampleRate, Params params, Cancellation cancel) throws Exception;

    /** Sample rate of process() output; most processors preserve the input rate. */
    default int outputSampleRate(int inputSampleRate) { return inputSampleRate; }

    /** Engines holding native resources release them here. */
    default void close() { }

    enum Preset {
        ORIGINAL("原声"),
        CLEAR("清亮"),
        DEEP("低沉"),
        ROBOT("机器人"),
        CHIPMUNK("花栗鼠"),
        ECHO_REVERB("回声混响"),
        RADIO_TELEPHONE("收音机/电话"),
        CHORUS("合唱");

        private final String label;

        Preset(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }

        public static String[] labels() {
            Preset[] all = values();
            String[] names = new String[all.length];
            for (int i = 0; i < all.length; i++) names[i] = all[i].label;
            return names;
        }

        public static Preset fromIndex(int index) {
            Preset[] all = values();
            if (index < 0 || index >= all.length) return ORIGINAL;
            return all[index];
        }
    }

    final class Params {
        public final Preset preset;
        public final float pitchSemitones;
        public final float speed;

        public Params(Preset preset, float pitchSemitones, float speed) {
            if (preset == null) throw new IllegalArgumentException("缺少效果预设");
            if (!Float.isFinite(pitchSemitones)
                    || pitchSemitones < MIN_PITCH_SEMITONES || pitchSemitones > MAX_PITCH_SEMITONES) {
                throw new IllegalArgumentException("音调应在 -12.0 到 +12.0 半音之间");
            }
            if (!Float.isFinite(speed) || speed < MIN_SPEED || speed > MAX_SPEED) {
                throw new IllegalArgumentException("速度应在 0.25 到 4.00 之间");
            }
            this.preset = preset;
            this.pitchSemitones = pitchSemitones;
            this.speed = speed;
        }
    }

    interface ProgressListener {
        void onProgress(long processedFrames, long totalFrames);
    }

    interface Cancellation {
        boolean isCancelled();

        default void throwIfCancelled() throws CancelledException {
            if (isCancelled() || Thread.currentThread().isInterrupted()) throw new CancelledException();
        }
    }

    final class CancelledException extends Exception {
        public CancelledException() { super("任务已取消"); }
    }
}
