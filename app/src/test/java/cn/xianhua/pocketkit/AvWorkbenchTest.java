package cn.xianhua.pocketkit;

import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import cn.xianhua.pocketkit.av.AvDraftStore;
import cn.xianhua.pocketkit.av.AvMediaEngine;
import cn.xianhua.pocketkit.av.AvPreviewController;
import cn.xianhua.pocketkit.av.AvTimelineMath;
import cn.xianhua.pocketkit.media.Cancel;
import cn.xianhua.pocketkit.media.video.VideoEditSpec;
import cn.xianhua.pocketkit.media.video.VideoTranscoder;
import cn.xianhua.pocketkit.voice.AudioWorkbenchEngine;
import cn.xianhua.pocketkit.voice.DspNodes;
import cn.xianhua.pocketkit.voice.PcmFrameSource;
import cn.xianhua.pocketkit.voice.PcmTrackStore;
import cn.xianhua.pocketkit.voice.WavFormat;

/** Pure JVM unit tests for AvWorkbenchActivity contracts, AvTimelineMath, AvDraftStore, and AvMediaEngine. */
public final class AvWorkbenchTest {

    @Test
    public void verifyActivityHostJvmContracts() {
        for (String id : new String[]{"048", "V01", "V02", "080", "A08", "V03", "V04"}) {
            require(AvWorkbenchActivity.supports(id), "Expected AvWorkbenchActivity.supports(" + id + ") == true");
            String lim = AvWorkbenchActivity.limitation(id);
            require(lim != null && !lim.trim().isEmpty(), "Expected non-empty limitation for " + id);
        }
        require(!AvWorkbenchActivity.supports("N03"), "Must not claim unrelated N03");
        require(!AvWorkbenchActivity.supports(null), "Must reject null id");
    }

    @Test
    public void verifyAdditiveGuardrailsAndHardenedIntegrations() throws Exception {
        Path root = locateProjectRoot();
        String avActivity = readUtf8(root.resolve("app/src/main/java/cn/xianhua/pocketkit/AvWorkbenchActivity.java"));
        require(!avActivity.contains("MAX_RECORD_SECONDS"),
                "AvWorkbenchActivity must not reintroduce MAX_RECORD_SECONDS cap");
        require(avActivity.contains("VoiceTeardownCoordinator"),
                "AvWorkbenchActivity must integrate PR #108 VoiceTeardownCoordinator");
        require(avActivity.contains("AudioWorkbenchEngine"),
                "AvWorkbenchActivity must integrate PR #108 AudioWorkbenchEngine");
        require(avActivity.contains("PcmTrackStore.create("),
                "AvWorkbenchActivity must use disk-backed streaming PcmTrackStore recording");
        require(avActivity.contains("AvTimelineMath.resolveActiveSegments("),
                "AvWorkbenchActivity must wire AvTimelineMath segment resolution into exports");
        require(avActivity.contains("splitAtTimelineFrame("),
                "AvWorkbenchActivity must wire AudioWorkbenchEngine.splitAtTimelineFrame");
        require(avActivity.contains("FLAG_GRANT_PERSISTABLE_URI_PERMISSION"),
                "AvWorkbenchActivity must request persistable URI permission for batch/media picks");
        require(avActivity.contains("takePersistableUriPermission("),
                "AvWorkbenchActivity must take persistable URI permission for picked URIs");
        require(avActivity.contains("releasePersistableUriPermission"),
                "AvWorkbenchActivity must release replaced SAF read grants");
        require(avActivity.contains("SafQuotaHint.securityExceptionMessage"),
                "AvWorkbenchActivity must report SAF quota pressure via SafQuotaHint");
        require(avActivity.contains("VideoEditSpec.Builder"),
                "AvWorkbenchActivity must delegate video segments/transforms/subtitles/merge to VideoEditSpec");
        require(avActivity.contains("SubtitleParser.parse("),
                "AvWorkbenchActivity must wire SRT/VTT subtitle parsing");
        require(avActivity.contains("DspNodes.MasterSettings"),
                "AvWorkbenchActivity must wire gain and fade controls to DspNodes.MasterSettings");
        int hideTabsIdx = avActivity.indexOf("WorkbenchTabBar.EXTRA_HIDE_TABS");
        int superCreateIdx = avActivity.indexOf("super.onCreate(state);");
        require(hideTabsIdx > 0 && superCreateIdx > hideTabsIdx,
                "AvWorkbenchActivity must set WorkbenchTabBar.EXTRA_HIDE_TABS before super.onCreate(state)");

        List<ToolCatalog.TabSpec> specialized = AvWorkbenchActivity.specializedTabs();
        require(specialized.size() == 4,
                "Expected 4 specialized AV tabs (V01, V03, A08, 080), got " + specialized.size());
        java.util.List<String> specializedIds = new java.util.ArrayList<>();
        for (ToolCatalog.TabSpec tab : specialized) {
            specializedIds.add(tab.id);
        }
        require(specializedIds.equals(Arrays.asList("V01", "V03", "A08", "080")),
                "Unexpected specialized AV tabs: " + specializedIds);

        String avEngine = readUtf8(root.resolve("app/src/main/java/cn/xianhua/pocketkit/av/AvMediaEngine.java"));
        require(avEngine.contains("AndroidAudioIo.exportM4a("),
                "AvMediaEngine must delegate M4A export to PR #96 AndroidAudioIo.exportM4a");
        require(avEngine.contains("LosslessRemuxer.trim("),
                "AvMediaEngine must delegate lossless trim to PR #96 LosslessRemuxer");
        require(avEngine.contains("VideoTranscoder.transcode("),
                "AvMediaEngine must delegate video compression to PR #96 VideoTranscoder");
        require(avEngine.contains("SampleBuffer.forVideo("),
                "AvMediaEngine must use growable SampleBuffer.forVideo instead of fixed 1 MB buffers");
        require(avEngine.contains("VideoTranscoder.reorderLimitUs("),
                "AvMediaEngine must drain B-frames with VideoTranscoder.reorderLimitUs");
        require(!avEngine.contains("ByteBuffer.allocate("),
                "AvMediaEngine must not allocate fixed-size ByteBuffers for remuxing");

        String avPreview = readUtf8(root.resolve("app/src/main/java/cn/xianhua/pocketkit/av/AvPreviewController.java"));
        require(avPreview.contains("StreamingAudioPlayer"),
                "AvPreviewController must delegate audio playback to PR #96 StreamingAudioPlayer");
        require(avPreview.contains("processedTrimmed"),
                "AvPreviewController must track processedTrimmed to prevent double-slicing");
        require(avPreview.contains("this.videoUri = null;"),
                "AvPreviewController must clear videoUri when switching to audio preview");
        int normIdx = avActivity.indexOf("private void runAudioNormalize()");
        int extractIdx = avActivity.indexOf("private void runExtractAudio()");
        require(normIdx >= 0 && extractIdx > normIdx, "Could not locate runAudioNormalize in AvWorkbenchActivity");
        String normBody = avActivity.substring(normIdx, extractIdx);
        require(normBody.contains("previewController.loadAudio(origSource, outStore, nextTrimmed)"),
                "runAudioNormalize must load both A and B sources via previewController.loadAudio");
        require(!normBody.contains("previewController.setProcessedAudio("),
                "runAudioNormalize must not rely on setProcessedAudio without loading originalAudio");

        // Owner features and existing routes must remain untouched (additive only).
        String aiVoice = readUtf8(root.resolve("app/src/main/java/cn/xianhua/pocketkit/AiVoiceToolsActivity.java"));
        require(!aiVoice.contains("AvWorkbenchActivity"),
                "AiVoiceToolsActivity must not be converted into a redirect stub");
        String overlay = readUtf8(root.resolve("app/src/main/java/cn/xianhua/pocketkit/VoiceOverlayActivity.java"));
        require(!overlay.contains("AvWorkbenchActivity"),
                "VoiceOverlayActivity must not be converted into a redirect stub");
        org.json.JSONArray catalogArray = new org.json.JSONArray(
                readUtf8(root.resolve("app/src/main/assets/selected-tools.json")));
        boolean sawV04 = false;
        for (int i = 0; i < catalogArray.length(); i++) {
            org.json.JSONObject entry = catalogArray.getJSONObject(i);
            String id = entry.getString("id");
            String module = entry.getString("module");
            if ("048".equals(id) || "V01".equals(id) || "V02".equals(id)) {
                require("AiVoiceToolsActivity".equals(module),
                        "Existing voice tool " + id + " must remain on AiVoiceToolsActivity without owner approval, got " + module);
            } else if ("V03".equals(id)) {
                require("VoiceOverlayActivity".equals(module),
                        "Existing V03 must remain on VoiceOverlayActivity, got " + module);
            } else if ("080".equals(id) || "A08".equals(id)) {
                require("MediaToolsActivity".equals(module),
                        "Existing " + id + " must remain on MediaToolsActivity, got " + module);
            } else if ("V04".equals(id)) {
                require("AvWorkbenchActivity".equals(module),
                        "V04 additive entry must route to AvWorkbenchActivity, got " + module);
                sawV04 = true;
            }
        }
        require(sawV04, "Expected additive V04 entry wiring AvWorkbenchActivity in selected-tools.json");
        require(Files.isRegularFile(root.resolve("tools/voice-selftest/run.sh")),
                "voice-selftest runner must remain intact");
    }

    @Test
    public void verifyTimelineMathGeometryAndClamping() {
        float x = AvTimelineMath.timeToX(5_000L, 10_000L, 20f, 200f);
        require(Math.abs(x - 120f) < 0.01f, "Expected midpoint x=120, got " + x);
        long t = AvTimelineMath.xToTime(120f, 10_000L, 20f, 200f);
        require(t == 5_000L, "Expected midpoint t=5000, got " + t);

        // Trim start/end enforce minimum gap
        long start = AvTimelineMath.clampTrimStart(9_950L, 10_000L, 10_000L);
        require(start == 10_000L - AvTimelineMath.MIN_TRIM_GAP_MS, "Expected clamped start, got " + start);
        long end = AvTimelineMath.clampTrimEnd(100L, 500L, 10_000L);
        require(end == 500L + AvTimelineMath.MIN_TRIM_GAP_MS, "Expected clamped end, got " + end);

        // Split points deduplication & segment splitting
        List<Long> splits = AvTimelineMath.addSplitPoint(Collections.emptyList(), 3_000L, 1_000L, 9_000L, 300L);
        splits = AvTimelineMath.addSplitPoint(splits, 3_100L, 1_000L, 9_000L, 300L); // too close, ignored
        splits = AvTimelineMath.addSplitPoint(splits, 6_000L, 1_000L, 9_000L, 300L);
        require(splits.equals(Arrays.asList(3_000L, 6_000L)), "Unexpected splits: " + splits);

        List<AvTimelineMath.Segment> segs = AvTimelineMath.buildSegments(1_000L, 9_000L, splits);
        require(segs.size() == 3, "Expected 3 segments, got " + segs.size());
        require(segs.get(0).startMs == 1_000L && segs.get(0).endMs == 3_000L, "Seg 0 mismatch");
        require(segs.get(1).startMs == 3_000L && segs.get(1).endMs == 6_000L, "Seg 1 mismatch");
        require(segs.get(2).startMs == 6_000L && segs.get(2).endMs == 9_000L, "Seg 2 mismatch");

        // Hit testing prioritizes trim handles, then split handles, then playhead
        AvTimelineMath.HitResult hitStart = AvTimelineMath.hitTest(
                AvTimelineMath.timeToX(1_000L, 10_000L, 0f, 1000f),
                10_000L, 1_000L, 9_000L, 5_000L, splits, 0f, 1000f, 20f);
        require(hitStart.handle == AvTimelineMath.Handle.TRIM_START, "Expected TRIM_START hit");

        AvTimelineMath.HitResult hitSplit = AvTimelineMath.hitTest(
                AvTimelineMath.timeToX(6_000L, 10_000L, 0f, 1000f),
                10_000L, 1_000L, 9_000L, 5_000L, splits, 0f, 1000f, 20f);
        require(hitSplit.handle == AvTimelineMath.Handle.SPLIT_HANDLE && hitSplit.splitIndex == 1,
                "Expected SPLIT_HANDLE index 1 hit");
    }

    @Test
    public void verifyWaveformNormalizeSliceAndAbCursor() {
        float[] samples = new float[1000];
        for (int i = 0; i < samples.length; i++) {
            samples[i] = (i < 500) ? 0.2f : -0.4f;
        }
        float[] peaks = AvTimelineMath.computeWaveformPeaks(samples, 10);
        require(peaks.length == 10, "Expected 10 bars");
        require(Math.abs(peaks[0] - 0.5f) < 0.01f && Math.abs(peaks[9] - 1.0f) < 0.01f,
                "Expected normalized peak ratios 0.5 and 1.0");

        float[] normalized = AvTimelineMath.normalizePcm(samples, 0.8f);
        float maxAbs = 0f;
        for (float v : normalized) maxAbs = Math.max(maxAbs, Math.abs(v));
        require(Math.abs(maxAbs - 0.8f) < 0.001f, "Expected normalized peak 0.8, got " + maxAbs);

        float[] sliced = AvTimelineMath.slicePcm(samples, 1000, 200L, 700L);
        require(sliced.length == 500, "Expected 500 sliced samples, got " + sliced.length);

        int mapped = AvTimelineMath.mapCursorProportionally(500, 1000, 800);
        require(mapped == 400, "Expected proportional A/B cursor 400, got " + mapped);
    }

    @Test
    public void verifyFrameSourceAdapterSliceAndWavExport() throws Exception {
        float[] samples = new float[16000];
        for (int i = 0; i < samples.length; i++) {
            samples[i] = (i % 2 == 0) ? 0.25f : -0.25f;
        }
        PcmFrameSource src = AvMediaEngine.asFrameSource(new AvMediaEngine.AudioData(samples, 16000));
        require(src.sampleRate() == 16000 && src.channels() == 1 && src.totalFrames() == 16000,
                "Unexpected source metadata");

        PcmFrameSource sliced = AvMediaEngine.sliceFrameSource(src, 200L, 700L);
        require(sliced.totalFrames() == 8000L, "Expected 8000 sliced frames, got " + sliced.totalFrames());
        float[] readBuf = new float[8000];
        int got = sliced.readFrames(0L, readBuf, 8000);
        require(got == 8000 && Math.abs(readBuf[0] - 0.25f) < 1e-6f, "Expected 8000 frames read from slice");

        Path tmpDir = Files.createTempDirectory("av-engine-wav-test");
        try {
            File wav = tmpDir.resolve("slice.wav").toFile();
            AvMediaEngine.writePcmToWav(wav, sliced, () -> false);
            long expectedBytes = WavFormat.HEADER_BYTES + 8000L * 2L;
            require(wav.isFile() && wav.length() == expectedBytes,
                    "Expected WAV size " + expectedBytes + ", got " + wav.length());
        } finally {
            deleteRecursively(tmpDir.toFile());
        }
    }

    @Test
    public void verifyPreviewWindowSelectionAndProportionalMapping() throws Exception {
        int rate = 16000;
        // 10s original audio where each sample encodes its frame index / 1e6
        float[] origSamples = new float[rate * 10];
        for (int i = 0; i < origSamples.length; i++) {
            origSamples[i] = i / 1_000_000f;
        }
        // 2s already-trimmed processed clip (e.g., trimmed from [5000ms, 7000ms])
        float[] trimmedSamples = new float[rate * 2];
        for (int i = 0; i < trimmedSamples.length; i++) {
            trimmedSamples[i] = 0.5f + (i / 1_000_000f);
        }
        PcmFrameSource original = AvMediaEngine.asFrameSource(new AvMediaEngine.AudioData(origSamples, rate));
        PcmFrameSource fullProcessed = AvMediaEngine.asFrameSource(new AvMediaEngine.AudioData(origSamples, rate));
        PcmFrameSource trimmedProcessed = AvMediaEngine.asFrameSource(new AvMediaEngine.AudioData(trimmedSamples, rate));

        // 1. Full-span processed audio is sliced by [trimStartMs, trimEndMs]
        PcmFrameSource fullWindow = AvPreviewController.selectWindowedAudioSource(
                original, fullProcessed, true, false, 2_000L, 6_000L);
        require(fullWindow != null && fullWindow.totalFrames() == rate * 4L,
                "Expected full-span processed window of 4s (64000 frames), got "
                        + (fullWindow == null ? -1 : fullWindow.totalFrames()));

        // 2. Already-trimmed processed audio is NOT double-sliced even when trimStartMs > trimmed duration
        PcmFrameSource trimmedWindow = AvPreviewController.selectWindowedAudioSource(
                original, trimmedProcessed, true, true, 5_000L, 7_000L);
        require(trimmedWindow == trimmedProcessed && trimmedWindow.totalFrames() == rate * 2L,
                "Expected trimmed processed clip returned directly with 32000 frames, got "
                        + (trimmedWindow == null ? -1 : trimmedWindow.totalFrames()));
        float[] probe = new float[1];
        require(trimmedWindow.readFrames(0L, probe, 1) == 1 && Math.abs(probe[0] - 0.5f) < 1e-6f,
                "Expected trimmed processed clip to start at frame 0, got " + probe[0]);

        // 3. Switching back to A-track slices original audio to [5000ms, 7000ms]
        PcmFrameSource aWindow = AvPreviewController.selectWindowedAudioSource(
                original, trimmedProcessed, false, true, 5_000L, 7_000L);
        require(aWindow != null && aWindow.totalFrames() == rate * 2L,
                "Expected A-track window of 2s (32000 frames), got "
                        + (aWindow == null ? -1 : aWindow.totalFrames()));
        require(aWindow.readFrames(0L, probe, 1) == 1 && Math.abs(probe[0] - (rate * 5 / 1_000_000f)) < 1e-6f,
                "Expected A-track window to start at 5000ms of original, got " + probe[0]);

        // 4. Proportional seek & playhead mapping for speed-changed trimmed clip
        // Trim window [2000ms, 6000ms] (4s), 1.25x speed -> 3.2s = 51200 frames at 16 kHz
        long speedFrames = 51_200L;
        require(AvPreviewController.timelineMsToFrame(2_000L, 2_000L, 6_000L, speedFrames, rate, true) == 0L,
                "Start of trim window must map to frame 0");
        require(AvPreviewController.timelineMsToFrame(4_000L, 2_000L, 6_000L, speedFrames, rate, true) == 25_600L,
                "Midpoint of trim window must map proportionally to midpoint frame");
        require(AvPreviewController.timelineMsToFrame(6_000L, 2_000L, 6_000L, speedFrames, rate, true) == speedFrames,
                "End of trim window must map to totalFrames");
        require(AvPreviewController.timelineMsToFrame(1_000L, 2_000L, 6_000L, speedFrames, rate, true) == 0L,
                "Position before trimStartMs must clamp to frame 0");
        require(AvPreviewController.timelineMsToFrame(9_000L, 2_000L, 6_000L, speedFrames, rate, true) == speedFrames,
                "Position after trimEndMs must clamp to totalFrames");

        require(AvPreviewController.frameToTimelineMs(0L, speedFrames, rate, 2_000L, 6_000L, true) == 2_000L,
                "Frame 0 must map to trimStartMs");
        require(AvPreviewController.frameToTimelineMs(25_600L, speedFrames, rate, 2_000L, 6_000L, true) == 4_000L,
                "Midpoint frame must map proportionally to midpoint timeline ms");
        require(AvPreviewController.frameToTimelineMs(speedFrames, speedFrames, rate, 2_000L, 6_000L, true) == 6_000L,
                "End frame must map to trimEndMs");

        // 5. Linear fallback when non-proportional or unbounded trimEndMs
        require(AvPreviewController.timelineMsToFrame(3_500L, 2_000L, 6_000L, 64_000L, rate, false) == 24_000L,
                "Non-proportional seek should use linear sampleRate mapping");
        require(AvPreviewController.frameToTimelineMs(24_000L, 64_000L, rate, 2_000L, 6_000L, false) == 3_500L,
                "Non-proportional position should use linear sampleRate mapping");
        require(AvPreviewController.timelineMsToFrame(3_500L, 2_000L, Long.MAX_VALUE, 64_000L, rate, true) == 24_000L,
                "Unbounded trimEndMs should fall back to linear mapping");
        require(AvPreviewController.frameToTimelineMs(24_000L, 64_000L, rate, 2_000L, Long.MAX_VALUE, true) == 3_500L,
                "Unbounded trimEndMs position should fall back to linear mapping");
    }

    @Test
    public void verifyDraftPersistenceAndOrphanCleanup() throws Exception {
        require(AvDraftStore.TAB_VIDEO.equals(AvDraftStore.drawerTabForLegacyId("A08")), "A08 -> video");
        require(AvDraftStore.TAB_AUDIO.equals(AvDraftStore.drawerTabForLegacyId("080")), "080 -> audio");
        require(AvDraftStore.TAB_VOICE.equals(AvDraftStore.drawerTabForLegacyId("V03")), "V03 -> voice");
        require(AvDraftStore.TAB_VOICE.equals(AvDraftStore.drawerTabForLegacyId("048")), "048 -> voice");

        Path tempRoot = Files.createTempDirectory("av-draft-test");
        try {
            File filesDir = tempRoot.toFile();
            File activeScratch = AvDraftStore.createScratchFile(filesDir, "rec-", ".wav");
            File orphanScratch = AvDraftStore.createScratchFile(filesDir, "old-", ".wav");
            Files.write(activeScratch.toPath(), new byte[]{1, 2, 3, 4});
            Files.write(orphanScratch.toPath(), new byte[]{5, 6, 7, 8});

            AvDraftStore.AvDraft draft = new AvDraftStore.AvDraft();
            draft.sourceScratchPath = activeScratch.getAbsolutePath();
            draft.sourceDisplayName = "测试录音.wav";
            draft.mediaType = "voice";
            draft.durationMs = 12_000L;
            draft.trimStartMs = 1_500L;
            draft.trimEndMs = 9_500L;
            draft.playheadMs = 4_000L;
            draft.splitPointsMs.add(5_000L);
            draft.activeTab = AvDraftStore.TAB_VOICE;
            draft.voicePreset = 7; // verify all 8 presets round-trip
            draft.pitchSemitones = -3f;
            draft.speed = 1.15f;
            draft.abProcessed = false;
            draft.ttsText = "你好拾用";
            draft.convertFormat = AvDraftStore.CONVERT_M4A;
            draft.batchAction = AvDraftStore.BATCH_COMPRESS_720P;
            draft.batchUris.add("content://example/1");
            draft.batchUris.add("content://example/2");

            AvDraftStore.save(filesDir, draft);
            AvDraftStore.AvDraft restored = AvDraftStore.load(filesDir);
            require(restored.sourceScratchPath.equals(activeScratch.getAbsolutePath()), "Scratch path restored");
            require("测试录音.wav".equals(restored.sourceDisplayName), "Display name restored");
            require(restored.trimStartMs == 1_500L && restored.trimEndMs == 9_500L, "Trim range restored");
            require(restored.splitPointsMs.equals(Collections.singletonList(5_000L)), "Split points restored");
            require(restored.voicePreset == 7 && Math.abs(restored.pitchSemitones + 3f) < 0.01f, "Voice DSP params restored");
            require(Math.abs(restored.speed - 1.15f) < 0.01f && !restored.abProcessed, "Speed & A/B restored");
            require("你好拾用".equals(restored.ttsText), "TTS text restored");
            require(AvDraftStore.CONVERT_M4A.equals(restored.convertFormat), "convertFormat restored");
            require(AvDraftStore.BATCH_COMPRESS_720P.equals(restored.batchAction), "batchAction restored");
            require(restored.batchUris.size() == 2, "Batch URIs restored");

            // Bidirectional index mapping & legacy JSON backward compatibility
            require(AvDraftStore.convertFormatIndex(AvDraftStore.CONVERT_MP4) == 2, "mp4 -> 2");
            require(AvDraftStore.CONVERT_WAV.equals(AvDraftStore.convertFormatForIndex(99)), "out-of-range -> wav");
            require(AvDraftStore.batchActionIndex(AvDraftStore.BATCH_VOICE_DSP) == 3, "voice_dsp -> 3");
            require(AvDraftStore.BATCH_EXTRACT_AUDIO.equals(AvDraftStore.batchActionForIndex(-1)), "out-of-range -> extract_audio");
            AvDraftStore.AvDraft legacy = AvDraftStore.AvDraft.fromJson(
                    new org.json.JSONObject("{\"activeTab\":\"audio\",\"durationMs\":5000}"));
            require(AvDraftStore.CONVERT_WAV.equals(legacy.convertFormat), "Legacy JSON defaults convertFormat to wav");
            require(AvDraftStore.BATCH_EXTRACT_AUDIO.equals(legacy.batchAction), "Legacy JSON defaults batchAction");

            int cleaned = AvDraftStore.cleanupOrphanedScratch(filesDir);
            require(cleaned == 1, "Expected 1 orphaned scratch deleted, got " + cleaned);
            require(activeScratch.exists(), "Active scratch must be preserved");
            require(!orphanScratch.exists(), "Orphaned scratch must be deleted");

            // Corrupt JSON falls back cleanly to default draft
            Files.write(AvDraftStore.draftFile(filesDir).toPath(), "{not-json".getBytes(StandardCharsets.UTF_8));
            AvDraftStore.AvDraft fallback = AvDraftStore.load(filesDir);
            require(AvDraftStore.TAB_VOICE.equals(fallback.activeTab), "Corrupt JSON falls back to default draft");
        } finally {
            deleteRecursively(tempRoot.toFile());
        }
    }

    @Test
    public void verifySplitWiringHelpersConcatCropAndEdlUndo() throws Exception {
        // Segment resolution and non-destructive middle-segment removal
        List<AvTimelineMath.Segment> segs = AvTimelineMath.resolveActiveSegments(
                0L, 0L, 10_000L, Arrays.asList(3_000L, 7_000L));
        require(segs.size() == 3, "Expected 3 segments when trimEndMs=0 falls back to durationMs");
        List<AvTimelineMath.Segment> withoutMiddle = AvTimelineMath.excludeSegment(segs, 1);
        require(withoutMiddle.size() == 2, "Expected 2 remaining segments after excluding middle");
        require(withoutMiddle.get(0).startMs == 0L && withoutMiddle.get(0).endMs == 3_000L, "First segment intact");
        require(withoutMiddle.get(1).startMs == 7_000L && withoutMiddle.get(1).endMs == 10_000L, "Last segment intact");

        // Clearing splits restores single-span behavior
        List<AvTimelineMath.Segment> single = AvTimelineMath.resolveActiveSegments(
                1_000L, 8_000L, 10_000L, Collections.emptyList());
        require(single.size() == 1 && single.get(0).startMs == 1_000L && single.get(0).endMs == 8_000L,
                "Empty splits must restore single-span segment");

        // Millisecond to frame conversion clamping
        require(AvTimelineMath.msToFrame(500L, 16_000, 16_000L) == 8_000L, "500ms at 16kHz -> 8000 frames");
        require(AvTimelineMath.msToFrame(2_000L, 16_000, 16_000L) == 16_000L, "Clamped to totalFrames");

        // Crop preset resolution (including 90-degree rotation swap)
        VideoEditSpec.CropRect full = AvMediaEngine.resolveCropPreset(new int[]{1920, 1080}, 0, 0);
        require(full.isFullFrame(), "Preset 0 must be full frame");
        VideoEditSpec.CropRect square = AvMediaEngine.resolveCropPreset(new int[]{1920, 1080}, 0, 3);
        require(!square.isFullFrame() && Math.abs(square.height() - 1f) < 1e-4f, "1:1 crop on 16:9 trims width");
        VideoEditSpec.CropRect rotated = AvMediaEngine.resolveCropPreset(new int[]{1920, 1080}, 90, 1);
        require(!rotated.isFullFrame() && Math.abs(rotated.width() - 1f) < 1e-4f,
                "16:9 crop on rotated portrait trims height");

        // Multi-segment audio concat + AudioWorkbenchEngine splitAtTimelineFrame & undo
        Path tmpDir = Files.createTempDirectory("av-concat-edl-test");
        try {
            float[] samples = new float[16_000];
            for (int i = 0; i < samples.length; i++) samples[i] = (i < 8_000) ? 0.2f : 0.6f;
            PcmFrameSource src = AvMediaEngine.asFrameSource(new AvMediaEngine.AudioData(samples, 16_000));
            PcmFrameSource s1 = AvMediaEngine.sliceFrameSource(src, 0L, 250L);
            PcmFrameSource s2 = AvMediaEngine.sliceFrameSource(src, 750L, 1_000L);
            try (PcmTrackStore stitched = AvMediaEngine.concatFrameSources(
                    Arrays.asList(s1, s2), tmpDir.toFile(), () -> false)) {
                require(stitched.totalFrames() == 8_000L, "Expected 8000 concatenated frames, got " + stitched.totalFrames());
            }

            try (AudioWorkbenchEngine engine = new AudioWorkbenchEngine()) {
                PcmTrackStore clip = AvMediaEngine.copyToTrackStore(src, tmpDir.toFile(), () -> false);
                engine.replaceWithSingleClip(clip, "clip1");
                require(engine.clipCount() == 1, "Initial clip count 1");
                long splitFrame = AvTimelineMath.msToFrame(500L, engine.outputSampleRate(), engine.totalOutputFrames());
                require(engine.splitAtTimelineFrame(splitFrame), "Expected splitAtTimelineFrame to succeed");
                require(engine.clipCount() == 2, "Expected 2 clips after split");
                engine.setClipGainDb(0, 6f);
                engine.setClipFades(1, 0.1f, 0.2f, DspNodes.FadeCurve.LINEAR);
                require(engine.canUndo(), "Expected undo available");
                require(engine.undo() && engine.undo() && engine.undo(), "Expected 3 undo steps");
                require(engine.clipCount() == 1, "Undo should restore single clip");
            }
        } finally {
            deleteRecursively(tmpDir.toFile());
        }
    }

    @Test
    public void verifyReplaceVideoAudioInterleavesAndCapsAfterBackwardKeyframeSnap() throws Exception {
        // User requested trim [2_000_000, 3_000_000] us, but SEEK_TO_PREVIOUS_SYNC snapped backward
        // to baseVideoUs = 1_000_000 us. Actual rebased video runs 0..2_000_000 us (2s, not 1s).
        long baseVideoUs = 1_000_000L;
        long endUs = 3_000_000L;
        long[] videoPts = {
                1_000_000L, 1_500_000L, 2_000_000L, 2_500_000L, 3_000_000L,
                3_600_000L // past reorderLimitUs(3_000_000) = 3_500_000
        };
        // Replacement audio starts at non-zero base (50_000) and runs longer than the video.
        long[] audioPts = {
                50_000L, 550_000L, 1_050_000L, 1_550_000L, 2_050_000L, 2_550_000L, 3_050_000L
        };

        List<String> written = new ArrayList<>();
        long videoCount = AvMediaEngine.interleaveReplacedAudio(
                new FakeSampleStream("V", videoPts, written),
                new FakeSampleStream("A", audioPts, written),
                baseVideoUs, endUs, 0L, new Cancel());

        require(videoCount == 5L, "Expected 5 video frames written, got " + videoCount);
        // Expected audio cap: maxVideoPts (2_000_000) + lastFrameDuration (500_000) = 2_500_000 us.
        // Audio at raw 3_050_000 -> rebased 3_000_000 > 2_500_000 must be dropped.
        List<String> expected = Arrays.asList(
                "V:0", "A:0",
                "V:500000", "A:500000",
                "V:1000000", "A:1000000",
                "V:1500000", "A:1500000",
                "V:2000000", "A:2000000",
                "A:2500000");
        require(written.equals(expected),
                "Expected chronological interleaving up to rebased video duration, got " + written);
    }

    @Test
    public void verifyReplaceVideoAudioRetainsTrailingBFramesWithinReorderMargin() throws Exception {
        long baseVideoUs = 0L;
        long endUs = 1_000_000L;
        // Reference P-frame at 1_100_000 is > endUs but <= reorderLimitUs(1_000_000) = 1_500_000;
        // trailing B-frame at 966_667 follows in decode order and must be retained.
        long[] videoPts = {
                0L, 900_000L, 1_100_000L, 933_333L, 966_667L, 1_000_000L,
                VideoTranscoder.reorderLimitUs(endUs) + 1L,
                990_000L // past reorder margin stop, must not be reached
        };
        long[] audioPts = { 0L, 500_000L, 1_000_000L, 1_033_333L, 1_100_000L };

        List<String> written = new ArrayList<>();
        long videoCount = AvMediaEngine.interleaveReplacedAudio(
                new FakeSampleStream("V", videoPts, written),
                new FakeSampleStream("A", audioPts, written),
                baseVideoUs, endUs, 0L, new Cancel());

        require(videoCount == 5L, "Expected 5 video frames (including trailing B-frames), got " + videoCount);
        require(written.contains("V:933333") && written.contains("V:966667") && written.contains("V:1000000"),
                "Trailing B-frames <= endUs must be retained: " + written);
        require(!written.contains("V:1100000"), "Out-of-range reference frame > endUs must be skipped: " + written);
        require(!written.contains("V:990000"), "Frames past reorderLimitUs must not be read: " + written);
        // maxVideoPts = 1_000_000, prevMaxVideoPts = 966_667 => lastFrameDuration = 33_333 => cap = 1_033_333
        require(written.contains("A:1033333"), "Audio within last video frame duration must be kept: " + written);
        require(!written.contains("A:1100000"), "Audio past maxVideoPts + lastFrameDuration must be capped: " + written);
    }

    @Test
    public void verifyReplaceVideoAudioEdgeCasesShortAudioSingleFrameAndUnboundedEnd() throws Exception {
        // 1. Replacement audio shorter than video: remaining video frames must still be written.
        List<String> shortAudioOut = new ArrayList<>();
        long videoCount = AvMediaEngine.interleaveReplacedAudio(
                new FakeSampleStream("V", new long[]{0L, 33_333L, 66_666L, 100_000L}, shortAudioOut),
                new FakeSampleStream("A", new long[]{0L, 20_000L}, shortAudioOut),
                0L, Long.MAX_VALUE, 33_333L, new Cancel());
        require(videoCount == 4L, "Expected all 4 video frames when audio is shorter, got " + videoCount);
        require(shortAudioOut.equals(Arrays.asList("V:0", "A:0", "A:20000", "V:33333", "V:66666", "V:100000")),
                "Unexpected short-audio interleave order: " + shortAudioOut);

        // 2. Single-frame video with no frame-rate metadata: audio cap falls back to maxVideoPts (0).
        List<String> singleFrameNoFps = new ArrayList<>();
        AvMediaEngine.interleaveReplacedAudio(
                new FakeSampleStream("V", new long[]{500_000L}, singleFrameNoFps),
                new FakeSampleStream("A", new long[]{0L, 20_000L}, singleFrameNoFps),
                500_000L, Long.MAX_VALUE, 0L, new Cancel());
        require(singleFrameNoFps.equals(Arrays.asList("V:0", "A:0")),
                "Single-frame video without FPS should cap audio at maxVideoPts=0, got " + singleFrameNoFps);

        // 3. Single-frame video WITH frame-rate metadata (30 fps -> 33_333 us): audio up to 33_333 is kept.
        List<String> singleFrameWithFps = new ArrayList<>();
        AvMediaEngine.interleaveReplacedAudio(
                new FakeSampleStream("V", new long[]{500_000L}, singleFrameWithFps),
                new FakeSampleStream("A", new long[]{0L, 30_000L, 50_000L}, singleFrameWithFps),
                500_000L, Long.MAX_VALUE, 33_333L, new Cancel());
        require(singleFrameWithFps.equals(Arrays.asList("V:0", "A:0", "A:30000")),
                "Single-frame video with fallback duration should keep audio <= 33_333, got " + singleFrameWithFps);
    }

    private static final class FakeSampleStream implements AvMediaEngine.SampleStream {
        private final String tag;
        private final long[] timestampsUs;
        private final List<String> sink;
        private int index = 0;

        FakeSampleStream(String tag, long[] timestampsUs, List<String> sink) {
            this.tag = tag;
            this.timestampsUs = timestampsUs;
            this.sink = sink;
        }

        @Override
        public long sampleTimeUs() {
            return index < timestampsUs.length ? timestampsUs[index] : -1L;
        }

        @Override
        public boolean writeSample(long rebasedPtsUs) {
            if (index >= timestampsUs.length) return false;
            sink.add(tag + ":" + rebasedPtsUs);
            return true;
        }

        @Override
        public void advance() {
            index++;
        }
    }

    private static Path locateProjectRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        if (Files.isRegularFile(cwd.resolve("app/src/main/assets/selected-tools.json"))) {
            return cwd;
        }
        Path parent = cwd.getParent();
        if (parent != null && Files.isRegularFile(parent.resolve("app/src/main/assets/selected-tools.json"))) {
            return parent;
        }
        throw new AssertionError("Could not locate PocketKit project root from " + cwd);
    }

    private static String readUtf8(Path path) throws Exception {
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }

    private static void deleteRecursively(File file) {
        if (file == null || !file.exists()) return;
        File[] children = file.listFiles();
        if (children != null) {
            for (File c : children) deleteRecursively(c);
        }
        file.delete();
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
