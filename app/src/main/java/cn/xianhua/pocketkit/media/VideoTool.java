package cn.xianhua.pocketkit.media;

import android.content.Context;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.SystemClock;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.Spinner;
import android.widget.TextView;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

import cn.xianhua.pocketkit.media.video.LosslessRemuxer;
import cn.xianhua.pocketkit.media.video.ProgressListener;
import cn.xianhua.pocketkit.media.video.SubtitleParser;
import cn.xianhua.pocketkit.media.video.VideoEditSpec;
import cn.xianhua.pocketkit.media.video.VideoTranscoder;

/**
 * A08 视频编辑（裁剪 / 分段 / 合并 / 裁切 / 旋转翻转 / 变速 / 字幕烧录 / 压缩），兼 080 视频提取音频。
 *
 * <p>Uses two pure-Java Android platform pipelines with zero external native libraries:
 * <ul>
 *   <li>{@link LosslessRemuxer}: fast lossless {@code MediaExtractor -> MediaMuxer} path for
 *       keyframe-aligned trim, container rotation-hint updates, and audio extraction.</li>
 *   <li>{@link VideoTranscoder}: EGL 1.4 / OpenGL ES 2.0 + {@code MediaCodec} Surface pipeline
 *       with WSOLA PCM audio time-stretching and Canvas-to-GL subtitle burn-in.</li>
 * </ul>
 */
public final class VideoTool implements Tool {

    private static final float[] SPEED_CHOICES = {1.0f, 0.5f, 0.75f, 1.25f, 1.5f, 2.0f};
    private static final int[] ROTATION_CHOICES = {0, 90, 180, 270};

    private final Host host;

    public VideoTool(Host host) {
        this.host = host;
    }

    /** Duration in milliseconds, or -1 when the container does not report it. */
    static long duration(Context ctx, Uri uri) {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(ctx, uri);
            String value = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            return value == null ? -1 : Long.parseLong(value);
        } catch (Exception e) {
            return -1;
        } finally {
            try {
                retriever.release();
            } catch (Exception ignored) {
                // Releasing the retriever only frees native resources.
            }
        }
    }

    /** Reads display dimensions [width, height] (with rotation applied), or null if unavailable. */
    private static int[] displayDimensions(Context ctx, Uri uri) {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(ctx, uri);
            String wStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH);
            String hStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT);
            String rStr = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
            if (wStr == null || hStr == null) {
                return null;
            }
            int w = Integer.parseInt(wStr);
            int h = Integer.parseInt(hStr);
            int rot = rStr == null ? 0 : VideoEditSpec.normalizeRotation(Integer.parseInt(rStr));
            return (rot == 90 || rot == 270) ? new int[]{h, w} : new int[]{w, h};
        } catch (Exception e) {
            return null;
        } finally {
            try {
                retriever.release();
            } catch (Exception ignored) {
            }
        }
    }

    @Override
    public void build() {
        String id = host.activity().getIntent().getStringExtra("tool_id");
        if ("080".equals(id)) {
            buildExtractAudio();
            return;
        }
        buildVideo();
    }

    // ------------------------------------------------------------ A08

    private void buildVideo() {
        host.note("纯本机 MediaCodec + OpenGL ES 2.0 离线处理：仅裁剪或改方向时自动走无损快通道，"
                + "启用帧精确裁剪、多段拼接、裁切、翻转、变速、字幕或压缩时自动重编码并保持音画同步。");

        final Uri[] source = {null};
        final long[] sourceDurationMs = {-1L};
        final int[][] sourceDims = {null};
        final List<SubtitleParser.Cue>[] subtitleCues = new List[]{Collections.emptyList()};
        final String[] subtitleName = {null};
        final List<Uri> mergeSources = new ArrayList<>();

        final TextView info = host.note("尚未选择视频");
        host.button("选择视频", () -> host.pickDocument("video/*", uri -> {
            source[0] = uri;
            sourceDurationMs[0] = -1L;
            sourceDims[0] = null;
            info.setText("正在读取视频信息…");
            host.background(() -> {
                long ms = duration(host.activity(), uri);
                long size = MediaIo.size(host.activity(), uri);
                int[] dims = displayDimensions(host.activity(), uri);
                String name = MediaIo.displayName(host.activity(), uri);
                host.post(() -> {
                    if (uri.equals(source[0])) {
                        sourceDurationMs[0] = ms;
                        sourceDims[0] = dims;
                        info.setText("已选择：" + name
                                + (ms > 0 ? "\n时长：" + formatDuration(ms) : "\n（容器未报告时长）")
                                + (dims != null ? "，画面：" + dims[0] + "×" + dims[1] : "")
                                + (size > 0 ? "，大小：" + cn.xianhua.pocketkit.core.SizeFmt.bytes(size) : ""));
                        host.show("已选择：" + name);
                    }
                });
            });
        }));

        host.note("—— 时间裁剪 / 多段分割 ——");
        final EditText startAt = host.field("起始时间（mm:ss，留空表示开头）", "例如 00:10");
        final EditText endAt = host.field("结束时间（mm:ss，留空表示结尾）", "例如 00:45");
        final EditText splitRanges = host.field(
                "多段分割拼接（可选，逗号分隔，如 00:00-00:10, 00:20-00:35）",
                "留空则使用上方起止时间");
        final CheckBox frameAccurate = host.checkbox("帧精确裁剪（强制重编码，关闭则优先快速无损）", false);

        host.note("—— 画面变换 / 变速 / 压缩 ——");
        final Spinner cropPreset = host.select("画面裁切", "不裁切", "16:9 横屏", "9:16 竖屏", "1:1 正方形", "4:3");
        final Spinner rotateSpinner = host.select("顺时针旋转", "0°（保持）", "90°", "180°", "270°");
        final CheckBox flipH = host.checkbox("水平翻转", false);
        final CheckBox flipV = host.checkbox("垂直翻转", false);
        final Spinner speedSpinner = host.select("播放倍速（音画同步）", "1.0x 原速", "0.5x 慢放", "0.75x", "1.25x", "1.5x", "2.0x 倍速");
        final Spinner resolution = host.select("输出分辨率", "保持原始", "1080p", "720p", "480p");
        final Spinner bitrate = host.select("视频码率", "自动（按分辨率）", "1 Mbps（最小）", "2 Mbps", "4 Mbps", "8 Mbps");

        host.note("—— 字幕烧录（SRT / WebVTT）——");
        final TextView subInfo = host.note("未加载字幕");
        host.button("选择 SRT / VTT 字幕", () -> host.pickDocument("*/*", uri -> host.background(() -> {
            List<SubtitleParser.Cue> parsed;
            try (InputStream in = MediaIo.openInput(host.activity(), uri)) {
                parsed = SubtitleParser.parse(in);
            }
            if (parsed.isEmpty()) {
                throw new IOException("未能从该文件中解析出有效 SRT/VTT 字幕条目。");
            }
            String name = MediaIo.displayName(host.activity(), uri);
            host.post(() -> {
                subtitleCues[0] = parsed;
                subtitleName[0] = name;
                subInfo.setText("已加载字幕：" + name + "（共 " + parsed.size() + " 条）");
                host.show("已加载字幕 " + name + "（" + parsed.size() + " 条）。");
            });
        })));
        host.button("清除已选字幕", () -> {
            subtitleCues[0] = Collections.emptyList();
            subtitleName[0] = null;
            subInfo.setText("未加载字幕");
        });

        host.button("开始处理并保存", () -> {
            Uri uri = source[0];
            if (uri == null) {
                host.show("未完成：请先选择一个视频。");
                return;
            }
            long total = sourceDurationMs[0];
            VideoEditSpec.Builder builder = new VideoEditSpec.Builder();

            String rangesText = splitRanges.getText().toString().trim();
            if (!rangesText.isEmpty()) {
                try {
                    List<long[]> ranges = parseSegmentRanges(rangesText, total);
                    for (long[] r : ranges) {
                        builder.addSegment(uri, r[0], r[1]);
                    }
                } catch (IllegalArgumentException ex) {
                    host.show("未完成：" + ex.getMessage());
                    return;
                }
            } else {
                long startMs;
                long endMs;
                try {
                    startMs = parseTime(startAt.getText().toString(), 0);
                    endMs = parseTime(endAt.getText().toString(), total > 0 ? total : Long.MAX_VALUE);
                } catch (IllegalArgumentException ex) {
                    host.show("未完成：" + ex.getMessage());
                    return;
                }
                if (total > 0 && endMs > total) {
                    endMs = total;
                }
                if (endMs <= startMs) {
                    host.show("未完成：结束时间必须晚于起始时间。当前解析为 "
                            + formatDuration(startMs) + " 到 " + formatDuration(endMs) + "。");
                    return;
                }
                builder.addSegment(uri, startMs, endMs);
            }
            int rotIdx = rotateSpinner.getSelectedItemPosition();
            int userRot = rotIdx >= 0 && rotIdx < ROTATION_CHOICES.length ? ROTATION_CHOICES[rotIdx] : 0;
            int speedIdx = speedSpinner.getSelectedItemPosition();
            float speed = speedIdx >= 0 && speedIdx < SPEED_CHOICES.length ? SPEED_CHOICES[speedIdx] : 1.0f;

            VideoEditSpec.CropRect crop = resolveCropPreset(
                    sourceDims[0], userRot, cropPreset.getSelectedItemPosition());

            VideoEditSpec spec = builder
                    .crop(crop)
                    .rotationDegrees(userRot)
                    .flipHorizontal(flipH.isChecked())
                    .flipVertical(flipV.isChecked())
                    .speed(speed)
                    .resolutionIndex(resolution.getSelectedItemPosition())
                    .bitrateIndex(bitrate.getSelectedItemPosition())
                    .subtitles(subtitleCues[0])
                    .forceReencode(frameAccurate.isChecked())
                    .build();

            run("视频处理", (cancel, progress) -> processEdit(spec, cancel, progress));
        });

        host.note("—— 多视频合并（按选择顺序拼接）——");
        final TextView mergeInfo = host.note("尚未选择待合并的视频");
        host.button("选择多个视频合并", () -> host.pickDocuments("video/*", uris -> {
            mergeSources.clear();
            if (uris != null) {
                mergeSources.addAll(uris);
            }
            if (mergeSources.isEmpty()) {
                mergeInfo.setText("尚未选择待合并的视频");
            } else {
                StringBuilder sb = new StringBuilder("已选择 " + mergeSources.size() + " 个视频：");
                for (int i = 0; i < mergeSources.size(); i++) {
                    sb.append("\n").append(i + 1).append(". ")
                            .append(MediaIo.displayName(host.activity(), mergeSources.get(i)));
                }
                mergeInfo.setText(sb.toString());
            }
        }));
        host.button("合并视频并保存", () -> {
            if (mergeSources.size() < 2) {
                host.show("未完成：请至少选择 2 个视频进行合并。");
                return;
            }
            List<Uri> snapshot = new ArrayList<>(mergeSources);
            int speedIdx = speedSpinner.getSelectedItemPosition();
            float speed = speedIdx >= 0 && speedIdx < SPEED_CHOICES.length ? SPEED_CHOICES[speedIdx] : 1.0f;
            int resIdx = resolution.getSelectedItemPosition();
            int brIdx = bitrate.getSelectedItemPosition();
            List<SubtitleParser.Cue> subs = subtitleCues[0];
            run("合并视频", (cancel, progress) -> {
                VideoEditSpec.Builder builder = new VideoEditSpec.Builder();
                for (Uri u : snapshot) {
                    cancel.check();
                    long dur = duration(host.activity(), u);
                    builder.addSegment(u, 0L, dur > 0 ? dur : Long.MAX_VALUE);
                }
                VideoEditSpec spec = builder
                        .speed(speed)
                        .resolutionIndex(resIdx)
                        .bitrateIndex(brIdx)
                        .subtitles(subs)
                        .forceReencode(true)
                        .build();
                return processEdit(spec, cancel, progress);
            });
        });

        host.note("—— 音频静音 / 音轨替换 / BGM 混音（视频流无损复制）——");
        final Spinner mixModeSpinner = host.select("音频处理模式",
                "静音（移除音轨）",
                "替换音轨（用新音频替换原声）",
                "原声 + BGM 混音");
        final Uri[] bgmSource = {null};
        final TextView bgmInfo = host.note("尚未选择背景音频（静音模式无需选择）");
        host.button("选择背景/替换音频", () -> host.pickDocument("audio/*", uri -> {
            bgmSource[0] = uri;
            bgmInfo.setText("已选择音频：" + MediaIo.displayName(host.activity(), uri));
        }));
        final EditText primaryGainField = host.field("原声音量倍率（0.0 – 2.0，留空=1.0）", "1.0");
        final EditText bgmGainField = host.field("背景音频音量倍率（0.0 – 2.0，留空=0.6）", "0.6");
        final EditText bgmOffsetField = host.field("BGM 起始偏移（mm:ss 或秒数，留空=0）", "例如 00:05");
        final CheckBox loopBgmBox = host.checkbox("BGM 短于视频时自动循环并按视频时长截断", true);
        host.button("导出音轨处理后的 MP4", () -> {
            Uri videoUri = source[0];
            if (videoUri == null) {
                host.show("未完成：请先在上方选择一个视频。");
                return;
            }
            int modeIdx = mixModeSpinner.getSelectedItemPosition();
            PcmMixer.MixMode mode = modeIdx == 0
                    ? PcmMixer.MixMode.MUTE
                    : (modeIdx == 1 ? PcmMixer.MixMode.REPLACE : PcmMixer.MixMode.MIX_BGM);
            Uri bgmUri = bgmSource[0];
            if (mode != PcmMixer.MixMode.MUTE && bgmUri == null) {
                host.show("未完成：请先选择背景/替换音频文件。");
                return;
            }
            float pGain;
            float bGain;
            long offsetMs;
            try {
                pGain = parseGain(primaryGainField.getText().toString(), 1.0f);
                bGain = parseGain(bgmGainField.getText().toString(), mode == PcmMixer.MixMode.REPLACE ? 1.0f : 0.6f);
                offsetMs = Math.max(0L, parseTime(bgmOffsetField.getText().toString(), 0L));
            } catch (IllegalArgumentException ex) {
                host.show("未完成：" + ex.getMessage());
                return;
            }
            boolean loopBgm = loopBgmBox.isChecked();
            PcmMixer.MixConfig config = new PcmMixer.MixConfig(
                    mode, pGain, bGain, offsetMs, loopBgm, 44_100, 2, 0L);
            run("音频处理", (cancel, progress) -> {
                MediaConvertBatchEngine.EngineOutput out = MediaConvertBatchEngine.mixOrReplaceVideoAudio(
                        host.activity(), videoUri, bgmUri, config, 128_000, cancel);
                return new Result(out.file, out.suggestedName, out.mimeType, out.summary);
            });
        });

        host.note("—— 离线格式转换与批量队列 ——");
        final List<Uri> batchUris = new ArrayList<>();
        final TextView batchInfo = host.note("尚未选择待转换文件（支持多选，多文件将自动保存到媒体库 PocketKit 目录）");
        host.button("选择待转换文件（可多选）", () -> host.pickDocuments("*/*", uris -> {
            batchUris.clear();
            if (uris != null) {
                batchUris.addAll(uris);
            }
            batchInfo.setText(describeSelection(batchUris));
        }));
        final MediaRouting.ConversionPreset[] presets = MediaRouting.ConversionPreset.values();
        String[] presetLabels = new String[presets.length];
        for (int i = 0; i < presets.length; i++) {
            presetLabels[i] = presets[i].label;
        }
        final Spinner presetSpinner = host.select("目标格式", presetLabels);
        final Spinner audioBitrateSpinner = host.select("音频码率",
                "128 kbps（推荐）", "64 kbps", "96 kbps", "192 kbps", "256 kbps");
        final Spinner sampleRateSpinner = host.select("音频采样率",
                "保持原始", "48000 Hz", "44100 Hz", "24000 Hz", "16000 Hz");
        final Spinner convResSpinner = host.select("视频输出分辨率（仅视频预设生效）",
                "保持原始", "1080p", "720p", "480p");
        host.button("开始离线转换", () -> {
            List<Uri> targets = new ArrayList<>(batchUris);
            if (targets.isEmpty() && source[0] != null) {
                targets.add(source[0]);
            }
            if (targets.isEmpty()) {
                host.show("未完成：请先选择至少一个音视频文件。");
                return;
            }
            MediaRouting.ConversionPreset preset = presets[presetSpinner.getSelectedItemPosition()];
            int audioBitrate = audioBitrateFor(audioBitrateSpinner.getSelectedItemPosition());
            int sampleRate = sampleRateFor(sampleRateSpinner.getSelectedItemPosition());
            int resIdx = convResSpinner.getSelectedItemPosition();
            MediaConvertBatchEngine.ConversionOptions options =
                    new MediaConvertBatchEngine.ConversionOptions(
                            preset, audioBitrate, sampleRate, resIdx, 0);

            if (targets.size() == 1) {
                Uri single = targets.get(0);
                run("格式转换", (cancel, progress) -> {
                    MediaConvertBatchEngine.EngineOutput out = MediaConvertBatchEngine.convertMedia(
                            host.activity(), single, options, cancel);
                    return new Result(out.file, out.suggestedName, out.mimeType, out.summary);
                });
            } else {
                runBatch("批量转换", targets, preset.audioOnly, (uri, idx, cancel) -> {
                    MediaConvertBatchEngine.EngineOutput out = MediaConvertBatchEngine.convertMedia(
                            host.activity(), uri, options, cancel);
                    try {
                        boolean isVideo = out.mimeType != null && out.mimeType.startsWith("video/");
                        String savedTo = MediaConvertBatchEngine.publishToMediaStoreFolder(
                                host.activity(), out.file, out.suggestedName, out.mimeType, isVideo, cancel);
                        return "已保存到 " + savedTo + (out.plan != null && out.plan.fallbackApplied ? "（已兼容回退）" : "");
                    } finally {
                        if (out.file != null && out.file.exists()) {
                            out.file.delete();
                        }
                    }
                });
            }
        });

        host.note("说明：直接通过系统 SAF 读取源文件，不复制临时缓存，支持超过 512 MB 的大视频。"
                + "处理期间随时可点「取消当前任务」，会立即停止编解码器并清理临时文件。"
                + "批量任务会把结果统一保存到 Music/PocketKit 或 Movies/PocketKit，单个文件损坏不会中断其余文件。");
    }

    // ------------------------------------------------------------ 080

    private void buildExtractAudio() {
        host.note("从视频中提取音轨：兼容格式（AAC→M4A、Opus→OGG/WebM、Vorbis→WebM）直接无损重封装；"
                + "不兼容格式（如 MP3、PCM）自动解码转码为 AAC/M4A 或 WAV，避免容器损坏。");
        final List<Uri> selected = new ArrayList<>();
        final TextView info = host.note("尚未选择视频（可单选或批量多选）");
        host.button("选择单个视频", () -> host.pickDocument("video/*", uri -> {
            selected.clear();
            selected.add(uri);
            info.setText(describeSelection(selected));
        }));
        host.button("批量选择多个视频", () -> host.pickDocuments("video/*", uris -> {
            selected.clear();
            selected.addAll(uris);
            info.setText(describeSelection(selected));
        }));
        final Spinner modeSpinner = host.select("输出模式",
                "自动（兼容无损封装，否则转码 M4A）",
                "统一导出 M4A（AAC）",
                "统一导出 WAV（16-bit PCM 无损）");
        host.button("提取音频", () -> {
            if (selected.isEmpty()) {
                host.show("未完成：请先选择至少一个视频。");
                return;
            }
            int modeIdx = modeSpinner.getSelectedItemPosition();
            MediaRouting.AudioExtractPreference pref = modeIdx == 1
                    ? MediaRouting.AudioExtractPreference.FORCE_M4A
                    : (modeIdx == 2
                            ? MediaRouting.AudioExtractPreference.FORCE_WAV
                            : MediaRouting.AudioExtractPreference.AUTO_LOSSLESS_OR_M4A);
            List<Uri> targets = new ArrayList<>(selected);
            if (targets.size() == 1) {
                Uri single = targets.get(0);
                run("提取音频", (cancel, progress) -> extractAudio(single, pref, cancel));
            } else {
                runBatch("批量提取音频", targets, true, (uri, idx, cancel) -> {
                    MediaConvertBatchEngine.EngineOutput out = MediaConvertBatchEngine.extractAudio(
                            host.activity(), uri, pref, 128_000, 0, cancel);
                    try {
                        String savedTo = MediaConvertBatchEngine.publishToMediaStoreFolder(
                                host.activity(), out.file, out.suggestedName, out.mimeType, false, cancel);
                        String modeTag = out.plan != null && out.plan.isLosslessRemux() ? "无损" : "转码";
                        return modeTag + " → " + savedTo;
                    } finally {
                        if (out.file != null && out.file.exists()) {
                            out.file.delete();
                        }
                    }
                });
            }
        });
        host.note("如果视频里没有音轨，会如实告知。单文件通过系统文件选择器保存，多文件统一保存到 Music/PocketKit。");
    }

    // ------------------------------------------------------------ jobs

    private interface Job {
        Result call(Cancel cancel, ProgressListener progress) throws Exception;
    }

    private static final class Result {
        final File file;
        final String name;
        final String mime;
        final String summary;

        Result(File file, String name, String mime, String summary) {
            this.file = file;
            this.name = name;
            this.mime = mime;
            this.summary = summary;
        }
    }

    private void run(String what, Job job) {
        final Cancel cancel = new Cancel();
        host.onCancel(cancel::cancel);
        host.setRunning(true);
        final long[] lastUiUpdateMs = {0L};
        final int[] lastPercent = {-1};
        ProgressListener throttledProgress = (fraction, stage) -> {
            int pct = Math.max(0, Math.min(100, Math.round(fraction * 100f)));
            long now = SystemClock.uptimeMillis();
            if (pct != lastPercent[0] && (pct == 100 || now - lastUiUpdateMs[0] >= 120L)) {
                lastPercent[0] = pct;
                lastUiUpdateMs[0] = now;
                String msg = what + "：" + stage + " " + pct + "%";
                host.post(() -> host.show(msg));
            }
        };

        host.background(() -> {
            File prepared = null;
            try {
                Result result = job.call(cancel, throttledProgress);
                cancel.check();
                prepared = result.file;
                final File ready = prepared;
                final String name = result.name;
                final String mime = result.mime;
                final String summary = result.summary;
                prepared = null;
                host.post(() -> {
                    host.setRunning(false);
                    host.show(summary + "\n\n请选择保存位置。");
                    host.createDocument(name, mime, target -> {
                        if (target == null) {
                            if (ready.exists()) {
                                ready.delete();
                            }
                            return;
                        }
                        final Cancel saveCancel = new Cancel();
                        host.onCancel(saveCancel::cancel);
                        host.setRunning(true);
                        host.background(() -> {
                            long totalBytes = Math.max(1L, ready.length());
                            final long[] lastSaveUiMs = {0L};
                            try {
                                MediaIo.publish(host.activity(), target, ready, saveCancel, copied -> {
                                    long now = SystemClock.uptimeMillis();
                                    if (now - lastSaveUiMs[0] >= 120L || copied >= totalBytes) {
                                        lastSaveUiMs[0] = now;
                                        int pct = (int) Math.min(100L, (copied * 100L) / totalBytes);
                                        host.post(() -> host.show("正在保存文件：" + pct + "%"));
                                    }
                                });
                                host.post(() -> {
                                    host.setRunning(false);
                                    host.show(summary + "\n\n已保存：" + name);
                                });
                            } catch (Cancel.Stop stopped) {
                                host.post(() -> {
                                    host.setRunning(false);
                                    host.show("已取消保存。");
                                });
                            } finally {
                                if (ready.exists()) {
                                    ready.delete();
                                }
                            }
                        });
                    });
                });
            } catch (Cancel.Stop stopped) {
                host.post(() -> {
                    host.setRunning(false);
                    host.show("已取消，未写出文件。");
                });
            } catch (Exception ex) {
                host.post(() -> {
                    host.setRunning(false);
                    host.fail(ex);
                });
            } finally {
                if (prepared != null && prepared.exists()) {
                    prepared.delete();
                }
            }
        });
    }

    private void runBatch(String title,
                          List<Uri> uris,
                          boolean audioOnly,
                          BatchQueueRunner.ItemProcessor<Uri> processor) {
        final Cancel cancel = new Cancel();
        host.onCancel(cancel::cancel);
        host.setRunning(true);
        final List<String> labels = new ArrayList<>(uris.size());
        for (Uri uri : uris) {
            labels.add(MediaIo.displayName(host.activity(), uri));
        }
        int concurrency = BatchQueueRunner.recommendedConcurrency(audioOnly);
        host.background(() -> {
            BatchQueueRunner.Snapshot finalSnapshot = BatchQueueRunner.run(
                    uris,
                    labels,
                    concurrency,
                    cancel,
                    processor,
                    snapshot -> host.post(() -> host.show(snapshot.formatSummary(title))));
            host.post(() -> {
                host.setRunning(false);
                host.show(finalSnapshot.formatSummary(title));
            });
        });
    }

    /** Executes either the fast lossless remuxer or the EGL/MediaCodec transcoder per spec. */
    Result processEdit(VideoEditSpec spec, Cancel cancel, ProgressListener progress) throws Exception {
        Context ctx = host.activity();
        File out = MediaIo.scratch(ctx, ".mp4");
        try {
            Uri firstUri = spec.segments.get(0).uri;
            String baseName = MediaIo.displayName(ctx, firstUri);
            if (spec.canUseLosslessFastPath()) {
                VideoEditSpec.ClipSegment seg = spec.segments.get(0);
                LosslessRemuxer.trim(ctx, seg.uri, out, seg.startMs, seg.endMs,
                        spec.rotationDegrees, cancel, progress);
                String name = ImageCompressTool.suggestName(baseName, "trimmed.mp4");
                return new Result(out, name, "video/mp4",
                        "无损处理完成：" + formatDuration(seg.startMs) + " – " + formatDuration(seg.endMs)
                                + (spec.rotationDegrees != 0 ? "，附加旋转 " + spec.rotationDegrees + "°" : "")
                                + "\n文件大小 " + cn.xianhua.pocketkit.core.SizeFmt.bytes(out.length()));
            } else {
                VideoTranscoder.TranscodeResult r = VideoTranscoder.transcode(
                        ctx, spec, out, cancel, progress);
                String suffix = spec.segments.size() > 1 ? "merged.mp4" : "edited.mp4";
                String name = ImageCompressTool.suggestName(baseName, suffix);
                StringBuilder summary = new StringBuilder();
                summary.append("导出完成：").append(r.srcWidth).append("×").append(r.srcHeight)
                        .append(" → ").append(r.outWidth).append("×").append(r.outHeight)
                        .append("，码率 ").append(String.format(Locale.US, "%.1f", r.videoBitrate / 1_000_000.0))
                        .append(" Mbps");
                if (spec.segments.size() > 1) {
                    summary.append("\n片段数：").append(spec.segments.size());
                }
                if (Math.abs(spec.speed - 1.0f) >= 1e-3f) {
                    summary.append("，倍速：").append(spec.speed).append("x");
                }
                if (!spec.subtitles.isEmpty()) {
                    summary.append("，已烧录字幕（").append(spec.subtitles.size()).append(" 条）");
                }
                summary.append("\n文件大小 ").append(cn.xianhua.pocketkit.core.SizeFmt.bytes(out.length()))
                        .append(r.hasAudio ? "，音轨已同步重编码（AAC）。" : "，原视频无音轨。");
                return new Result(out, name, "video/mp4", summary.toString());
            }
        } catch (Exception ex) {
            if (out.exists()) {
                out.delete();
            }
            throw ex;
        }
    }

    /** Convenience method for lossless trim with cooperative cancellation and progress. */
    Result trim(Uri uri, long startMs, long endMs, Cancel cancel, ProgressListener progress) throws Exception {
        VideoEditSpec spec = new VideoEditSpec.Builder()
                .addSegment(uri, startMs, endMs)
                .build();
        return processEdit(spec, cancel, progress);
    }

    /** Convenience method for re-encoding compression with cooperative cancellation and progress. */
    Result compress(Uri uri, int resolutionIndex, int bitrateIndex, long startMs, long endMs,
                    Cancel cancel, ProgressListener progress) throws Exception {
        VideoEditSpec spec = new VideoEditSpec.Builder()
                .addSegment(uri, startMs, endMs)
                .resolutionIndex(resolutionIndex)
                .bitrateIndex(bitrateIndex)
                .forceReencode(true)
                .build();
        return processEdit(spec, cancel, progress);
    }

    Result extractAudio(Uri uri, MediaRouting.AudioExtractPreference preference, Cancel cancel)
            throws Exception {
        MediaConvertBatchEngine.EngineOutput output = MediaConvertBatchEngine.extractAudio(
                host.activity(), uri, preference, 128_000, 0, cancel);
        return new Result(output.file, output.suggestedName, output.mimeType, output.summary);
    }

    /**
     * Backward-compatible facade for {@code LinkExtractActivity} and callers expecting valid
     * MP4/M4A audio output: remuxes AAC losslessly or transcodes non-AAC tracks to AAC.
     */
    public static String remuxAudio(Context context, Uri uri, File out) throws Exception {
        return remuxAudio(context, uri, out, new Cancel(), ProgressListener.NONE);
    }

    public static String remuxAudio(Context context, Uri uri, File out,
                                    Cancel cancel, ProgressListener progress) throws Exception {
        return MediaConvertBatchEngine.extractAudioToM4a(context, uri, out, cancel);
    }

    public static String extensionFor(String mime) {
        return MediaRouting.extensionFor(mime, Build.VERSION.SDK_INT);
    }

    public static String mimeFor(String trackMime) {
        return MediaRouting.mimeFor(trackMime, Build.VERSION.SDK_INT);
    }

    static int frameRate(MediaFormat format) {
        if (format.containsKey(MediaFormat.KEY_FRAME_RATE)) {
            try {
                int fps = format.getInteger(MediaFormat.KEY_FRAME_RATE);
                if (fps >= 1 && fps <= 120) {
                    return fps;
                }
            } catch (Exception ignored) {
                // Some encoders report a float here; fall through to the default.
            }
        }
        return 30;
    }

    private String describeSelection(List<Uri> uris) {
        if (uris == null || uris.isEmpty()) {
            return "尚未选择文件";
        }
        if (uris.size() == 1) {
            return "已选择 1 个文件：" + MediaIo.displayName(host.activity(), uris.get(0));
        }
        StringBuilder sb = new StringBuilder();
        sb.append("已选择 ").append(uris.size()).append(" 个文件：");
        int limit = Math.min(3, uris.size());
        for (int i = 0; i < limit; i++) {
            if (i > 0) {
                sb.append("、");
            }
            sb.append(MediaIo.displayName(host.activity(), uris.get(i)));
        }
        if (uris.size() > limit) {
            sb.append(" 等");
        }
        return sb.toString();
    }

    private static float parseGain(String text, float fallback) {
        if (text == null || text.trim().isEmpty()) {
            return fallback;
        }
        try {
            float v = Float.parseFloat(text.trim());
            if (v < 0f || v > 4f) {
                throw new IllegalArgumentException("音量倍率需在 0.0 到 4.0 之间");
            }
            return v;
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("音量倍率格式不正确，请输入数字（例如 1.0 或 0.5）");
        }
    }

    private static int audioBitrateFor(int index) {
        switch (index) {
            case 1: return 64_000;
            case 2: return 96_000;
            case 3: return 192_000;
            case 4: return 256_000;
            default: return 128_000;
        }
    }

    private static int sampleRateFor(int index) {
        switch (index) {
            case 1: return 48_000;
            case 2: return 44_100;
            case 3: return 24_000;
            case 4: return 16_000;
            default: return 0;
        }
    }

    private static VideoEditSpec.CropRect resolveCropPreset(
            int[] dims, int userRotation, int presetIndex) {
        if (presetIndex <= 0 || dims == null) {
            return VideoEditSpec.CropRect.FULL;
        }
        float aspect;
        switch (presetIndex) {
            case 1:
                aspect = 16f / 9f;
                break;
            case 2:
                aspect = 9f / 16f;
                break;
            case 3:
                aspect = 1f;
                break;
            case 4:
                aspect = 4f / 3f;
                break;
            default:
                return VideoEditSpec.CropRect.FULL;
        }
        int w = (userRotation == 90 || userRotation == 270) ? dims[1] : dims[0];
        int h = (userRotation == 90 || userRotation == 270) ? dims[0] : dims[1];
        return VideoEditSpec.CropRect.centerAspect(w, h, aspect);
    }

    /** Parses comma-separated ranges like {@code "00:00-00:10, 00:20-00:35"} into [startMs, endMs] pairs. */
    public static List<long[]> parseSegmentRanges(String text, long totalDurationMs) {
        if (text == null || text.trim().isEmpty()) {
            throw new IllegalArgumentException("片段范围不能为空");
        }
        String[] tokens = text.split("[,，;；]");
        List<long[]> ranges = new ArrayList<>();
        for (String raw : tokens) {
            String token = raw.trim();
            if (token.isEmpty()) {
                continue;
            }
            int dash = token.indexOf('-');
            if (dash < 0) {
                throw new IllegalArgumentException("片段「" + token + "」格式应为 起始-结束，例如 00:05-00:15");
            }
            long startMs = parseTime(token.substring(0, dash), 0L);
            long endMs = parseTime(token.substring(dash + 1),
                    totalDurationMs > 0 ? totalDurationMs : Long.MAX_VALUE);
            if (totalDurationMs > 0 && endMs > totalDurationMs) {
                endMs = totalDurationMs;
            }
            if (endMs <= startMs) {
                throw new IllegalArgumentException("片段「" + token + "」结束时间必须晚于起始时间");
            }
            ranges.add(new long[]{startMs, endMs});
        }
        if (ranges.isEmpty()) {
            throw new IllegalArgumentException("未解析到有效的时间片段");
        }
        return ranges;
    }

    /** Target size per preset; "keep original" also snaps to even numbers, which H.264 requires. */
    public static int[] targetSize(int srcW, int srcH, int resolutionIndex) {
        int longEdge = Math.max(srcW, srcH);
        int target;
        switch (resolutionIndex) {
            case 1: target = 1920; break;
            case 2: target = 1280; break;
            case 3: target = 854; break;
            default: target = longEdge;
        }
        if (target >= longEdge && resolutionIndex != 0) {
            target = longEdge;
        }
        double k = target / (double) longEdge;
        int w = even((int) Math.round(srcW * k));
        int h = even((int) Math.round(srcH * k));
        return new int[]{Math.max(2, w), Math.max(2, h)};
    }

    private static int even(int v) {
        return v % 2 == 0 ? v : v - 1;
    }

    public static int targetBitrate(int w, int h, int bitrateIndex) {
        switch (bitrateIndex) {
            case 1: return 1_000_000;
            case 2: return 2_000_000;
            case 3: return 4_000_000;
            case 4: return 8_000_000;
            default:
                return (int) Math.max(1_000_000L, Math.min(20_000_000L, (long) w * h * 3L));
        }
    }

    /** Parses "mm:ss" or "hh:mm:ss" or a raw seconds count into milliseconds. */
    public static long parseTime(String text, long fallback) {
        if (text == null || text.trim().isEmpty()) {
            return fallback;
        }
        String trimmed = text.trim();
        String[] parts = trimmed.split(":");
        try {
            if (parts.length == 1) {
                double seconds = Double.parseDouble(parts[0]);
                return (long) (seconds * 1000);
            }
            long total = 0;
            for (String part : parts) {
                total = total * 60 + Long.parseLong(part.trim());
            }
            return total * 1000;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("时间「" + trimmed + "」看不懂，请用 mm:ss（例如 01:30）或秒数（例如 90）");
        }
    }

    public static String formatDuration(long ms) {
        if (ms < 0) {
            return "未知";
        }
        long totalSeconds = ms / 1000;
        long hours = totalSeconds / 3600;
        long minutes = (totalSeconds % 3600) / 60;
        long seconds = totalSeconds % 60;
        if (hours > 0) {
            return String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds);
        }
        return String.format(Locale.US, "%02d:%02d", minutes, seconds);
    }
}
