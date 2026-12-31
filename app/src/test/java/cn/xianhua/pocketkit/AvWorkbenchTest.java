package cn.xianhua.pocketkit;

import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import cn.xianhua.pocketkit.av.AvDraftStore;
import cn.xianhua.pocketkit.av.AvTimelineMath;

/** Pure JVM unit tests for AvWorkbenchActivity contracts, AvTimelineMath, and AvDraftStore. */
public final class AvWorkbenchTest {

    @Test
    public void verifyActivityHostJvmContracts() {
        for (String id : new String[]{"048", "V01", "V02", "080", "A08", "V03"}) {
            require(AvWorkbenchActivity.supports(id), "Expected AvWorkbenchActivity.supports(" + id + ") == true");
            String lim = AvWorkbenchActivity.limitation(id);
            require(lim != null && !lim.trim().isEmpty(), "Expected non-empty limitation for " + id);
        }
        require(!AvWorkbenchActivity.supports("N03"), "Must not claim unrelated N03");
        require(!AvWorkbenchActivity.supports(null), "Must reject null id");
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
            draft.voicePreset = 2;
            draft.pitchSemitones = -3f;
            draft.speed = 1.15f;
            draft.abProcessed = false;
            draft.ttsText = "你好拾用";
            draft.batchUris.add("content://example/1");

            AvDraftStore.save(filesDir, draft);
            AvDraftStore.AvDraft restored = AvDraftStore.load(filesDir);
            require(restored.sourceScratchPath.equals(activeScratch.getAbsolutePath()), "Scratch path restored");
            require("测试录音.wav".equals(restored.sourceDisplayName), "Display name restored");
            require(restored.trimStartMs == 1_500L && restored.trimEndMs == 9_500L, "Trim range restored");
            require(restored.splitPointsMs.equals(Collections.singletonList(5_000L)), "Split points restored");
            require(restored.voicePreset == 2 && Math.abs(restored.pitchSemitones + 3f) < 0.01f, "Voice DSP params restored");
            require(Math.abs(restored.speed - 1.15f) < 0.01f && !restored.abProcessed, "Speed & A/B restored");
            require("你好拾用".equals(restored.ttsText), "TTS text restored");
            require(restored.batchUris.size() == 1, "Batch URIs restored");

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
