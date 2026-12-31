package cn.xianhua.pocketkit.av;

import android.content.Context;
import android.graphics.SurfaceTexture;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.view.Surface;
import android.view.TextureView;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import cn.xianhua.pocketkit.voice.AndroidAudioIo;

/**
 * Unified seekable A/V preview controller.
 * <ul>
 *   <li>Video mode: {@link TextureView} + {@link MediaPlayer} with seek and trim-range enforcement.</li>
 *   <li>Audio / Voice A/B mode: non-blocking seekable {@link AudioTrack} loop that toggles cleanly
 *       between original (A) and processed (B) PCM buffers without locking the UI thread.</li>
 * </ul>
 */
public final class AvPreviewController implements TextureView.SurfaceTextureListener {
    public interface Callback {
        void onPositionChanged(long positionMs);
        void onPlaybackStateChanged(boolean playing);
        void onPreviewError(String message);
    }

    private final Context context;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService audioExecutor = Executors.newSingleThreadExecutor();
    private final AtomicBoolean audioPlaying = new AtomicBoolean(false);
    private final AtomicBoolean useProcessed = new AtomicBoolean(true);
    private final AtomicInteger audioCursorSample = new AtomicInteger(0);
    private final AtomicBoolean released = new AtomicBoolean(false);

    private Callback callback;
    private TextureView textureView;
    private Surface surface;
    private MediaPlayer mediaPlayer;
    private Uri videoUri;
    private boolean videoPrepared;
    private long trimStartMs = 0L;
    private long trimEndMs = Long.MAX_VALUE;

    private volatile AndroidAudioIo.AudioData originalAudio;
    private volatile AndroidAudioIo.AudioData processedAudio;
    private volatile AudioTrack activeTrack;
    private volatile int activeSampleRate;

    private final Runnable videoPoller = new Runnable() {
        @Override public void run() {
            MediaPlayer mp = mediaPlayer;
            if (mp == null || !videoPrepared || released.get()) return;
            try {
                if (mp.isPlaying()) {
                    long pos = mp.getCurrentPosition();
                    if (trimEndMs > 0L && pos >= trimEndMs) {
                        mp.pause();
                        mp.seekTo((int) Math.max(0L, trimStartMs));
                        notifyPosition(trimStartMs);
                        notifyPlaying(false);
                        return;
                    }
                    notifyPosition(pos);
                    mainHandler.postDelayed(this, 60L);
                }
            } catch (RuntimeException ignored) {
                notifyPlaying(false);
            }
        }
    };

    public AvPreviewController(Context context, Callback callback) {
        this.context = context.getApplicationContext();
        this.callback = callback;
    }

    public void attachTextureView(TextureView view) {
        this.textureView = view;
        view.setSurfaceTextureListener(this);
        if (view.isAvailable() && view.getSurfaceTexture() != null) {
            onSurfaceTextureAvailable(view.getSurfaceTexture(), view.getWidth(), view.getHeight());
        }
    }

    public void setTrimRange(long startMs, long endMs) {
        this.trimStartMs = Math.max(0L, startMs);
        this.trimEndMs = endMs <= 0L ? Long.MAX_VALUE : endMs;
    }

    public void loadVideo(Uri uri) {
        stop();
        this.videoUri = uri;
        this.originalAudio = null;
        this.processedAudio = null;
        prepareVideoPlayer();
    }

    public void loadAudio(AndroidAudioIo.AudioData original, AndroidAudioIo.AudioData processed) {
        stopVideo();
        this.videoUri = null;
        this.originalAudio = original;
        this.processedAudio = processed;
        if (processed == null) {
            useProcessed.set(false);
        }
        audioCursorSample.set(0);
    }

    public void setProcessedAudio(AndroidAudioIo.AudioData processed) {
        AndroidAudioIo.AudioData prev = currentAudioBuffer();
        int prevLen = prev == null ? 0 : prev.samples.length;
        int cur = audioCursorSample.get();
        this.processedAudio = processed;
        if (processed != null) {
            useProcessed.set(true);
            audioCursorSample.set(AvTimelineMath.mapCursorProportionally(cur, prevLen, processed.samples.length));
        }
    }

    public boolean isUseProcessed() {
        return useProcessed.get() && processedAudio != null;
    }

    public void setUseProcessed(boolean processed) {
        if (processed && processedAudio == null) {
            useProcessed.set(false);
            return;
        }
        AndroidAudioIo.AudioData before = currentAudioBuffer();
        int beforeLen = before == null ? 0 : before.samples.length;
        int cur = audioCursorSample.get();
        useProcessed.set(processed);
        AndroidAudioIo.AudioData after = currentAudioBuffer();
        int afterLen = after == null ? 0 : after.samples.length;
        audioCursorSample.set(AvTimelineMath.mapCursorProportionally(cur, beforeLen, afterLen));
    }

    public boolean isPlaying() {
        if (videoUri != null && mediaPlayer != null && videoPrepared) {
            try { return mediaPlayer.isPlaying(); } catch (RuntimeException ignored) { return false; }
        }
        return audioPlaying.get();
    }

    public void togglePlayPause() {
        if (isPlaying()) pause();
        else play();
    }

    public void play() {
        if (released.get()) return;
        if (videoUri != null) {
            playVideo();
        } else if (currentAudioBuffer() != null) {
            playAudio();
        }
    }

    public void pause() {
        if (videoUri != null && mediaPlayer != null && videoPrepared) {
            try {
                if (mediaPlayer.isPlaying()) mediaPlayer.pause();
            } catch (RuntimeException ignored) { }
            mainHandler.removeCallbacks(videoPoller);
            notifyPlaying(false);
        }
        if (audioPlaying.compareAndSet(true, false)) {
            AudioTrack track = activeTrack;
            if (track != null) {
                try { track.pause(); track.flush(); } catch (RuntimeException ignored) { }
            }
            notifyPlaying(false);
        }
    }

    public void stop() {
        pause();
        stopVideo();
        audioCursorSample.set(0);
    }

    public void seekTo(long positionMs) {
        long clamped = Math.max(0L, positionMs);
        if (videoUri != null && mediaPlayer != null && videoPrepared) {
            try {
                mediaPlayer.seekTo((int) clamped);
                notifyPosition(clamped);
            } catch (RuntimeException ignored) { }
            return;
        }
        AndroidAudioIo.AudioData buf = currentAudioBuffer();
        if (buf != null) {
            int sample = (int) AvTimelineMath.clamp(
                    Math.round(clamped * (buf.sampleRate / 1000.0)), 0L, Math.max(0, buf.samples.length - 1));
            audioCursorSample.set(sample);
            AudioTrack track = activeTrack;
            if (track != null && audioPlaying.get()) {
                try { track.flush(); } catch (RuntimeException ignored) { }
            }
            notifyPosition(clamped);
        }
    }

    public void release() {
        released.set(true);
        stop();
        releaseAudioTrack();
        audioExecutor.shutdownNow();
        if (surface != null) {
            surface.release();
            surface = null;
        }
        mainHandler.removeCallbacksAndMessages(null);
    }

    private void prepareVideoPlayer() {
        stopVideo();
        if (videoUri == null) return;
        MediaPlayer mp = new MediaPlayer();
        mp.setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                .build());
        mp.setOnPreparedListener(player -> {
            if (released.get() || player != mediaPlayer) return;
            videoPrepared = true;
            if (surface != null) {
                try { player.setSurface(surface); } catch (RuntimeException ignored) { }
            }
            if (trimStartMs > 0L) {
                try { player.seekTo((int) trimStartMs); } catch (RuntimeException ignored) { }
            }
        });
        mp.setOnCompletionListener(player -> {
            mainHandler.removeCallbacks(videoPoller);
            notifyPlaying(false);
        });
        mp.setOnErrorListener((player, what, extra) -> {
            videoPrepared = false;
            mainHandler.removeCallbacks(videoPoller);
            notifyPlaying(false);
            notifyError("视频预览播放失败（" + what + "）");
            return true;
        });
        try {
            mp.setDataSource(context, videoUri);
            if (surface != null) mp.setSurface(surface);
            mediaPlayer = mp;
            mp.prepareAsync();
        } catch (Exception ex) {
            mp.release();
            notifyError("无法加载视频预览：" + ex.getMessage());
        }
    }

    private void playVideo() {
        MediaPlayer mp = mediaPlayer;
        if (mp == null) {
            prepareVideoPlayer();
            return;
        }
        if (!videoPrepared) return;
        try {
            long pos = mp.getCurrentPosition();
            if (pos < trimStartMs || (trimEndMs > 0L && pos >= trimEndMs)) {
                mp.seekTo((int) trimStartMs);
            }
            mp.start();
            notifyPlaying(true);
            mainHandler.removeCallbacks(videoPoller);
            mainHandler.post(videoPoller);
        } catch (RuntimeException ex) {
            notifyError("视频播放失败：" + ex.getMessage());
        }
    }

    private void stopVideo() {
        mainHandler.removeCallbacks(videoPoller);
        videoPrepared = false;
        MediaPlayer mp = mediaPlayer;
        mediaPlayer = null;
        if (mp != null) {
            try { mp.stop(); } catch (RuntimeException ignored) { }
            try { mp.release(); } catch (RuntimeException ignored) { }
        }
    }

    private AndroidAudioIo.AudioData currentAudioBuffer() {
        if (useProcessed.get() && processedAudio != null) return processedAudio;
        return originalAudio != null ? originalAudio : processedAudio;
    }

    private void playAudio() {
        if (!audioPlaying.compareAndSet(false, true)) return;
        AndroidAudioIo.AudioData initial = currentAudioBuffer();
        if (initial == null) {
            audioPlaying.set(false);
            return;
        }
        int startSample = (int) AvTimelineMath.clamp(
                Math.round(trimStartMs * (initial.sampleRate / 1000.0)), 0L, initial.samples.length);
        int endSample = trimEndMs == Long.MAX_VALUE ? initial.samples.length
                : (int) AvTimelineMath.clamp(Math.round(trimEndMs * (initial.sampleRate / 1000.0)), startSample, initial.samples.length);
        int cur = audioCursorSample.get();
        if (cur < startSample || cur >= endSample) {
            audioCursorSample.set(startSample);
        }
        notifyPlaying(true);
        audioExecutor.execute(this::runAudioLoop);
    }

    private void runAudioLoop() {
        short[] chunk = new short[1024];
        try {
            while (audioPlaying.get() && !released.get()) {
                AndroidAudioIo.AudioData buf = currentAudioBuffer();
                if (buf == null) break;
                ensureAudioTrack(buf.sampleRate);
                AudioTrack track = activeTrack;
                if (track == null) break;

                int endLimit = trimEndMs == Long.MAX_VALUE ? buf.samples.length
                        : (int) AvTimelineMath.clamp(Math.round(trimEndMs * (buf.sampleRate / 1000.0)), 0L, buf.samples.length);
                int pos = audioCursorSample.get();
                if (pos >= endLimit || pos >= buf.samples.length) {
                    int restart = (int) AvTimelineMath.clamp(
                            Math.round(trimStartMs * (buf.sampleRate / 1000.0)), 0L, buf.samples.length);
                    audioCursorSample.set(restart);
                    notifyPosition(Math.round(restart * 1000.0 / buf.sampleRate));
                    break;
                }
                int count = Math.min(chunk.length, Math.min(buf.samples.length, endLimit) - pos);
                for (int i = 0; i < count; i++) {
                    float v = Math.max(-1f, Math.min(1f, buf.samples[pos + i]));
                    chunk[i] = (short) Math.round(v * (v < 0 ? 32768f : 32767f));
                }
                int written = track.write(chunk, 0, count, AudioTrack.WRITE_NON_BLOCKING);
                if (written < 0) {
                    throw new IllegalStateException("音频播放失败：" + written);
                }
                if (written == 0) {
                    Thread.sleep(10L);
                    continue;
                }
                // Only advance if user didn't seek concurrently
                audioCursorSample.compareAndSet(pos, pos + written);
                long posMs = Math.round((pos + written) * 1000.0 / buf.sampleRate);
                notifyPosition(posMs);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException ex) {
            if (!released.get()) notifyError(ex.getMessage());
        } finally {
            audioPlaying.set(false);
            AudioTrack track = activeTrack;
            if (track != null) {
                try { track.pause(); track.flush(); } catch (RuntimeException ignored) { }
            }
            notifyPlaying(false);
        }
    }

    private void ensureAudioTrack(int sampleRate) {
        if (activeTrack != null && activeSampleRate == sampleRate) {
            if (activeTrack.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) {
                activeTrack.play();
            }
            return;
        }
        releaseAudioTrack();
        int min = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
        if (min <= 0) throw new IllegalStateException("设备不支持 " + sampleRate + " Hz 播放");
        AudioTrack track = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build())
                .setAudioFormat(new AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build())
                .setBufferSizeInBytes(Math.max(min, sampleRate / 10 * 2))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build();
        track.play();
        activeTrack = track;
        activeSampleRate = sampleRate;
    }

    private void releaseAudioTrack() {
        AudioTrack track = activeTrack;
        activeTrack = null;
        activeSampleRate = 0;
        if (track != null) {
            try { track.stop(); } catch (RuntimeException ignored) { }
            try { track.release(); } catch (RuntimeException ignored) { }
        }
    }

    private void notifyPosition(long posMs) {
        if (callback == null || released.get()) return;
        mainHandler.post(() -> { if (callback != null && !released.get()) callback.onPositionChanged(posMs); });
    }

    private void notifyPlaying(boolean playing) {
        if (callback == null || released.get()) return;
        mainHandler.post(() -> { if (callback != null && !released.get()) callback.onPlaybackStateChanged(playing); });
    }

    private void notifyError(String message) {
        if (callback == null || released.get()) return;
        mainHandler.post(() -> { if (callback != null && !released.get()) callback.onPreviewError(message); });
    }

    @Override public void onSurfaceTextureAvailable(SurfaceTexture st, int width, int height) {
        if (surface != null) surface.release();
        surface = new Surface(st);
        if (mediaPlayer != null) {
            try { mediaPlayer.setSurface(surface); } catch (RuntimeException ignored) { }
        }
    }

    @Override public void onSurfaceTextureSizeChanged(SurfaceTexture st, int width, int height) { }

    @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
        if (mediaPlayer != null) {
            try { mediaPlayer.setSurface(null); } catch (RuntimeException ignored) { }
        }
        if (surface != null) {
            surface.release();
            surface = null;
        }
        return true;
    }

    @Override public void onSurfaceTextureUpdated(SurfaceTexture st) { }
}
