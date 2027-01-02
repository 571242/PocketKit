package cn.xianhua.pocketkit;

import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import cn.xianhua.pocketkit.av.AvDraftStore;
import cn.xianhua.pocketkit.av.AvMediaEngine;
import cn.xianhua.pocketkit.av.AvTimelineMath;
import cn.xianhua.pocketkit.voice.PcmFrameSource;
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
        require(avActivity.contains("releasePersistableUriPermission"),
                "AvWorkbenchActivity must release replaced SAF read grants");
        require(avActivity.contains("SafQuotaHint.securityExceptionMessage"),
                "AvWorkbenchActivity must report SAF quota pressure via SafQuotaHint");

        String avEngine = readUtf8(root.resolve("app/src/main/java/cn/xianhua/pocketkit/av/AvMediaEngine.java"));
        require(avEngine.contains("AndroidAudioIo.exportM4a("),
                "AvMediaEngine must delegate M4A export to PR #96 AndroidAudioIo.exportM4a");
        require(avEngine.contains("LosslessRemuxer.trim("),
                "AvMediaEngine must delegate lossless trim to PR #96 LosslessRemuxer");
        require(avEngine.contains("VideoTranscoder.transcode("),
                "AvMediaEngine must delegate video compression to PR #96 VideoTranscoder");

        String avPreview = readUtf8(root.resolve("app/src/main/java/cn/xianhua/pocketkit/av/AvPreviewController.java"));
        require(avPreview.contains("StreamingAudioPlayer"),
                "AvPreviewController must delegate audio playback to PR #96 StreamingAudioPlayer");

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
            draft.batchAction = "normalize_audio";
            draft.batchUris.add("content://example/1");

            require(!draft.toJson().has("batchUris"), "Transient batchUris must not be serialized to draft JSON");

            AvDraftStore.save(filesDir, draft);
            AvDraftStore.AvDraft restored = AvDraftStore.load(filesDir);
            require(restored.sourceScratchPath.equals(activeScratch.getAbsolutePath()), "Scratch path restored");
            require("测试录音.wav".equals(restored.sourceDisplayName), "Display name restored");
            require(restored.trimStartMs == 1_500L && restored.trimEndMs == 9_500L, "Trim range restored");
            require(restored.splitPointsMs.equals(Collections.singletonList(5_000L)), "Split points restored");
            require(restored.voicePreset == 7 && Math.abs(restored.pitchSemitones + 3f) < 0.01f, "Voice DSP params restored");
            require(Math.abs(restored.speed - 1.15f) < 0.01f && !restored.abProcessed, "Speed & A/B restored");
            require("你好拾用".equals(restored.ttsText), "TTS text restored");
            require("normalize_audio".equals(restored.batchAction), "Batch action restored");
            require(restored.batchUris.isEmpty(), "Transient batchUris must not survive save/load");

            // Legacy draft JSON containing batchUris must ignore them on load
            org.json.JSONObject legacyJson = draft.toJson();
            legacyJson.put("batchUris", new org.json.JSONArray(Collections.singletonList("content://example/legacy")));
            Files.write(AvDraftStore.draftFile(filesDir).toPath(),
                    legacyJson.toString(2).getBytes(StandardCharsets.UTF_8));
            AvDraftStore.AvDraft legacyRestored = AvDraftStore.load(filesDir);
            require(legacyRestored.batchUris.isEmpty(), "Legacy batchUris array must be ignored on load");
            require("normalize_audio".equals(legacyRestored.batchAction), "Legacy batchAction still restored");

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
