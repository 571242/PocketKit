package cn.xianhua.pocketkit.voiceoverlay;

import android.app.*;
import android.content.*;
import android.content.pm.ServiceInfo;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.media.*;
import android.net.Uri;
import android.os.*;
import android.provider.Settings;
import android.view.*;
import android.widget.*;
import cn.xianhua.pocketkit.AvWorkbenchActivity;
import cn.xianhua.pocketkit.ToolUi;
import cn.xianhua.pocketkit.av.AvMediaExporter;
import cn.xianhua.pocketkit.voice.AndroidAudioIo;
import cn.xianhua.pocketkit.voice.DspNodes;
import cn.xianhua.pocketkit.voice.DspVoiceProcessor;
import cn.xianhua.pocketkit.voice.PcmTrackStore;
import cn.xianhua.pocketkit.voice.VoiceProcessor;
import cn.xianhua.pocketkit.voice.VoiceStorage;
import java.io.*;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * User-started foreground local streaming recorder.
 * Uses the shared streaming DSP engine, AudioRecord.READ_BLOCKING, M4A/WAV export,
 * and automatic stale export cache cleanup. Never injects audio into another app.
 */
public final class VoiceOverlayService extends Service {
    private static final String CHANNEL = "voice_overlay", STOP = "voice_overlay_stop";
    private static final int NOTIFY = 989;
    private static final int RECORD_CHUNK_SAMPLES = 2048;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private volatile boolean destroyed, stopCapture;
    private volatile AudioRecord activeRecorder;
    private boolean busy, capturing;
    private VoiceProcessor.Preset preset = VoiceProcessor.Preset.CLEAR;
    private float pitchSemitones = 0f;
    private float speed = 1f;
    private AndroidAudioIo.ExportFormat exportFormat = AndroidAudioIo.ExportFormat.M4A;
    private String outputMime = AndroidAudioIo.ExportFormat.M4A.mimeType;
    private WindowManager manager;
    private WindowManager.LayoutParams position;
    private LinearLayout panel, expanded, controls;
    private TextView status, ball;
    private int dockSide = -1;
    private Button record, presetBtn, formatBtn, preview, share;
    private MediaPlayer player;
    private Uri outputUri;
    private boolean collapsed;

    @Override
    public void onCreate() {
        super.onCreate();
        getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel(CHANNEL, "悬浮录音", NotificationManager.IMPORTANCE_LOW));
        worker.execute(() -> VoiceStorage.cleanupExports(exportsDir(), VoiceStorage.DEFAULT_EXPORT_MAX_AGE_MS, null));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        try {
            if (intent != null && !busy) {
                preset = VoiceProcessor.Preset.fromIndex(intent.getIntExtra("preset", 1));
                float p = intent.getFloatExtra("pitch", 0f);
                pitchSemitones = Float.isFinite(p)
                        ? Math.max(VoiceProcessor.MIN_PITCH_SEMITONES, Math.min(VoiceProcessor.MAX_PITCH_SEMITONES, p))
                        : 0f;
                float s = intent.getFloatExtra("speed", 1f);
                speed = Float.isFinite(s)
                        ? Math.max(VoiceProcessor.MIN_SPEED, Math.min(VoiceProcessor.MAX_SPEED, s))
                        : 1f;
                String fmt = intent.getStringExtra("format");
                exportFormat = "WAV".equalsIgnoreCase(fmt)
                        ? AndroidAudioIo.ExportFormat.WAV
                        : AndroidAudioIo.ExportFormat.M4A;
            }
            PendingIntent close = PendingIntent.getService(this, NOTIFY,
                    new Intent(this, VoiceOverlayService.class).setAction(STOP), PendingIntent.FLAG_IMMUTABLE);
            PendingIntent open = PendingIntent.getActivity(this, NOTIFY,
                    new Intent(this, AvWorkbenchActivity.class)
                            .putExtra("tool_id", "V01")
                            .putExtra("legacy_tool_id", "V03")
                            .putExtra("title", "影音工作台"),
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            Notification notification = new Notification.Builder(this, CHANNEL)
                    .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                    .setContentTitle("拾用 · 悬浮录音")
                    .setContentText("悬浮控制已开启 · " + preset.label())
                    .setContentIntent(open)
                    .setOngoing(true)
                    .addAction(new Notification.Action.Builder(null, "关闭", close).build())
                    .build();
            if (Build.VERSION.SDK_INT >= 30) {
                startForeground(NOTIFY, notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE | ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            } else {
                startForeground(NOTIFY, notification);
            }
            if (!Settings.canDrawOverlays(this)) throw new IllegalStateException("悬浮窗权限已关闭");
            if (panel == null) createWindow();
            else refresh();
        } catch (RuntimeException e) {
            Toast.makeText(this, "悬浮录音未启动：" + e.getMessage(), Toast.LENGTH_LONG).show();
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    private void createWindow() {
        manager = getSystemService(WindowManager.class);
        panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        expanded = new LinearLayout(this);
        expanded.setOrientation(LinearLayout.VERTICAL);
        expanded.setPadding(dp(8), dp(4), dp(8), dp(6));
        expanded.setBackground(ToolUi.fill(Color.rgb(23, 52, 55), dp(14), Color.rgb(101, 206, 193), dp(1)));
        TextView title = text("变声", 14);
        title.setContentDescription("拖到侧边收起变声窗口");
        expanded.addView(title, new LinearLayout.LayoutParams(-1, dp(40)));
        status = text("就绪", 12);
        expanded.addView(status);
        controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.VERTICAL);
        expanded.addView(controls);
        presetBtn = button("音色：" + preset.label(), this::cyclePreset);
        formatBtn = button("格式：" + exportFormat.name(), this::toggleFormat);
        record = button("录音", this::toggleRecord);
        preview = button("试听", this::preview);
        share = button("分享", this::share);
        button("收起", () -> collapse(EdgeDock.nearest(position.x, position.width, screenWidth())));
        button("关闭", this::stopSelf);

        ball = text("变声", 12);
        ball.setGravity(Gravity.CENTER);
        ball.setContentDescription("变声小球，点击展开，拖动移动");
        ball.setBackground(ToolUi.ripple(this, Color.rgb(23, 52, 55), dp(24), Color.rgb(101, 206, 193), dp(1)));
        ball.setOnClickListener(v -> expand());
        panel.addView(expanded);
        position = new WindowManager.LayoutParams(
                Math.min(dp(226), screenWidth()),
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT);
        position.gravity = Gravity.TOP | Gravity.LEFT;
        position.x = dp(8);
        position.y = dp(60);
        attachDrag(title);
        attachDrag(ball);
        manager.addView(panel, position);
        refresh();
    }

    private void cyclePreset() {
        if (busy) return;
        VoiceProcessor.Preset[] all = VoiceProcessor.Preset.values();
        preset = all[(preset.ordinal() + 1) % all.length];
        refresh();
    }

    private void toggleFormat() {
        if (busy) return;
        exportFormat = exportFormat == AndroidAudioIo.ExportFormat.M4A
                ? AndroidAudioIo.ExportFormat.WAV
                : AndroidAudioIo.ExportFormat.M4A;
        refresh();
    }

    private int screenWidth() { return getResources().getDisplayMetrics().widthPixels; }
    private int screenHeight() { return getResources().getDisplayMetrics().heightPixels; }

    private void attachDrag(View handle) {
        handle.setOnTouchListener(new View.OnTouchListener() {
            float x, y; int ox, oy; boolean moved;
            @Override
            public boolean onTouch(View view, MotionEvent event) {
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        x = event.getRawX(); y = event.getRawY(); ox = position.x; oy = position.y; moved = false;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        float dx = event.getRawX() - x, dy = event.getRawY() - y;
                        if (Math.hypot(dx, dy) > ViewConfiguration.get(VoiceOverlayService.this).getScaledTouchSlop()) moved = true;
                        if (moved) {
                            position.x = EdgeDock.clamp(ox + (int) dx, screenWidth() - position.width);
                            position.y = EdgeDock.clamp(oy + (int) dy, screenHeight() - panel.getHeight());
                            layout();
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                        if (moved) {
                            int side = EdgeDock.nearEdge(position.x, position.width, screenWidth(), dp(24));
                            if (collapsed) collapse(EdgeDock.nearest(position.x, position.width, screenWidth()));
                            else if (side != 0) collapse(side);
                        } else {
                            view.performClick();
                        }
                        return true;
                    case MotionEvent.ACTION_CANCEL:
                        return true;
                    default:
                        return false;
                }
            }
        });
    }

    private void collapse(int side) {
        dockSide = side; collapsed = true; panel.removeAllViews();
        panel.addView(ball, new LinearLayout.LayoutParams(-1, -1));
        position.width = position.height = dp(48);
        position.x = EdgeDock.x(side, position.width, screenWidth());
        position.y = EdgeDock.clamp(position.y, screenHeight() - position.height);
        layout();
        refresh();
    }
    private void expand() {
        if (!collapsed) return;
        collapsed = false;
        panel.removeAllViews();
        panel.addView(expanded);
        position.width = Math.min(dp(226), screenWidth());
        position.height = WindowManager.LayoutParams.WRAP_CONTENT;
        position.x = EdgeDock.x(dockSide, position.width, screenWidth());
        position.y = EdgeDock.clamp(position.y, screenHeight() - dp(380));
        layout();
        panel.post(() -> {
            if (!destroyed) {
                position.y = EdgeDock.clamp(position.y, screenHeight() - panel.getHeight());
                layout();
            }
        });
    }

    private void layout() {
        if (panel != null && panel.isAttachedToWindow()) manager.updateViewLayout(panel, position);
    }

    @Override
    public void onConfigurationChanged(android.content.res.Configuration config) {
        super.onConfigurationChanged(config);
        if (panel == null) return;
        if (collapsed) collapse(dockSide);
        else {
            position.width = Math.min(dp(226), screenWidth());
            position.x = EdgeDock.clamp(position.x, screenWidth() - position.width);
            position.y = EdgeDock.clamp(position.y, screenHeight() - panel.getHeight());
            layout();
        }
    }
    private void toggleRecord() {
        if (capturing) {
            stopCapture = true;
            AudioRecord rec = activeRecorder;
            if (rec != null) {
                try { rec.stop(); } catch (RuntimeException ignored) {}
            }
            record.setEnabled(false);
            status.setText("停止中…");
            return;
        }
        if (busy) return;
        releasePlayer();
        stopCapture = false;
        busy = true;
        capturing = true;
        refresh();
        status.setText("录音中…");
        final VoiceProcessor.Preset chosenPreset = preset;
        final float chosenPitch = pitchSemitones;
        final float chosenSpeed = speed;
        final AndroidAudioIo.ExportFormat chosenFormat = exportFormat;

        worker.execute(() -> {
            AudioRecord recorder = null;
            PcmTrackStore recordedStore = null;
            PcmTrackStore processedStore = null;
            try {
                if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                        != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    throw new SecurityException("麦克风权限已关闭");
                }
                int sampleRate = supportedRecordRate();
                int minimum = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
                if (minimum <= 0) throw new IOException("设备不支持麦克风 PCM 录音");
                recorder = new AudioRecord(MediaRecorder.AudioSource.MIC, sampleRate,
                        AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(minimum * 2, 8192));
                if (recorder.getState() != AudioRecord.STATE_INITIALIZED) throw new IOException("麦克风不可用");
                activeRecorder = recorder;

                recordedStore = PcmTrackStore.create(getCacheDir(), sampleRate, 1);
                short[] buffer = new short[RECORD_CHUNK_SAMPLES];
                double energySum = 0.0;
                long totalFrames = 0;
                long lastUiUpdate = 0;

                recorder.startRecording();
                if (recorder.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                    throw new IOException("麦克风未进入录音状态");
                }

                while (!destroyed && !stopCapture) {
                    int n = recorder.read(buffer, 0, buffer.length, AudioRecord.READ_BLOCKING);
                    if (n < 0) {
                        if (stopCapture || destroyed) break;
                        throw new IOException("录音失败：" + n);
                    }
                    if (n == 0) continue;
                    recordedStore.appendInterleavedShorts(buffer, n);
                    for (int i = 0; i < n; i++) {
                        float f = buffer[i] / 32768f;
                        energySum += f * f;
                    }
                    totalFrames += n;
                    long now = SystemClock.elapsedRealtime();
                    if (now - lastUiUpdate >= 500) {
                        lastUiUpdate = now;
                        double sec = totalFrames / (double) sampleRate;
                        main.post(() -> {
                            if (!destroyed && capturing) {
                                status.setText(String.format(java.util.Locale.ROOT, "录音中 %.1f 秒", sec));
                            }
                        });
                    }
                }

                activeRecorder = null;
                try { recorder.stop(); } catch (RuntimeException ignored) {}
                recorder.release();
                recorder = null;

                if (destroyed) return;
                if (totalFrames < sampleRate / 4L) throw new IOException("录音太短，请至少录制片刻");
                if (energySum / totalFrames < 1e-9) {
                    throw new IOException("录音近乎静音；其他应用可能占用麦克风，请结束游戏语音后重试");
                }

                main.post(() -> {
                    if (!destroyed) {
                        capturing = false;
                        refresh();
                        status.setText("转换中…");
                    }
                });

                processedStore = PcmTrackStore.create(getCacheDir(), sampleRate, 1);
                VoiceProcessor.Params params = new VoiceProcessor.Params(chosenPreset, chosenPitch, chosenSpeed);
                new DspVoiceProcessor().processStream(
                        recordedStore, processedStore, params, DspNodes.MasterSettings.neutral(), null, () -> destroyed);
                if (destroyed) return;

                File tmp = File.createTempFile("overlay-voice-", chosenFormat.extension, getCacheDir());
                Uri exportedUri;
                try {
                    if (chosenFormat == AndroidAudioIo.ExportFormat.M4A) {
                        AndroidAudioIo.exportM4a(tmp, processedStore, null, () -> destroyed);
                    } else {
                        AndroidAudioIo.exportWav(tmp, processedStore, null, () -> destroyed);
                    }
                    if (destroyed) return;
                    String displayName = "PocketKit-overlay-" + UUID.randomUUID().toString().substring(0, 8) + chosenFormat.extension;
                    exportedUri = AvMediaExporter.exportToMediaStore(this, tmp, displayName, chosenFormat.mimeType, false);
                    AvMediaExporter.cleanupLegacyCacheExports(this);
                } finally {
                    tmp.delete();
                }

                final Uri readyUri = exportedUri;
                final String readyMime = chosenFormat.mimeType;
                main.post(() -> {
                    if (destroyed) return;
                    outputUri = readyUri;
                    outputMime = readyMime;
                    busy = false;
                    capturing = false;
                    refresh();
                    status.setText("已存入媒体库 (" + chosenFormat.name() + ")");
                });
            } catch (Exception e) {
                main.post(() -> {
                    if (!destroyed) {
                        busy = false;
                        capturing = false;
                        refresh();
                        status.setText("未完成：" + e.getMessage());
                    }
                });
            } catch (Error e) {
                main.post(() -> {
                    if (!destroyed) {
                        busy = false;
                        capturing = false;
                        refresh();
                        status.setText("未完成：内存不足或处理失败");
                    }
                });
                throw e;
            } finally {
                activeRecorder = null;
                if (recorder != null) {
                    try { recorder.stop(); } catch (RuntimeException ignored) {}
                    recorder.release();
                }
                if (recordedStore != null) recordedStore.close();
                if (processedStore != null) processedStore.close();
            }
        });
    }

    private int supportedRecordRate() {
        for (int rate : new int[]{ 48000, 44100, 24000, 16000 }) {
            if (AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT) > 0) {
                return rate;
            }
        }
        return 24000;
    }

    private File exportsDir() {
        return new File(getCacheDir(), "manager-exports");
    }

    private void preview() {
        if (busy || outputUri == null) return;
        if (player != null) {
            releasePlayer();
            refresh();
            return;
        }
        try {
            player = new MediaPlayer();
            player.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build());
            player.setDataSource(this, outputUri);
            player.setOnCompletionListener(p -> { releasePlayer(); refresh(); });
            player.setOnErrorListener((p, w, e) -> { releasePlayer(); refresh(); status.setText("试听失败：" + w); return true; });
            player.setOnPreparedListener(p -> { if (!destroyed && player == p) { p.start(); refresh(); } });
            player.prepareAsync();
            refresh();
        } catch (IOException | RuntimeException e) {
            releasePlayer();
            refresh();
            status.setText("试听失败：" + e.getMessage());
        }
    }

    private void share() {
        if (busy || outputUri == null) return;
        releasePlayer();
        refresh();
        try {
            AvMediaExporter.shareUri(this, outputUri, outputMime, "分享音频");
        } catch (RuntimeException e) {
            status.setText("无法打开分享面板，音频已保存至系统媒体库");
        }
    }

    private void refresh() {
        if (record == null) return;
        if (presetBtn != null) {
            presetBtn.setText("音色：" + preset.label());
            presetBtn.setEnabled(!busy);
        }
        if (formatBtn != null) {
            formatBtn.setText("格式：" + exportFormat.name());
            formatBtn.setEnabled(!busy);
        }
        record.setText(capturing ? "停止录音" : "录音");
        record.setEnabled(!busy || capturing);
        preview.setEnabled(!busy && outputUri != null);
        share.setEnabled(!busy && outputUri != null);
        preview.setText(player == null ? "试听" : "停止试听");
        if (ball != null) {
            ball.setText(capturing ? "录音" : busy ? "转换" : player != null ? "试听" : "变声");
            ball.setTextColor(capturing ? Color.rgb(255, 180, 170) : Color.WHITE);
        }
    }

    private void releasePlayer() {
        if (player != null) {
            player.release();
            player = null;
        }
    }

    private int dp(int n) { return Math.round(n * getResources().getDisplayMetrics().density); }
    private TextView text(String value, int size) { TextView v = new TextView(this); v.setText(value); v.setTextSize(size); v.setTextColor(Color.WHITE); return v; }

    private Button button(String label, Runnable action) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(14);
        b.setMinHeight(dp(44));
        b.setOnClickListener(v -> {
            try { action.run(); } catch (RuntimeException e) { status.setText("未完成：" + e.getMessage()); }
        });
        controls.addView(b, new LinearLayout.LayoutParams(-1, -2));
        return b;
    }

    @Override
    public void onDestroy() {
        destroyed = true;
        stopCapture = true;
        AudioRecord rec = activeRecorder;
        if (rec != null) {
            try { rec.stop(); } catch (RuntimeException ignored) {}
        }
        worker.shutdownNow();
        releasePlayer();
        VoiceStorage.cleanupExports(exportsDir(), VoiceStorage.DEFAULT_EXPORT_MAX_AGE_MS, null);
        if (panel != null && manager != null) {
            try { manager.removeView(panel); } catch (RuntimeException ignored) {}
        }
        panel = null;
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
