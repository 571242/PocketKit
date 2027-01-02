package cn.xianhua.pocketkit;

import android.Manifest;
import android.content.ClipData;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.Gravity;
import android.view.TextureView;
import android.view.View;
import android.widget.AdapterView;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

import cn.xianhua.pocketkit.av.AvDraftStore;
import cn.xianhua.pocketkit.av.AvMediaEngine;
import cn.xianhua.pocketkit.av.AvMediaExporter;
import cn.xianhua.pocketkit.av.AvPreviewController;
import cn.xianhua.pocketkit.av.AvTimelineMath;
import cn.xianhua.pocketkit.av.MediaTimelineView;
import cn.xianhua.pocketkit.core.SizeFmt;
import cn.xianhua.pocketkit.local.TtsHelper;
import cn.xianhua.pocketkit.media.Cancel;
import cn.xianhua.pocketkit.media.MediaIo;
import cn.xianhua.pocketkit.media.VideoTool;
import cn.xianhua.pocketkit.media.video.SubtitleParser;
import cn.xianhua.pocketkit.media.video.VideoEditSpec;
import cn.xianhua.pocketkit.voice.AudioWorkbenchEngine;
import cn.xianhua.pocketkit.voice.DspNodes;
import cn.xianhua.pocketkit.voice.DspVoiceProcessor;
import cn.xianhua.pocketkit.voice.PcmFrameSource;
import cn.xianhua.pocketkit.voice.PcmTrackStore;
import cn.xianhua.pocketkit.voice.VoiceProcessor;
import cn.xianhua.pocketkit.voice.VoiceStorage;
import cn.xianhua.pocketkit.voice.VoiceTeardownCoordinator;
import cn.xianhua.pocketkit.voiceoverlay.VoiceOverlayService;

/**
 * Additive offline audio, video, and voice workbench supporting {@code 048}, {@code V01},
 * {@code V02}, {@code 080}, {@code A08}, and {@code V03}.
 *
 * <p>Uses disk-backed streaming {@link PcmTrackStore} recording (no artificial duration cap),
 * delegates playback/M4A/video pipelines to the hardened {@code master} engines, and coordinates
 * background worker teardown via {@link VoiceTeardownCoordinator} and {@link AudioWorkbenchEngine}.
 *
 * <p>Host-JVM contract: no Android runtime calls or {@code System.loadLibrary} in static blocks,
 * so {@code tools/release-coverage.py} and {@link ToolRegistry} can inspect {@link #supports(String)}
 * and {@link #limitation(String)} safely on JDK 17.
 */
public final class AvWorkbenchActivity extends BaseToolActivity {
    private static final int REQ_PICK_MEDIA = 8101;
    private static final int REQ_PICK_REPLACE_AUDIO = 8102;
    private static final int REQ_PICK_BATCH = 8103;
    private static final int REQ_CREATE_SAF = 8104;
    private static final int REQ_PERM_MIC = 8105;
    private static final int REQ_PERM_NOTIFY = 8106;
    private static final int REQ_PICK_APPEND_AUDIO = 8107;
    private static final int REQ_PICK_SUBTITLE = 8108;
    private static final int REQ_PICK_MERGE_VIDEOS = 8109;
    private static final int RECORD_CHUNK_SAMPLES = 2048;

    private static final int[] VIDEO_ROTATION_CHOICES = {0, 90, 180, 270};
    private static final float[] VIDEO_SPEED_CHOICES = {1.0f, 0.5f, 0.75f, 1.25f, 1.5f, 2.0f};

    private static final String[] SUPPORTED_IDS = {"048", "V01", "V02", "080", "A08", "V03", "V04"};

    public static boolean supports(String id) {
        if (id == null) return false;
        for (String candidate : SUPPORTED_IDS) {
            if (candidate.equals(id)) return true;
        }
        return false;
    }

    public static String limitation(String id) {
        if (!supports(id)) {
            return id == null || id.isEmpty() ? "缺少 tool_id。" : "暂时没有这个影音工具。";
        }
        return "离线音视频工作台：支持时间轴波形/缩略图预览、裁剪压缩、音轨提取/静音/替换、"
                + "系统 TTS 配音、流式麦克风录音、本地 DSP 变声、悬浮录音、格式转换与批量导出。"
                + "不提供云端 AI 音色、DRM 解密或游戏麦克风注入；重编码能力取决于设备自带编解码器。";
    }

    private final ExecutorService draftExecutor = Executors.newSingleThreadExecutor();
    private final AtomicBoolean jobRunning = new AtomicBoolean(false);
    private final AtomicBoolean recording = new AtomicBoolean(false);
    private final DspVoiceProcessor voiceProcessor = new DspVoiceProcessor();
    private final AudioWorkbenchEngine workbenchEngine = new AudioWorkbenchEngine();
    private final VoiceTeardownCoordinator teardownCoordinator = new VoiceTeardownCoordinator();

    private volatile Cancel activeCancel = new Cancel();
    private volatile AudioRecord audioRecord;
    private volatile PcmTrackStore processedStore;
    private volatile boolean processedStoreTrimmed;
    private TtsHelper ttsHelper;
    private AvPreviewController previewController;

    private AvDraftStore.AvDraft draft = new AvDraftStore.AvDraft();
    private Uri activeSourceUri;
    private boolean activeSourceIsVideo;
    private volatile int[] activeVideoDims;
    private volatile List<SubtitleParser.Cue> subtitleCues = Collections.emptyList();
    private final List<Uri> mergeVideoUris = new ArrayList<>();
    private boolean restoringDraftUi;

    private File lastExportedScratch;
    private String lastExportName = "PocketKit-output.wav";
    private String lastExportMime = "audio/wav";
    private boolean lastExportIsVideo = false;
    private Uri lastSavedMediaStoreUri;

    private boolean startRecordAfterPermission;

    // UI references
    private FrameLayout videoFrame;
    private TextureView videoSurface;
    private TextView sourceBadge;
    private Button playPauseBtn;
    private Button abToggleBtn;
    private MediaTimelineView timelineView;
    private Button cancelJobBtn;

    private final Map<String, TextView> drawerTabs = new LinkedHashMap<>();
    private final Map<String, LinearLayout> drawerPanels = new LinkedHashMap<>();

    // Drawer controls
    private TextView audioTrackStatusLabel;
    private TextView audioGainLabel;
    private SeekBar audioGainSeek;
    private TextView audioFadeInLabel;
    private SeekBar audioFadeInSeek;
    private TextView audioFadeOutLabel;
    private SeekBar audioFadeOutSeek;
    private Spinner audioFadeCurveSpinner;
    private TextView videoSplitStatusLabel;
    private Spinner videoResSpinner;
    private Spinner videoBitrateSpinner;
    private Spinner videoCropSpinner;
    private Spinner videoRotateSpinner;
    private CheckBox videoFlipHBox;
    private CheckBox videoFlipVBox;
    private Spinner videoSpeedSpinner;
    private TextView videoSubtitleLabel;
    private TextView videoMergeLabel;
    private EditText ttsInput;
    private Spinner voicePresetSpinner;
    private SeekBar pitchSeek;
    private SeekBar speedSeek;
    private TextView pitchLabel;
    private TextView speedLabel;
    private Button recordBtn;
    private Spinner convertFormatSpinner;
    private Spinner batchActionSpinner;
    private TextView batchQueueLabel;

    /** Returns the specialized legacy AV tabs reachable from inside the unified V04 workbench. */
    static List<ToolCatalog.TabSpec> specializedTabs() {
        List<ToolCatalog.TabSpec> all = ToolCatalog.tabsFor("V04");
        List<ToolCatalog.TabSpec> specialized = new ArrayList<>();
        for (ToolCatalog.TabSpec tab : all) {
            if (!"V04".equals(tab.id)) {
                specialized.add(tab);
            }
        }
        return java.util.Collections.unmodifiableList(specialized);
    }

    @Override protected void onCreate(Bundle state) {
        getIntent().putExtra(WorkbenchTabBar.EXTRA_HIDE_TABS, true);
        getIntent().putExtra("title", ToolCatalog.name("V04", "影音工作台"));
        super.onCreate(state);
        if (!supports(toolId)) {
            note("这个工具暂时不可用。");
            show(limitation(toolId));
            return;
        }

        ttsHelper = new TtsHelper(this);
        previewController = new AvPreviewController(this, new AvPreviewController.Callback() {
            @Override public void onPositionChanged(long positionMs) {
                if (timelineView != null) timelineView.setPlayhead(positionMs);
                draft.playheadMs = positionMs;
            }

            @Override public void onPlaybackStateChanged(boolean playing) {
                if (playPauseBtn != null) playPauseBtn.setText(playing ? "暂停" : "播放");
            }

            @Override public void onPreviewError(String message) {
                show("预览提示：" + message);
            }
        });

        buildCanvasArea();
        buildTimelineArea();
        buildModularDrawer();
        buildExportBar();
        buildSpecializedSwitcher();

        String incomingLegacy = getIntent().getStringExtra("legacy_tool_id");
        String initialTabOverride = (incomingLegacy != null && !incomingLegacy.isEmpty())
                ? AvDraftStore.drawerTabForLegacyId(incomingLegacy)
                : (!"V01".equals(toolId) && !"V04".equals(toolId) ? AvDraftStore.drawerTabForLegacyId(toolId) : null);

        File filesDir = getFilesDir();
        try {
            draftExecutor.execute(() -> {
                VoiceStorage.purgeLegacyModels(filesDir);
                AvDraftStore.cleanupOrphanedScratch(filesDir);
                AvMediaExporter.cleanupLegacyCacheExports(this);
                AvDraftStore.AvDraft loaded = AvDraftStore.load(filesDir);
                if (initialTabOverride != null) {
                    loaded.activeTab = initialTabOverride;
                }
                runOnUiThread(() -> {
                    if (!isFinishing() && !isDestroyed()) {
                        applyLoadedDraft(loaded);
                    }
                });
            });
        } catch (RejectedExecutionException ignored) { }
    }

    private void buildCanvasArea() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(12), dp(12), dp(12), dp(12));
        card.setBackground(ToolUi.fill(surface, dp(18), Color.TRANSPARENT, 0));

        sourceBadge = new TextView(this);
        ToolUi.text(sourceBadge, ink, 14);
        sourceBadge.setText("未加载媒体 · 点击下方「导入媒体」或在「变声」标签录音/配音");
        card.addView(sourceBadge);

        videoFrame = new FrameLayout(this);
        videoFrame.setBackgroundColor(0xFF0C1524);
        videoSurface = new TextureView(this);
        videoFrame.addView(videoSurface, new FrameLayout.LayoutParams(-1, -1));
        videoFrame.setVisibility(View.GONE);
        LinearLayout.LayoutParams vfLp = new LinearLayout.LayoutParams(-1, dp(196));
        vfLp.topMargin = dp(8);
        card.addView(videoFrame, vfLp);
        previewController.attachTextureView(videoSurface);

        LinearLayout transport = new LinearLayout(this);
        transport.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(-1, -2);
        tLp.topMargin = dp(10);

        Button importBtn = makeMiniButton("导入媒体", true, this::pickMedia);
        playPauseBtn = makeMiniButton("播放", false, () -> {
            if (previewController != null) previewController.togglePlayPause();
        });
        abToggleBtn = makeMiniButton("对比:效果B", false, this::toggleAbPreview);
        Button splitBtn = makeMiniButton("分割", false, () -> {
            if (timelineView == null) return;
            int before = timelineView.getSplitPointsMs().size();
            timelineView.addSplitAtPlayhead();
            int after = timelineView.getSplitPointsMs().size();
            if (after > before) {
                show("已添加分割点，当前共 " + (after + 1) + " 段（可在音频或视频抽屉分段/拼接导出）。");
            } else if (timelineView.getDurationMs() <= AvTimelineMath.MIN_TRIM_GAP_MS) {
                show("请先导入或录制媒体后再添加分割点。");
            } else {
                show("当前播放头距离端点或已有分割点过近，请移动播放头后再分割。");
            }
        });
        Button resetBtn = makeMiniButton("重置", false, () -> {
            if (timelineView != null) timelineView.resetTrim();
        });

        addRowButtons(transport, importBtn, playPauseBtn, abToggleBtn, splitBtn, resetBtn);
        card.addView(transport, tLp);
        body.addView(card, new LinearLayout.LayoutParams(-1, -2));
    }

    private void buildTimelineArea() {
        timelineView = new MediaTimelineView(this, dark);
        timelineView.setListener(new MediaTimelineView.Listener() {
            @Override public void onPlayheadChanged(long playheadMs, boolean fromUser) {
                draft.playheadMs = playheadMs;
                if (fromUser && previewController != null) {
                    previewController.seekTo(playheadMs);
                }
            }

            @Override public void onTrimChanged(long trimStartMs, long trimEndMs, boolean fromUser) {
                draft.trimStartMs = trimStartMs;
                draft.trimEndMs = trimEndMs;
                if (previewController != null) {
                    previewController.setTrimRange(trimStartMs, trimEndMs);
                }
                scheduleDraftSave();
            }

            @Override public void onSplitsChanged(List<Long> splitPointsMs) {
                draft.splitPointsMs.clear();
                draft.splitPointsMs.addAll(splitPointsMs);
                updateSplitAndTrackStatus();
                scheduleDraftSave();
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(10);
        body.addView(timelineView, lp);
    }

    private void buildModularDrawer() {
        LinearLayout tabBar = new LinearLayout(this);
        tabBar.setPadding(0, dp(10), 0, dp(8));
        String[][] tabs = {
                {AvDraftStore.TAB_AUDIO, "音频"},
                {AvDraftStore.TAB_VIDEO, "视频"},
                {AvDraftStore.TAB_VOICE, "变声"},
                {AvDraftStore.TAB_CONVERT, "转换"},
                {AvDraftStore.TAB_BATCH, "批量"}
        };
        for (int i = 0; i < tabs.length; i++) {
            final String key = tabs[i][0];
            TextView tab = new TextView(this);
            tab.setText(tabs[i][1]);
            ToolUi.text(tab, muted, 13);
            tab.setGravity(Gravity.CENTER);
            tab.setMinHeight(dp(48));
            tab.setPadding(dp(4), dp(8), dp(4), dp(8));
            tab.setFocusable(true);
            tab.setOnClickListener(v -> selectDrawerTab(key));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
            if (i < tabs.length - 1) lp.rightMargin = dp(4);
            tabBar.addView(tab, lp);
            drawerTabs.put(key, tab);
        }
        body.addView(tabBar);

        LinearLayout savedBody = body;
        for (String[] tab : tabs) {
            String key = tab[0];
            LinearLayout panel = new LinearLayout(this);
            panel.setOrientation(LinearLayout.VERTICAL);
            panel.setPadding(dp(14), dp(10), dp(14), dp(14));
            panel.setBackground(ToolUi.fill(surface, dp(18), Color.TRANSPARENT, 0));
            body = panel;
            switch (key) {
                case AvDraftStore.TAB_AUDIO: buildAudioPanel(); break;
                case AvDraftStore.TAB_VIDEO: buildVideoPanel(); break;
                case AvDraftStore.TAB_VOICE: buildVoicePanel(); break;
                case AvDraftStore.TAB_CONVERT: buildConvertPanel(); break;
                case AvDraftStore.TAB_BATCH: buildBatchPanel(); break;
            }
            body = savedBody;
            savedBody.addView(panel, new LinearLayout.LayoutParams(-1, -2));
            drawerPanels.put(key, panel);
        }
    }

    private void buildAudioPanel() {
        note("音频工具：支持按时间轴区间与分割点裁剪/分段导出、追加多段合并、播放头非破坏分割、音量增益与淡入淡出、响度归一化及无损提取音轨。");
        audioTrackStatusLabel = note("轨道状态：尚未加载音频");
        button("按时间轴裁剪音频", this::runAudioTrim);
        button("响度归一化（-1 dBFS）", this::runAudioNormalize);
        button("从视频提取音轨（无损）", this::runExtractAudio);

        LinearLayout edlRow = new LinearLayout(this);
        Button appendBtn = makeMiniButton("追加合并音频", false, this::pickAppendAudioMedia);
        Button splitTrackBtn = makeMiniButton("播放头分割", false, this::splitAudioTrackAtPlayhead);
        Button undoBtn = makeMiniButton("撤销编辑", false, this::undoAudioEdl);
        addRowButtons(edlRow, appendBtn, splitTrackBtn, undoBtn);
        LinearLayout.LayoutParams edlLp = new LinearLayout.LayoutParams(-1, -2);
        edlLp.topMargin = dp(8);
        body.addView(edlRow, edlLp);

        audioGainLabel = note("音量增益：0 dB");
        audioGainSeek = new SeekBar(this);
        audioGainSeek.setMax(48);
        audioGainSeek.setProgress(24);
        audioGainSeek.setContentDescription("音量增益，负二十四到正二十四分贝");
        audioGainSeek.setOnSeekBarChangeListener(new SimpleSeekBarListener() {
            @Override public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                int db = progress - 24;
                audioGainLabel.setText("音量增益：" + (db > 0 ? "+" : "") + db + " dB");
            }
        });
        body.addView(audioGainSeek);

        audioFadeInLabel = note("淡入：0.0 秒");
        audioFadeInSeek = new SeekBar(this);
        audioFadeInSeek.setMax(50);
        audioFadeInSeek.setProgress(0);
        audioFadeInSeek.setContentDescription("淡入时长，零到五秒");
        audioFadeInSeek.setOnSeekBarChangeListener(new SimpleSeekBarListener() {
            @Override public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                audioFadeInLabel.setText(String.format(Locale.ROOT, "淡入：%.1f 秒", progress / 10f));
            }
        });
        body.addView(audioFadeInSeek);

        audioFadeOutLabel = note("淡出：0.0 秒");
        audioFadeOutSeek = new SeekBar(this);
        audioFadeOutSeek.setMax(50);
        audioFadeOutSeek.setProgress(0);
        audioFadeOutSeek.setContentDescription("淡出时长，零到五秒");
        audioFadeOutSeek.setOnSeekBarChangeListener(new SimpleSeekBarListener() {
            @Override public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                audioFadeOutLabel.setText(String.format(Locale.ROOT, "淡出：%.1f 秒", progress / 10f));
            }
        });
        body.addView(audioFadeOutSeek);

        audioFadeCurveSpinner = select("淡入淡出曲线",
                DspNodes.FadeCurve.EQUAL_POWER.label(),
                DspNodes.FadeCurve.LINEAR.label());
        button("应用音量与淡入淡出（更新 B 轨）", this::runAudioGainAndFade);
    }

    private void buildVideoPanel() {
        note("视频工具：无损裁剪、多段分割拼接、H.264 压缩、裁切/旋转/翻转、倍速、SRT/VTT 字幕烧录、多视频合并、静音与替换音轨。");
        videoSplitStatusLabel = note("分段状态：单段（未设置分割点）");
        button("无损裁剪视频", this::runVideoTrim);
        videoResSpinner = select("压缩分辨率", "保持原始", "1080p", "720p", "480p");
        videoBitrateSpinner = select("视频码率", "自动（按分辨率）", "1 Mbps（最小）", "2 Mbps", "4 Mbps", "8 Mbps");
        button("压缩视频（H.264）", this::runVideoCompress);
        button("视频静音（移除音轨）", this::runVideoMute);
        button("替换视频音轨（选音频或用当前变声）", this::pickReplaceAudioOrUseProcessed);

        note("—— 画面变换 / 倍速 / 字幕烧录 ——");
        videoCropSpinner = select("画面裁切", "不裁切", "16:9 横屏", "9:16 竖屏", "1:1 正方形", "4:3");
        videoRotateSpinner = select("顺时针旋转", "0°（保持）", "90°", "180°", "270°");

        LinearLayout flipRow = new LinearLayout(this);
        videoFlipHBox = new CheckBox(this);
        videoFlipHBox.setText("水平翻转");
        videoFlipHBox.setMinHeight(dp(48));
        ToolUi.text(videoFlipHBox, ink, 14);
        videoFlipVBox = new CheckBox(this);
        videoFlipVBox.setText("垂直翻转");
        videoFlipVBox.setMinHeight(dp(48));
        ToolUi.text(videoFlipVBox, ink, 14);
        flipRow.addView(videoFlipHBox, new LinearLayout.LayoutParams(0, -2, 1));
        flipRow.addView(videoFlipVBox, new LinearLayout.LayoutParams(0, -2, 1));
        body.addView(flipRow);

        videoSpeedSpinner = select("播放倍速（音画同步）", "1.0x 原速", "0.5x 慢放", "0.75x", "1.25x", "1.5x", "2.0x 倍速");
        videoSubtitleLabel = note("字幕：未加载（支持 SRT / VTT）");
        LinearLayout subRow = new LinearLayout(this);
        Button pickSubBtn = makeMiniButton("选择 SRT/VTT 字幕", false, this::pickSubtitleFile);
        Button clearSubBtn = makeMiniButton("清除字幕", false, this::clearSubtitleSelection);
        addRowButtons(subRow, pickSubBtn, clearSubBtn);
        body.addView(subRow);

        button("应用画面编辑/倍速/字幕并导出（MP4）", this::runVideoAdvancedEdit);

        note("—— 多视频合并（按选择顺序拼接）——");
        videoMergeLabel = note("待合并视频：0 个");
        LinearLayout mergeRow = new LinearLayout(this);
        Button pickMergeBtn = makeMiniButton("选择多个视频", false, this::pickMergeVideos);
        Button runMergeBtn = makeMiniButton("合并视频（MP4）", true, this::runVideoMerge);
        addRowButtons(mergeRow, pickMergeBtn, runMergeBtn);
        body.addView(mergeRow);
    }

    private void buildVoicePanel() {
        note("声音工坊：系统 TTS 配音、流式磁盘麦克风录音（无时长上限）、本地 DSP 变声与悬浮窗录音。");
        ttsInput = field("文字配音（TTS）", "输入要合成的中文或英文文本");
        ttsInput.setMinLines(2);
        ttsInput.setGravity(Gravity.TOP);

        LinearLayout sourceRow = new LinearLayout(this);
        Button ttsBtn = makeMiniButton("合成配音", true, this::runTtsSynthesis);
        recordBtn = makeMiniButton("开始录音", false, this::toggleMicRecording);
        Button ttsSetBtn = makeMiniButton("语音设置", false, () -> ttsHelper.openSettings());
        addRowButtons(sourceRow, ttsBtn, recordBtn, ttsSetBtn);
        LinearLayout.LayoutParams srLp = new LinearLayout.LayoutParams(-1, -2);
        srLp.topMargin = dp(8);
        body.addView(sourceRow, srLp);

        voicePresetSpinner = select("DSP 变声音色", VoiceProcessor.Preset.labels());
        pitchLabel = note("音调：0 半音");
        pitchSeek = new SeekBar(this);
        pitchSeek.setMax(16);
        pitchSeek.setProgress(8);
        pitchSeek.setContentDescription("音调，负八到正八半音");
        pitchSeek.setOnSeekBarChangeListener(new SimpleSeekBarListener() {
            @Override public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                int semi = progress - 8;
                pitchLabel.setText("音调：" + (semi > 0 ? "+" : "") + semi + " 半音");
                draft.pitchSemitones = semi;
                if (fromUser) scheduleDraftSave();
            }
        });
        body.addView(pitchSeek);

        speedLabel = note("速度：1.00×");
        speedSeek = new SeekBar(this);
        speedSeek.setMax(50);
        speedSeek.setProgress(25);
        speedSeek.setContentDescription("速度，零点七五到一点二五倍");
        speedSeek.setOnSeekBarChangeListener(new SimpleSeekBarListener() {
            @Override public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                float spd = 0.75f + progress / 100f;
                speedLabel.setText(String.format(Locale.ROOT, "速度：%.2f×", spd));
                draft.speed = spd;
                if (fromUser) scheduleDraftSave();
            }
        });
        body.addView(speedSeek);

        button("应用 DSP 变声并更新 B 轨对比", this::runDspVoiceChange);
        button("启动悬浮录音变声（前台服务）", this::launchFloatingOverlay);
        Button stopOverlayBtn = button("关闭悬浮录音窗口", () -> {
            stopService(new Intent(this, VoiceOverlayService.class));
            show("已请求关闭悬浮录音窗口。");
        });
        stopOverlayBtn.setTextColor(muted);
        stopOverlayBtn.setBackground(ToolUi.ripple(this, Color.TRANSPARENT, dp(14), Color.TRANSPARENT, 0));
    }

    private void buildConvertPanel() {
        note("格式转换：使用本机 Android MediaCodec / MediaMuxer 离线转换容器与编码。");
        convertFormatSpinner = select("目标格式",
                "WAV（16-bit PCM 无损音频）",
                "M4A（AAC 128 kbps 音频）",
                "MP4（视频容器重封装）");
        convertFormatSpinner.setOnItemSelectedListener(new SimpleItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                if (!restoringDraftUi) {
                    draft.convertFormat = AvDraftStore.convertFormatForIndex(pos);
                    scheduleDraftSave();
                }
            }
        });
        button("开始转换并准备导出", this::runConvert);
    }

    private void buildBatchPanel() {
        note("批量队列：一次选择多个音视频文件，按所选动作依次处理并直接写入系统媒体库。");
        batchActionSpinner = select("批量操作",
                "提取音轨（视频 → M4A）",
                "响度归一化（音频 → WAV）",
                "视频压缩 720p（视频 → MP4）",
                "应用当前 DSP 变声（音频 → WAV）");
        batchActionSpinner.setOnItemSelectedListener(new SimpleItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                if (!restoringDraftUi) {
                    draft.batchAction = AvDraftStore.batchActionForIndex(pos);
                    scheduleDraftSave();
                }
            }
        });
        batchQueueLabel = note("当前队列：0 个文件");
        button("选择多个媒体文件", this::pickBatchMedia);
        button("执行批量导出到媒体库", this::runBatchExport);
    }

    private void buildExportBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setPadding(0, dp(12), 0, 0);
        Button saveMediaStore = makeMiniButton("保存到媒体库", true, this::exportCurrentToMediaStore);
        Button saveSaf = makeMiniButton("另存为 (SAF)", false, this::exportCurrentViaSaf);
        Button shareBtn = makeMiniButton("分享", false, this::shareLastExport);
        addRowButtons(bar, saveMediaStore, saveSaf, shareBtn);
        body.addView(bar, new LinearLayout.LayoutParams(-1, -2));

        cancelJobBtn = button("取消当前任务", this::cancelActiveJob);
        cancelJobBtn.setVisibility(View.GONE);
    }

    private void buildSpecializedSwitcher() {
        List<ToolCatalog.TabSpec> tabs = specializedTabs();
        if (tabs.isEmpty()) return;

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(12), dp(10), dp(12), dp(10));
        card.setBackground(ToolUi.fill(surface, dp(16), Color.TRANSPARENT, 0));

        TextView heading = new TextView(this);
        heading.setText("专项工具（高级编辑）");
        ToolUi.text(heading, muted, 12);
        card.addView(heading);

        HorizontalScrollView scroll = new HorizontalScrollView(this);
        scroll.setHorizontalScrollBarEnabled(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(6), 0, 0);

        for (int i = 0; i < tabs.size(); i++) {
            final ToolCatalog.TabSpec tab = tabs.get(i);
            TextView pill = new TextView(this);
            pill.setText(tab.label);
            ToolUi.text(pill, accent, 13);
            pill.setGravity(Gravity.CENTER);
            pill.setMinHeight(dp(48));
            pill.setPadding(dp(12), dp(8), dp(12), dp(8));
            pill.setFocusable(true);
            pill.setContentDescription("打开专项工具：" + tab.label);
            pill.setBackground(ToolUi.ripple(this, Color.TRANSPARENT, dp(12), outline, dp(1)));
            pill.setOnClickListener(v -> openSpecializedTool(tab));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
            if (i < tabs.size() - 1) lp.rightMargin = dp(8);
            row.addView(pill, lp);
        }

        scroll.addView(row);
        card.addView(scroll, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(-1, -2);
        cardLp.topMargin = dp(10);
        body.addView(card, cardLp);
    }

    private void openSpecializedTool(ToolCatalog.TabSpec tab) {
        if (jobRunning.get() || recording.get()) {
            show("请先等待或取消当前任务。");
            return;
        }
        scheduleDraftSave();
        WorkbenchTabBar.switchTo(this, "V04", tab);
    }

    private void selectDrawerTab(String key) {
        draft.activeTab = AvDraftStore.normalizeTab(key);
        for (Map.Entry<String, LinearLayout> e : drawerPanels.entrySet()) {
            e.getValue().setVisibility(e.getKey().equals(draft.activeTab) ? View.VISIBLE : View.GONE);
        }
        for (Map.Entry<String, TextView> e : drawerTabs.entrySet()) {
            boolean selected = e.getKey().equals(draft.activeTab);
            TextView tv = e.getValue();
            tv.setSelected(selected);
            tv.setTextColor(selected ? surface : muted);
            tv.setBackground(ToolUi.ripple(this, selected ? accent : surface, dp(12), Color.TRANSPARENT, 0));
        }
        scheduleDraftSave();
    }

    private void applyLoadedDraft(AvDraftStore.AvDraft loaded) {
        this.draft = loaded;
        restoringDraftUi = true;
        try {
            selectDrawerTab(loaded.activeTab);
            if (ttsInput != null) ttsInput.setText(loaded.ttsText);
            if (voicePresetSpinner != null) {
                voicePresetSpinner.setSelection(Math.max(0, Math.min(VoiceProcessor.Preset.values().length - 1, loaded.voicePreset)));
            }
            if (pitchSeek != null) pitchSeek.setProgress(Math.max(0, Math.min(16, Math.round(loaded.pitchSemitones) + 8)));
            if (speedSeek != null) speedSeek.setProgress(Math.max(0, Math.min(50, Math.round((loaded.speed - 0.75f) * 100f))));
            if (videoResSpinner != null) videoResSpinner.setSelection(Math.max(0, Math.min(3, loaded.videoResolutionIndex)));
            if (videoBitrateSpinner != null) videoBitrateSpinner.setSelection(Math.max(0, Math.min(4, loaded.videoBitrateIndex)));
            if (convertFormatSpinner != null) {
                convertFormatSpinner.setSelection(AvDraftStore.convertFormatIndex(loaded.convertFormat));
            }
            if (batchActionSpinner != null) {
                batchActionSpinner.setSelection(AvDraftStore.batchActionIndex(loaded.batchAction));
            }
            if (previewController != null) previewController.setUseProcessed(loaded.abProcessed);
        } finally {
            restoringDraftUi = false;
        }
        updateAbToggleLabel();
        updateBatchQueueLabel();
        updateSplitAndTrackStatus();

        if (!loaded.sourceScratchPath.isEmpty() && new File(loaded.sourceScratchPath).isFile()) {
            File scratchFile = new File(loaded.sourceScratchPath);
            boolean isVideo = "video".equals(loaded.mediaType);
            loadMediaIntoWorkbench(Uri.fromFile(scratchFile), loaded.sourceDisplayName, isVideo, true);
        } else if (!loaded.sourceUri.isEmpty()) {
            Uri uri = Uri.parse(loaded.sourceUri);
            boolean isVideo = "video".equals(loaded.mediaType);
            loadMediaIntoWorkbench(uri, loaded.sourceDisplayName, isVideo, true);
        }
    }

    private void scheduleDraftSave() {
        if (teardownCoordinator.isDestroyRequested() || draftExecutor.isShutdown()) return;
        if (ttsInput != null) draft.ttsText = ttsInput.getText().toString();
        if (voicePresetSpinner != null) draft.voicePreset = voicePresetSpinner.getSelectedItemPosition();
        if (videoResSpinner != null) draft.videoResolutionIndex = videoResSpinner.getSelectedItemPosition();
        if (videoBitrateSpinner != null) draft.videoBitrateIndex = videoBitrateSpinner.getSelectedItemPosition();
        if (convertFormatSpinner != null) {
            draft.convertFormat = AvDraftStore.convertFormatForIndex(convertFormatSpinner.getSelectedItemPosition());
        }
        if (batchActionSpinner != null) {
            draft.batchAction = AvDraftStore.batchActionForIndex(batchActionSpinner.getSelectedItemPosition());
        }
        final AvDraftStore.AvDraft snapshot = AvDraftStore.AvDraft.fromJson(draft.toJson());
        final File filesDir = getFilesDir();
        try {
            draftExecutor.execute(() -> {
                try { AvDraftStore.save(filesDir, snapshot); } catch (IOException ignored) { }
            });
        } catch (RejectedExecutionException ignored) { }
    }

    private synchronized void setProcessedStore(PcmTrackStore next, boolean trimmed) {
        PcmTrackStore old = processedStore;
        processedStore = next;
        processedStoreTrimmed = next != null && trimmed;
        if (old != null && old != next) {
            old.close();
        }
    }

    private void clearProcessedStore() {
        setProcessedStore(null, false);
    }

    private PcmFrameSource currentActiveAudioSource() {
        PcmTrackStore proc = processedStore;
        if (proc != null && previewController != null && previewController.isUseProcessed()) {
            return proc;
        }
        return workbenchEngine.isEmpty() ? proc : workbenchEngine.asFrameSource();
    }

    // ------------------------------------------------------------ Media loading & preview

    private void pickMedia() {
        if (jobRunning.get()) { show("请先等待或取消当前任务。"); return; }
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"video/*", "audio/*"});
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        UiLifecycle.startActivityForResultSafe(this, intent, REQ_PICK_MEDIA, null, this::fail);
    }

    private void releaseSourceUriPermissionIfReplaced(String previousUriString, String nextUriString) {
        if (previousUriString == null) return;
        String prev = previousUriString.trim();
        if (prev.isEmpty()) return;
        String next = nextUriString == null ? "" : nextUriString.trim();
        if (prev.equals(next)) return;
        Uri previous = Uri.parse(prev);
        if (!"content".equals(previous.getScheme())) return;
        try {
            getContentResolver().releasePersistableUriPermission(previous,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (SecurityException | IllegalArgumentException ignored) {
            // Prior grant may already be transient, revoked, or released.
        }
    }

    private void loadMediaIntoWorkbench(Uri uri, String displayName, boolean isVideo, boolean restoringDraft) {
        loadMediaIntoWorkbench(uri, displayName, isVideo, restoringDraft, null);
    }

    private void loadMediaIntoWorkbench(Uri uri, String displayName, boolean isVideo, boolean restoringDraft, String grantWarning) {
        activeSourceUri = uri;
        activeSourceIsVideo = isVideo;
        lastSavedMediaStoreUri = null;
        videoFrame.setVisibility(isVideo ? View.VISIBLE : View.GONE);
        String name = (displayName == null || displayName.isEmpty()) ? MediaIo.displayName(this, uri) : displayName;
        sourceBadge.setText((isVideo ? "视频：" : "音频：") + name);
        draft.sourceDisplayName = name;
        draft.mediaType = isVideo ? "video" : "audio";
        if (!"file".equals(uri.getScheme())) {
            String nextUri = uri.toString();
            releaseSourceUriPermissionIfReplaced(draft.sourceUri, nextUri);
            draft.sourceUri = nextUri;
        }

        if (isVideo) {
            previewController.loadVideo(uri);
        }

        final Cancel loadCancel = new Cancel();
        try {
            workers.execute(() -> {
                if (!teardownCoordinator.tryEnterWorker()) return;
                PcmTrackStore decoded = null;
                boolean kept = false;
                try {
                    long durMs = AvMediaEngine.probeDurationMs(this, uri);
                    int[] dims = isVideo ? AvMediaEngine.probeDisplayDimensions(this, uri) : null;
                    activeVideoDims = dims;
                    List<Bitmap> thumbs = isVideo ? AvMediaEngine.extractThumbnails(this, uri, 8, loadCancel) : null;
                    float[] wave = new float[0];
                    try {
                        decoded = AvMediaEngine.decodeAudioToStore(this, uri, getCacheDir(),
                                () -> loadCancel.isCancelled() || teardownCoordinator.isDestroyRequested());
                        wave = decoded.waveformPeaks().sampleForWidth(96);
                        if (durMs <= 0L) durMs = Math.round(decoded.durationSeconds() * 1000.0);
                        if (!teardownCoordinator.isDestroyRequested()) {
                            workbenchEngine.replaceWithSingleClip(decoded, name);
                            kept = true;
                            clearProcessedStore();
                        }
                    } catch (Exception ignored) {
                        // Silent or unsupported audio in video still renders thumbnails and supports MediaMuxer operations.
                    }
                    final long finalDur = durMs;
                    final PcmFrameSource edlSource = kept ? workbenchEngine.asFrameSource() : null;
                    final float[] finalWave = wave;
                    runOnUiThread(() -> {
                        if (isFinishing() || isDestroyed() || teardownCoordinator.isDestroyRequested()) {
                            if (thumbs != null) for (Bitmap b : thumbs) if (b != null) b.recycle();
                            return;
                        }
                        if (!isVideo && edlSource != null) {
                            previewController.loadAudio(edlSource, null);
                        }
                        if (restoringDraft && draft.durationMs > 0L && finalDur > 0L) {
                            timelineView.setState(finalDur, draft.trimStartMs, draft.trimEndMs, draft.playheadMs, draft.splitPointsMs);
                        } else {
                            timelineView.setDuration(finalDur);
                            draft.durationMs = finalDur;
                            draft.trimStartMs = 0L;
                            draft.trimEndMs = finalDur;
                            draft.playheadMs = 0L;
                            draft.splitPointsMs.clear();
                        }
                        previewController.setTrimRange(timelineView.getTrimStartMs(), timelineView.getTrimEndMs());
                        timelineView.setWaveform(finalWave);
                        timelineView.setThumbnails(thumbs);
                        updateAbToggleLabel();
                        updateSplitAndTrackStatus();
                        scheduleDraftSave();
                        String loadedMsg = "已加载：" + name + (finalDur > 0L ? "（时长 " + VideoTool.formatDuration(finalDur) + "）" : "");
                        if (grantWarning != null && !grantWarning.isEmpty()) {
                            loadedMsg = loadedMsg + "\n" + grantWarning;
                        }
                        show(loadedMsg);
                    });
                } finally {
                    if (!kept && decoded != null) decoded.close();
                    teardownCoordinator.exitWorker();
                }
            });
        } catch (RejectedExecutionException ignored) { }
    }

    private void toggleAbPreview() {
        if (processedStore == null) {
            show("尚无处理后的 B 轨音频；请先执行变声或响度归一化后再切换 A/B 对比。");
            return;
        }
        boolean next = !previewController.isUseProcessed();
        previewController.setUseProcessed(next);
        draft.abProcessed = next;
        updateAbToggleLabel();
        scheduleDraftSave();
    }

    private void updateAbToggleLabel() {
        if (abToggleBtn == null) return;
        if (processedStore == null) {
            abToggleBtn.setText("对比:原声A");
        } else {
            abToggleBtn.setText(previewController.isUseProcessed() ? "对比:效果B" : "对比:原声A");
        }
    }

    private void updateSplitAndTrackStatus() {
        List<AvTimelineMath.Segment> segs = activeTimelineSegments();
        int segCount = segs.size();
        if (videoSplitStatusLabel != null) {
            if (segCount > 1) {
                videoSplitStatusLabel.setText("分段状态：已分割为 " + segCount + " 段（裁剪/压缩/高级编辑将自动应用分段）");
            } else {
                videoSplitStatusLabel.setText("分段状态：单段（未设置分割点）");
            }
        }
        if (audioTrackStatusLabel != null) {
            int clips = workbenchEngine.clipCount();
            if (clips <= 0) {
                audioTrackStatusLabel.setText("轨道状态：尚未加载音频");
            } else {
                long totalMs = Math.round(workbenchEngine.totalDurationSeconds() * 1000.0);
                String segPart = segCount > 1 ? " · 时间轴 " + segCount + " 段" : "";
                String undoPart = workbenchEngine.canUndo() ? " · 可撤销" : "";
                audioTrackStatusLabel.setText("轨道状态：" + clips + " 个 EDL 片段（"
                        + VideoTool.formatDuration(totalMs) + "）" + segPart + undoPart);
            }
        }
    }

    private List<AvTimelineMath.Segment> activeTimelineSegments() {
        if (timelineView == null) return Collections.emptyList();
        return AvTimelineMath.resolveActiveSegments(
                timelineView.getTrimStartMs(),
                timelineView.getTrimEndMs(),
                timelineView.getDurationMs(),
                timelineView.getSplitPointsMs());
    }

    private void takePersistableReadPermission(Uri uri) {
        if (uri == null || "file".equals(uri.getScheme())) return;
        try {
            getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (RuntimeException ignored) { }
    }

    // ------------------------------------------------------------ Audio drawer actions

    private void runAudioTrim() {
        long start = timelineView.getTrimStartMs();
        long end = timelineView.getTrimEndMs();
        List<AvTimelineMath.Segment> segments = activeTimelineSegments();
        PcmFrameSource activeSource = (processedStoreTrimmed && !workbenchEngine.isEmpty())
                ? workbenchEngine.asFrameSource()
                : currentActiveAudioSource();
        if (activeSource != null && activeSource.totalFrames() > 0L) {
            if (segments.size() > 1) {
                new android.app.AlertDialog.Builder(this)
                        .setTitle("检测到 " + segments.size() + " 个时间轴分段")
                        .setItems(new String[]{
                                "分别导出全部 " + segments.size() + " 段到媒体库（WAV）",
                                "移除某一段并拼接导出（WAV）",
                                "按起止区间整体裁剪（忽略分割点）"
                        }, (d, which) -> {
                            if (which == 0) {
                                runAudioExportSegmentsSeparately(activeSource, segments);
                            } else if (which == 1) {
                                showAudioExcludeSegmentDialog(activeSource, segments);
                            } else {
                                runAudioTrimSingleSpan(activeSource, start, end);
                            }
                        })
                        .setNegativeButton("取消", null)
                        .show();
                return;
            }
            runAudioTrimSingleSpan(activeSource, start, end);
            return;
        }
        if (activeSourceUri == null) { show("请先导入音视频或录制音频。"); return; }
        if (segments.size() > 1) {
            runJob("按分段提取音频", cancel -> {
                int exported = 0;
                File lastFile = null;
                String lastExt = ".m4a";
                String lastMime = "audio/mp4";
                long total = timelineView.getDurationMs();
                for (int i = 0; i < segments.size(); i++) {
                    cancel.check();
                    AvTimelineMath.Segment seg = segments.get(i);
                    File segFile = MediaIo.scratch(this, ".m4a");
                    String mime = AvMediaEngine.extractAudio(this, activeSourceUri, seg.startMs, seg.endMs, total, segFile, cancel);
                    String ext = VideoTool.extensionFor(mime);
                    String outMime = VideoTool.mimeFor(mime);
                    AvMediaExporter.exportToMediaStore(this, segFile, "PocketKit-audio-seg" + (i + 1) + ext, outMime, false);
                    if (lastFile != null && lastFile.exists()) lastFile.delete();
                    lastFile = segFile;
                    lastExt = ext;
                    lastMime = outMime;
                    exported++;
                }
                if (lastFile != null) {
                    setPreparedExport(lastFile, "PocketKit-audio-seg" + exported + lastExt, lastMime, false);
                }
                final int count = exported;
                UiLifecycle.runIfAlive(AvWorkbenchActivity.this, () -> show("已按分割点分别导出 " + count + " 段音频到系统媒体库（Music/PocketKit）。"));
            });
            return;
        }
        runJob("裁剪音频", cancel -> {
            File outFile = MediaIo.scratch(this, ".m4a");
            String mime = AvMediaEngine.extractAudio(this, activeSourceUri, start, end,
                    timelineView.getDurationMs(), outFile, cancel);
            String ext = VideoTool.extensionFor(mime);
            setPreparedExport(outFile, "PocketKit-audio-trim" + ext, VideoTool.mimeFor(mime), false);
            UiLifecycle.runIfAlive(AvWorkbenchActivity.this, () -> show("音频无损裁剪完成（" + SizeFmt.bytes(outFile.length()) + "）。请点击「保存到媒体库」导出。"));
        });
    }

    private void runAudioTrimSingleSpan(PcmFrameSource activeSource, long start, long end) {
        runJob("裁剪音频", cancel -> {
            PcmFrameSource sliced = AvMediaEngine.sliceFrameSource(activeSource, start, end);
            if (sliced.totalFrames() <= 0L) throw new IOException("所选裁剪区间为空");
            PcmTrackStore outStore = AvMediaEngine.copyToTrackStore(sliced, getCacheDir(), cancel::isCancelled);
            boolean kept = false;
            try {
                File outFile = MediaIo.scratch(this, ".wav");
                AvMediaEngine.writePcmToWav(outFile, outStore, cancel::isCancelled);
                setPreparedExport(outFile, "PocketKit-audio-trim.wav", "audio/wav", false);
                float[] peaks = outStore.waveformPeaks().sampleForWidth(96);
                setProcessedStore(outStore, true);
                kept = true;
                PcmFrameSource orig = workbenchEngine.isEmpty() ? outStore : workbenchEngine.asFrameSource();
                UiLifecycle.runIfAlive(AvWorkbenchActivity.this, () -> {
                    previewController.loadAudio(orig, outStore, true);
                    previewController.setUseProcessed(true);
                    draft.abProcessed = true;
                    timelineView.setWaveform(peaks);
                    updateAbToggleLabel();
                    scheduleDraftSave();
                    show("音频裁剪完成（" + VideoTool.formatDuration(start) + " – " + VideoTool.formatDuration(end)
                            + "，大小 " + SizeFmt.bytes(outFile.length()) + "）。可点击下方「保存到媒体库」导出。");
                });
            } finally {
                if (!kept) outStore.close();
            }
        });
    }

    private void runAudioExportSegmentsSeparately(PcmFrameSource activeSource, List<AvTimelineMath.Segment> segments) {
        runJob("分段导出音频", cancel -> {
            int exported = 0;
            File lastWav = null;
            for (int i = 0; i < segments.size(); i++) {
                cancel.check();
                AvTimelineMath.Segment seg = segments.get(i);
                PcmFrameSource sliced = AvMediaEngine.sliceFrameSource(activeSource, seg.startMs, seg.endMs);
                if (sliced.totalFrames() <= 0L) continue;
                File segWav = MediaIo.scratch(this, ".wav");
                AvMediaEngine.writePcmToWav(segWav, sliced, cancel::isCancelled);
                AvMediaExporter.exportToMediaStore(this, segWav, "PocketKit-audio-seg" + (i + 1) + ".wav", "audio/wav", false);
                if (lastWav != null && lastWav.exists()) lastWav.delete();
                lastWav = segWav;
                exported++;
            }
            if (exported == 0) throw new IOException("所有分段区间均为空，无法导出");
            if (lastWav != null) {
                setPreparedExport(lastWav, "PocketKit-audio-seg" + exported + ".wav", "audio/wav", false);
            }
            final int count = exported;
            UiLifecycle.runIfAlive(AvWorkbenchActivity.this, () -> show("已按分割点导出 " + count + " 个独立音频段到系统媒体库（Music/PocketKit）。"));
        });
    }

    private void showAudioExcludeSegmentDialog(PcmFrameSource activeSource, List<AvTimelineMath.Segment> segments) {
        String[] labels = new String[segments.size()];
        for (int i = 0; i < segments.size(); i++) {
            AvTimelineMath.Segment seg = segments.get(i);
            labels[i] = "移除第 " + (i + 1) + " 段（" + VideoTool.formatDuration(seg.startMs)
                    + " – " + VideoTool.formatDuration(seg.endMs) + "）";
        }
        new android.app.AlertDialog.Builder(this)
                .setTitle("选择要移除的音频段")
                .setItems(labels, (d, excludeIdx) -> {
                    List<AvTimelineMath.Segment> keptSegs = AvTimelineMath.excludeSegment(segments, excludeIdx);
                    runJob("拼接保留音频段", cancel -> {
                        List<PcmFrameSource> slices = new ArrayList<>();
                        for (AvTimelineMath.Segment seg : keptSegs) {
                            slices.add(AvMediaEngine.sliceFrameSource(activeSource, seg.startMs, seg.endMs));
                        }
                        PcmTrackStore outStore = AvMediaEngine.concatFrameSources(slices, getCacheDir(), cancel::isCancelled);
                        boolean kept = false;
                        try {
                            File outFile = MediaIo.scratch(this, ".wav");
                            AvMediaEngine.writePcmToWav(outFile, outStore, cancel::isCancelled);
                            setPreparedExport(outFile, "PocketKit-audio-stitched.wav", "audio/wav", false);
                            float[] peaks = outStore.waveformPeaks().sampleForWidth(96);
                            setProcessedStore(outStore, true);
                            kept = true;
                            PcmFrameSource orig = workbenchEngine.isEmpty() ? outStore : workbenchEngine.asFrameSource();
                            UiLifecycle.runIfAlive(AvWorkbenchActivity.this, () -> {
                                previewController.loadAudio(orig, outStore, true);
                                previewController.setUseProcessed(true);
                                draft.abProcessed = true;
                                timelineView.setWaveform(peaks);
                                updateAbToggleLabel();
                                scheduleDraftSave();
                                show("已移除第 " + (excludeIdx + 1) + " 段并拼接剩余 " + keptSegs.size() + " 段音频（"
                                        + SizeFmt.bytes(outFile.length()) + "）。可保存到媒体库或 SAF。");
                            });
                        } finally {
                            if (!kept) outStore.close();
                        }
                    });
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void pickAppendAudioMedia() {
        if (jobRunning.get()) { show("请先等待或取消当前任务。"); return; }
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("audio/*");
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        UiLifecycle.startActivityForResultSafe(this, intent, REQ_PICK_APPEND_AUDIO, null, this::fail);
    }

    private void appendAudioUris(List<Uri> uris) {
        if (uris == null || uris.isEmpty()) return;
        runJob("追加合并音频", cancel -> {
            int added = 0;
            for (Uri u : uris) {
                cancel.check();
                PcmTrackStore decoded = AvMediaEngine.decodeAudioToStore(this, u, getCacheDir(), cancel::isCancelled);
                boolean kept = false;
                try {
                    String name = MediaIo.displayName(this, u);
                    workbenchEngine.addClip(decoded, name);
                    kept = true;
                    added++;
                } finally {
                    if (!kept) decoded.close();
                }
            }
            refreshAudioEdlAfterEdit("已追加 " + added + " 个音频片段，当前共 " + workbenchEngine.clipCount() + " 段。");
        });
    }

    private void splitAudioTrackAtPlayhead() {
        if (workbenchEngine.isEmpty()) { show("请先导入、录音或合成音频后再分割。"); return; }
        long playheadMs = timelineView.getPlayheadMs();
        long frame = AvTimelineMath.msToFrame(playheadMs, workbenchEngine.outputSampleRate(), workbenchEngine.totalOutputFrames());
        boolean ok = workbenchEngine.splitAtTimelineFrame(frame);
        if (!ok) {
            show("当前播放头位于端点处，无法在此处分割 EDL 片段，请先拖动播放头到片段内部。");
            return;
        }
        timelineView.addSplitAtPlayhead();
        updateSplitAndTrackStatus();
        show("已在 " + VideoTool.formatDuration(playheadMs) + " 处非破坏分割音轨（当前 " + workbenchEngine.clipCount() + " 个 EDL 片段，可撤销）。");
    }

    private void undoAudioEdl() {
        if (!workbenchEngine.canUndo()) {
            show("当前没有可撤销的音频编辑步骤。");
            return;
        }
        if (!workbenchEngine.undo()) {
            show("撤销未生效。");
            return;
        }
        runJob("撤销音频编辑", cancel -> refreshAudioEdlAfterEdit("已撤销上一步音频编辑（当前 " + workbenchEngine.clipCount() + " 个片段）。"));
    }

    private void refreshAudioEdlAfterEdit(String message) throws Exception {
        clearProcessedStore();
        PcmFrameSource edlSource = workbenchEngine.asFrameSource();
        long durMs = Math.round(workbenchEngine.totalDurationSeconds() * 1000.0);
        float[] wave = new float[0];
        File previewWav = null;
        if (edlSource.totalFrames() > 0L) {
            try (PcmTrackStore tmpStore = AvMediaEngine.copyToTrackStore(edlSource, getCacheDir(), () -> activeCancel.isCancelled())) {
                wave = tmpStore.waveformPeaks().sampleForWidth(96);
                previewWav = MediaIo.scratch(this, ".wav");
                AvMediaEngine.writePcmToWav(previewWav, tmpStore, () -> activeCancel.isCancelled());
            }
        }
        if (previewWav != null) {
            setPreparedExport(previewWav, "PocketKit-audio-merged.wav", "audio/wav", false);
        }
        final float[] finalWave = wave;
        runOnUiThread(() -> {
            if (isFinishing() || isDestroyed()) return;
            draft.durationMs = durMs;
            draft.trimStartMs = 0L;
            draft.trimEndMs = durMs;
            timelineView.setDuration(durMs);
            timelineView.setWaveform(finalWave);
            if (!activeSourceIsVideo && edlSource.totalFrames() > 0L) {
                previewController.loadAudio(edlSource, null);
                previewController.setTrimRange(0L, durMs);
            }
            updateAbToggleLabel();
            updateSplitAndTrackStatus();
            scheduleDraftSave();
            show(message);
        });
    }

    private void runAudioGainAndFade() {
        PcmFrameSource activeSource = currentActiveAudioSource();
        if (activeSource == null || activeSource.totalFrames() <= 0L) {
            show("请先导入音频、或先录音/配音。");
            return;
        }
        float gainDb = audioGainSeek == null ? 0f : (audioGainSeek.getProgress() - 24);
        float fadeInSec = audioFadeInSeek == null ? 0f : (audioFadeInSeek.getProgress() / 10f);
        float fadeOutSec = audioFadeOutSeek == null ? 0f : (audioFadeOutSeek.getProgress() / 10f);
        DspNodes.FadeCurve curve = (audioFadeCurveSpinner != null && audioFadeCurveSpinner.getSelectedItemPosition() == 1)
                ? DspNodes.FadeCurve.LINEAR
                : DspNodes.FadeCurve.EQUAL_POWER;
        DspNodes.MasterSettings master = new DspNodes.MasterSettings(gainDb, fadeInSec, fadeOutSec, curve, false);
        VoiceProcessor.Params neutral = new VoiceProcessor.Params(VoiceProcessor.Preset.ORIGINAL, 0f, 1.0f);
        final boolean usingProcessed = processedStore != null && previewController.isUseProcessed();
        final boolean nextTrimmed = usingProcessed && processedStoreTrimmed;
        runJob("应用音量与淡入淡出", cancel -> {
            PcmTrackStore outStore;
            if (usingProcessed) {
                outStore = PcmTrackStore.create(getCacheDir(), activeSource.sampleRate(), activeSource.channels());
                try {
                    voiceProcessor.processStream(activeSource, outStore, neutral, master, null, cancel::isCancelled);
                } catch (Exception | Error ex) {
                    outStore.close();
                    throw ex;
                }
            } else {
                outStore = workbenchEngine.render(voiceProcessor, neutral, master, getCacheDir(), null, cancel::isCancelled);
            }
            boolean kept = false;
            try {
                File outFile = MediaIo.scratch(this, ".wav");
                AvMediaEngine.writePcmToWav(outFile, outStore, cancel::isCancelled);
                setPreparedExport(outFile, "PocketKit-audio-fx.wav", "audio/wav", false);
                float[] peaks = outStore.waveformPeaks().sampleForWidth(96);
                setProcessedStore(outStore, nextTrimmed);
                kept = true;
                PcmFrameSource orig = workbenchEngine.isEmpty() ? outStore : workbenchEngine.asFrameSource();
                UiLifecycle.runIfAlive(AvWorkbenchActivity.this, () -> {
                    previewController.loadAudio(orig, outStore, nextTrimmed);
                    previewController.setUseProcessed(true);
                    draft.abProcessed = true;
                    timelineView.setWaveform(peaks);
                    updateAbToggleLabel();
                    scheduleDraftSave();
                    show(String.format(Locale.ROOT,
                            "已应用增益 %+.0f dB、淡入 %.1f 秒、淡出 %.1f 秒（%s曲线，%s）。可用 A/B 对比并导出。",
                            gainDb, fadeInSec, fadeOutSec, curve.label(), SizeFmt.bytes(outFile.length())));
                });
            } finally {
                if (!kept) outStore.close();
            }
        });
    }

    private void runAudioNormalize() {
        PcmFrameSource activeSource = currentActiveAudioSource();
        if (activeSource == null || activeSource.totalFrames() <= 0L) {
            show("请先导入音频、或先录音/配音。");
            return;
        }
        final boolean normalizingProcessed = processedStore != null && previewController.isUseProcessed();
        final boolean nextTrimmed = normalizingProcessed && processedStoreTrimmed;
        runJob("响度归一化", cancel -> {
            VoiceProcessor.Params neutral = new VoiceProcessor.Params(VoiceProcessor.Preset.ORIGINAL, 0f, 1.0f);
            DspNodes.MasterSettings normMaster = new DspNodes.MasterSettings(
                    0f, 0f, 0f, DspNodes.FadeCurve.EQUAL_POWER, true);
            PcmTrackStore outStore;
            if (normalizingProcessed) {
                outStore = PcmTrackStore.create(getCacheDir(), activeSource.sampleRate(), activeSource.channels());
                try {
                    voiceProcessor.processStream(activeSource, outStore, neutral, normMaster, null, cancel::isCancelled);
                } catch (Exception | Error ex) {
                    outStore.close();
                    throw ex;
                }
            } else {
                outStore = workbenchEngine.render(voiceProcessor, neutral, normMaster,
                        getCacheDir(), null, cancel::isCancelled);
            }
            boolean kept = false;
            try {
                File outFile = MediaIo.scratch(this, ".wav");
                AvMediaEngine.writePcmToWav(outFile, outStore, cancel::isCancelled);
                setPreparedExport(outFile, "PocketKit-normalized.wav", "audio/wav", false);
                float[] peaks = nextTrimmed ? null : outStore.waveformPeaks().sampleForWidth(96);
                setProcessedStore(outStore, nextTrimmed);
                kept = true;
                PcmFrameSource origSource = workbenchEngine.isEmpty() ? outStore : workbenchEngine.asFrameSource();
                UiLifecycle.runIfAlive(AvWorkbenchActivity.this, () -> {
                    previewController.loadAudio(origSource, outStore, nextTrimmed);
                    previewController.setUseProcessed(true);
                    draft.abProcessed = true;
                    if (!nextTrimmed && peaks != null) {
                        timelineView.setWaveform(peaks);
                    }
                    updateAbToggleLabel();
                    scheduleDraftSave();
                    show("响度已归一化至 -1 dBFS（" + SizeFmt.bytes(outFile.length()) + "）。可用 A/B 按钮对比原声并导出。");
                });
            } finally {
                if (!kept) outStore.close();
            }
        });
    }

    private void runExtractAudio() {
        if (activeSourceUri == null) { show("请先导入视频文件。"); return; }
        long start = timelineView.getTrimStartMs();
        long end = timelineView.getTrimEndMs();
        long total = timelineView.getDurationMs();
        runJob("提取音轨", cancel -> {
            File outFile = MediaIo.scratch(this, ".m4a");
            String trackMime = AvMediaEngine.extractAudio(this, activeSourceUri, start, end, total, outFile, cancel);
            String ext = VideoTool.extensionFor(trackMime);
            setPreparedExport(outFile, "PocketKit-extracted" + ext, VideoTool.mimeFor(trackMime), false);
            UiLifecycle.runIfAlive(AvWorkbenchActivity.this, () -> show("音轨无损提取完成（" + trackMime + "，" + SizeFmt.bytes(outFile.length())
                    + "）。点击「保存到媒体库」导出。"));
        });
    }

    // ------------------------------------------------------------ Video drawer actions

    private void runVideoTrim() {
        if (activeSourceUri == null || !activeSourceIsVideo) { show("请先导入视频文件。"); return; }
        long start = timelineView.getTrimStartMs();
        long end = timelineView.getTrimEndMs();
        List<AvTimelineMath.Segment> segments = activeTimelineSegments();
        if (segments.size() > 1) {
            new android.app.AlertDialog.Builder(this)
                    .setTitle("检测到 " + segments.size() + " 个时间轴分段")
                    .setItems(new String[]{
                            "分别导出全部 " + segments.size() + " 段到媒体库（MP4）",
                            "移除某一段并拼接导出（MP4）",
                            "拼接全部 " + segments.size() + " 段为单个 MP4",
                            "仅按起止区间无损裁剪（忽略分割点）"
                    }, (d, which) -> {
                        if (which == 0) {
                            runVideoExportSegmentsSeparately(segments);
                        } else if (which == 1) {
                            showVideoExcludeSegmentDialog(segments);
                        } else if (which == 2) {
                            runVideoStitchSegments(segments, "拼接视频分段");
                        } else {
                            runVideoTrimSingleSpan(start, end);
                        }
                    })
                    .setNegativeButton("取消", null)
                    .show();
            return;
        }
        runVideoTrimSingleSpan(start, end);
    }

    private void runVideoTrimSingleSpan(long start, long end) {
        runJob("无损裁剪视频", cancel -> {
            File outFile = MediaIo.scratch(this, ".mp4");
            AvMediaEngine.trimVideo(this, activeSourceUri, start, end, true, outFile, cancel);
            setPreparedExport(outFile, "PocketKit-trimmed.mp4", "video/mp4", true);
            UiLifecycle.runIfAlive(AvWorkbenchActivity.this, () -> show("视频无损裁剪完成：" + VideoTool.formatDuration(start) + " – "
                    + VideoTool.formatDuration(end) + "（" + SizeFmt.bytes(outFile.length()) + "）。"));
        });
    }

    private void runVideoExportSegmentsSeparately(List<AvTimelineMath.Segment> segments) {
        runJob("分段导出视频", cancel -> {
            int exported = 0;
            File lastFile = null;
            for (int i = 0; i < segments.size(); i++) {
                cancel.check();
                AvTimelineMath.Segment seg = segments.get(i);
                File segFile = MediaIo.scratch(this, ".mp4");
                AvMediaEngine.trimVideo(this, activeSourceUri, seg.startMs, seg.endMs, true, segFile, cancel);
                AvMediaExporter.exportToMediaStore(this, segFile, "PocketKit-video-seg" + (i + 1) + ".mp4", "video/mp4", true);
                if (lastFile != null && lastFile.exists()) lastFile.delete();
                lastFile = segFile;
                exported++;
            }
            if (lastFile != null) {
                setPreparedExport(lastFile, "PocketKit-video-seg" + exported + ".mp4", "video/mp4", true);
            }
            final int count = exported;
            UiLifecycle.runIfAlive(AvWorkbenchActivity.this, () -> show("已按分割点导出 " + count + " 个独立视频段到系统媒体库（Movies/PocketKit）。"));
        });
    }

    private void showVideoExcludeSegmentDialog(List<AvTimelineMath.Segment> segments) {
        String[] labels = new String[segments.size()];
        for (int i = 0; i < segments.size(); i++) {
            AvTimelineMath.Segment seg = segments.get(i);
            labels[i] = "移除第 " + (i + 1) + " 段（" + VideoTool.formatDuration(seg.startMs)
                    + " – " + VideoTool.formatDuration(seg.endMs) + "）";
        }
        new android.app.AlertDialog.Builder(this)
                .setTitle("选择要移除的视频段")
                .setItems(labels, (d, excludeIdx) -> {
                    List<AvTimelineMath.Segment> kept = AvTimelineMath.excludeSegment(segments, excludeIdx);
                    runVideoStitchSegments(kept, "移除第 " + (excludeIdx + 1) + " 段并拼接视频");
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void runVideoStitchSegments(List<AvTimelineMath.Segment> segments, String label) {
        int resIdx = videoResSpinner == null ? 0 : videoResSpinner.getSelectedItemPosition();
        int brIdx = videoBitrateSpinner == null ? 0 : videoBitrateSpinner.getSelectedItemPosition();
        runJob(label, cancel -> {
            VideoEditSpec.Builder builder = new VideoEditSpec.Builder();
            for (AvTimelineMath.Segment seg : segments) {
                builder.addSegment(activeSourceUri, seg.startMs, seg.endMs);
            }
            VideoEditSpec spec = builder
                    .resolutionIndex(resIdx)
                    .bitrateIndex(brIdx)
                    .forceReencode(segments.size() > 1)
                    .build();
            File outFile = MediaIo.scratch(this, ".mp4");
            String report = AvMediaEngine.processVideoSpec(this, spec, outFile, cancel);
            setPreparedExport(outFile, "PocketKit-stitched.mp4", "video/mp4", true);
            UiLifecycle.runIfAlive(AvWorkbenchActivity.this, () -> show(label + "完成：" + report + "（" + SizeFmt.bytes(outFile.length()) + "）。"));
        });
    }

    private void runVideoCompress() {
        if (activeSourceUri == null || !activeSourceIsVideo) { show("请先导入视频文件。"); return; }
        int resIdx = videoResSpinner.getSelectedItemPosition();
        int brIdx = videoBitrateSpinner.getSelectedItemPosition();
        List<AvTimelineMath.Segment> segments = activeTimelineSegments();
        long start = timelineView.getTrimStartMs();
        long end = timelineView.getTrimEndMs();
        runJob("压缩视频", cancel -> {
            File outFile = MediaIo.scratch(this, ".mp4");
            String report = segments.size() > 1
                    ? AvMediaEngine.compressVideoSegments(this, activeSourceUri, segments, resIdx, brIdx, outFile, cancel)
                    : AvMediaEngine.compressVideo(this, activeSourceUri, resIdx, brIdx, start, end, outFile, cancel);
            setPreparedExport(outFile, "PocketKit-compressed.mp4", "video/mp4", true);
            UiLifecycle.runIfAlive(AvWorkbenchActivity.this, () -> show("视频压缩完成：" + report + "，文件大小 " + SizeFmt.bytes(outFile.length()) + "。"));
        });
    }

    private void pickSubtitleFile() {
        if (jobRunning.get()) { show("请先等待或取消当前任务。"); return; }
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        UiLifecycle.startActivityForResultSafe(this, intent, REQ_PICK_SUBTITLE, null, this::fail);
    }

    private void clearSubtitleSelection() {
        subtitleCues = Collections.emptyList();
        if (videoSubtitleLabel != null) {
            videoSubtitleLabel.setText("字幕：未加载（支持 SRT / VTT）");
        }
        show("已清除已选字幕。");
    }

    private void loadSubtitleFromUri(Uri uri) {
        runJob("解析字幕文件", cancel -> {
            List<SubtitleParser.Cue> parsed;
            try (InputStream in = MediaIo.openInput(this, uri)) {
                parsed = SubtitleParser.parse(in);
            }
            if (parsed.isEmpty()) {
                throw new IOException("未能从该文件中解析出有效 SRT / WebVTT 字幕条目。");
            }
            String name = MediaIo.displayName(this, uri);
            subtitleCues = parsed;
            UiLifecycle.runIfAlive(AvWorkbenchActivity.this, () -> {
                if (videoSubtitleLabel != null) {
                    videoSubtitleLabel.setText("已加载字幕：" + name + "（共 " + parsed.size() + " 条）");
                }
                show("字幕加载成功：" + name + "（" + parsed.size() + " 条）。");
            });
        });
    }

    private void runVideoAdvancedEdit() {
        if (activeSourceUri == null || !activeSourceIsVideo) { show("请先导入视频文件。"); return; }
        int cropIdx = videoCropSpinner == null ? 0 : videoCropSpinner.getSelectedItemPosition();
        int rotIdx = videoRotateSpinner == null ? 0 : videoRotateSpinner.getSelectedItemPosition();
        int userRot = (rotIdx >= 0 && rotIdx < VIDEO_ROTATION_CHOICES.length) ? VIDEO_ROTATION_CHOICES[rotIdx] : 0;
        boolean flipH = videoFlipHBox != null && videoFlipHBox.isChecked();
        boolean flipV = videoFlipVBox != null && videoFlipVBox.isChecked();
        int speedIdx = videoSpeedSpinner == null ? 0 : videoSpeedSpinner.getSelectedItemPosition();
        float speed = (speedIdx >= 0 && speedIdx < VIDEO_SPEED_CHOICES.length) ? VIDEO_SPEED_CHOICES[speedIdx] : 1.0f;
        int resIdx = videoResSpinner == null ? 0 : videoResSpinner.getSelectedItemPosition();
        int brIdx = videoBitrateSpinner == null ? 0 : videoBitrateSpinner.getSelectedItemPosition();
        List<SubtitleParser.Cue> subs = subtitleCues;
        List<AvTimelineMath.Segment> segments = activeTimelineSegments();
        long start = timelineView.getTrimStartMs();
        long end = timelineView.getTrimEndMs();

        runJob("视频画面与字幕处理", cancel -> {
            int[] dims = activeVideoDims;
            if (dims == null && cropIdx > 0) {
                dims = AvMediaEngine.probeDisplayDimensions(this, activeSourceUri);
                activeVideoDims = dims;
            }
            VideoEditSpec.CropRect crop = AvMediaEngine.resolveCropPreset(dims, userRot, cropIdx);
            VideoEditSpec.Builder builder = new VideoEditSpec.Builder();
            if (!segments.isEmpty()) {
                for (AvTimelineMath.Segment seg : segments) {
                    builder.addSegment(activeSourceUri, seg.startMs, seg.endMs);
                }
            } else {
                long safeEnd = end > start ? end : Long.MAX_VALUE / 2000L;
                builder.addSegment(activeSourceUri, Math.max(0L, start), safeEnd);
            }
            VideoEditSpec spec = builder
                    .crop(crop)
                    .rotationDegrees(userRot)
                    .flipHorizontal(flipH)
                    .flipVertical(flipV)
                    .speed(speed)
                    .resolutionIndex(resIdx)
                    .bitrateIndex(brIdx)
                    .subtitles(subs)
                    .build();
            File outFile = MediaIo.scratch(this, ".mp4");
            String report = AvMediaEngine.processVideoSpec(this, spec, outFile, cancel);
            setPreparedExport(outFile, "PocketKit-edited.mp4", "video/mp4", true);
            UiLifecycle.runIfAlive(AvWorkbenchActivity.this, () -> show("视频高级编辑完成：" + report + "，文件大小 " + SizeFmt.bytes(outFile.length()) + "。可保存到媒体库。"));
        });
    }

    private void pickMergeVideos() {
        if (jobRunning.get()) { show("请先等待或取消当前任务。"); return; }
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("video/*");
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        UiLifecycle.startActivityForResultSafe(this, intent, REQ_PICK_MERGE_VIDEOS, null, this::fail);
    }

    private void runVideoMerge() {
        if (mergeVideoUris.size() < 2) {
            show("请先至少选择 2 个视频文件后再合并。");
            return;
        }
        final List<Uri> snapshot = new ArrayList<>(mergeVideoUris);
        int speedIdx = videoSpeedSpinner == null ? 0 : videoSpeedSpinner.getSelectedItemPosition();
        float speed = (speedIdx >= 0 && speedIdx < VIDEO_SPEED_CHOICES.length) ? VIDEO_SPEED_CHOICES[speedIdx] : 1.0f;
        int resIdx = videoResSpinner == null ? 0 : videoResSpinner.getSelectedItemPosition();
        int brIdx = videoBitrateSpinner == null ? 0 : videoBitrateSpinner.getSelectedItemPosition();
        List<SubtitleParser.Cue> subs = subtitleCues;
        runJob("合并多个视频", cancel -> {
            VideoEditSpec.Builder builder = new VideoEditSpec.Builder();
            for (Uri u : snapshot) {
                cancel.check();
                long dur = AvMediaEngine.probeDurationMs(this, u);
                builder.addSegment(u, 0L, dur > 0L ? dur : Long.MAX_VALUE / 2000L);
            }
            VideoEditSpec spec = builder
                    .speed(speed)
                    .resolutionIndex(resIdx)
                    .bitrateIndex(brIdx)
                    .subtitles(subs)
                    .forceReencode(true)
                    .build();
            File outFile = MediaIo.scratch(this, ".mp4");
            String report = AvMediaEngine.processVideoSpec(this, spec, outFile, cancel);
            setPreparedExport(outFile, "PocketKit-merged.mp4", "video/mp4", true);
            UiLifecycle.runIfAlive(AvWorkbenchActivity.this, () -> show("多视频合并完成（共 " + snapshot.size() + " 个）：" + report
                    + "，文件大小 " + SizeFmt.bytes(outFile.length()) + "。可保存到媒体库。"));
        });
    }

    private void runVideoMute() {
        if (activeSourceUri == null || !activeSourceIsVideo) { show("请先导入视频文件。"); return; }
        long start = timelineView.getTrimStartMs();
        long end = timelineView.getTrimEndMs();
        runJob("视频静音", cancel -> {
            File outFile = MediaIo.scratch(this, ".mp4");
            AvMediaEngine.trimVideo(this, activeSourceUri, start, end, false, outFile, cancel);
            setPreparedExport(outFile, "PocketKit-muted.mp4", "video/mp4", true);
            UiLifecycle.runIfAlive(AvWorkbenchActivity.this, () -> show("已移除视频音轨（" + SizeFmt.bytes(outFile.length()) + "）。可保存到媒体库。"));
        });
    }

    private void pickReplaceAudioOrUseProcessed() {
        if (activeSourceUri == null || !activeSourceIsVideo) { show("请先导入视频文件。"); return; }
        if (jobRunning.get()) { show("请先等待或取消当前任务。"); return; }
        PcmTrackStore currentProcessed = processedStore;
        if (currentProcessed != null && currentProcessed.totalFrames() > 0L) {
            new android.app.AlertDialog.Builder(this)
                    .setTitle("替换视频音轨")
                    .setItems(new String[]{"使用当前变声/处理音频（自动编码为 AAC）", "从文件选择替换音频"}, (d, which) -> {
                        if (which == 0) runReplaceVideoAudioWithSource(currentProcessed);
                        else pickReplaceAudioFile();
                    })
                    .setNegativeButton("取消", null)
                    .show();
        } else {
            pickReplaceAudioFile();
        }
    }

    private void pickReplaceAudioFile() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("audio/*");
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        UiLifecycle.startActivityForResultSafe(this, intent, REQ_PICK_REPLACE_AUDIO, null, this::fail);
    }

    private void runReplaceVideoAudioWithSource(PcmFrameSource audioSource) {
        long start = timelineView.getTrimStartMs();
        long end = timelineView.getTrimEndMs();
        runJob("替换视频音轨", cancel -> {
            File tmpM4a = MediaIo.scratch(this, ".m4a");
            File outMp4 = MediaIo.scratch(this, ".mp4");
            try {
                AvMediaEngine.encodePcmToM4a(tmpM4a, audioSource, cancel::isCancelled);
                AvMediaEngine.replaceVideoAudio(this, activeSourceUri, Uri.fromFile(tmpM4a), start, end, outMp4, cancel);
                setPreparedExport(outMp4, "PocketKit-replaced-audio.mp4", "video/mp4", true);
                UiLifecycle.runIfAlive(AvWorkbenchActivity.this, () -> show("视频音轨替换完成（" + SizeFmt.bytes(outMp4.length()) + "）。"));
            } finally {
                tmpM4a.delete();
            }
        });
    }

    private void runReplaceVideoAudioWithUri(Uri audioUri) {
        long start = timelineView.getTrimStartMs();
        long end = timelineView.getTrimEndMs();
        runJob("替换视频音轨", cancel -> {
            File outMp4 = MediaIo.scratch(this, ".mp4");
            AvMediaEngine.replaceVideoAudio(this, activeSourceUri, audioUri, start, end, outMp4, cancel);
            setPreparedExport(outMp4, "PocketKit-replaced-audio.mp4", "video/mp4", true);
            UiLifecycle.runIfAlive(AvWorkbenchActivity.this, () -> show("视频音轨替换完成（" + SizeFmt.bytes(outMp4.length()) + "）。"));
        });
    }

    // ------------------------------------------------------------ Voice drawer actions

    private void runTtsSynthesis() {
        String text = ttsInput == null ? "" : ttsInput.getText().toString().trim();
        if (text.isEmpty()) { show("请先输入要合成的配音文字。"); return; }
        if (!jobRunning.compareAndSet(false, true)) { show("已有任务正在进行。"); return; }
        activeCancel = new Cancel();
        cancelJobBtn.setVisibility(View.VISIBLE);
        show("正在使用系统 TTS 合成语音…");
        try {
            File scratchWav = AvDraftStore.createScratchFile(getFilesDir(), "tts-", ".wav");
            ttsHelper.synthesizeToFile(text, scratchWav, new TtsHelper.SynthesisCallback() {
                @Override public void onDone(File audioFile) {
                    try {
                        workers.execute(() -> {
                            if (!teardownCoordinator.tryEnterWorker()) {
                                UiLifecycle.runIfAlive(AvWorkbenchActivity.this, AvWorkbenchActivity.this::finishJobUi);
                                return;
                            }
                            PcmTrackStore decoded = null;
                            boolean kept = false;
                            try {
                                decoded = AvMediaEngine.decodeAudioToStore(
                                        AvWorkbenchActivity.this, Uri.fromFile(audioFile), getCacheDir(),
                                        () -> activeCancel.isCancelled() || teardownCoordinator.isDestroyRequested());
                                float[] wave = decoded.waveformPeaks().sampleForWidth(96);
                                long durMs = Math.round(decoded.durationSeconds() * 1000.0);
                                workbenchEngine.replaceWithSingleClip(decoded, "TTS 配音");
                                kept = true;
                                clearProcessedStore();
                                PcmFrameSource edlSource = workbenchEngine.asFrameSource();
                                runOnUiThread(() -> {
                                    finishJobUi();
                                    if (isFinishing() || isDestroyed()) return;
                                    activeSourceUri = Uri.fromFile(audioFile);
                                    activeSourceIsVideo = false;
                                    videoFrame.setVisibility(View.GONE);
                                    sourceBadge.setText("配音素材：TTS（" + VideoTool.formatDuration(durMs) + "）");
                                    releaseSourceUriPermissionIfReplaced(draft.sourceUri, "");
                                    draft.sourceScratchPath = audioFile.getAbsolutePath();
                                    draft.sourceUri = "";
                                    draft.sourceDisplayName = "TTS 配音";
                                    draft.mediaType = "voice";
                                    draft.durationMs = durMs;
                                    draft.trimStartMs = 0L;
                                    draft.trimEndMs = durMs;
                                    timelineView.setDuration(durMs);
                                    timelineView.setWaveform(wave);
                                    timelineView.clearThumbnails();
                                    previewController.loadAudio(edlSource, null);
                                    previewController.setTrimRange(0L, durMs);
                                    updateAbToggleLabel();
                                    updateSplitAndTrackStatus();
                                    setPreparedExport(audioFile, "PocketKit-tts.wav", "audio/wav", false);
                                    scheduleDraftSave();
                                    show("TTS 合成完成（" + VideoTool.formatDuration(durMs) + "）。可试听、应用变声或直接导出。");
                                });
                            } catch (Exception ex) {
                                UiLifecycle.runIfAlive(AvWorkbenchActivity.this, () -> { finishJobUi(); fail(ex); });
                            } finally {
                                if (!kept && decoded != null) decoded.close();
                                teardownCoordinator.exitWorker();
                            }
                        });
                    } catch (RejectedExecutionException rejected) {
                        UiLifecycle.runIfAlive(AvWorkbenchActivity.this, AvWorkbenchActivity.this::finishJobUi);
                    }
                }

                @Override public void onError(Exception failure) {
                    scratchWav.delete();
                    UiLifecycle.runIfAlive(AvWorkbenchActivity.this, () -> { finishJobUi(); fail(failure); });
                }
            });
        } catch (Exception ex) {
            finishJobUi();
            fail(ex);
        }
    }

    private void toggleMicRecording() {
        if (recording.get()) {
            recording.set(false);
            AudioRecord rec = audioRecord;
            if (rec != null) {
                try { rec.stop(); } catch (RuntimeException ignored) { }
            }
            return;
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            startRecordAfterPermission = true;
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_PERM_MIC);
            return;
        }
        startMicRecording();
    }

    private void startMicRecording() {
        if (!jobRunning.compareAndSet(false, true)) { show("已有任务正在进行。"); return; }
        previewController.pause();
        activeCancel = new Cancel();
        recording.set(true);
        recordBtn.setText("停止录音");
        cancelJobBtn.setVisibility(View.VISIBLE);
        show("正在流式录音…无时长上限，离开页面自动停止并释放麦克风。");

        try {
            workers.execute(this::recordLoop);
        } catch (RejectedExecutionException rejected) {
            recording.set(false);
            recordBtn.setText("开始录音");
            finishJobUi();
        }
    }

    private AudioRecord createStartedRecorder(int sampleRate, int bufferBytes) {
        RuntimeException last = null;
        for (int source : new int[]{ MediaRecorder.AudioSource.MIC,
                MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.DEFAULT }) {
            AudioRecord candidate = null;
            try {
                candidate = new AudioRecord(source, sampleRate, AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT, bufferBytes);
                if (candidate.getState() != AudioRecord.STATE_INITIALIZED) {
                    throw new IllegalStateException("麦克风初始化失败");
                }
                candidate.startRecording();
                if (candidate.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                    throw new IllegalStateException("麦克风未进入录音状态");
                }
                return candidate;
            } catch (SecurityException denied) {
                if (candidate != null) candidate.release();
                throw denied;
            } catch (RuntimeException failure) {
                last = failure;
                if (candidate != null) {
                    try { candidate.release(); } catch (RuntimeException ignored) { }
                }
            }
        }
        throw new IllegalStateException("麦克风无法开始录音，可能正被其他应用占用", last);
    }

    private void recordLoop() {
        if (!teardownCoordinator.tryEnterWorker()) {
            recording.set(false);
            UiLifecycle.runIfAlive(AvWorkbenchActivity.this, () -> {
                if (recordBtn != null) recordBtn.setText("开始录音");
                finishJobUi();
            });
            return;
        }
        PcmTrackStore store = null;
        boolean kept = false;
        try {
            int sampleRate = supportedRecordRate();
            int min = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            int bufBytes = Math.max(min, sampleRate / 5);
            AudioRecord rec = createStartedRecorder(sampleRate, bufBytes);
            audioRecord = rec;

            store = PcmTrackStore.create(getCacheDir(), sampleRate, 1);
            short[] chunk = new short[RECORD_CHUNK_SAMPLES];
            long lastUi = 0L;
            while (recording.get() && !activeCancel.isCancelled() && !teardownCoordinator.isDestroyRequested()) {
                int n = rec.read(chunk, 0, chunk.length, AudioRecord.READ_BLOCKING);
                if (n < 0) {
                    if (!recording.get() || activeCancel.isCancelled()) break;
                    throw new IllegalStateException("录音读取失败：" + n);
                }
                if (n == 0) continue;
                store.appendInterleavedShorts(chunk, n);
                long now = SystemClock.elapsedRealtime();
                if (now - lastUi >= 400L) {
                    lastUi = now;
                    double sec = store.durationSeconds();
                    float[] liveWave = store.waveformPeaks().sampleForWidth(96);
                    runOnUiThread(() -> {
                        if (!isFinishing() && !isDestroyed()) {
                            timelineView.setWaveform(liveWave);
                            show(String.format(Locale.ROOT, "正在流式录音… %.1f 秒（%d Hz）", sec, sampleRate));
                        }
                    });
                }
            }
            if (!activeCancel.isCancelled() && !teardownCoordinator.isDestroyRequested() && store.totalFrames() > 0L) {
                File scratchWav = AvDraftStore.createScratchFile(getFilesDir(), "rec-", ".wav");
                AvMediaEngine.writePcmToWav(scratchWav, store,
                        () -> activeCancel.isCancelled() || teardownCoordinator.isDestroyRequested());
                float[] wave = store.waveformPeaks().sampleForWidth(96);
                long durMs = Math.round(store.durationSeconds() * 1000.0);
                double durSec = store.durationSeconds();
                workbenchEngine.replaceWithSingleClip(store, "麦克风录音");
                kept = true;
                clearProcessedStore();
                PcmFrameSource edlSource = workbenchEngine.asFrameSource();
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    activeSourceUri = Uri.fromFile(scratchWav);
                    activeSourceIsVideo = false;
                    videoFrame.setVisibility(View.GONE);
                    sourceBadge.setText("麦克风录音（" + VideoTool.formatDuration(durMs) + "）");
                    releaseSourceUriPermissionIfReplaced(draft.sourceUri, "");
                    draft.sourceScratchPath = scratchWav.getAbsolutePath();
                    draft.sourceUri = "";
                    draft.sourceDisplayName = "麦克风录音";
                    draft.mediaType = "voice";
                    draft.durationMs = durMs;
                    draft.trimStartMs = 0L;
                    draft.trimEndMs = durMs;
                    timelineView.setDuration(durMs);
                    timelineView.setWaveform(wave);
                    timelineView.clearThumbnails();
                    previewController.loadAudio(edlSource, null);
                    previewController.setTrimRange(0L, durMs);
                    updateAbToggleLabel();
                    updateSplitAndTrackStatus();
                    setPreparedExport(scratchWav, "PocketKit-record.wav", "audio/wav", false);
                    scheduleDraftSave();
                    show("录音完成：" + String.format(Locale.ROOT, "%.1f 秒", durSec) + "，可试听、变声或导出。");
                });
            }
        } catch (Exception ex) {
            if (!activeCancel.isCancelled() && !teardownCoordinator.isDestroyRequested()) {
                UiLifecycle.runIfAlive(AvWorkbenchActivity.this, () -> fail(ex));
            }
        } finally {
            if (!kept && store != null) store.close();
            recording.set(false);
            releaseRecorder();
            UiLifecycle.runIfAlive(AvWorkbenchActivity.this, () -> {
                if (recordBtn != null) recordBtn.setText("开始录音");
                finishJobUi();
            });
            teardownCoordinator.exitWorker();
        }
    }

    private synchronized void releaseRecorder() {
        AudioRecord rec = audioRecord;
        audioRecord = null;
        if (rec != null) {
            try { rec.stop(); } catch (RuntimeException ignored) { }
            try { rec.release(); } catch (RuntimeException ignored) { }
        }
    }

    private void runDspVoiceChange() {
        if (workbenchEngine.isEmpty()) { show("请先录音、合成 TTS 或导入音视频。"); return; }
        VoiceProcessor.Params params = currentVoiceParams();
        long start = timelineView.getTrimStartMs();
        long end = timelineView.getTrimEndMs();
        long totalDuration = timelineView.getDurationMs();
        boolean fullSpan = start <= 0L && (totalDuration <= 0L || end <= 0L || end >= totalDuration - 50L);
        runJob("DSP 变声", cancel -> {
            PcmTrackStore outStore;
            if (fullSpan) {
                outStore = workbenchEngine.render(voiceProcessor, params,
                        DspNodes.MasterSettings.neutral(), getCacheDir(), null, cancel::isCancelled);
            } else {
                PcmFrameSource sliced = AvMediaEngine.sliceFrameSource(workbenchEngine.asFrameSource(), start, end);
                if (sliced.totalFrames() <= 0L) throw new IOException("所选音频区间为空");
                outStore = PcmTrackStore.create(getCacheDir(),
                        voiceProcessor.outputSampleRate(sliced.sampleRate()), sliced.channels());
                try {
                    voiceProcessor.processStream(sliced, outStore, params,
                            DspNodes.MasterSettings.neutral(), null, cancel::isCancelled);
                } catch (Exception | Error ex) {
                    outStore.close();
                    throw ex;
                }
            }
            boolean kept = false;
            try {
                File outFile = MediaIo.scratch(this, ".wav");
                AvMediaEngine.writePcmToWav(outFile, outStore, cancel::isCancelled);
                setPreparedExport(outFile, "PocketKit-voice.wav", "audio/wav", false);
                float[] peaks = fullSpan ? outStore.waveformPeaks().sampleForWidth(96) : null;
                double sec = outStore.durationSeconds();
                int outRate = outStore.sampleRate();
                boolean trimmed = !fullSpan;
                setProcessedStore(outStore, trimmed);
                kept = true;
                PcmFrameSource origSource = workbenchEngine.asFrameSource();
                UiLifecycle.runIfAlive(AvWorkbenchActivity.this, () -> {
                    previewController.loadAudio(origSource, outStore, trimmed);
                    previewController.setUseProcessed(true);
                    draft.abProcessed = true;
                    if (fullSpan && peaks != null) {
                        timelineView.setWaveform(peaks);
                    }
                    updateAbToggleLabel();
                    scheduleDraftSave();
                    show(String.format(Locale.ROOT, "变声完成：%.1f 秒，%d Hz。可点击「对比:效果B」与原声 A 实时切换试听。",
                            sec, outRate));
                });
            } finally {
                if (!kept) outStore.close();
            }
        });
    }

    private void launchFloatingOverlay() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_PERM_MIC);
            show("请先授予麦克风权限后再开启悬浮录音。");
            return;
        }
        if (!Settings.canDrawOverlays(this)) {
            startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName())));
            show("请先在系统设置中授予悬浮窗权限。");
            return;
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_PERM_NOTIFY);
        }
        VoiceProcessor.Params params = currentVoiceParams();
        Intent svc = new Intent(this, VoiceOverlayService.class)
                .putExtra("preset", voicePresetSpinner.getSelectedItemPosition())
                .putExtra("pitch", params.pitchSemitones)
                .putExtra("speed", params.speed);
        startForegroundService(svc);
        show("悬浮录音服务已启动（预设：" + voicePresetSpinner.getSelectedItem() + "）。");
    }

    // ------------------------------------------------------------ Convert & Batch drawer actions

    private void runConvert() {
        int fmt = convertFormatSpinner.getSelectedItemPosition();
        if (fmt == 2) {
            if (activeSourceUri == null || !activeSourceIsVideo) { show("MP4 重封装请先导入视频文件。"); return; }
            runJob("MP4 容器转换", cancel -> {
                File out = MediaIo.scratch(this, ".mp4");
                AvMediaEngine.trimVideo(this, activeSourceUri, timelineView.getTrimStartMs(),
                        timelineView.getTrimEndMs(), true, out, cancel);
                setPreparedExport(out, "PocketKit-converted.mp4", "video/mp4", true);
                UiLifecycle.runIfAlive(AvWorkbenchActivity.this, () -> show("MP4 转换完成（" + SizeFmt.bytes(out.length()) + "）。可保存到媒体库。"));
            });
            return;
        }
        PcmFrameSource src = currentActiveAudioSource();
        if (src == null || src.totalFrames() <= 0L) { show("请先导入音频、录音或合成配音。"); return; }
        boolean toM4a = (fmt == 1);
        runJob(toM4a ? "转换为 M4A (AAC)" : "转换为 WAV", cancel -> {
            File out = MediaIo.scratch(this, toM4a ? ".m4a" : ".wav");
            if (toM4a) {
                AvMediaEngine.encodePcmToM4a(out, src, cancel::isCancelled);
                setPreparedExport(out, "PocketKit-converted.m4a", "audio/mp4", false);
            } else {
                AvMediaEngine.writePcmToWav(out, src, cancel::isCancelled);
                setPreparedExport(out, "PocketKit-converted.wav", "audio/wav", false);
            }
            UiLifecycle.runIfAlive(AvWorkbenchActivity.this, () -> show("格式转换完成：" + lastExportName + "（" + SizeFmt.bytes(out.length()) + "）。"));
        });
    }

    private void pickBatchMedia() {
        if (jobRunning.get()) { show("请先等待或取消当前任务。"); return; }
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"video/*", "audio/*"});
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        UiLifecycle.startActivityForResultSafe(this, intent, REQ_PICK_BATCH, null, this::fail);
    }

    private void updateBatchQueueLabel() {
        if (batchQueueLabel != null) {
            batchQueueLabel.setText("当前队列：" + draft.batchUris.size() + " 个文件");
        }
    }

    private void runBatchExport() {
        if (draft.batchUris.isEmpty()) { show("请先选择多个要批量处理的媒体文件。"); return; }
        final List<String> uris = new ArrayList<>(draft.batchUris);
        final int action = batchActionSpinner.getSelectedItemPosition();
        final VoiceProcessor.Params voiceParams = currentVoiceParams();
        runJob("批量导出", cancel -> {
            int ok = 0;
            int fail = 0;
            StringBuilder log = new StringBuilder();
            for (int i = 0; i < uris.size(); i++) {
                cancel.check();
                String rawUri = uris.get(i);
                String base = "第 " + (i + 1) + " 项";
                File tmp = null;
                try {
                    Uri uri = Uri.parse(rawUri);
                    base = MediaIo.displayName(this, uri).replaceAll("\\.[^.]+$", "");
                    try (InputStream probe = getContentResolver().openInputStream(uri)) {
                        if (probe == null) {
                            throw new IOException("文件不可读或已被移除");
                        }
                    }
                    if (action == 0) {
                        tmp = MediaIo.scratch(this, ".m4a");
                        String mime = AvMediaEngine.extractAudio(this, uri, 0L, 0L, 0L, tmp, cancel);
                        String ext = VideoTool.extensionFor(mime);
                        AvMediaExporter.exportToMediaStore(this, tmp, base + "-audio" + ext, VideoTool.mimeFor(mime), false);
                    } else if (action == 1) {
                        try (PcmTrackStore decoded = AvMediaEngine.decodeAudioToStore(this, uri, getCacheDir(), cancel::isCancelled);
                             PcmTrackStore normalized = PcmTrackStore.create(getCacheDir(), decoded.sampleRate(), decoded.channels())) {
                            voiceProcessor.processStream(decoded, normalized,
                                    new VoiceProcessor.Params(VoiceProcessor.Preset.ORIGINAL, 0f, 1.0f),
                                    new DspNodes.MasterSettings(0f, 0f, 0f, DspNodes.FadeCurve.EQUAL_POWER, true),
                                    null, cancel::isCancelled);
                            tmp = MediaIo.scratch(this, ".wav");
                            AvMediaEngine.writePcmToWav(tmp, normalized, cancel::isCancelled);
                            AvMediaExporter.exportToMediaStore(this, tmp, base + "-norm.wav", "audio/wav", false);
                        }
                    } else if (action == 2) {
                        tmp = MediaIo.scratch(this, ".mp4");
                        AvMediaEngine.compressVideo(this, uri, 2, 0, 0L, 0L, tmp, cancel);
                        AvMediaExporter.exportToMediaStore(this, tmp, base + "-720p.mp4", "video/mp4", true);
                    } else {
                        try (PcmTrackStore decoded = AvMediaEngine.decodeAudioToStore(this, uri, getCacheDir(), cancel::isCancelled);
                             PcmTrackStore processed = PcmTrackStore.create(getCacheDir(),
                                     voiceProcessor.outputSampleRate(decoded.sampleRate()), decoded.channels())) {
                            voiceProcessor.processStream(decoded, processed, voiceParams,
                                    DspNodes.MasterSettings.neutral(), null, cancel::isCancelled);
                            tmp = MediaIo.scratch(this, ".wav");
                            AvMediaEngine.writePcmToWav(tmp, processed, cancel::isCancelled);
                            AvMediaExporter.exportToMediaStore(this, tmp, base + "-voice.wav", "audio/wav", false);
                        }
                    }
                    ok++;
                } catch (Cancel.Stop | VoiceProcessor.CancelledException stopped) {
                    throw stopped;
                } catch (SecurityException denied) {
                    fail++;
                    log.append("\n失败：").append(base).append(" - 读取权限已失效或文件不可读，请重新选择");
                } catch (Exception ex) {
                    fail++;
                    log.append("\n失败：").append(base).append(" - ").append(ex.getMessage());
                } finally {
                    if (tmp != null && tmp.exists()) tmp.delete();
                }
            }
            final int okCount = ok;
            final int failCount = fail;
            final String details = log.toString();
            UiLifecycle.runIfAlive(AvWorkbenchActivity.this, () -> show("批量处理结束：成功 " + okCount + " 个，失败 " + failCount + " 个（已写入媒体库）。" + details));
        });
    }

    // ------------------------------------------------------------ Unified Export

    private synchronized void setPreparedExport(File file, String name, String mime, boolean isVideo) {
        this.lastExportedScratch = file;
        this.lastExportName = name;
        this.lastExportMime = mime;
        this.lastExportIsVideo = isVideo;
        this.lastSavedMediaStoreUri = null;
    }

    private void exportCurrentToMediaStore() {
        File ready = lastExportedScratch;
        if (ready == null || !ready.isFile()) {
            PcmFrameSource activeSource = currentActiveAudioSource();
            if (activeSource != null && activeSource.totalFrames() > 0L) {
                runJob("导出到媒体库", cancel -> {
                    File tmp = MediaIo.scratch(this, ".wav");
                    try {
                        AvMediaEngine.writePcmToWav(tmp, activeSource, cancel::isCancelled);
                        Uri uri = AvMediaExporter.exportToMediaStore(this, tmp, "PocketKit-audio.wav", "audio/wav", false);
                        lastSavedMediaStoreUri = uri;
                        lastExportMime = "audio/wav";
                        UiLifecycle.runIfAlive(AvWorkbenchActivity.this, () -> show("已保存到系统媒体库（Music/PocketKit）：PocketKit-audio.wav"));
                    } finally {
                        tmp.delete();
                    }
                });
                return;
            }
            show("尚无待导出结果，请先在下方抽屉执行裁剪、压缩、提取、变声或转换。");
            return;
        }
        final String name = lastExportName;
        final String mime = lastExportMime;
        final boolean isVideo = lastExportIsVideo;
        runJob("保存到媒体库", cancel -> {
            Uri saved = AvMediaExporter.exportToMediaStore(this, ready, name, mime, isVideo);
            lastSavedMediaStoreUri = saved;
            UiLifecycle.runIfAlive(AvWorkbenchActivity.this, () -> show("已保存到系统媒体库（" + (isVideo ? "Movies/PocketKit" : "Music/PocketKit")
                    + "）：" + name));
        });
    }

    private void exportCurrentViaSaf() {
        if (lastExportedScratch == null || !lastExportedScratch.isFile()) {
            show("尚无待导出结果，请先执行一次处理操作。");
            return;
        }
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType(lastExportMime);
        intent.putExtra(Intent.EXTRA_TITLE, lastExportName);
        intent.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        UiLifecycle.startActivityForResultSafe(this, intent, REQ_CREATE_SAF, null, this::fail);
    }

    private void shareLastExport() {
        if (lastSavedMediaStoreUri != null) {
            AvMediaExporter.shareUri(this, lastSavedMediaStoreUri, lastExportMime, "分享影音作品");
            return;
        }
        if (lastExportedScratch != null && lastExportedScratch.isFile()) {
            runJob("准备分享", cancel -> {
                Uri saved = AvMediaExporter.exportToMediaStore(
                        this, lastExportedScratch, lastExportName, lastExportMime, lastExportIsVideo);
                lastSavedMediaStoreUri = saved;
                UiLifecycle.runIfAlive(AvWorkbenchActivity.this, () -> AvMediaExporter.shareUri(this, saved, lastExportMime, "分享影音作品"));
            });
            return;
        }
        show("请先处理并导出作品后再分享。");
    }

    // ------------------------------------------------------------ Job runner & helpers

    private interface CancelableWork {
        void run(Cancel cancel) throws Exception;
    }

    private void runJob(String label, CancelableWork work) {
        if (!jobRunning.compareAndSet(false, true)) {
            show("已有任务正在进行，请先停止或取消。");
            return;
        }
        final Cancel cancel = new Cancel();
        activeCancel = cancel;
        cancelJobBtn.setVisibility(View.VISIBLE);
        show("正在执行：" + label + "…");
        try {
            workers.execute(() -> {
                if (!teardownCoordinator.tryEnterWorker()) {
                    UiLifecycle.runIfAlive(AvWorkbenchActivity.this, this::finishJobUi);
                    return;
                }
                try {
                    work.run(cancel);
                } catch (Cancel.Stop | VoiceProcessor.CancelledException stopped) {
                    if (!teardownCoordinator.isDestroyRequested()) {
                        UiLifecycle.runIfAlive(AvWorkbenchActivity.this, () -> show("已取消：" + label));
                    }
                } catch (Exception | LinkageError ex) {
                    if (!teardownCoordinator.isDestroyRequested()) {
                        UiLifecycle.runIfAlive(AvWorkbenchActivity.this, () -> fail(ex));
                    }
                } finally {
                    UiLifecycle.runIfAlive(AvWorkbenchActivity.this, this::finishJobUi);
                    teardownCoordinator.exitWorker();
                }
            });
        } catch (RejectedExecutionException rejected) {
            finishJobUi();
        }
    }

    private void cancelActiveJob() {
        activeCancel.cancel();
        if (recording.get()) {
            recording.set(false);
            AudioRecord rec = audioRecord;
            if (rec != null) {
                try { rec.stop(); } catch (RuntimeException ignored) { }
            }
        }
        if (ttsHelper != null) ttsHelper.stop();
        show("已请求取消当前任务…");
    }

    private void finishJobUi() {
        jobRunning.set(false);
        if (cancelJobBtn != null) cancelJobBtn.setVisibility(View.GONE);
    }

    private VoiceProcessor.Params currentVoiceParams() {
        int idx = voicePresetSpinner == null ? 0 : voicePresetSpinner.getSelectedItemPosition();
        VoiceProcessor.Preset preset = VoiceProcessor.Preset.fromIndex(idx);
        float semi = pitchSeek == null ? 0f : (pitchSeek.getProgress() - 8);
        float spd = speedSeek == null ? 1.0f : (0.75f + speedSeek.getProgress() / 100f);
        return new VoiceProcessor.Params(preset, semi, spd);
    }

    private int supportedRecordRate() {
        for (int rate : new int[]{48000, 44100, 32000, 16000}) {
            if (AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT) > 0) {
                return rate;
            }
        }
        throw new IllegalStateException("设备没有可用的 PCM 麦克风采样率");
    }

    private Button makeMiniButton(String label, boolean primary, Runnable action) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        ToolUi.text(b, primary ? surface : accent, 12);
        b.setMinHeight(dp(48));
        b.setPadding(dp(8), dp(6), dp(8), dp(6));
        b.setStateListAnimator(null);
        b.setBackground(ToolUi.ripple(this, primary ? accent : Color.TRANSPARENT, dp(12),
                primary ? Color.TRANSPARENT : accent, primary ? 0 : dp(1)));
        b.setOnClickListener(v -> {
            try { action.run(); } catch (Exception | LinkageError ex) { fail(ex); }
        });
        return b;
    }

    private void addRowButtons(LinearLayout row, Button... buttons) {
        for (int i = 0; i < buttons.length; i++) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
            if (i < buttons.length - 1) lp.rightMargin = dp(6);
            row.addView(buttons[i], lp);
        }
    }

    // ------------------------------------------------------------ Activity callbacks

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == REQ_PERM_MIC) {
            boolean granted = results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED;
            if (granted && startRecordAfterPermission) {
                startMicRecording();
            } else if (!granted) {
                show("麦克风权限未授予，无法录音。");
            }
            startRecordAfterPermission = false;
        }
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null) return;
        if (requestCode == REQ_PICK_MEDIA && data.getData() != null) {
            Uri uri = data.getData();
            String nextUri = uri.toString();
            releaseSourceUriPermissionIfReplaced(draft.sourceUri, nextUri);
            if (!nextUri.equals(draft.sourceUri)) {
                draft.sourceUri = "";
            }
            String grantHint = null;
            try {
                getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (SecurityException ex) {
                int persistedCount = 0;
                try {
                    persistedCount = getContentResolver().getPersistedUriPermissions().size();
                } catch (RuntimeException ignoredCount) {
                    // Fall back to default message if persisted grants cannot be queried.
                }
                grantHint = SafQuotaHint.securityExceptionMessage(persistedCount, Build.VERSION.SDK_INT);
                show(grantHint);
            } catch (RuntimeException ignored) { }
            String mime = getContentResolver().getType(uri);
            boolean isVideo = (mime != null && mime.startsWith("video/")) || AvMediaEngine.hasVideoTrack(this, uri);
            draft.sourceScratchPath = "";
            loadMediaIntoWorkbench(uri, MediaIo.displayName(this, uri), isVideo, false, grantHint);
        } else if (requestCode == REQ_PICK_REPLACE_AUDIO && data.getData() != null) {
            runReplaceVideoAudioWithUri(data.getData());
        } else if (requestCode == REQ_PICK_BATCH) {
            draft.batchUris.clear();
            ClipData clip = data.getClipData();
            if (clip != null) {
                for (int i = 0; i < clip.getItemCount(); i++) {
                    Uri u = clip.getItemAt(i).getUri();
                    if (u != null) {
                        takePersistableReadPermission(u);
                        draft.batchUris.add(u.toString());
                    }
                }
            } else if (data.getData() != null) {
                Uri u = data.getData();
                takePersistableReadPermission(u);
                draft.batchUris.add(u.toString());
            }
            updateBatchQueueLabel();
            scheduleDraftSave();
            show("已加入批量队列：" + draft.batchUris.size() + " 个文件（已申请持久化读取权限）。");
        } else if (requestCode == REQ_PICK_APPEND_AUDIO) {
            List<Uri> picked = new ArrayList<>();
            ClipData clip = data.getClipData();
            if (clip != null) {
                for (int i = 0; i < clip.getItemCount(); i++) {
                    Uri u = clip.getItemAt(i).getUri();
                    if (u != null) {
                        takePersistableReadPermission(u);
                        picked.add(u);
                    }
                }
            } else if (data.getData() != null) {
                takePersistableReadPermission(data.getData());
                picked.add(data.getData());
            }
            appendAudioUris(picked);
        } else if (requestCode == REQ_PICK_SUBTITLE && data.getData() != null) {
            loadSubtitleFromUri(data.getData());
        } else if (requestCode == REQ_PICK_MERGE_VIDEOS) {
            mergeVideoUris.clear();
            ClipData clip = data.getClipData();
            if (clip != null) {
                for (int i = 0; i < clip.getItemCount(); i++) {
                    Uri u = clip.getItemAt(i).getUri();
                    if (u != null) {
                        takePersistableReadPermission(u);
                        mergeVideoUris.add(u);
                    }
                }
            } else if (data.getData() != null) {
                takePersistableReadPermission(data.getData());
                mergeVideoUris.add(data.getData());
            }
            if (videoMergeLabel != null) {
                videoMergeLabel.setText("待合并视频：" + mergeVideoUris.size() + " 个");
            }
            show("已选择 " + mergeVideoUris.size() + " 个待合并视频。");
        } else if (requestCode == REQ_CREATE_SAF && data.getData() != null) {
            Uri dest = data.getData();
            File src = lastExportedScratch;
            if (src != null && src.isFile()) {
                runJob("另存为 (SAF)", cancel -> {
                    AvMediaExporter.exportToSaf(this, dest, src);
                    UiLifecycle.runIfAlive(AvWorkbenchActivity.this, () -> show("已通过 SAF 另存：" + lastExportName));
                });
            }
        }
    }

    @Override protected void onPause() {
        scheduleDraftSave();
        super.onPause();
    }

    @Override protected void onStop() {
        if (previewController != null) previewController.pause();
        if (recording.get()) cancelActiveJob();
        super.onStop();
    }

    @Override protected void onDestroy() {
        activeCancel.cancel();
        recording.set(false);
        AudioRecord rec = audioRecord;
        if (rec != null) {
            try { rec.stop(); } catch (RuntimeException ignored) { }
        }
        if (previewController != null) previewController.stop();
        if (timelineView != null) timelineView.clearThumbnails();
        if (ttsHelper != null) ttsHelper.shutdown();
        super.onDestroy();
        teardownCoordinator.requestDestroy(this::releaseOwnedResources);
    }

    private void releaseOwnedResources() {
        releaseRecorder();
        if (previewController != null) previewController.release();
        clearProcessedStore();
        workbenchEngine.close();
        try { voiceProcessor.close(); } catch (RuntimeException ignored) { }
        draftExecutor.shutdown();
    }

    private abstract static class SimpleSeekBarListener implements SeekBar.OnSeekBarChangeListener {
        @Override public void onStartTrackingTouch(SeekBar seekBar) { }
        @Override public void onStopTrackingTouch(SeekBar seekBar) { }
    }

    private abstract static class SimpleItemSelectedListener implements AdapterView.OnItemSelectedListener {
        @Override public void onNothingSelected(AdapterView<?> parent) { }
    }
}
