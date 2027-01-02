package cn.xianhua.pocketkit;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;

import cn.xianhua.pocketkit.local.TtsHelper;
import cn.xianhua.pocketkit.voice.AndroidAudioIo;
import cn.xianhua.pocketkit.voice.AudioWorkbenchEngine;
import cn.xianhua.pocketkit.voice.DspNodes;
import cn.xianhua.pocketkit.voice.DspVoiceProcessor;
import cn.xianhua.pocketkit.voice.PcmFrameSource;
import cn.xianhua.pocketkit.voice.PcmTrackStore;
import cn.xianhua.pocketkit.voice.StreamingAudioPlayer;
import cn.xianhua.pocketkit.voice.VoiceProcessor;
import cn.xianhua.pocketkit.voice.VoiceStorage;
import cn.xianhua.pocketkit.voice.VoiceTeardownCoordinator;
import cn.xianhua.pocketkit.voice.WaveformPeaks;
import cn.xianhua.pocketkit.voice.WaveformView;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Offline streaming stereo audio workbench & voice changer:
 * 048 text-to-speech, V01 microphone recording, V02 file import,
 * non-destructive EDL editing, 8-preset modular DSP graph, waveform scrubbing, and M4A/WAV export.
 */
public class VoiceToolsActivity extends BaseToolActivity {
    private static final int REQUEST_RECORD_AUDIO = 7101;
    private static final int REQUEST_OPEN_AUDIO = 7102;
    private static final int REQUEST_CREATE_EXPORT = 7103;
    private static final int RECORD_CHUNK_SAMPLES = 2048;

    private final AtomicBoolean operationRunning = new AtomicBoolean();
    private final AtomicBoolean cancelled = new AtomicBoolean();
    private final AtomicBoolean recordingRequested = new AtomicBoolean();
    private final DspVoiceProcessor processor = new DspVoiceProcessor();
    private final AudioWorkbenchEngine workbench = new AudioWorkbenchEngine();
    private final StreamingAudioPlayer streamingPlayer = new StreamingAudioPlayer();
    private final VoiceTeardownCoordinator teardownCoordinator = new VoiceTeardownCoordinator();

    private volatile AudioRecord recorder;
    private PcmTrackStore recordedAudio;
    private PcmTrackStore importedAudio;
    private PcmTrackStore processedAudio;
    private WaveformPeaks originalPeaks;
    private Uri selectedAudio;
    private String selectedAudioName = "导入音频";
    private boolean startAfterPermission;
    private boolean appendNextImport;
    private boolean previewOriginal;
    private long playheadFrame;

    private Spinner preset;
    private Spinner fadeCurveSpinner;
    private Spinner exportFormatSpinner;
    private Spinner clipSpinner;
    private SeekBar pitch;
    private SeekBar speed;
    private SeekBar gainBar;
    private SeekBar fadeInBar;
    private SeekBar fadeOutBar;
    private SeekBar trimStartBar;
    private SeekBar trimEndBar;
    private CheckBox normalizeBox;

    private TextView pitchValue;
    private TextView speedValue;
    private TextView gainValue;
    private TextView fadeInValue;
    private TextView fadeOutValue;
    private TextView trimValue;
    private TextView timecodeView;
    private TextView timelineSummary;
    private WaveformView waveformView;

    private Button stopRecording;
    private Button playPauseButton;
    private Button stopPlaybackButton;
    private Button abToggleButton;
    private Button undoButton;
    private Button convertButton;

    private EditText textInput;
    private TtsHelper ttsHelper;
    private volatile File synthesizedInput;
    private String inputMode;
    private Spinner inputModeSpinner;
    private boolean updatingInputSpinner;
    private final Map<String, LinearLayout> inputPanels = new LinkedHashMap<>();

    @Override
    protected void onCreate(Bundle state) {
        if (!getIntent().hasExtra("title")) getIntent().putExtra("title", "影音工作台");
        super.onCreate(state);
        if (!supports(toolId)) {
            note("这个工具暂时不可用。");
            show(limitation(toolId));
            return;
        }
        note("流式立体声音频工作台：支持不限时长录音/导入、裁剪分割合并、波形定位、8 种音效与 M4A/WAV 导出。");
        inputMode = state == null ? toolId : state.getString("input_mode", toolId);
        if (!supports(inputMode)) inputMode = "V01";
        buildInputSwitcher();
        buildWaveformAndPlayer();
        buildEdlEditor();

        preset = select("音色预设", VoiceProcessor.Preset.labels());
        buildParameterSliders();

        convertButton = button("渲染效果", this::renderWorkbench);
        exportFormatSpinner = select("导出格式",
                AndroidAudioIo.ExportFormat.M4A.label,
                AndroidAudioIo.ExportFormat.WAV.label);

        LinearLayout actions = new LinearLayout(this);
        Button export = button("导出音频", this::chooseExport);
        Button cancel = button("取消当前任务", this::cancelCurrent);
        body.removeView(export);
        body.removeView(cancel);
        export.setTextColor(surface);
        export.setBackground(ToolUi.ripple(this, accent, dp(15), Color.TRANSPARENT, 0));
        cancel.setTextColor(muted);
        cancel.setBackground(ToolUi.ripple(this, surface, dp(15), Color.TRANSPARENT, 0));
        LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(0, -2, 1);
        lp1.setMargins(0, dp(8), dp(8), 0);
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(0, -2, 1);
        lp2.setMargins(0, dp(8), 0, 0);
        actions.addView(export, lp1);
        actions.addView(cancel, lp2);
        body.addView(actions);

        Button help = button("使用说明", () -> new android.app.AlertDialog.Builder(this)
                .setTitle("声音工作台")
                .setMessage("• 流式磁盘 PCM 存储：保留立体声，移除 60 秒录音与 120 秒导入上限，仅受可用空间保护。\n"
                        + "• 非破坏性编辑：支持多片段追加合并、裁剪、在播放头分割、调序与撤销，不改写源文件。\n"
                        + "• 模块化 DSP：8 种音色、-12~+12 半音小数音调、0.25×~4.00× 变速、±24 dB 增益、线性/等功率淡入淡出及峰值归一化。\n"
                        + "• 导出：通过系统文档选择器另存为 M4A (AAC) 或 WAV，不修改原文件。")
                .setPositiveButton("知道了", null).show());
        help.setTextColor(muted);
        help.setBackgroundColor(Color.TRANSPARENT);

        refreshInputMode();
        refreshTimelineUi();

        File privateDir = getFilesDir();
        workers.execute(() -> VoiceStorage.purgeLegacyModels(privateDir));
    }

    public static boolean supports(String id) {
        return "048".equals(id) || "V01".equals(id) || "V02".equals(id);
    }

    public static String limitation(String id) {
        if ("048".equals(id)) {
            return "由系统文字转语音合成后载入流式工作台，可与录音或音频文件合并、裁剪并应用本地 DSP 变声。";
        }
        if ("V01".equals(id)) {
            return "前台流式麦克风录音直接写入磁盘缓存，无 60 秒内存上限；切到后台自动停止。不提供实时耳返或第三方应用麦克风注入。";
        }
        if ("V02".equals(id)) {
            return "流式解码 8–48 kHz 单/立体声音频至磁盘工作区，无 120 秒时长上限；原文件只读，支持导出 M4A (AAC) 与 WAV。";
        }
        return id == null || id.isEmpty() ? "缺少 tool_id。" : "暂时没有这个音频工具。";
    }

    private static final String[] INPUT_MODE_IDS = { "048", "V01", "V02" };
    private static final String[] INPUT_MODE_LABELS = { "文字配音", "录音变声", "导入音频" };

    private void buildInputSwitcher() {
        inputModeSpinner = select("输入来源", INPUT_MODE_LABELS);
        inputModeSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (updatingInputSpinner || position < 0 || position >= INPUT_MODE_IDS.length) return;
                String mode = INPUT_MODE_IDS[position];
                if (mode.equals(inputMode)) return;
                if (operationRunning.get()) {
                    show("请先停止或取消当前任务，再切换输入方式。");
                    syncInputSpinnerSelection();
                    return;
                }
                inputMode = mode;
                refreshInputMode();
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {}
        });
        LinearLayout page = body;
        for (String mode : INPUT_MODE_IDS) {
            LinearLayout panel = new LinearLayout(this);
            panel.setOrientation(LinearLayout.VERTICAL);
            panel.setPadding(dp(16), dp(10), dp(16), dp(16));
            panel.setBackground(ToolUi.fill(surface, dp(20), Color.TRANSPARENT, 0));
            LinearLayout.LayoutParams panelLp = new LinearLayout.LayoutParams(-1, -2);
            panelLp.topMargin = dp(8);
            body = panel;
            if ("048".equals(mode)) buildTextInput();
            else if ("V01".equals(mode)) buildRecorderInput();
            else buildFileInput();
            body = page;
            page.addView(panel, panelLp);
            inputPanels.put(mode, panel);
        }
    }

    private void refreshInputMode() {
        for (Map.Entry<String, LinearLayout> panel : inputPanels.entrySet()) {
            panel.getValue().setVisibility(panel.getKey().equals(inputMode) ? View.VISIBLE : View.GONE);
        }
        syncInputSpinnerSelection();
        if (convertButton != null) {
            convertButton.setText("048".equals(inputMode) ? "合成并渲染效果" : "渲染效果");
        }
    }

    private void syncInputSpinnerSelection() {
        if (inputModeSpinner == null) return;
        for (int i = 0; i < INPUT_MODE_IDS.length; i++) {
            if (INPUT_MODE_IDS[i].equals(inputMode)) {
                if (inputModeSpinner.getSelectedItemPosition() != i) {
                    updatingInputSpinner = true;
                    inputModeSpinner.setSelection(i, false);
                    updatingInputSpinner = false;
                }
                break;
            }
        }
    }

    private void buildTextInput() {
        textInput = field("配音文字", "输入想说的话，合成后自动加入工作台");
        textInput.setMinLines(3);
        textInput.setGravity(Gravity.TOP);
        ttsHelper = new TtsHelper(this);
        LinearLayout row = new LinearLayout(this);
        Button synthAppend = button("合成并追加为片段", () -> synthesizeText(true));
        Button settings = button("系统语音设置", () -> {
            if (operationRunning.get()) { show("请先停止当前任务。"); return; }
            ttsHelper.openSettings();
        });
        body.removeView(synthAppend);
        body.removeView(settings);
        synthAppend.setTextColor(accent);
        synthAppend.setBackground(ToolUi.ripple(this, Color.TRANSPARENT, dp(14), Color.TRANSPARENT, 0));
        settings.setTextColor(muted);
        settings.setBackgroundColor(Color.TRANSPARENT);
        row.addView(synthAppend, new LinearLayout.LayoutParams(0, -2, 1));
        row.addView(settings, new LinearLayout.LayoutParams(0, -2, 1));
        body.addView(row);
    }

    private void buildRecorderInput() {
        LinearLayout row = new LinearLayout(this);
        Button startRec = button("开始录音", () -> requestRecording(false));
        stopRecording = button("停止录音", () -> stopRecording(false));
        body.removeView(startRec);
        body.removeView(stopRecording);
        stopRecording.setEnabled(false);
        LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(0, -2, 1);
        lp1.setMargins(0, dp(6), dp(8), 0);
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(0, -2, 1);
        lp2.setMargins(0, dp(6), 0, 0);
        row.addView(startRec, lp1);
        row.addView(stopRecording, lp2);
        body.addView(row);

        Button recAppend = button("录音并追加到时间线", () -> requestRecording(true));
        recAppend.setTextColor(accent);
        recAppend.setBackground(ToolUi.ripple(this, Color.TRANSPARENT, dp(14), Color.TRANSPARENT, 0));
    }

    private void buildFileInput() {
        LinearLayout row = new LinearLayout(this);
        Button open = button("导入音频文件", () -> openAudioPicker(false));
        Button openAppend = button("追加文件合并", () -> openAudioPicker(true));
        body.removeView(open);
        body.removeView(openAppend);
        openAppend.setTextColor(accent);
        openAppend.setBackground(ToolUi.ripple(this, Color.TRANSPARENT, dp(14), Color.TRANSPARENT, 0));
        LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(0, -2, 1);
        lp1.setMargins(0, dp(6), dp(8), 0);
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(0, -2, 1);
        lp2.setMargins(0, dp(6), 0, 0);
        row.addView(open, lp1);
        row.addView(openAppend, lp2);
        body.addView(row);
    }

    private void buildWaveformAndPlayer() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(14), dp(12), dp(14), dp(12));
        card.setBackground(ToolUi.fill(surface, dp(18), Color.TRANSPARENT, 0));
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(-1, -2);
        cardLp.topMargin = dp(10);

        timecodeView = new TextView(this);
        ToolUi.text(timecodeView, ink, 14);
        timecodeView.setText("播放进度：00:00.0 / 00:00.0（原声）");
        card.addView(timecodeView);

        waveformView = new WaveformView(this, accent, muted);
        LinearLayout.LayoutParams wfLp = new LinearLayout.LayoutParams(-1, dp(76));
        wfLp.topMargin = dp(8);
        wfLp.bottomMargin = dp(8);
        card.addView(waveformView, wfLp);
        waveformView.setOnSeekListener((fraction, finished) -> {
            PcmFrameSource active = activePlaybackSource();
            if (active == null || active.totalFrames() <= 0) return;
            long target = Math.round(fraction * active.totalFrames());
            playheadFrame = target;
            if (streamingPlayer.isActive()) {
                streamingPlayer.seekToFrame(target);
            }
            updateTimecode(target, active.totalFrames(), active.sampleRate());
        });

        LinearLayout controls = new LinearLayout(this);
        playPauseButton = makeCompactButton("播放", this::togglePlayPause, true);
        stopPlaybackButton = makeCompactButton("停止", this::stopPlayback, false);
        stopPlaybackButton.setEnabled(false);
        abToggleButton = makeCompactButton("A/B：处理后", this::toggleAbSource, false);
        LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(0, -2, 1);
        bLp.setMargins(0, 0, dp(6), 0);
        controls.addView(playPauseButton, bLp);
        controls.addView(stopPlaybackButton, bLp);
        controls.addView(abToggleButton, new LinearLayout.LayoutParams(0, -2, 1));
        card.addView(controls);
        body.addView(card, cardLp);
    }

    private void buildEdlEditor() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(14), dp(12), dp(14), dp(12));
        card.setBackground(ToolUi.fill(surface, dp(18), Color.TRANSPARENT, 0));
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(-1, -2);
        cardLp.topMargin = dp(10);

        timelineSummary = new TextView(this);
        ToolUi.text(timelineSummary, ink, 14);
        timelineSummary.setText("时间线：暂无片段");
        card.addView(timelineSummary);

        LinearLayout prevBody = body;
        body = card;
        clipSpinner = select("当前编辑片段", "暂无片段");
        clipSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) { syncTrimSlidersToSelectedClip(); }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });

        trimValue = note("裁剪区间：0% – 100%");
        trimStartBar = new SeekBar(this);
        trimStartBar.setMax(100);
        trimStartBar.setProgress(0);
        trimStartBar.setContentDescription("裁剪起点百分比");
        trimEndBar = new SeekBar(this);
        trimEndBar.setMax(100);
        trimEndBar.setProgress(100);
        trimEndBar.setContentDescription("裁剪终点百分比");
        SimpleSeekListener trimListener = new SimpleSeekListener() {
            @Override public void onProgressChanged(SeekBar bar, int value, boolean fromUser) {
                int s = trimStartBar.getProgress();
                int e = trimEndBar.getProgress();
                if (e <= s) {
                    if (bar == trimStartBar) { s = Math.max(0, e - 1); trimStartBar.setProgress(s); }
                    else { e = Math.min(100, s + 1); trimEndBar.setProgress(e); }
                }
                trimValue.setText(String.format(Locale.ROOT, "裁剪区间：%d%% – %d%%", s, e));
                waveformView.setTrimRange(s / 100f, e / 100f);
            }
        };
        trimStartBar.setOnSeekBarChangeListener(trimListener);
        trimEndBar.setOnSeekBarChangeListener(trimListener);
        card.addView(trimStartBar);
        card.addView(trimEndBar);

        LinearLayout row1 = new LinearLayout(this);
        Button applyTrim = makeCompactButton("应用裁剪", this::applyTrimToSelectedClip, false);
        Button splitBtn = makeCompactButton("在播放头分割", this::splitAtPlayhead, false);
        undoButton = makeCompactButton("撤销编辑", this::undoEdl, false);
        LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(0, -2, 1);
        rLp.setMargins(0, dp(6), dp(6), 0);
        row1.addView(applyTrim, rLp);
        row1.addView(splitBtn, rLp);
        LinearLayout.LayoutParams rEnd = new LinearLayout.LayoutParams(0, -2, 1);
        rEnd.setMargins(0, dp(6), 0, 0);
        row1.addView(undoButton, rEnd);
        card.addView(row1);

        LinearLayout row2 = new LinearLayout(this);
        Button moveUp = makeCompactButton("上移", () -> moveSelectedClip(-1), false);
        Button moveDown = makeCompactButton("下移", () -> moveSelectedClip(1), false);
        Button remove = makeCompactButton("移除片段", this::removeSelectedClip, false);
        row2.addView(moveUp, rLp);
        row2.addView(moveDown, rLp);
        row2.addView(remove, rEnd);
        card.addView(row2);

        body = prevBody;
        body.addView(card, cardLp);
    }

    private void buildParameterSliders() {
        pitchValue = note("音调：0.0 半音");
        pitch = new SeekBar(this);
        pitch.setMax(48); // -12.0 .. +12.0 in 0.5 semitone steps
        pitch.setProgress(24);
        pitch.setContentDescription("音调，负十二到正十二半音");
        pitch.setOnSeekBarChangeListener(new SimpleSeekListener() {
            @Override public void onProgressChanged(SeekBar bar, int value, boolean fromUser) {
                float semi = (value - 24) * 0.5f;
                pitchValue.setText(String.format(Locale.ROOT, "音调：%s%.1f 半音", semi > 0 ? "+" : "", semi));
            }
        });
        body.addView(pitch);

        speedValue = note("速度：1.00×");
        speed = new SeekBar(this);
        speed.setMax(75); // 0.25x .. 4.00x in 0.05x steps
        speed.setProgress(15);
        speed.setContentDescription("速度，0.25 到 4.00 倍");
        speed.setOnSeekBarChangeListener(new SimpleSeekListener() {
            @Override public void onProgressChanged(SeekBar bar, int value, boolean fromUser) {
                speedValue.setText(String.format(Locale.ROOT, "速度：%.2f×", 0.25f + value * 0.05f));
            }
        });
        body.addView(speed);

        gainValue = note("音量增益：0 dB");
        gainBar = new SeekBar(this);
        gainBar.setMax(48); // -24 .. +24 dB
        gainBar.setProgress(24);
        gainBar.setContentDescription("音量增益，负二十四到正二十四分贝");
        gainBar.setOnSeekBarChangeListener(new SimpleSeekListener() {
            @Override public void onProgressChanged(SeekBar bar, int value, boolean fromUser) {
                int db = value - 24;
                gainValue.setText("音量增益：" + (db > 0 ? "+" : "") + db + " dB");
            }
        });
        body.addView(gainBar);

        fadeInValue = note("淡入：0.0 秒");
        fadeInBar = new SeekBar(this);
        fadeInBar.setMax(50); // 0.0 .. 5.0 s
        fadeInBar.setProgress(0);
        fadeInBar.setOnSeekBarChangeListener(new SimpleSeekListener() {
            @Override public void onProgressChanged(SeekBar bar, int value, boolean fromUser) {
                fadeInValue.setText(String.format(Locale.ROOT, "淡入：%.1f 秒", value / 10f));
            }
        });
        body.addView(fadeInBar);

        fadeOutValue = note("淡出：0.0 秒");
        fadeOutBar = new SeekBar(this);
        fadeOutBar.setMax(50);
        fadeOutBar.setProgress(0);
        fadeOutBar.setOnSeekBarChangeListener(new SimpleSeekListener() {
            @Override public void onProgressChanged(SeekBar bar, int value, boolean fromUser) {
                fadeOutValue.setText(String.format(Locale.ROOT, "淡出：%.1f 秒", value / 10f));
            }
        });
        body.addView(fadeOutBar);

        fadeCurveSpinner = select("淡入淡出曲线",
                DspNodes.FadeCurve.EQUAL_POWER.label(),
                DspNodes.FadeCurve.LINEAR.label());

        normalizeBox = new CheckBox(this);
        normalizeBox.setText("峰值归一化（自动对齐响度并防削波）");
        ToolUi.text(normalizeBox, ink, 14);
        body.addView(normalizeBox);
    }

    private Button makeCompactButton(String label, Runnable action, boolean primary) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setMinHeight(dp(48));
        b.setPadding(dp(8), dp(6), dp(8), dp(6));
        ToolUi.text(b, primary ? surface : accent, 13);
        b.setStateListAnimator(null);
        b.setBackground(ToolUi.ripple(this, primary ? accent : Color.TRANSPARENT, dp(12), Color.TRANSPARENT, 0));
        b.setOnClickListener(v -> {
            try { action.run(); } catch (Exception | LinkageError ex) { fail(ex); }
        });
        return b;
    }

    private void openAudioPicker(boolean append) {
        if (operationRunning.get()) { show("请先停止当前任务。"); return; }
        appendNextImport = append;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("audio/*");
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        UiLifecycle.startActivityForResultSafe(this, intent, REQUEST_OPEN_AUDIO, () -> appendNextImport = false, this::fail);
    }

    private void requestRecording(boolean append) {
        appendNextImport = append;
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            startAfterPermission = true;
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQUEST_RECORD_AUDIO);
            return;
        }
        startRecording();
    }

    private void startRecording() {
        stopPlayback();
        if (!beginOperation("录音")) return;
        try {
            int sampleRate = supportedRecordRate();
            int min = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            if (min <= 0) throw new IllegalStateException("设备不支持 PCM 录音");
            int bufferBytes = Math.max(min * 2, sampleRate / 5);
            AudioRecord local = createStartedRecorder(sampleRate, bufferBytes);
            recorder = local;
            recordingRequested.set(true);
            if (stopRecording != null) stopRecording.setEnabled(true);
            show("正在流式录音（无 60 秒内存上限，实时写入磁盘）…离开页面将停止并释放麦克风。");
            workers.execute(() -> recordLoop(local, sampleRate, appendNextImport));
        } catch (SecurityException denied) {
            recordingRequested.set(false);
            releaseRecorder();
            finishOperation();
            fail(new IllegalStateException("没有麦克风权限", denied));
        } catch (RuntimeException failure) {
            recordingRequested.set(false);
            releaseRecorder();
            finishOperation();
            fail(failure);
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
                    try { candidate.release(); } catch (RuntimeException ignored) {}
                }
            }
        }
        throw new IllegalStateException("麦克风无法开始录音，可能正被其他应用占用", last);
    }

    private void recordLoop(AudioRecord local, int sampleRate, boolean appendToTimeline) {
        if (!teardownCoordinator.tryEnterWorker()) {
            recordingRequested.set(false);
            finishOperation();
            return;
        }
        PcmTrackStore store = null;
        boolean kept = false;
        short[] chunk = new short[RECORD_CHUNK_SAMPLES];
        long lastUi = 0;
        try {
            store = PcmTrackStore.create(getCacheDir(), sampleRate, 1);
            while (recordingRequested.get() && !cancelled.get()) {
                int count = local.read(chunk, 0, chunk.length, AudioRecord.READ_BLOCKING);
                if (count < 0) {
                    if (!recordingRequested.get() || cancelled.get()) break;
                    throw new IllegalStateException("录音读取失败：" + count);
                }
                if (count == 0) continue;
                store.appendInterleavedShorts(chunk, count);
                long now = SystemClock.elapsedRealtime();
                if (now - lastUi >= 400) {
                    lastUi = now;
                    double sec = store.durationSeconds();
                    WaveformPeaks livePeaks = store.waveformPeaks();
                    UiLifecycle.runIfAlive(VoiceToolsActivity.this, () -> {
                        waveformView.setPeaks(livePeaks);
                        show(String.format(Locale.ROOT, "正在录音… %.1f 秒（%d Hz）", sec, sampleRate));
                    });
                }
            }
            if (!cancelled.get() && store.totalFrames() > 0) {
                String label = "录音 #" + (workbench.clipCount() + 1);
                if (appendToTimeline) workbench.addClip(store, label);
                else workbench.replaceWithSingleClip(store, label);
                recordedAudio = store;
                kept = true;
                clearProcessedOutput();
                rebuildOriginalPeaksAndUi(String.format(Locale.ROOT,
                        "录音已停止：%.1f 秒，%d Hz。可试听、裁剪或渲染效果。",
                        store.durationSeconds(), sampleRate));
            } else if (!cancelled.get()) {
                UiLifecycle.runIfAlive(VoiceToolsActivity.this, () -> show("没有录到可用音频。"));
            }
        } catch (Exception failure) {
            if (!cancelled.get() && recordingRequested.get()) UiLifecycle.runIfAlive(VoiceToolsActivity.this, () -> fail(failure));
        } finally {
            if (!kept && store != null) store.close();
            recordingRequested.set(false);
            releaseRecorder();
            finishOperation();
            UiLifecycle.runIfAlive(VoiceToolsActivity.this, () -> { if (stopRecording != null) stopRecording.setEnabled(false); });
            teardownCoordinator.exitWorker();
        }
    }

    private void stopRecording(boolean discard) {
        if (discard) cancelled.set(true);
        recordingRequested.set(false);
        AudioRecord local = recorder;
        if (local != null) {
            try { local.stop(); } catch (RuntimeException ignored) {}
        }
    }

    private void importSelectedUri(Uri uri, boolean append) {
        stopPlayback();
        if (!beginOperation("导入")) return;
        String name = AndroidAudioIo.displayName(getContentResolver(), uri);
        selectedAudio = uri;
        selectedAudioName = name;
        submit(() -> {
            PcmTrackStore decoded = null;
            boolean kept = false;
            try {
                show("正在流式解码：" + name + "…");
                decoded = AndroidAudioIo.decodeToStore(this, uri, getCacheDir(),
                        (done, total) -> {
                            if (total > 0 && (done % 48000 < 4096)) {
                                int pct = (int) Math.min(100, (done * 100L) / total);
                                UiLifecycle.runIfAlive(VoiceToolsActivity.this, () -> show("正在流式解码 " + name + "：" + pct + "%"));
                            }
                        }, cancellation());
                cancellation().throwIfCancelled();
                if (append) workbench.addClip(decoded, name);
                else workbench.replaceWithSingleClip(decoded, name);
                importedAudio = decoded;
                kept = true;
                clearProcessedOutput();
                String chLabel = decoded.channels() == 2 ? "立体声" : "单声道";
                rebuildOriginalPeaksAndUi(String.format(Locale.ROOT,
                        "已载入 %s：%.1f 秒，%d Hz %s。原文件只读，未修改。",
                        name, decoded.durationSeconds(), decoded.sampleRate(), chLabel));
            } finally {
                if (!kept && decoded != null) decoded.close();
                finishOperation();
            }
        });
    }

    private void synthesizeText(boolean appendOnly) {
        if (textInput == null || textInput.getText().toString().trim().isEmpty()) {
            show("请输入要合成并变声的文字。");
            return;
        }
        stopPlayback();
        if (!beginOperation("文字合成")) return;
        synthesizedInput = new File(getCacheDir(), "voice-tts-" + System.nanoTime() + ".wav");
        show("正在用系统语音引擎合成文字…");
        try {
            ttsHelper.synthesizeToFile(textInput.getText().toString(), synthesizedInput,
                    new TtsHelper.SynthesisCallback() {
                        @Override public void onDone(File audioFile) {
                            if (cancelled.get()) {
                                audioFile.delete();
                                finishOperation();
                                return;
                            }
                            submit(() -> {
                                PcmTrackStore decoded = null;
                                boolean kept = false;
                                try {
                                    decoded = AndroidAudioIo.decodeToStore(VoiceToolsActivity.this,
                                            Uri.fromFile(audioFile), getCacheDir(), null, cancellation());
                                    cancellation().throwIfCancelled();
                                    String label = "配音 #" + (workbench.clipCount() + 1);
                                    if (appendOnly) workbench.addClip(decoded, label);
                                    else workbench.replaceWithSingleClip(decoded, label);
                                    kept = true;
                                    clearProcessedOutput();
                                    if (appendOnly) {
                                        rebuildOriginalPeaksAndUi("文字配音已追加到时间线。");
                                    } else {
                                        runRenderInternal();
                                    }
                                } finally {
                                    audioFile.delete();
                                    if (!kept && decoded != null) decoded.close();
                                    finishOperation();
                                }
                            });
                        }

                        @Override public void onError(Exception failure) {
                            if (synthesizedInput != null) synthesizedInput.delete();
                            finishOperation();
                            UiLifecycle.runIfAlive(VoiceToolsActivity.this, () -> {
                                if (cancelled.get()) show("任务已取消。"); else fail(failure);
                            });
                        }
                    });
        } catch (Exception failure) {
            synthesizedInput.delete();
            finishOperation();
            fail(failure);
        }
    }

    private void renderWorkbench() {
        if (operationRunning.get()) { show("已有任务正在进行，请先停止或取消。"); return; }
        if ("048".equals(inputMode) && workbench.isEmpty()) {
            synthesizeText(false);
            return;
        }
        if ("V01".equals(inputMode) && workbench.isEmpty() && recordedAudio == null) {
            show("请先完成一段录音。");
            return;
        }
        if ("V02".equals(inputMode) && workbench.isEmpty() && selectedAudio == null) {
            show("请先选择音频文件。");
            return;
        }
        if (workbench.isEmpty()) {
            show("时间线上没有音频片段，请先录音、导入或合成文字。");
            return;
        }
        stopPlayback();
        if (!beginOperation("渲染")) return;
        submit(() -> {
            try {
                runRenderInternal();
            } finally {
                finishOperation();
            }
        });
    }

    private void runRenderInternal() throws Exception {
        VoiceProcessor.Params params = selectedParams();
        DspNodes.MasterSettings master = selectedMasterSettings();
        show("正在流式渲染 DSP 效果…");
        PcmTrackStore rendered = workbench.render(processor, params, master, getCacheDir(),
                (done, total) -> {
                    if (total > 0 && (done % 48000 < 4096)) {
                        int pct = (int) Math.min(100, (done * 100L) / total);
                        UiLifecycle.runIfAlive(VoiceToolsActivity.this, () -> show("正在流式渲染：" + pct + "%"));
                    }
                }, cancellation());
        cancellation().throwIfCancelled();

        PcmTrackStore old = processedAudio;
        processedAudio = rendered;
        if (old != null) old.close();
        previewOriginal = false;
        playheadFrame = 0;

        int outRate = processor.outputSampleRate(rendered.sampleRate());
        String chLabel = rendered.channels() == 2 ? "立体声" : "单声道";
        UiLifecycle.runIfAlive(VoiceToolsActivity.this, () -> {
            waveformView.setPeaks(rendered.waveformPeaks());
            waveformView.setPlayheadFraction(0f);
            updateTimecode(0, rendered.totalFrames(), outRate);
            abToggleButton.setText("A/B：处理后");
            show(String.format(Locale.ROOT,
                    "渲染完成：%.1f 秒，%d Hz %s（%s）。可拖动波形试听或导出。",
                    rendered.durationSeconds(), outRate, chLabel, params.preset.label()));
        });
    }

    private void togglePlayPause() {
        if (streamingPlayer.isPlaying()) {
            streamingPlayer.pause();
            playPauseButton.setText("继续");
            return;
        }
        if (streamingPlayer.isPaused()) {
            streamingPlayer.resume();
            playPauseButton.setText("暂停");
            return;
        }
        PcmFrameSource source = activePlaybackSource();
        if (source == null || source.totalFrames() <= 0) {
            show("没有可试听的音频，请先导入、录音或渲染。");
            return;
        }
        if (playheadFrame >= source.totalFrames()) playheadFrame = 0;
        playPauseButton.setText("暂停");
        stopPlaybackButton.setEnabled(true);
        streamingPlayer.start(source, playheadFrame, playerListener());
    }

    private void stopPlayback() {
        streamingPlayer.stop();
        playheadFrame = 0;
        UiLifecycle.runIfAlive(VoiceToolsActivity.this, () -> {
            if (playPauseButton != null) playPauseButton.setText("播放");
            if (stopPlaybackButton != null) stopPlaybackButton.setEnabled(false);
            if (waveformView != null) waveformView.setPlayheadFraction(0f);
            PcmFrameSource src = activePlaybackSource();
            if (src != null) updateTimecode(0, src.totalFrames(), src.sampleRate());
        });
    }

    private void toggleAbSource() {
        if (workbench.isEmpty() && processedAudio == null) {
            show("暂无可对比的音频。");
            return;
        }
        if (processedAudio == null) {
            previewOriginal = true;
            abToggleButton.setText("A/B：原声");
            show("尚未渲染处理结果，当前试听原声时间线。");
            return;
        }
        previewOriginal = !previewOriginal;
        abToggleButton.setText(previewOriginal ? "A/B：原声" : "A/B：处理后");
        PcmFrameSource next = activePlaybackSource();
        if (next != null) {
            waveformView.setPeaks(previewOriginal ? originalPeaks : processedAudio.waveformPeaks());
            streamingPlayer.switchSource(next, playerListener());
        }
    }

    private PcmFrameSource activePlaybackSource() {
        if (!previewOriginal && processedAudio != null && !processedAudio.isClosed()) {
            return processedAudio;
        }
        return workbench.isEmpty() ? null : workbench.asFrameSource();
    }

    private StreamingAudioPlayer.Listener playerListener() {
        return new StreamingAudioPlayer.Listener() {
            @Override
            public void onPosition(long currentFrame, long totalFrames, int sampleRate, boolean playing, boolean paused) {
                playheadFrame = currentFrame;
                UiLifecycle.runIfAlive(VoiceToolsActivity.this, () -> {
                    float frac = totalFrames > 0 ? currentFrame / (float) totalFrames : 0f;
                    waveformView.setPlayheadFraction(frac);
                    updateTimecode(currentFrame, totalFrames, sampleRate);
                    playPauseButton.setText(playing ? "暂停" : paused ? "继续" : "播放");
                    stopPlaybackButton.setEnabled(playing || paused);
                });
            }

            @Override
            public void onCompleted() {
                UiLifecycle.runIfAlive(VoiceToolsActivity.this, () -> {
                    playPauseButton.setText("播放");
                    stopPlaybackButton.setEnabled(false);
                    show("试听完成。");
                });
            }

            @Override
            public void onError(Exception failure) {
                UiLifecycle.runIfAlive(VoiceToolsActivity.this, () -> {
                    playPauseButton.setText("播放");
                    stopPlaybackButton.setEnabled(false);
                    fail(failure);
                });
            }
        };
    }

    private void applyTrimToSelectedClip() {
        int idx = selectedClipIndex();
        if (idx < 0) { show("请先加载至少一个音频片段。"); return; }
        AudioWorkbenchEngine.EdlClip clip = workbench.clips().get(idx);
        long srcFrames = clip.source.totalFrames();
        long newStart = Math.round(srcFrames * (trimStartBar.getProgress() / 100.0));
        long newEnd = Math.round(srcFrames * (trimEndBar.getProgress() / 100.0));
        if (newEnd <= newStart) { show("裁剪终点必须大于起点。"); return; }
        stopPlayback();
        workbench.trimClip(idx, newStart, newEnd);
        clearProcessedOutput();
        rebuildOriginalPeaksAsync("已应用非破坏性裁剪。");
    }

    private void splitAtPlayhead() {
        if (workbench.isEmpty()) { show("请先加载音频片段。"); return; }
        stopPlayback();
        long splitFrame = playheadFrame > 0 ? playheadFrame : workbench.totalOutputFrames() / 2;
        if (!workbench.splitAtTimelineFrame(splitFrame)) {
            show("请先拖动波形将播放头移至片段内部后再分割。");
            return;
        }
        clearProcessedOutput();
        rebuildOriginalPeaksAsync("已在播放头位置完成非破坏性分割。");
    }

    private void moveSelectedClip(int delta) {
        int idx = selectedClipIndex();
        if (idx < 0) return;
        int target = idx + delta;
        if (target < 0 || target >= workbench.clipCount()) return;
        stopPlayback();
        workbench.reorderClip(idx, target);
        clearProcessedOutput();
        rebuildOriginalPeaksAsync("已调整片段顺序。");
    }

    private void removeSelectedClip() {
        int idx = selectedClipIndex();
        if (idx < 0) return;
        stopPlayback();
        workbench.removeClip(idx);
        clearProcessedOutput();
        rebuildOriginalPeaksAsync("已从时间线移除片段（可撤销）。");
    }

    private void undoEdl() {
        if (!workbench.canUndo()) { show("没有可撤销的编辑操作。"); return; }
        stopPlayback();
        workbench.undo();
        clearProcessedOutput();
        rebuildOriginalPeaksAsync("已撤销上一步时间线编辑。");
    }

    private int selectedClipIndex() {
        if (workbench.isEmpty() || clipSpinner == null) return -1;
        int pos = clipSpinner.getSelectedItemPosition();
        return (pos >= 0 && pos < workbench.clipCount()) ? pos : 0;
    }

    private void syncTrimSlidersToSelectedClip() {
        int idx = selectedClipIndex();
        if (idx < 0) {
            trimStartBar.setProgress(0);
            trimEndBar.setProgress(100);
            waveformView.setTrimRange(0f, 1f);
            return;
        }
        AudioWorkbenchEngine.EdlClip clip = workbench.clips().get(idx);
        long total = Math.max(1L, clip.source.totalFrames());
        int startPct = (int) Math.round((clip.trimStartFrame * 100.0) / total);
        int endPct = (int) Math.max(startPct + 1, Math.round((clip.trimEndFrame * 100.0) / total));
        trimStartBar.setProgress(Math.min(99, startPct));
        trimEndBar.setProgress(Math.min(100, endPct));
        waveformView.setTrimRange(startPct / 100f, endPct / 100f);
    }

    private void rebuildOriginalPeaksAsync(String message) {
        if (workbench.isEmpty()) {
            originalPeaks = null;
            UiLifecycle.runIfAlive(VoiceToolsActivity.this, () -> {
                waveformView.setPeaks(null);
                refreshTimelineUi();
                show(message);
            });
            return;
        }
        try {
            workers.execute(() -> {
                if (!teardownCoordinator.tryEnterWorker()) return;
                try {
                    rebuildOriginalPeaksAndUi(message);
                } catch (VoiceProcessor.CancelledException ignored) {
                    // Activity cancelled or destroyed while rebuilding waveform peaks.
                } catch (Exception e) {
                    if (!cancelled.get()) UiLifecycle.runIfAlive(VoiceToolsActivity.this, () -> fail(e));
                } finally {
                    teardownCoordinator.exitWorker();
                }
            });
        } catch (RejectedExecutionException ignored) {}
    }

    private void rebuildOriginalPeaksAndUi(String message) throws Exception {
        PcmFrameSource edl = workbench.asFrameSource();
        WaveformPeaks peaks = WaveformPeaks.buildFromSource(edl, cancellation());
        originalPeaks = peaks;
        playheadFrame = 0;
        UiLifecycle.runIfAlive(VoiceToolsActivity.this, () -> {
            waveformView.setPeaks(peaks);
            waveformView.setPlayheadFraction(0f);
            updateTimecode(0, edl.totalFrames(), edl.sampleRate());
            refreshTimelineUi();
            show(message);
        });
    }

    private void refreshTimelineUi() {
        List<AudioWorkbenchEngine.EdlClip> list = workbench.clips();
        List<String> labels = new ArrayList<>();
        if (list.isEmpty()) {
            labels.add("暂无片段");
            timelineSummary.setText("时间线：暂无片段");
        } else {
            for (int i = 0; i < list.size(); i++) {
                AudioWorkbenchEngine.EdlClip c = list.get(i);
                labels.add(String.format(Locale.ROOT, "%d. %s (%.1fs)", i + 1, c.label, c.durationSeconds()));
            }
            String ch = workbench.outputChannels() == 2 ? "立体声" : "单声道";
            timelineSummary.setText(String.format(Locale.ROOT,
                    "时间线：%d 个片段 · 总长 %.1f 秒 · %d Hz %s",
                    list.size(), workbench.totalDurationSeconds(), workbench.outputSampleRate(), ch));
        }
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, labels) {
            @Override public View getView(int p, View convert, android.view.ViewGroup parent) {
                TextView v = (TextView) super.getView(p, convert, parent);
                ToolUi.text(v, ink, 14);
                return v;
            }
        };
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        clipSpinner.setAdapter(adapter);
        undoButton.setEnabled(workbench.canUndo());
        syncTrimSlidersToSelectedClip();
    }

    private synchronized void clearProcessedOutput() {
        PcmTrackStore old = processedAudio;
        processedAudio = null;
        if (old != null) old.close();
        previewOriginal = true;
    }

    private void chooseExport() {
        PcmFrameSource source = activeExportSource();
        if (source == null || source.totalFrames() <= 0) {
            show("请先录音、导入或渲染后再导出。");
            return;
        }
        if (operationRunning.get()) { show("请先停止当前任务。"); return; }
        AndroidAudioIo.ExportFormat fmt = selectedExportFormat();
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType(fmt.mimeType);
        intent.putExtra(Intent.EXTRA_TITLE, "PocketKit-audio" + fmt.extension);
        intent.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        UiLifecycle.startActivityForResultSafe(this, intent, REQUEST_CREATE_EXPORT, null, this::fail);
    }

    private void exportToUri(Uri destination) {
        PcmFrameSource source = activeExportSource();
        if (source == null || !beginOperation("导出")) return;
        AndroidAudioIo.ExportFormat fmt = selectedExportFormat();
        submit(() -> {
            boolean complete = false;
            try {
                VoiceProcessor.ProgressListener prog = (done, total) -> {
                    if (total > 0 && (done % 48000 < 4096 || done == total)) {
                        int pct = (int) Math.min(100, (done * 100L) / total);
                        UiLifecycle.runIfAlive(VoiceToolsActivity.this, () -> show("正在导出 " + fmt.name() + "：" + pct + "%"));
                    }
                };
                long bytes;
                if (fmt == AndroidAudioIo.ExportFormat.M4A) {
                    bytes = AndroidAudioIo.exportM4a(getContentResolver(), destination, getCacheDir(),
                            source, prog, cancellation());
                } else {
                    bytes = AndroidAudioIo.exportWav(getContentResolver(), destination,
                            source, prog, cancellation());
                }
                cancellation().throwIfCancelled();
                complete = true;
                double kb = bytes / 1024.0;
                UiLifecycle.runIfAlive(VoiceToolsActivity.this, () -> show(String.format(Locale.ROOT,
                        "%s 已另存（%.1f KB）；原文件未修改。", fmt.name(), kb)));
            } finally {
                if (!complete) {
                    try { getContentResolver().delete(destination, null, null); } catch (RuntimeException ignored) {}
                }
                finishOperation();
            }
        });
    }

    private PcmFrameSource activeExportSource() {
        if (processedAudio != null && !processedAudio.isClosed()) return processedAudio;
        return workbench.isEmpty() ? null : workbench.asFrameSource();
    }

    private AndroidAudioIo.ExportFormat selectedExportFormat() {
        return exportFormatSpinner != null && exportFormatSpinner.getSelectedItemPosition() == 1
                ? AndroidAudioIo.ExportFormat.WAV
                : AndroidAudioIo.ExportFormat.M4A;
    }

    private VoiceProcessor.Params selectedParams() {
        VoiceProcessor.Preset effect = VoiceProcessor.Preset.fromIndex(preset.getSelectedItemPosition());
        float semitones = (pitch.getProgress() - 24) * 0.5f;
        float speedVal = 0.25f + speed.getProgress() * 0.05f;
        return new VoiceProcessor.Params(effect, semitones, speedVal);
    }

    private DspNodes.MasterSettings selectedMasterSettings() {
        float gainDb = gainBar.getProgress() - 24f;
        float fadeIn = fadeInBar.getProgress() / 10f;
        float fadeOut = fadeOutBar.getProgress() / 10f;
        DspNodes.FadeCurve curve = fadeCurveSpinner.getSelectedItemPosition() == 1
                ? DspNodes.FadeCurve.LINEAR
                : DspNodes.FadeCurve.EQUAL_POWER;
        return new DspNodes.MasterSettings(gainDb, fadeIn, fadeOut, curve, normalizeBox.isChecked());
    }

    private void updateTimecode(long frame, long totalFrames, int sampleRate) {
        double cur = sampleRate > 0 ? frame / (double) sampleRate : 0.0;
        double tot = sampleRate > 0 ? totalFrames / (double) sampleRate : 0.0;
        String mode = (processedAudio != null && !previewOriginal) ? "处理后" : "原声";
        timecodeView.setText(String.format(Locale.ROOT, "播放进度：%s / %s（%s）",
                formatTime(cur), formatTime(tot), mode));
    }

    private static String formatTime(double seconds) {
        double safe = Math.max(0.0, seconds);
        int mins = (int) (safe / 60.0);
        double rem = safe - mins * 60.0;
        return String.format(Locale.ROOT, "%02d:%04.1f", mins, rem);
    }

    private boolean beginOperation(String name) {
        if (!operationRunning.compareAndSet(false, true)) {
            show("已有任务正在进行，请先停止或取消。");
            return false;
        }
        cancelled.set(false);
        return true;
    }

    private void finishOperation() { operationRunning.set(false); }

    private void cancelCurrent() {
        if (!operationRunning.get() && !streamingPlayer.isActive()) {
            show("当前没有正在进行的任务。");
            return;
        }
        cancelled.set(true);
        stopRecording(true);
        stopPlayback();
        if (ttsHelper != null) ttsHelper.stop();
        show("已请求取消，正在释放资源…");
    }

    private void submit(Work work) {
        try {
            workers.execute(() -> {
                if (!teardownCoordinator.tryEnterWorker()) {
                    finishOperation();
                    return;
                }
                try { work.run(); }
                catch (VoiceProcessor.CancelledException cancelledEx) { UiLifecycle.runIfAlive(VoiceToolsActivity.this, () -> show("任务已取消。")); }
                catch (Exception | LinkageError failure) { if (!cancelled.get()) UiLifecycle.runIfAlive(VoiceToolsActivity.this, () -> fail(failure)); }
                finally { teardownCoordinator.exitWorker(); }
            });
        } catch (RejectedExecutionException rejected) {
            finishOperation();
            fail(rejected);
        }
    }

    private VoiceProcessor.Cancellation cancellation() { return cancelled::get; }

    private int supportedRecordRate() {
        for (int rate : new int[]{ 48000, 44100, 32000, 16000 }) {
            if (AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT) > 0) {
                return rate;
            }
        }
        throw new IllegalStateException("设备没有可用的 PCM 麦克风采样率");
    }

    private synchronized void releaseRecorder() {
        AudioRecord local = recorder;
        recorder = null;
        if (local != null) {
            try { if (local.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) local.stop(); } catch (RuntimeException ignored) {}
            local.release();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode != REQUEST_RECORD_AUDIO) return;
        boolean granted = results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED;
        if (granted && startAfterPermission) startRecording();
        else show("麦克风权限被拒绝，无法录音；你仍可返回，不会创建空结果。");
        startAfterPermission = false;
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        Uri uri = data == null ? null : data.getData();
        if (requestCode == REQUEST_OPEN_AUDIO) {
            if (resultCode == RESULT_OK && uri != null) {
                importSelectedUri(uri, appendNextImport);
            } else {
                show("已取消选择，未读取任何文件。");
            }
        } else if (requestCode == REQUEST_CREATE_EXPORT) {
            if (resultCode == RESULT_OK && uri != null) {
                exportToUri(uri);
            } else {
                show("已取消保存位置选择，结果仍可试听，未写出文件。");
            }
        }
    }

    @Override
    protected void onStop() {
        if (operationRunning.get() || streamingPlayer.isActive()) {
            cancelled.set(true);
            stopRecording(true);
            stopPlayback();
            if (ttsHelper != null) ttsHelper.stop();
        }
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        cancelled.set(true);
        stopRecording(true);
        streamingPlayer.stop();
        if (ttsHelper != null) ttsHelper.shutdown();
        super.onDestroy();
        teardownCoordinator.requestDestroy(this::releaseOwnedResources);
    }

    private void releaseOwnedResources() {
        releaseRecorder();
        File synth = synthesizedInput;
        synthesizedInput = null;
        if (synth != null) synth.delete();
        clearProcessedOutput();
        workbench.close();
        try { processor.close(); } catch (RuntimeException ignored) {}
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        state.putString("input_mode", inputMode);
        super.onSaveInstanceState(state);
    }

    private abstract static class SimpleSeekListener implements SeekBar.OnSeekBarChangeListener {
        @Override public void onStartTrackingTouch(SeekBar seekBar) {}
        @Override public void onStopTrackingTouch(SeekBar seekBar) {}
    }
}
