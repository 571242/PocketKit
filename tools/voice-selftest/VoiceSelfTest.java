import cn.xianhua.pocketkit.voice.*;
import cn.xianhua.pocketkit.voiceoverlay.EdgeDock;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

public final class VoiceSelfTest {
    static int checks;
    static void check(boolean ok, String name) { checks++; if (!ok) throw new AssertionError(name); }
    static double crossings(float[] x, int rate) {
        int n = 0;
        for (int i = rate / 4 + 1; i < x.length - rate / 4; i++) {
            if (x[i - 1] <= 0 && x[i] > 0) n++;
        }
        return n / (double) (x.length - rate / 2) * rate;
    }
    static String source(String path) throws Exception { return Files.readString(Paths.get(path), StandardCharsets.UTF_8); }

    public static void main(String[] args) throws Exception {
        check(EdgeDock.nearEdge(0, 226, 1080, 24) == -1, "left edge");
        check(EdgeDock.nearEdge(854, 226, 1080, 24) == 1, "right edge");
        check(EdgeDock.nearEdge(300, 226, 1080, 24) == 0, "middle");
        check(EdgeDock.x(1, 48, 1080) == 1032, "ball right");
        check(EdgeDock.x(1, 48, 32) == 0, "small screen");
        check(EdgeDock.clamp(1500, 720 - 48) == 672, "rotation clamp");
        check(EdgeDock.clamp(-20, 720) == 0, "negative clamp");
        check(EdgeDock.nearest(600, 226, 1080) == 1, "nearest right");
        check(EdgeDock.nearest(0, 226, 1080) == -1, "nearest left");

        int rate = 24000;
        float[] x = new float[rate * 2];
        for (int i = 0; i < x.length; i++) x[i] = (float) (0.25 * Math.sin(2 * Math.PI * 220 * i / rate));
        DspVoiceProcessor dsp = new DspVoiceProcessor();
        check(dsp.outputSampleRate(rate) == rate, "DSP output rate");
        check(VoiceProcessor.Preset.values().length == 8, "8 voice presets exposed");

        float[] plain = dsp.process(x, rate, new VoiceProcessor.Params(VoiceProcessor.Preset.ORIGINAL, 0, 1), () -> false);
        check(plain.length == x.length, "identity length");
        check(Math.abs(crossings(plain, rate) - 220) < 2, "identity pitch");

        float[] up = dsp.process(x, rate, new VoiceProcessor.Params(VoiceProcessor.Preset.ORIGINAL, 7.5f, 1), () -> false);
        check(up.length == x.length, "fractional pitch preserves duration");
        check(crossings(up, rate) > 300, "fractional pitch increased");

        float[] fast = dsp.process(x, rate, new VoiceProcessor.Params(VoiceProcessor.Preset.ORIGINAL, 0, 2.0f), () -> false);
        check(fast.length == Math.round(x.length / 2.0f), "2.0x speed length");
        check(Math.abs(crossings(fast, rate) - 220) < 16, "2.0x speed preserves pitch");

        float[] slow = dsp.process(x, rate, new VoiceProcessor.Params(VoiceProcessor.Preset.ORIGINAL, -12f, 0.25f), () -> false);
        check(slow.length == Math.round(x.length / 0.25f), "0.25x speed length");

        for (VoiceProcessor.Preset preset : VoiceProcessor.Preset.values()) {
            float[] out = dsp.process(x, rate, new VoiceProcessor.Params(preset, 0, 1), () -> false);
            for (float value : out) {
                if (!Float.isFinite(value) || Math.abs(value) > 1.0001f) throw new AssertionError("invalid sample in " + preset);
            }
            checks++;
        }

        boolean cancelled = false;
        try {
            dsp.process(x, rate, new VoiceProcessor.Params(VoiceProcessor.Preset.CLEAR, 0, 1), () -> true);
        } catch (VoiceProcessor.CancelledException e) {
            cancelled = true;
        }
        check(cancelled, "cancellation");

        // Stereo streaming PcmTrackStore + EDL trim/split/merge + WAV export verification
        Path tmpCache = Files.createTempDirectory("pocketkit-voice-stream");
        try (AudioWorkbenchEngine engine = new AudioWorkbenchEngine()) {
            PcmTrackStore stereo = PcmTrackStore.create(tmpCache.toFile(), 24000, 2, 0L);
            float[] stereoChunk = new float[24000 * 2];
            for (int i = 0; i < 24000; i++) {
                stereoChunk[i * 2] = (float) (0.3 * Math.sin(2 * Math.PI * 300 * i / 24000.0));
                stereoChunk[i * 2 + 1] = (float) (0.3 * Math.sin(2 * Math.PI * 600 * i / 24000.0));
            }
            stereo.appendInterleavedFloats(stereoChunk, 24000);
            check(stereo.channels() == 2 && stereo.totalFrames() == 24000, "stereo store preserves channels");
            check(stereo.waveformPeaks().sampleForWidth(32).length == 32, "waveform peaks built");

            engine.addClip(stereo, "stereo");
            engine.splitClip(0, 12000);
            check(engine.clipCount() == 2, "EDL split produces 2 clips");
            engine.reorderClip(0, 1);
            engine.trimClip(0, 14000, 22000);
            check(engine.totalOutputFrames() == 20000, "EDL trim+reorder total frames");

            PcmTrackStore rendered = engine.render(dsp,
                    new VoiceProcessor.Params(VoiceProcessor.Preset.CHORUS, 0.5f, 1.0f),
                    new DspNodes.MasterSettings(3f, 0.05f, 0.05f, DspNodes.FadeCurve.EQUAL_POWER, true),
                    tmpCache.toFile(), null, () -> false);
            try {
                check(rendered.channels() == 2 && rendered.totalFrames() == 20000, "stereo render preserves channels");
                ByteArrayOutputStream wavOut = new ByteArrayOutputStream();
                long wavBytes = WavFormat.writeStreaming(wavOut, rendered, null, () -> false);
                check(wavBytes == WavFormat.HEADER_BYTES + 20000L * 2 * 2, "stereo WAV byte count");
            } finally {
                rendered.close();
            }
        } finally {
            deleteRecursively(tmpCache.toFile());
        }

        // Built-in AI voices are gone: no engine package, no model assets, no engine hooks in the workbench.
        check(!Files.exists(Paths.get("app/src/main/java/cn/xianhua/pocketkit/voice/ai")), "AI voice package removed");
        check(!Files.exists(Paths.get("app/src/main/assets/voice-ai")), "AI voice assets removed");
        String activity = source("app/src/main/java/cn/xianhua/pocketkit/VoiceToolsActivity.java");
        check(!activity.contains("voice.ai.") && !activity.contains("OpenVoiceProcessor"), "workbench has no AI engine hooks");
        check(!activity.contains("MAX_RECORD_SECONDS"), "60-second recording cap removed");

        String audioIo = source("app/src/main/java/cn/xianhua/pocketkit/voice/AndroidAudioIo.java");
        check(!audioIo.contains("MAX_INPUT_SECONDS"), "120-second import cap removed");
        check(audioIo.contains("MediaMuxer") && audioIo.contains("exportM4a"), "M4A AAC export present");

        String overlaySvc = source("app/src/main/java/cn/xianhua/pocketkit/voiceoverlay/VoiceOverlayService.java");
        check(overlaySvc.contains("READ_BLOCKING") && !overlaySvc.contains("READ_NON_BLOCKING"), "overlay uses READ_BLOCKING");
        check(!overlaySvc.contains("private static void writeWav"), "duplicated overlay WAV writer removed");
        check(overlaySvc.contains("VoiceStorage.cleanupExports"), "overlay cleans up stale exports");

        // Old links keep resolving: 048/V01/V02 still route to the AI-free workbench.
        String catalog = source("app/src/main/assets/selected-tools.json");
        String legacy = source("app/src/main/java/cn/xianhua/pocketkit/AiVoiceToolsActivity.java");
        check(legacy.contains("extends VoiceToolsActivity") && !legacy.contains("OpenVoiceProcessor"), "legacy route is a plain alias");
        check(!legacy.contains("addVoiceProcessors"), "legacy route adds no engine");
        check(!activity.contains("addVoiceProcessors"), "extension hook for extra engines removed");
        check(catalog.contains("\"V01\"") && catalog.contains("\"V02\"") && catalog.contains("\"048\""), "legacy voice ids kept");
        check(!catalog.contains("OpenVoice"), "catalog names no AI engine");
        check(Files.exists(Paths.get("app/src/main/java/cn/xianhua/pocketkit/VoiceToolsActivity.java")), "catalog module target exists");
        check(activity.contains("\"048\".equals(id)"), "text route supported");
        check(activity.contains("processor.outputSampleRate("), "processor output rate used");
        check(source("app/src/main/java/cn/xianhua/pocketkit/local/TtsHelper.java").contains("public synchronized void synthesizeToFile"), "system TTS still drives 048");
        check(activity.contains("new DspVoiceProcessor()"), "local DSP remains the only engine");
        check(!activity.contains("prepareEngine") && !activity.contains("rebuildPresets") && !activity.contains("dspControls"), "no model unpack or engine-switch UI left");
        check(activity.contains("buildInputSwitcher()") && activity.contains("文字配音") && activity.contains("录音变声") && activity.contains("导入音频"), "all input modes reachable in one workbench");
        check(activity.contains("recordedAudio") && activity.contains("\"V01\".equals(inputMode)"), "recorded source is independent of text/file decoding");
        check(activity.contains("getRecordingState() != AudioRecord.RECORDSTATE_RECORDING"), "recording checks actual running state");

        // Unpacked models and stale exports cleanup
        Path privateDir = Files.createTempDirectory("pocketkit-voice");
        try {
            Path leftover = privateDir.resolve("voice-ai"); Files.createDirectories(leftover);
            Files.write(leftover.resolve("tone_color.onnx"), new byte[4096]);
            Path keep = privateDir.resolve("PocketKit-voice.wav"); Files.write(keep, new byte[32]);
            check(VoiceStorage.purgeLegacyModels(privateDir.toFile()) == 4096, "purge reports the reclaimed bytes");
            check(!Files.exists(leftover), "leftover AI models deleted");
            check(Files.exists(keep), "user recordings untouched");
            check(VoiceStorage.purgeLegacyModels(privateDir.toFile()) == 0, "purge is idempotent");
            check(VoiceStorage.purgeLegacyModels(privateDir.toFile()) == 0, "purge tolerates a missing dir");

            Path exports = privateDir.resolve("manager-exports");
            Files.createDirectories(exports);
            File stale = exports.resolve("voice-old.wav").toFile();
            File active = exports.resolve("voice-active.m4a").toFile();
            File other = exports.resolve("unrelated.txt").toFile();
            Files.write(stale.toPath(), new byte[16]);
            Files.write(active.toPath(), new byte[16]);
            Files.write(other.toPath(), new byte[16]);
            stale.setLastModified(System.currentTimeMillis() - 3_600_000L);
            check(VoiceStorage.cleanupExports(exports.toFile(), 60_000L, active) == 1, "stale voice export cleaned");
            check(!stale.exists() && active.exists() && other.exists(), "only expired voice-* deleted");
        } finally {
            deleteRecursively(privateDir.toFile());
        }
        System.out.println("VoiceSelfTest PASS: " + checks + " checks");
    }

    private static void deleteRecursively(File f) {
        if (f == null || !f.exists()) return;
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) deleteRecursively(c);
        }
        f.delete();
    }
}
