package cn.xianhua.pocketkit.voice;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Non-destructive Edit Decision List (EDL) audio workbench engine.
 * Supports trim, split, clip reordering, multi-clip merge (including mixed mono/stereo
 * and sample-rate conversion on the fly), per-clip gain & fades, and undo without rewriting
 * source PCM files on every edit.
 */
public final class AudioWorkbenchEngine implements Closeable {
    private static final int MAX_UNDO_DEPTH = 32;

    /** Immutable EDL clip referencing a slice of a disk-backed {@link PcmTrackStore}. */
    public static final class EdlClip {
        public final String id;
        public final String label;
        public final PcmTrackStore source;
        public final long trimStartFrame;
        public final long trimEndFrame;
        public final float gainDb;
        public final float fadeInSeconds;
        public final float fadeOutSeconds;
        public final DspNodes.FadeCurve fadeCurve;

        public EdlClip(String id, String label, PcmTrackStore source,
                       long trimStartFrame, long trimEndFrame,
                       float gainDb, float fadeInSeconds, float fadeOutSeconds,
                       DspNodes.FadeCurve fadeCurve) {
            if (source == null) throw new IllegalArgumentException("片段缺少音频源");
            long maxFrames = source.totalFrames();
            long start = Math.max(0L, Math.min(trimStartFrame, Math.max(0L, maxFrames - 1)));
            long end = Math.max(start + 1, Math.min(trimEndFrame, maxFrames));
            if (maxFrames <= 0) {
                start = 0;
                end = 0;
            }
            this.id = id == null ? UUID.randomUUID().toString() : id;
            this.label = (label == null || label.trim().isEmpty()) ? "音频片段" : label;
            this.source = source;
            this.trimStartFrame = start;
            this.trimEndFrame = end;
            this.gainDb = DspNodes.clamp(Float.isFinite(gainDb) ? gainDb : 0f,
                    DspNodes.MIN_GAIN_DB, DspNodes.MAX_GAIN_DB);
            this.fadeInSeconds = Math.max(0f, Float.isFinite(fadeInSeconds) ? fadeInSeconds : 0f);
            this.fadeOutSeconds = Math.max(0f, Float.isFinite(fadeOutSeconds) ? fadeOutSeconds : 0f);
            this.fadeCurve = fadeCurve == null ? DspNodes.FadeCurve.EQUAL_POWER : fadeCurve;
        }

        public static EdlClip full(PcmTrackStore source, String label) {
            return new EdlClip(UUID.randomUUID().toString(), label, source,
                    0L, source.totalFrames(), 0f, 0f, 0f, DspNodes.FadeCurve.EQUAL_POWER);
        }

        public long frameLength() {
            return Math.max(0L, trimEndFrame - trimStartFrame);
        }

        public double durationSeconds() {
            return frameLength() / (double) source.sampleRate();
        }

        public EdlClip withTrim(long newStart, long newEnd) {
            return new EdlClip(id, label, source, newStart, newEnd, gainDb, fadeInSeconds, fadeOutSeconds, fadeCurve);
        }

        public EdlClip withGainDb(float newGainDb) {
            return new EdlClip(id, label, source, trimStartFrame, trimEndFrame, newGainDb, fadeInSeconds, fadeOutSeconds, fadeCurve);
        }

        public EdlClip withFades(float inSec, float outSec, DspNodes.FadeCurve curve) {
            return new EdlClip(id, label, source, trimStartFrame, trimEndFrame, gainDb, inSec, outSec, curve);
        }
    }

    private final Set<PcmTrackStore> ownedSources = new LinkedHashSet<>();
    private final List<EdlClip> clips = new ArrayList<>();
    private final Deque<List<EdlClip>> undoStack = new ArrayDeque<>();
    private int activeRenders;
    private boolean closed;

    public synchronized void addClip(PcmTrackStore source, String label) {
        ensureNotClosed();
        if (source == null || source.totalFrames() <= 0) throw new IllegalArgumentException("无法添加空音频片段");
        pushUndo();
        ownedSources.add(source);
        clips.add(EdlClip.full(source, label));
    }

    public synchronized void replaceWithSingleClip(PcmTrackStore source, String label) {
        ensureNotClosed();
        if (source == null || source.totalFrames() <= 0) throw new IllegalArgumentException("无法加载空音频");
        pushUndo();
        ownedSources.add(source);
        clips.clear();
        clips.add(EdlClip.full(source, label));
    }

    public synchronized void trimClip(int index, long startFrame, long endFrame) {
        EdlClip clip = getClipOrThrow(index);
        if (endFrame <= startFrame) throw new IllegalArgumentException("裁剪结束位置必须大于开始位置");
        pushUndo();
        clips.set(index, clip.withTrim(startFrame, endFrame));
    }

    /**
     * Non-destructively splits the clip at {@code index} at {@code offsetFrames} relative
     * to the clip's current trimmed start. Both resulting clips reference the same backing PCM store.
     */
    public synchronized void splitClip(int index, long offsetFrames) {
        EdlClip clip = getClipOrThrow(index);
        long len = clip.frameLength();
        if (offsetFrames <= 0 || offsetFrames >= len) {
            throw new IllegalArgumentException("分割点必须在片段内部");
        }
        long splitSourceFrame = clip.trimStartFrame + offsetFrames;
        pushUndo();
        EdlClip first = new EdlClip(UUID.randomUUID().toString(), clip.label + " (A)",
                clip.source, clip.trimStartFrame, splitSourceFrame,
                clip.gainDb, clip.fadeInSeconds, 0f, clip.fadeCurve);
        EdlClip second = new EdlClip(UUID.randomUUID().toString(), clip.label + " (B)",
                clip.source, splitSourceFrame, clip.trimEndFrame,
                clip.gainDb, 0f, clip.fadeOutSeconds, clip.fadeCurve);
        clips.set(index, first);
        clips.add(index + 1, second);
    }

    /**
     * Splits the timeline at a global output frame position (in master timeline coordinates).
     */
    public synchronized boolean splitAtTimelineFrame(long timelineFrame) {
        if (clips.isEmpty() || timelineFrame <= 0) return false;
        int outRate = outputSampleRate();
        long cursor = 0;
        for (int i = 0; i < clips.size(); i++) {
            EdlClip clip = clips.get(i);
            long mappedLen = mappedFrameLength(clip, outRate);
            if (timelineFrame > cursor && timelineFrame < cursor + mappedLen) {
                long relOut = timelineFrame - cursor;
                long relSrc = Math.round(relOut * (clip.source.sampleRate() / (double) outRate));
                if (relSrc > 0 && relSrc < clip.frameLength()) {
                    splitClip(i, relSrc);
                    return true;
                }
                return false;
            }
            cursor += mappedLen;
        }
        return false;
    }

    public synchronized void reorderClip(int fromIndex, int toIndex) {
        if (fromIndex < 0 || fromIndex >= clips.size() || toIndex < 0 || toIndex >= clips.size()) {
            throw new IndexOutOfBoundsException("片段索引超出范围");
        }
        if (fromIndex == toIndex) return;
        pushUndo();
        EdlClip moved = clips.remove(fromIndex);
        clips.add(toIndex, moved);
    }

    public synchronized void removeClip(int index) {
        getClipOrThrow(index);
        pushUndo();
        clips.remove(index);
    }

    public synchronized void setClipGainDb(int index, float gainDb) {
        EdlClip clip = getClipOrThrow(index);
        pushUndo();
        clips.set(index, clip.withGainDb(gainDb));
    }

    public synchronized void setClipFades(int index, float fadeInSeconds, float fadeOutSeconds, DspNodes.FadeCurve curve) {
        EdlClip clip = getClipOrThrow(index);
        pushUndo();
        clips.set(index, clip.withFades(fadeInSeconds, fadeOutSeconds, curve));
    }

    public synchronized boolean canUndo() {
        return !undoStack.isEmpty();
    }

    public synchronized boolean undo() {
        if (undoStack.isEmpty()) return false;
        List<EdlClip> previous = undoStack.pop();
        clips.clear();
        clips.addAll(previous);
        return true;
    }

    public synchronized void clearClips() {
        if (clips.isEmpty()) return;
        pushUndo();
        clips.clear();
    }

    public synchronized List<EdlClip> clips() {
        return Collections.unmodifiableList(new ArrayList<>(clips));
    }

    public synchronized int clipCount() {
        return clips.size();
    }

    public synchronized boolean isEmpty() {
        return clips.isEmpty();
    }

    public synchronized int outputSampleRate() {
        int maxRate = 0;
        for (EdlClip clip : clips) {
            if (clip.source.sampleRate() > maxRate) maxRate = clip.source.sampleRate();
        }
        return maxRate > 0 ? maxRate : 48000;
    }

    public synchronized int outputChannels() {
        int maxCh = 1;
        for (EdlClip clip : clips) {
            if (clip.source.channels() > maxCh) maxCh = clip.source.channels();
        }
        return Math.min(2, maxCh);
    }

    public synchronized long totalOutputFrames() {
        if (clips.isEmpty()) return 0L;
        int outRate = outputSampleRate();
        long total = 0L;
        for (EdlClip clip : clips) {
            total += mappedFrameLength(clip, outRate);
        }
        return total;
    }

    public synchronized double totalDurationSeconds() {
        int rate = outputSampleRate();
        return rate <= 0 ? 0.0 : totalOutputFrames() / (double) rate;
    }

    /**
     * Returns a snapshot {@link PcmFrameSource} representing the current non-destructive EDL timeline.
     * Supports arbitrary random-access seeking and streaming without rewriting any source PCM files.
     */
    public synchronized PcmFrameSource asFrameSource() {
        return new EdlFrameSource(new ArrayList<>(clips), outputSampleRate(), outputChannels());
    }

    /**
     * Renders the current EDL through {@code processor} and {@code master} settings into a new
     * disk-backed {@link PcmTrackStore} using bounded chunk memory.
     */
    public PcmTrackStore render(DspVoiceProcessor processor, VoiceProcessor.Params params,
                                DspNodes.MasterSettings master, File cacheDir,
                                VoiceProcessor.ProgressListener progress,
                                VoiceProcessor.Cancellation cancel) throws Exception {
        PcmFrameSource edlSource;
        synchronized (this) {
            ensureNotClosed();
            edlSource = asFrameSource();
            if (edlSource.totalFrames() <= 0) throw new IllegalArgumentException("时间线上没有可处理的音频片段");
            activeRenders++;
        }
        try {
            PcmTrackStore out = PcmTrackStore.create(cacheDir, edlSource.sampleRate(), edlSource.channels());
            try {
                processor.processStream(edlSource, out, params, master, progress, cancel);
                if (cancel != null) cancel.throwIfCancelled();
                return out;
            } catch (Exception | Error failure) {
                out.close();
                throw failure;
            }
        } finally {
            finishRender();
        }
    }

    public synchronized boolean isClosed() {
        return closed;
    }

    private void ensureNotClosed() {
        if (closed) throw new IllegalStateException("音频工作台已关闭");
    }

    private synchronized void finishRender() {
        if (activeRenders > 0) {
            activeRenders--;
        }
        if (closed && activeRenders == 0) {
            closeOwnedSourcesLocked();
        }
    }

    private void closeOwnedSourcesLocked() {
        for (PcmTrackStore store : ownedSources) {
            store.close();
        }
        ownedSources.clear();
    }

    private EdlClip getClipOrThrow(int index) {
        if (index < 0 || index >= clips.size()) throw new IndexOutOfBoundsException("片段索引无效：" + index);
        return clips.get(index);
    }

    private void pushUndo() {
        undoStack.push(new ArrayList<>(clips));
        while (undoStack.size() > MAX_UNDO_DEPTH) {
            undoStack.removeLast();
        }
    }

    private static long mappedFrameLength(EdlClip clip, int targetSampleRate) {
        long srcLen = clip.frameLength();
        int srcRate = clip.source.sampleRate();
        if (srcRate == targetSampleRate || srcLen <= 0) return srcLen;
        return Math.max(1L, Math.round(srcLen * (targetSampleRate / (double) srcRate)));
    }

    @Override
    public synchronized void close() {
        closed = true;
        clips.clear();
        undoStack.clear();
        if (activeRenders == 0) {
            closeOwnedSourcesLocked();
        }
    }

    /** Random-access streaming view over an immutable snapshot of EDL clips. */
    private static final class EdlFrameSource implements PcmFrameSource {
        private final List<EdlClip> snapshot;
        private final long[] clipOffsets;
        private final long[] clipLengths;
        private final int sampleRate;
        private final int channels;
        private final long totalFrames;

        EdlFrameSource(List<EdlClip> snapshot, int sampleRate, int channels) {
            this.snapshot = snapshot;
            this.sampleRate = sampleRate;
            this.channels = channels;
            this.clipOffsets = new long[snapshot.size()];
            this.clipLengths = new long[snapshot.size()];
            long cursor = 0;
            for (int i = 0; i < snapshot.size(); i++) {
                clipOffsets[i] = cursor;
                long len = mappedFrameLength(snapshot.get(i), sampleRate);
                clipLengths[i] = len;
                cursor += len;
            }
            this.totalFrames = cursor;
        }

        @Override public int sampleRate() { return sampleRate; }
        @Override public int channels() { return channels; }
        @Override public long totalFrames() { return totalFrames; }

        @Override
        public int readFrames(long startFrame, float[] interleavedOut, int frameCount) throws IOException {
            if (frameCount <= 0 || startFrame < 0 || startFrame >= totalFrames) return 0;
            int totalToRead = (int) Math.min(frameCount, totalFrames - startFrame);
            int written = 0;
            long cursor = startFrame;

            while (written < totalToRead) {
                int clipIdx = findClipIndex(cursor);
                if (clipIdx < 0) break;
                EdlClip clip = snapshot.get(clipIdx);
                long clipStart = clipOffsets[clipIdx];
                long clipLen = clipLengths[clipIdx];
                long localPos = cursor - clipStart;
                int batch = (int) Math.min(totalToRead - written, clipLen - localPos);
                if (batch <= 0) break;

                float[] clipBuf = new float[batch * channels];
                readMappedClipFrames(clip, localPos, clipLen, clipBuf, batch);
                applyClipGainAndFades(clip, localPos, clipLen, clipBuf, batch);

                System.arraycopy(clipBuf, 0, interleavedOut, written * channels, batch * channels);
                written += batch;
                cursor += batch;
            }
            return written;
        }

        private int findClipIndex(long timelineFrame) {
            for (int i = 0; i < clipOffsets.length; i++) {
                if (timelineFrame >= clipOffsets[i] && timelineFrame < clipOffsets[i] + clipLengths[i]) {
                    return i;
                }
            }
            return -1;
        }

        private void readMappedClipFrames(EdlClip clip, long localPos, long mappedLen,
                                          float[] dstInterleaved, int frames) throws IOException {
            int srcCh = clip.source.channels();
            int srcRate = clip.source.sampleRate();
            long srcBase = clip.trimStartFrame;
            long srcLen = clip.frameLength();

            if (srcRate == sampleRate) {
                float[] raw = new float[frames * srcCh];
                int got = clip.source.readFrames(srcBase + localPos, raw, frames);
                convertChannels(raw, got, srcCh, dstInterleaved, frames, channels);
            } else {
                // On-the-fly linear-interpolated rate conversion for heterogeneous clip merge
                double ratio = srcRate / (double) sampleRate;
                long firstSrc = Math.max(0L, (long) Math.floor(localPos * ratio));
                long lastSrc = Math.min(srcLen - 1L, (long) Math.ceil((localPos + frames - 1) * ratio) + 1);
                int srcNeed = (int) Math.max(1L, lastSrc - firstSrc + 1);
                float[] raw = new float[srcNeed * srcCh];
                int got = clip.source.readFrames(srcBase + firstSrc, raw, srcNeed);
                if (got <= 0) return;

                for (int f = 0; f < frames; f++) {
                    double srcPos = (localPos + f) * ratio - firstSrc;
                    int i0 = Math.max(0, Math.min(got - 1, (int) Math.floor(srcPos)));
                    int i1 = Math.min(got - 1, i0 + 1);
                    float frac = (float) Math.max(0.0, Math.min(1.0, srcPos - i0));
                    int outBase = f * channels;
                    if (srcCh == channels) {
                        for (int c = 0; c < channels; c++) {
                            float a = raw[i0 * srcCh + c];
                            float b = raw[i1 * srcCh + c];
                            dstInterleaved[outBase + c] = a + (b - a) * frac;
                        }
                    } else if (srcCh == 1 && channels == 2) {
                        float v = raw[i0] + (raw[i1] - raw[i0]) * frac;
                        dstInterleaved[outBase] = v;
                        dstInterleaved[outBase + 1] = v;
                    } else {
                        float a = 0.5f * (raw[i0 * 2] + raw[i0 * 2 + 1]);
                        float b = 0.5f * (raw[i1 * 2] + raw[i1 * 2 + 1]);
                        dstInterleaved[outBase] = a + (b - a) * frac;
                    }
                }
            }
        }

        private void applyClipGainAndFades(EdlClip clip, long localPos, long clipLen,
                                           float[] buf, int frames) {
            if (Math.abs(clip.gainDb) > 1e-4f) {
                float g = (float) Math.pow(10.0, clip.gainDb / 20.0);
                int samples = frames * channels;
                for (int i = 0; i < samples; i++) buf[i] *= g;
            }
            if (clip.fadeInSeconds > 0f || clip.fadeOutSeconds > 0f) {
                DspNodes.FadeNode fade = new DspNodes.FadeNode(clip.fadeInSeconds, clip.fadeOutSeconds, clip.fadeCurve);
                fade.configure(sampleRate, channels);
                fade.process(buf, frames, localPos, clipLen);
            }
        }

        private static void convertChannels(float[] src, int srcFrames, int srcCh,
                                            float[] dst, int dstFrames, int dstCh) {
            int count = Math.min(srcFrames, dstFrames);
            if (srcCh == dstCh) {
                System.arraycopy(src, 0, dst, 0, count * dstCh);
            } else if (srcCh == 1 && dstCh == 2) {
                for (int i = 0; i < count; i++) {
                    float v = src[i];
                    dst[i * 2] = v;
                    dst[i * 2 + 1] = v;
                }
            } else {
                for (int i = 0; i < count; i++) {
                    dst[i] = 0.5f * (src[i * 2] + src[i * 2 + 1]);
                }
            }
        }
    }
}
