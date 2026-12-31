package cn.xianhua.pocketkit.voice;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Seekable streaming stereo/mono {@link AudioTrack} player supporting play, pause, resume,
 * random-access seek, live timecode callbacks, and original-versus-processed A/B switching.
 */
public final class StreamingAudioPlayer {
    public interface Listener {
        void onPosition(long currentFrame, long totalFrames, int sampleRate, boolean playing, boolean paused);
        void onCompleted();
        void onError(Exception failure);
    }

    interface TrackSink {
        void play();
        void pause();
        void flush();
        int write(short[] audioData, int offsetInShorts, int sizeInShorts);
        void stop();
        void release();
    }

    interface SinkFactory {
        TrackSink create(int sampleRate, int channels);
    }

    private static final int CHUNK_FRAMES = 2048;

    private final SinkFactory sinkFactory;
    private final AtomicBoolean active = new AtomicBoolean();
    private final AtomicBoolean paused = new AtomicBoolean();
    private final AtomicLong seekTargetFrame = new AtomicLong(-1L);

    private long activeSessionId;
    private volatile PcmFrameSource currentSource;
    private volatile long currentFrame;
    private volatile TrackSink track;
    private volatile Thread playbackThread;

    public StreamingAudioPlayer() {
        this(StreamingAudioPlayer::createAndroidTrackSink);
    }

    StreamingAudioPlayer(SinkFactory sinkFactory) {
        this.sinkFactory = sinkFactory;
    }

    private static TrackSink createAndroidTrackSink(int sampleRate, int channels) {
        int channelMask = channels == 2 ? AudioFormat.CHANNEL_OUT_STEREO : AudioFormat.CHANNEL_OUT_MONO;
        int minBuf = AudioTrack.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT);
        if (minBuf <= 0) throw new IllegalStateException("设备不支持该采样率播放：" + sampleRate + " Hz");
        AudioTrack local = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                .setAudioFormat(new AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(channelMask).build())
                .setBufferSizeInBytes(Math.max(minBuf, sampleRate / 5 * channels * 2))
                .setTransferMode(AudioTrack.MODE_STREAM).build();
        return new TrackSink() {
            @Override public void play() { local.play(); }
            @Override public void pause() { local.pause(); }
            @Override public void flush() { local.flush(); }
            @Override public int write(short[] audioData, int offsetInShorts, int sizeInShorts) {
                return local.write(audioData, offsetInShorts, sizeInShorts, AudioTrack.WRITE_BLOCKING);
            }
            @Override public void stop() { local.stop(); }
            @Override public void release() { local.release(); }
        };
    }

    public void start(PcmFrameSource source, long startFrame, Listener listener) {
        stop();
        if (source == null || source.totalFrames() <= 0) {
            if (listener != null) listener.onError(new IllegalStateException("没有可试听的音频"));
            return;
        }
        final long sessionId;
        final Thread t;
        synchronized (this) {
            sessionId = ++activeSessionId;
            currentSource = source;
            currentFrame = Math.max(0L, Math.min(startFrame, source.totalFrames()));
            paused.set(false);
            active.set(true);
            seekTargetFrame.set(-1L);
            t = new Thread(() -> runLoop(sessionId, source, listener), "PocketKit-AudioPlayer");
            playbackThread = t;
        }
        t.start();
    }

    /** Switches the active source (e.g. Original vs Processed A/B toggle) while preserving relative position. */
    public void switchSource(PcmFrameSource nextSource, Listener listener) {
        if (nextSource == null || nextSource.totalFrames() <= 0) return;
        final long nextFrame;
        final boolean wasPlaying;
        synchronized (this) {
            PcmFrameSource prev = currentSource;
            double fraction = (prev != null && prev.totalFrames() > 0)
                    ? currentFrame / (double) prev.totalFrames() : 0.0;
            nextFrame = Math.max(0L, Math.min(nextSource.totalFrames() - 1,
                    Math.round(fraction * nextSource.totalFrames())));
            wasPlaying = active.get() && !paused.get();
        }
        if (wasPlaying) {
            start(nextSource, nextFrame, listener);
        } else {
            stop();
            synchronized (this) {
                currentSource = nextSource;
                currentFrame = nextFrame;
            }
            if (listener != null) {
                listener.onPosition(nextFrame, nextSource.totalFrames(), nextSource.sampleRate(), false, false);
            }
        }
    }

    public void pause() {
        if (!active.get()) return;
        paused.set(true);
        TrackSink local = track;
        if (local != null) {
            try { local.pause(); } catch (RuntimeException ignored) {}
        }
    }

    public void resume() {
        if (!active.get()) return;
        paused.set(false);
        TrackSink local = track;
        if (local != null) {
            try { local.play(); } catch (RuntimeException ignored) {}
        }
    }

    public void seekToFrame(long frame) {
        PcmFrameSource src = currentSource;
        if (src == null) return;
        long clamped = Math.max(0L, Math.min(frame, src.totalFrames()));
        currentFrame = clamped;
        seekTargetFrame.set(clamped);
        TrackSink local = track;
        if (local != null && paused.get()) {
            try { local.flush(); } catch (RuntimeException ignored) {}
        }
    }

    public void stop() {
        Thread t;
        TrackSink local;
        synchronized (this) {
            activeSessionId++;
            active.set(false);
            paused.set(false);
            t = playbackThread;
            playbackThread = null;
            local = track;
        }
        if (local != null) {
            try { local.pause(); local.flush(); } catch (RuntimeException ignored) {}
        }
        if (t != null && t != Thread.currentThread()) {
            t.interrupt();
            try { t.join(250); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        releaseTrack(local);
    }

    public boolean isPlaying() { return active.get() && !paused.get(); }
    public boolean isPaused() { return active.get() && paused.get(); }
    public boolean isActive() { return active.get(); }
    public long currentFrame() { return currentFrame; }

    private void runLoop(long sessionId, PcmFrameSource source, Listener listener) {
        int sampleRate = source.sampleRate();
        int channels = source.channels();
        long totalFrames = source.totalFrames();
        TrackSink local = null;

        try {
            local = sinkFactory.create(sampleRate, channels);
            boolean aborted = false;
            synchronized (this) {
                if (activeSessionId != sessionId || !active.get()) {
                    aborted = true;
                } else {
                    track = local;
                }
            }
            if (aborted) {
                try { local.release(); } catch (RuntimeException ignored) {}
                local = null;
                return;
            }
            local.play();

            float[] floatBuf = new float[CHUNK_FRAMES * channels];
            short[] shortBuf = new short[CHUNK_FRAMES * channels];
            long pos = currentFrame;

            while (active.get() && isCurrentSession(sessionId) && pos < totalFrames) {
                long pendingSeek = seekTargetFrame.getAndSet(-1L);
                if (pendingSeek >= 0L) {
                    pos = Math.max(0L, Math.min(pendingSeek, totalFrames));
                    currentFrame = pos;
                    try { local.flush(); } catch (RuntimeException ignored) {}
                }

                if (paused.get()) {
                    if (listener != null) listener.onPosition(pos, totalFrames, sampleRate, false, true);
                    Thread.sleep(30);
                    continue;
                }

                int toRead = (int) Math.min(CHUNK_FRAMES, totalFrames - pos);
                int read = source.readFrames(pos, floatBuf, toRead);
                if (read <= 0) break;

                int samples = read * channels;
                for (int i = 0; i < samples; i++) {
                    float v = floatBuf[i];
                    if (!Float.isFinite(v)) v = 0f;
                    v = Math.max(-1f, Math.min(1f, v));
                    int s = Math.round(v * (v < 0f ? 32768f : 32767f));
                    if (s < -32768) s = -32768;
                    else if (s > 32767) s = 32767;
                    shortBuf[i] = (short) s;
                }

                int writtenSamples = local.write(shortBuf, 0, samples);
                if (writtenSamples < 0) {
                    if (!active.get() || !isCurrentSession(sessionId)) break;
                    throw new IllegalStateException("播放写入失败：" + writtenSamples);
                }
                pos += writtenSamples / channels;
                currentFrame = pos;
                if (listener != null) listener.onPosition(pos, totalFrames, sampleRate, true, false);
            }

            boolean completed = active.get() && isCurrentSession(sessionId) && pos >= totalFrames;
            if (completed) {
                currentFrame = totalFrames;
                if (listener != null) {
                    listener.onPosition(totalFrames, totalFrames, sampleRate, false, false);
                    listener.onCompleted();
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (Exception failure) {
            if (active.get() && isCurrentSession(sessionId) && listener != null) listener.onError(failure);
        } finally {
            synchronized (this) {
                if (activeSessionId == sessionId) {
                    active.set(false);
                    paused.set(false);
                    if (playbackThread == Thread.currentThread()) {
                        playbackThread = null;
                    }
                }
            }
            if (local != null) {
                releaseTrack(local);
            }
        }
    }

    private synchronized boolean isCurrentSession(long sessionId) {
        return activeSessionId == sessionId;
    }

    private void releaseTrack(TrackSink expected) {
        TrackSink toRelease = null;
        synchronized (this) {
            if (expected != null && track == expected) {
                toRelease = track;
                track = null;
            }
        }
        if (toRelease != null) {
            try { toRelease.stop(); } catch (RuntimeException ignored) {}
            try { toRelease.release(); } catch (RuntimeException ignored) {}
        }
    }
}
