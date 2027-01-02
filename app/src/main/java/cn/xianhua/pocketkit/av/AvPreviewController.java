package cn.xianhua.pocketkit.av;

import android.content.Context;
import android.graphics.SurfaceTexture;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.view.Surface;
import android.view.TextureView;

import java.util.concurrent.atomic.AtomicBoolean;

import cn.xianhua.pocketkit.voice.PcmFrameSource;
import cn.xianhua.pocketkit.voice.StreamingAudioPlayer;

/**
 * Unified seekable A/V preview controller.
 * <ul>
 *   <li>Video mode: {@link TextureView} + {@link MediaPlayer} with seek and trim-range enforcement.</li>
 *   <li>Audio / Voice A/B mode: delegates directly to {@link StreamingAudioPlayer} (with PR #96
 *       session-ID guards, clean track release, and proportional A/B source switching) over
 *       disk-backed {@link PcmFrameSource} instances.</li>
 * </ul>
 */
public final class AvPreviewController implements TextureView.SurfaceTextureListener {
    public interface Callback {
        void onPositionChanged(long positionMs);
        void onPlaybackStateChanged(boolean playing);
        void onPreviewError(String message);
    }

    private static final long OPEN_END_MS = Long.MAX_VALUE / 2000L;

    private final Context context;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final StreamingAudioPlayer streamingPlayer = new StreamingAudioPlayer();
    private final AtomicBoolean useProcessed = new AtomicBoolean(true);
    private final AtomicBoolean released = new AtomicBoolean(false);

    private Callback callback;
    private TextureView textureView;
    private Surface surface;
    private MediaPlayer mediaPlayer;
    private Uri videoUri;
    private boolean videoPrepared;
    private volatile long trimStartMs = 0L;
    private volatile long trimEndMs = Long.MAX_VALUE;
    private long pendingAudioPositionMs = 0L;

    private volatile PcmFrameSource originalAudio;
    private volatile PcmFrameSource processedAudio;
    private volatile boolean processedTrimmed;

    private final StreamingAudioPlayer.Listener audioListener = new StreamingAudioPlayer.Listener() {
        @Override
        public void onPosition(long currentFrame, long totalFrames, int sampleRate, boolean playing, boolean paused) {
            if (released.get()) return;
            long absMs = frameToTimelineMs(
                    currentFrame, totalFrames, sampleRate, trimStartMs, trimEndMs, isUsingTrimmedProcessed());
            pendingAudioPositionMs = absMs;
            notifyPosition(absMs);
            notifyPlaying(playing && !paused);
        }

        @Override
        public void onCompleted() {
            if (released.get()) return;
            pendingAudioPositionMs = trimStartMs;
            notifyPosition(trimStartMs);
            notifyPlaying(false);
        }

        @Override
        public void onError(Exception failure) {
            if (released.get()) return;
            notifyPlaying(false);
            notifyError(failure == null ? "音频预览失败" : failure.getMessage());
        }
    };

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
        if (streamingPlayer.isActive()) {
            PcmFrameSource windowed = activeWindowedAudioSource();
            if (windowed != null && windowed.totalFrames() > 0L) {
                streamingPlayer.switchSource(windowed, audioListener);
            } else {
                streamingPlayer.stop();
                notifyPlaying(false);
            }
        }
    }

    public void loadVideo(Uri uri) {
        stop();
        this.videoUri = uri;
        this.originalAudio = null;
        this.processedAudio = null;
        this.processedTrimmed = false;
        prepareVideoPlayer();
    }

    public void loadAudio(PcmFrameSource original, PcmFrameSource processed) {
        loadAudio(original, processed, false);
    }

    public void loadAudio(PcmFrameSource original, PcmFrameSource processed, boolean processedTrimmed) {
        stopVideo();
        streamingPlayer.stop();
        this.videoUri = null;
        this.originalAudio = original;
        this.processedAudio = processed;
        this.processedTrimmed = processed != null && processedTrimmed;
        if (processed == null) {
            useProcessed.set(false);
        }
        this.pendingAudioPositionMs = trimStartMs;
    }

    public void loadAudio(AvMediaEngine.AudioData original, AvMediaEngine.AudioData processed) {
        loadAudio(original == null ? null : AvMediaEngine.asFrameSource(original),
                processed == null ? null : AvMediaEngine.asFrameSource(processed));
    }

    public void setProcessedAudio(PcmFrameSource processed) {
        setProcessedAudio(processed, false);
    }

    public void setProcessedAudio(PcmFrameSource processed, boolean processedTrimmed) {
        this.processedAudio = processed;
        this.processedTrimmed = processed != null && processedTrimmed;
        if (processed != null) {
            if (videoUri != null || mediaPlayer != null) {
                stopVideo();
                this.videoUri = null;
            }
            if (!streamingPlayer.isActive()) {
                this.pendingAudioPositionMs = trimStartMs;
            }
            useProcessed.set(true);
            PcmFrameSource windowed = activeWindowedAudioSource();
            if (windowed != null && windowed.totalFrames() > 0L && streamingPlayer.isActive()) {
                streamingPlayer.switchSource(windowed, audioListener);
            }
        }
    }

    public void setProcessedAudio(AvMediaEngine.AudioData processed) {
        setProcessedAudio(processed == null ? null : AvMediaEngine.asFrameSource(processed));
    }

    public boolean isUseProcessed() {
        return useProcessed.get() && processedAudio != null;
    }

    public void setUseProcessed(boolean processed) {
        if (processed && processedAudio == null) {
            useProcessed.set(false);
            return;
        }
        useProcessed.set(processed);
        PcmFrameSource next = activeWindowedAudioSource();
        if (next != null && next.totalFrames() > 0L && streamingPlayer.isActive()) {
            streamingPlayer.switchSource(next, audioListener);
        }
    }

    public boolean isPlaying() {
        if (videoUri != null && mediaPlayer != null && videoPrepared) {
            try { return mediaPlayer.isPlaying(); } catch (RuntimeException ignored) { return false; }
        }
        return streamingPlayer.isPlaying();
    }

    public void togglePlayPause() {
        if (isPlaying()) pause();
        else play();
    }

    public void play() {
        if (released.get()) return;
        if (videoUri != null) {
            playVideo();
        } else if (currentAudioSource() != null) {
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
        if (streamingPlayer.isPlaying()) {
            streamingPlayer.pause();
            notifyPlaying(false);
        }
    }

    public void stop() {
        pause();
        stopVideo();
        streamingPlayer.stop();
        pendingAudioPositionMs = trimStartMs;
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
        PcmFrameSource windowed = activeWindowedAudioSource();
        if (windowed != null && windowed.sampleRate() > 0) {
            long safeStart = Math.max(0L, trimStartMs);
            long safeEnd = (trimEndMs > safeStart && trimEndMs < OPEN_END_MS) ? trimEndMs : Long.MAX_VALUE;
            long boundedMs = AvTimelineMath.clamp(clamped, safeStart, safeEnd);
            pendingAudioPositionMs = boundedMs;
            long targetFrame = timelineMsToFrame(
                    boundedMs, trimStartMs, trimEndMs,
                    windowed.totalFrames(), windowed.sampleRate(), isUsingTrimmedProcessed());
            if (streamingPlayer.isActive()) {
                streamingPlayer.seekToFrame(targetFrame);
            }
            notifyPosition(boundedMs);
        }
    }

    public void release() {
        released.set(true);
        stop();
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

    /**
     * Pure-Java helper selecting the active audio source for preview playback.
     * Already-trimmed {@code processed} tracks are returned directly without re-slicing.
     */
    public static PcmFrameSource selectWindowedAudioSource(
            PcmFrameSource original,
            PcmFrameSource processed,
            boolean useProcessed,
            boolean processedTrimmed,
            long trimStartMs,
            long trimEndMs) {
        boolean usingProcessed = useProcessed && processed != null;
        PcmFrameSource base = usingProcessed ? processed : (original != null ? original : processed);
        if (base == null) return null;
        if (base == processed && processedTrimmed) {
            return base;
        }
        return AvMediaEngine.sliceFrameSource(base, trimStartMs, trimEndMs);
    }

    /**
     * Pure-Java helper mapping an absolute timeline position in milliseconds to a frame offset
     * within the active windowed audio source. When {@code proportional} is true and the trim
     * window is bounded, maps proportionally across {@code [trimStartMs, trimEndMs]} so speed-adjusted
     * trimmed clips stay aligned with A/B switching.
     */
    public static long timelineMsToFrame(
            long positionMs,
            long trimStartMs,
            long trimEndMs,
            long totalFrames,
            int sampleRate,
            boolean proportional) {
        if (totalFrames <= 0L || sampleRate <= 0) return 0L;
        long safeStart = Math.max(0L, trimStartMs);
        boolean boundedEnd = trimEndMs > safeStart && trimEndMs < OPEN_END_MS;
        long boundedMs = AvTimelineMath.clamp(positionMs, safeStart, boundedEnd ? trimEndMs : Long.MAX_VALUE);
        long relMs = Math.max(0L, boundedMs - safeStart);
        if (proportional && boundedEnd) {
            long spanMs = trimEndMs - safeStart;
            double ratio = Math.max(0.0, Math.min(1.0, relMs / (double) spanMs));
            return AvTimelineMath.clamp(Math.round(ratio * totalFrames), 0L, totalFrames);
        }
        return AvTimelineMath.clamp(Math.round(relMs * (sampleRate / 1000.0)), 0L, totalFrames);
    }

    /**
     * Pure-Java helper mapping a playback frame offset back to an absolute timeline position in
     * milliseconds. Uses proportional mapping across {@code [trimStartMs, trimEndMs]} when
     * {@code proportional} is true and the trim window is bounded.
     */
    public static long frameToTimelineMs(
            long currentFrame,
            long totalFrames,
            int sampleRate,
            long trimStartMs,
            long trimEndMs,
            boolean proportional) {
        long safeStart = Math.max(0L, trimStartMs);
        boolean boundedEnd = trimEndMs > safeStart && trimEndMs < OPEN_END_MS;
        if (proportional && boundedEnd && totalFrames > 0L) {
            double ratio = Math.max(0.0, Math.min(1.0, currentFrame / (double) totalFrames));
            long spanMs = trimEndMs - safeStart;
            return safeStart + Math.round(ratio * spanMs);
        }
        long relMs = sampleRate > 0 ? Math.round(Math.max(0L, currentFrame) * 1000.0 / sampleRate) : 0L;
        return safeStart + relMs;
    }

    private PcmFrameSource currentAudioSource() {
        if (useProcessed.get() && processedAudio != null) return processedAudio;
        return originalAudio != null ? originalAudio : processedAudio;
    }

    private boolean isUsingTrimmedProcessed() {
        PcmFrameSource active = currentAudioSource();
        return processedTrimmed && processedAudio != null && active == processedAudio;
    }

    private PcmFrameSource activeWindowedAudioSource() {
        return selectWindowedAudioSource(
                originalAudio, processedAudio, useProcessed.get(), processedTrimmed, trimStartMs, trimEndMs);
    }

    private void playAudio() {
        if (streamingPlayer.isPaused()) {
            streamingPlayer.resume();
            notifyPlaying(true);
            return;
        }
        PcmFrameSource windowed = activeWindowedAudioSource();
        if (windowed == null || windowed.totalFrames() <= 0L) return;
        long startFrame = timelineMsToFrame(
                pendingAudioPositionMs, trimStartMs, trimEndMs,
                windowed.totalFrames(), windowed.sampleRate(), isUsingTrimmedProcessed());
        if (startFrame >= windowed.totalFrames()) {
            startFrame = 0L;
        }
        notifyPlaying(true);
        streamingPlayer.start(windowed, startFrame, audioListener);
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
