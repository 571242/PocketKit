package cn.xianhua.pocketkit.media;

import android.content.Context;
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

import cn.xianhua.pocketkit.media.video.ContainerFormat;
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

        host.note("说明：直接通过系统 SAF 读取源文件，不复制临时缓存，支持超过 512 MB 的大视频。"
                + "处理期间随时可点「取消当前任务」，会立即停止编解码器并清理临时文件。");
    }

    // ------------------------------------------------------------ 080

    private void buildExtractAudio() {
        host.note("从视频中提取音轨。不重新编码，直接把原始音频流封装成匹配容器的新文件，无损且快速。");
        final Uri[] source = {null};
        host.button("选择视频", () -> host.pickDocument("video/*", uri -> {
            source[0] = uri;
            host.show("已选择：" + MediaIo.displayName(host.activity(), uri) + "\n点「提取音频」。");
        }));
        host.button("提取音频", () -> {
            Uri uri = source[0];
            if (uri == null) {
                host.show("未完成：请先选择一个视频。");
                return;
            }
            run("提取音频", (cancel, progress) -> extractAudio(uri, cancel, progress));
        });
        host.note("如果视频里没有音轨，会如实告知。输出格式跟随原始音轨（AAC/M4A、Opus/Ogg、Vorbis/WebM 等）。");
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

    Result extractAudio(Uri uri, Cancel cancel, ProgressListener progress) throws Exception {
        File out = MediaIo.scratch(host.activity(), ".audio");
        try {
            String mime = remuxAudio(host.activity(), uri, out, cancel, progress);
            String name = ImageCompressTool.suggestName(
                    MediaIo.displayName(host.activity(), uri), "audio" + extensionFor(mime));
            return new Result(out, name, mimeFor(mime),
                    "提取完成（无重编码）：音轨格式 " + mime
                            + "\n文件大小 " + cn.xianhua.pocketkit.core.SizeFmt.bytes(out.length()));
        } catch (Exception e) {
            if (out.exists()) {
                out.delete();
            }
            throw e;
        }
    }

    /**
     * Backward-compatible entry point used by {@code LinkExtractActivity}.
     */
    public static String remuxAudio(Context context, Uri uri, File out) throws Exception {
        return remuxAudio(context, uri, out, new Cancel(), ProgressListener.NONE);
    }

    public static String remuxAudio(Context context, Uri uri, File out,
                                    Cancel cancel, ProgressListener progress) throws Exception {
        return LosslessRemuxer.extractAudio(context, uri, out, cancel, progress);
    }

    public static String extensionFor(String mime) {
        return ContainerFormat.extensionForAudio(mime, Build.VERSION.SDK_INT);
    }

    public static String mimeFor(String trackMime) {
        return ContainerFormat.mimeForAudio(trackMime, Build.VERSION.SDK_INT);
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
