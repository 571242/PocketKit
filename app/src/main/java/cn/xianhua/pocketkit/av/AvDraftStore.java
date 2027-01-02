package cn.xianhua.pocketkit.av;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import cn.xianhua.pocketkit.voice.VoiceProcessor;

/**
 * Pure Java 17 JSON draft store for {@code AvWorkbenchActivity}.
 * Persists editable project state under {@code <filesDir>/av-workbench/draft.json}
 * and automatically cleans up orphaned scratch files under {@code <filesDir>/av-workbench/scratch/}.
 */
public final class AvDraftStore {
    public static final String TAB_AUDIO = "audio";
    public static final String TAB_VIDEO = "video";
    public static final String TAB_VOICE = "voice";
    public static final String TAB_CONVERT = "convert";
    public static final String TAB_BATCH = "batch";

    public static final String CONVERT_WAV = "wav";
    public static final String CONVERT_M4A = "m4a";
    public static final String CONVERT_MP4 = "mp4";
    private static final String[] CONVERT_FORMATS = {CONVERT_WAV, CONVERT_M4A, CONVERT_MP4};

    public static final String BATCH_EXTRACT_AUDIO = "extract_audio";
    public static final String BATCH_NORMALIZE = "normalize";
    public static final String BATCH_COMPRESS_720P = "compress_720p";
    public static final String BATCH_VOICE_DSP = "voice_dsp";
    private static final String[] BATCH_ACTIONS = {
            BATCH_EXTRACT_AUDIO, BATCH_NORMALIZE, BATCH_COMPRESS_720P, BATCH_VOICE_DSP
    };

    private static final String ROOT_DIR = "av-workbench";
    private static final String SCRATCH_DIR = "scratch";
    private static final String DRAFT_FILE = "draft.json";
    private static final int MAX_VOICE_PRESET = VoiceProcessor.Preset.values().length - 1;

    public static final class AvDraft {
        public String sourceUri = "";
        public String sourceScratchPath = "";
        public String sourceDisplayName = "";
        public String mediaType = "voice";
        public long durationMs = 0L;
        public long trimStartMs = 0L;
        public long trimEndMs = 0L;
        public long playheadMs = 0L;
        public final List<Long> splitPointsMs = new ArrayList<>();
        public String activeTab = TAB_VOICE;
        public int voicePreset = 0;
        public float pitchSemitones = 0f;
        public float speed = 1.0f;
        public boolean abProcessed = true;
        public String ttsText = "";
        public int videoResolutionIndex = 0;
        public int videoBitrateIndex = 0;
        public String convertFormat = "wav";
        public final List<String> batchUris = new ArrayList<>();
        public String batchAction = "extract_audio";
        public long updatedAtMs = 0L;

        public JSONObject toJson() {
            JSONObject obj = new JSONObject();
            try {
                obj.put("sourceUri", safe(sourceUri));
                obj.put("sourceScratchPath", safe(sourceScratchPath));
                obj.put("sourceDisplayName", safe(sourceDisplayName));
                obj.put("mediaType", safe(mediaType));
                obj.put("durationMs", Math.max(0L, durationMs));
                obj.put("trimStartMs", Math.max(0L, trimStartMs));
                obj.put("trimEndMs", Math.max(0L, trimEndMs));
                obj.put("playheadMs", Math.max(0L, playheadMs));
                JSONArray splits = new JSONArray();
                for (Long s : splitPointsMs) {
                    if (s != null && s >= 0L) splits.put(s.longValue());
                }
                obj.put("splitPointsMs", splits);
                obj.put("activeTab", normalizeTab(activeTab));
                obj.put("voicePreset", Math.max(0, Math.min(MAX_VOICE_PRESET, voicePreset)));
                obj.put("pitchSemitones", Math.max(VoiceProcessor.MIN_PITCH_SEMITONES,
                        Math.min(VoiceProcessor.MAX_PITCH_SEMITONES, pitchSemitones)));
                obj.put("speed", Math.max(VoiceProcessor.MIN_SPEED,
                        Math.min(VoiceProcessor.MAX_SPEED, speed)));
                obj.put("abProcessed", abProcessed);
                obj.put("ttsText", safe(ttsText));
                obj.put("videoResolutionIndex", Math.max(0, Math.min(3, videoResolutionIndex)));
                obj.put("videoBitrateIndex", Math.max(0, Math.min(4, videoBitrateIndex)));
                obj.put("convertFormat", normalizeConvertFormat(convertFormat));
                JSONArray batch = new JSONArray();
                for (String uri : batchUris) {
                    if (uri != null && !uri.trim().isEmpty()) batch.put(uri);
                }
                obj.put("batchUris", batch);
                obj.put("batchAction", normalizeBatchAction(batchAction));
                obj.put("updatedAtMs", updatedAtMs);
            } catch (Exception ignored) {
                // org.json only throws on NaN/Infinity which are already clamped.
            }
            return obj;
        }

        public static AvDraft fromJson(JSONObject obj) {
            AvDraft d = new AvDraft();
            if (obj == null) return d;
            d.sourceUri = obj.optString("sourceUri", "");
            d.sourceScratchPath = obj.optString("sourceScratchPath", "");
            d.sourceDisplayName = obj.optString("sourceDisplayName", "");
            d.mediaType = obj.optString("mediaType", "voice");
            d.durationMs = Math.max(0L, obj.optLong("durationMs", 0L));
            d.trimStartMs = Math.max(0L, obj.optLong("trimStartMs", 0L));
            d.trimEndMs = Math.max(0L, obj.optLong("trimEndMs", d.durationMs));
            if (d.durationMs > 0L) {
                if (d.trimEndMs <= 0L || d.trimEndMs > d.durationMs) d.trimEndMs = d.durationMs;
                if (d.trimStartMs >= d.trimEndMs) d.trimStartMs = 0L;
            }
            d.playheadMs = AvTimelineMath.clamp(obj.optLong("playheadMs", 0L), 0L, d.durationMs);
            JSONArray splits = obj.optJSONArray("splitPointsMs");
            if (splits != null) {
                for (int i = 0; i < splits.length(); i++) {
                    long val = splits.optLong(i, -1L);
                    if (val > d.trimStartMs && val < d.trimEndMs) {
                        d.splitPointsMs.add(val);
                    }
                }
                Collections.sort(d.splitPointsMs);
            }
            d.activeTab = normalizeTab(obj.optString("activeTab", TAB_VOICE));
            d.voicePreset = Math.max(0, Math.min(MAX_VOICE_PRESET, obj.optInt("voicePreset", 0)));
            double pitch = obj.optDouble("pitchSemitones", 0.0);
            d.pitchSemitones = Float.isFinite((float) pitch)
                    ? Math.max(VoiceProcessor.MIN_PITCH_SEMITONES, Math.min(VoiceProcessor.MAX_PITCH_SEMITONES, (float) pitch))
                    : 0f;
            double spd = obj.optDouble("speed", 1.0);
            d.speed = Float.isFinite((float) spd)
                    ? Math.max(VoiceProcessor.MIN_SPEED, Math.min(VoiceProcessor.MAX_SPEED, (float) spd))
                    : 1.0f;
            d.abProcessed = obj.optBoolean("abProcessed", true);
            d.ttsText = obj.optString("ttsText", "");
            d.videoResolutionIndex = Math.max(0, Math.min(3, obj.optInt("videoResolutionIndex", 0)));
            d.videoBitrateIndex = Math.max(0, Math.min(4, obj.optInt("videoBitrateIndex", 0)));
            d.convertFormat = normalizeConvertFormat(obj.optString("convertFormat", CONVERT_WAV));
            JSONArray batch = obj.optJSONArray("batchUris");
            if (batch != null) {
                for (int i = 0; i < batch.length(); i++) {
                    String u = batch.optString(i, "");
                    if (!u.trim().isEmpty()) d.batchUris.add(u);
                }
            }
            d.batchAction = normalizeBatchAction(obj.optString("batchAction", BATCH_EXTRACT_AUDIO));
            d.updatedAtMs = obj.optLong("updatedAtMs", 0L);
            return d;
        }
    }

    private AvDraftStore() {
    }

    public static String drawerTabForLegacyId(String legacyId) {
        if (legacyId == null) return TAB_VOICE;
        switch (legacyId) {
            case "A08": return TAB_VIDEO;
            case "080": return TAB_AUDIO;
            case "048":
            case "V01":
            case "V02":
            case "V03":
            default:
                return TAB_VOICE;
        }
    }

    public static String normalizeTab(String tab) {
        if (TAB_AUDIO.equals(tab) || TAB_VIDEO.equals(tab) || TAB_VOICE.equals(tab)
                || TAB_CONVERT.equals(tab) || TAB_BATCH.equals(tab)) {
            return tab;
        }
        return TAB_VOICE;
    }

    public static String normalizeConvertFormat(String format) {
        if (format != null) {
            for (String candidate : CONVERT_FORMATS) {
                if (candidate.equals(format)) return candidate;
            }
        }
        return CONVERT_WAV;
    }

    public static String convertFormatForIndex(int index) {
        if (index < 0 || index >= CONVERT_FORMATS.length) return CONVERT_WAV;
        return CONVERT_FORMATS[index];
    }

    public static int convertFormatIndex(String format) {
        String norm = normalizeConvertFormat(format);
        for (int i = 0; i < CONVERT_FORMATS.length; i++) {
            if (CONVERT_FORMATS[i].equals(norm)) return i;
        }
        return 0;
    }

    public static String normalizeBatchAction(String action) {
        if (action != null) {
            for (String candidate : BATCH_ACTIONS) {
                if (candidate.equals(action)) return candidate;
            }
        }
        return BATCH_EXTRACT_AUDIO;
    }

    public static String batchActionForIndex(int index) {
        if (index < 0 || index >= BATCH_ACTIONS.length) return BATCH_EXTRACT_AUDIO;
        return BATCH_ACTIONS[index];
    }

    public static int batchActionIndex(String action) {
        String norm = normalizeBatchAction(action);
        for (int i = 0; i < BATCH_ACTIONS.length; i++) {
            if (BATCH_ACTIONS[i].equals(norm)) return i;
        }
        return 0;
    }

    public static File rootDir(File filesDir) {
        return new File(filesDir, ROOT_DIR);
    }

    public static File scratchDir(File filesDir) {
        return new File(rootDir(filesDir), SCRATCH_DIR);
    }

    public static File draftFile(File filesDir) {
        return new File(rootDir(filesDir), DRAFT_FILE);
    }

    public static File createScratchFile(File filesDir, String prefix, String suffix) throws IOException {
        File dir = scratchDir(filesDir);
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new IOException("无法创建草稿缓存目录：" + dir.getAbsolutePath());
        }
        return File.createTempFile(prefix, suffix, dir);
    }

    public static void save(File filesDir, AvDraft draft) throws IOException {
        if (filesDir == null || draft == null) return;
        File dir = rootDir(filesDir);
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new IOException("无法创建草稿目录：" + dir.getAbsolutePath());
        }
        draft.updatedAtMs = System.currentTimeMillis();
        File target = draftFile(filesDir);
        File tmp = new File(dir, DRAFT_FILE + ".tmp");
        byte[] bytes;
        try {
            bytes = draft.toJson().toString(2).getBytes(StandardCharsets.UTF_8);
        } catch (org.json.JSONException ex) {
            throw new IOException("草稿序列化失败", ex);
        }
        Files.write(tmp.toPath(), bytes);
        try {
            Files.move(tmp.toPath(), target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException atomicUnsupported) {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
    }

    public static AvDraft load(File filesDir) {
        if (filesDir == null) return new AvDraft();
        File file = draftFile(filesDir);
        if (!file.isFile()) return new AvDraft();
        try {
            String raw = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            return AvDraft.fromJson(new JSONObject(raw));
        } catch (Exception corrupt) {
            return new AvDraft();
        }
    }

    /**
     * Deletes orphaned files in {@code <filesDir>/av-workbench/scratch/} not referenced by the
     * active draft JSON. Skips symlinks to protect user files.
     *
     * @return number of deleted orphaned files
     */
    public static int cleanupOrphanedScratch(File filesDir) {
        if (filesDir == null) return 0;
        File scratch = scratchDir(filesDir);
        if (!scratch.isDirectory()) return 0;

        AvDraft active = load(filesDir);
        Set<String> keep = new HashSet<>();
        if (active.sourceScratchPath != null && !active.sourceScratchPath.trim().isEmpty()) {
            try {
                keep.add(new File(active.sourceScratchPath).getCanonicalPath());
            } catch (IOException ignored) {
                keep.add(new File(active.sourceScratchPath).getAbsolutePath());
            }
        }

        File[] entries = scratch.listFiles();
        if (entries == null) return 0;
        int deleted = 0;
        for (File entry : entries) {
            Path p = entry.toPath();
            if (Files.isSymbolicLink(p) || !entry.isFile()) continue;
            String key;
            try {
                key = entry.getCanonicalPath();
            } catch (IOException ignored) {
                key = entry.getAbsolutePath();
            }
            if (!keep.contains(key) && entry.delete()) {
                deleted++;
            }
        }
        return deleted;
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }
}
