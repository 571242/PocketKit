package cn.xianhua.pocketkit.voice;

import java.io.IOException;
import java.util.Arrays;

/**
 * Pure-Java streaming stereo/mono voice DSP engine.
 * Combines streaming WSOLA time-stretching, windowed-sinc anti-aliased resampling,
 * and a modular {@link DspNode} chain supporting 8 voice presets, gain, fades, peak normalization,
 * and safe soft clipping.
 */
public final class DspVoiceProcessor implements VoiceProcessor {
    private static final int CHUNK_FRAMES = 4096;

    @Override
    public float[] process(float[] mono, int sampleRate, Params params, Cancellation cancel) throws Exception {
        if (mono == null || mono.length == 0) throw new IllegalArgumentException("没有可处理的音频");
        if (sampleRate < 8000 || sampleRate > 48000) throw new IllegalArgumentException("仅支持 8–48 kHz 音频");
        if (params == null) throw new IllegalArgumentException("缺少处理参数");
        if (cancel != null) cancel.throwIfCancelled();

        PcmFrameSource memSource = new MemoryMonoSource(mono, sampleRate);
        int expected = Math.max(1, (int) Math.round(mono.length / (double) params.speed));
        GrowingFloatSink sink = new GrowingFloatSink(expected);
        processToSink(memSource, params, DspNodes.MasterSettings.neutral(), sink, null, cancel);
        float[] result = sink.toArray();
        // Normalize peak only if exceeding safe headroom (soft clip already guarantees [-1, 1])
        float peak = 0f;
        for (int i = 0; i < result.length; i++) {
            if ((i & 8191) == 0 && cancel != null) cancel.throwIfCancelled();
            if (!Float.isFinite(result[i])) result[i] = 0f;
            peak = Math.max(peak, Math.abs(result[i]));
        }
        if (peak > 0.98f) {
            float g = 0.98f / peak;
            for (int i = 0; i < result.length; i++) result[i] = clamp(result[i] * g, -1f, 1f);
        }
        return result;
    }

    /**
     * Streams stereo or mono audio from {@code source} through pitch/speed + preset DSP graph +
     * master gain/fades/normalization/soft-clip into disk-backed {@code dest} with bounded heap.
     */
    public long processStream(PcmFrameSource source, PcmTrackStore dest, Params params,
                              DspNodes.MasterSettings master, ProgressListener progress,
                              Cancellation cancel) throws Exception {
        if (source == null || source.totalFrames() <= 0) throw new IllegalArgumentException("没有可处理的音频");
        if (dest == null) throw new IllegalArgumentException("缺少输出音频存储");
        if (params == null) throw new IllegalArgumentException("缺少处理参数");
        if (cancel != null) cancel.throwIfCancelled();

        DspNodes.MasterSettings effectiveMaster = master == null ? DspNodes.MasterSettings.neutral() : master;

        if (!effectiveMaster.normalizePeak) {
            return processToSink(source, params, effectiveMaster, dest::appendInterleavedFloats, progress, cancel);
        }

        // Two-pass streaming peak normalization using a bounded temporary PcmTrackStore:
        // Pass 1 renders preset + pitch/speed + fades/gain to temp store (tracking global peak for free).
        // Pass 2 streams temp store through LinearScaleNode + SoftClipNode into dest.
        PcmTrackStore temp = PcmTrackStore.create(
                dest.backingFile().getParentFile().getParentFile(),
                dest.sampleRate(),
                dest.channels());
        try {
            long rendered = processToSink(source, params,
                    new DspNodes.MasterSettings(effectiveMaster.gainDb, effectiveMaster.fadeInSeconds,
                            effectiveMaster.fadeOutSeconds, effectiveMaster.fadeCurve, false),
                    temp::appendInterleavedFloats,
                    progress == null ? null : (done, tot) -> progress.onProgress(done / 2, tot),
                    cancel);

            float peak = temp.globalPeak();
            float scale = peak > 1e-5f ? (0.95f / peak) : 1f;
            DspNodes.DspChain normChain = new DspNodes.DspChain()
                    .add(new DspNodes.LinearScaleNode(scale))
                    .add(new DspNodes.SoftClipNode());
            normChain.configure(temp.sampleRate(), temp.channels());

            float[] buf = new float[CHUNK_FRAMES * temp.channels()];
            long pos = 0;
            while (pos < rendered) {
                if (cancel != null) cancel.throwIfCancelled();
                int toRead = (int) Math.min(CHUNK_FRAMES, rendered - pos);
                int read = temp.readFrames(pos, buf, toRead);
                if (read <= 0) break;
                normChain.process(buf, read, pos, rendered);
                dest.appendInterleavedFloats(buf, read);
                pos += read;
                if (progress != null) progress.onProgress(rendered / 2 + pos / 2, rendered);
            }
            return pos;
        } finally {
            temp.close();
        }
    }

    private long processToSink(PcmFrameSource source, Params params, DspNodes.MasterSettings master,
                               StreamingPitchSpeedProcessor.FrameSink sink,
                               ProgressListener progress, Cancellation cancel) throws Exception {
        int sampleRate = source.sampleRate();
        int channels = source.channels();
        if (sampleRate < 8000 || sampleRate > 48000) throw new IllegalArgumentException("仅支持 8–48 kHz 音频");

        float presetPitch = presetPitchOffset(params.preset);
        float totalSemitones = clamp(params.pitchSemitones + presetPitch, -16f, 16f);
        long expectedOutFrames = Math.max(1L, Math.round(source.totalFrames() / (double) params.speed));

        DspNodes.DspChain chain = buildDspChain(params.preset, master);
        chain.configure(sampleRate, channels);

        final long[] writtenFrames = { 0L };
        StreamingPitchSpeedProcessor.FrameSink chainedSink = (interleaved, frames) -> {
            chain.process(interleaved, frames, writtenFrames[0], expectedOutFrames);
            sink.writeFrames(interleaved, frames);
            writtenFrames[0] += frames;
        };

        return StreamingPitchSpeedProcessor.process(
                source, totalSemitones, params.speed, chainedSink, progress, cancel);
    }

    public static DspNodes.DspChain buildDspChain(Preset preset, DspNodes.MasterSettings master) {
        DspNodes.DspChain chain = new DspNodes.DspChain();
        switch (preset) {
            case CLEAR:
                chain.add(new DspNodes.BiquadNode(DspNodes.BiquadNode.Type.HIGHPASS, 110f, 0.707f, 0f));
                chain.add(new DspNodes.BiquadNode(DspNodes.BiquadNode.Type.PEAKING, 3200f, 1.1f, 4.0f));
                chain.add(new DspNodes.BiquadNode(DspNodes.BiquadNode.Type.HIGHSHELF, 7500f, 0.707f, 2.0f));
                break;
            case DEEP:
                chain.add(new DspNodes.BiquadNode(DspNodes.BiquadNode.Type.LOWSHELF, 190f, 0.707f, 4.5f));
                chain.add(new DspNodes.BiquadNode(DspNodes.BiquadNode.Type.LOWPASS, 3200f, 0.707f, 0f));
                break;
            case ROBOT:
                chain.add(new DspNodes.BiquadNode(DspNodes.BiquadNode.Type.BANDPASS, 1100f, 0.7f, 0f));
                chain.add(new DspNodes.RingModNode(72.0, 0.85f));
                chain.add(new DspNodes.BiquadNode(DspNodes.BiquadNode.Type.PEAKING, 2200f, 1.4f, 3.0f));
                break;
            case CHIPMUNK:
                chain.add(new DspNodes.BiquadNode(DspNodes.BiquadNode.Type.HIGHPASS, 220f, 0.707f, 0f));
                chain.add(new DspNodes.BiquadNode(DspNodes.BiquadNode.Type.HIGHSHELF, 2600f, 0.8f, 4.0f));
                break;
            case ECHO_REVERB:
                chain.add(new DspNodes.DelayReverbNode(0.55f, 0.52f));
                break;
            case RADIO_TELEPHONE:
                chain.add(new DspNodes.BiquadNode(DspNodes.BiquadNode.Type.HIGHPASS, 320f, 0.85f, 0f));
                chain.add(new DspNodes.BiquadNode(DspNodes.BiquadNode.Type.LOWPASS, 3100f, 0.85f, 0f));
                chain.add(new DspNodes.BiquadNode(DspNodes.BiquadNode.Type.PEAKING, 1450f, 1.5f, 5.0f));
                chain.add(new DspNodes.DriveNode(2.2f));
                break;
            case CHORUS:
                chain.add(new DspNodes.ChorusNode(1.35f, 16f, 4.5f, 0.58f));
                break;
            case ORIGINAL:
            default:
                break;
        }
        if (master != null) {
            if (Math.abs(master.gainDb) > 1e-4f) {
                chain.add(new DspNodes.GainNode(master.gainDb));
            }
            if (master.fadeInSeconds > 0f || master.fadeOutSeconds > 0f) {
                chain.add(new DspNodes.FadeNode(master.fadeInSeconds, master.fadeOutSeconds, master.fadeCurve));
            }
        }
        chain.add(new DspNodes.SoftClipNode());
        return chain;
    }

    static float presetPitchOffset(Preset preset) {
        switch (preset) {
            case CLEAR: return 1.0f;
            case DEEP: return -3.0f;
            case CHIPMUNK: return 6.0f;
            default: return 0.0f;
        }
    }

    private static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }

    private static final class MemoryMonoSource implements PcmFrameSource {
        private final float[] mono;
        private final int sampleRate;

        MemoryMonoSource(float[] mono, int sampleRate) {
            this.mono = mono;
            this.sampleRate = sampleRate;
        }

        @Override public int sampleRate() { return sampleRate; }
        @Override public int channels() { return 1; }
        @Override public long totalFrames() { return mono.length; }

        @Override
        public int readFrames(long startFrame, float[] interleavedOut, int frameCount) {
            if (startFrame < 0 || startFrame >= mono.length || frameCount <= 0) return 0;
            int toCopy = (int) Math.min(frameCount, mono.length - startFrame);
            System.arraycopy(mono, (int) startFrame, interleavedOut, 0, toCopy);
            return toCopy;
        }
    }

    private static final class GrowingFloatSink implements StreamingPitchSpeedProcessor.FrameSink {
        private float[] data;
        private int size;

        GrowingFloatSink(int initialCapacity) {
            this.data = new float[Math.max(256, initialCapacity)];
        }

        @Override
        public void writeFrames(float[] interleaved, int frameCount) {
            if (frameCount <= 0) return;
            if (size + frameCount > data.length) {
                data = Arrays.copyOf(data, Math.max(size + frameCount, data.length * 2));
            }
            System.arraycopy(interleaved, 0, data, size, frameCount);
            size += frameCount;
        }

        float[] toArray() {
            return Arrays.copyOf(data, size);
        }
    }
}
