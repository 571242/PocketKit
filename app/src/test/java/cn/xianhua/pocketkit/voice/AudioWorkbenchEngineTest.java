package cn.xianhua.pocketkit.voice;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

public class AudioWorkbenchEngineTest {
    private File tempDir;

    @Before
    public void setUp() throws IOException {
        tempDir = Files.createTempDirectory("edl-engine-test").toFile();
    }

    @After
    public void tearDown() {
        deleteRecursively(tempDir);
    }

    @Test
    public void trimSplitReorderAndUndoAreNonDestructive() throws IOException {
        try (AudioWorkbenchEngine engine = new AudioWorkbenchEngine()) {
            PcmTrackStore store = PcmTrackStore.create(tempDir, 16000, 2, 0L);
            // First half: L=0.2, R=-0.2; second half: L=0.6, R=-0.6
            float[] data = new float[16000 * 2];
            for (int i = 0; i < 8000; i++) { data[i * 2] = 0.2f; data[i * 2 + 1] = -0.2f; }
            for (int i = 8000; i < 16000; i++) { data[i * 2] = 0.6f; data[i * 2 + 1] = -0.6f; }
            store.appendInterleavedFloats(data, 16000);

            engine.addClip(store, "source");
            engine.splitClip(0, 8000);
            assertEquals(2, engine.clipCount());

            // Swap the two halves so 0.6 comes first, 0.2 comes second
            engine.reorderClip(0, 1);
            // Trim first clip (which is the 0.6 half) to 4000 frames
            engine.trimClip(0, 10000, 14000);
            assertEquals(12000, engine.totalOutputFrames());

            PcmFrameSource src = engine.asFrameSource();
            float[] out = new float[12000 * 2];
            assertEquals(12000, src.readFrames(0, out, 12000));
            assertEquals(0.6f, out[100 * 2], 1e-3f);
            assertEquals(-0.6f, out[100 * 2 + 1], 1e-3f);
            assertEquals(0.2f, out[5000 * 2], 1e-3f);
            assertEquals(-0.2f, out[5000 * 2 + 1], 1e-3f);

            // Original backing store is completely untouched
            assertEquals(16000, store.totalFrames());

            // Undo reverts trim
            assertTrue(engine.canUndo());
            assertTrue(engine.undo());
            assertEquals(16000, engine.totalOutputFrames());
        }
    }

    @Test
    public void mergeHeterogeneousMonoAndStereoDifferentSampleRates() throws IOException {
        try (AudioWorkbenchEngine engine = new AudioWorkbenchEngine()) {
            // Clip 1: 16 kHz mono, 0.5 sec = 8000 frames, value = 0.4
            PcmTrackStore mono = PcmTrackStore.create(tempDir, 16000, 1, 0L);
            float[] monoBuf = new float[8000];
            for (int i = 0; i < monoBuf.length; i++) monoBuf[i] = 0.4f;
            mono.appendInterleavedFloats(monoBuf, 8000);

            // Clip 2: 32 kHz stereo, 0.5 sec = 16000 frames, L=0.2, R=-0.3
            PcmTrackStore stereo = PcmTrackStore.create(tempDir, 32000, 2, 0L);
            float[] stereoBuf = new float[16000 * 2];
            for (int i = 0; i < 16000; i++) {
                stereoBuf[i * 2] = 0.2f;
                stereoBuf[i * 2 + 1] = -0.3f;
            }
            stereo.appendInterleavedFloats(stereoBuf, 16000);

            engine.addClip(mono, "mono-16k");
            engine.addClip(stereo, "stereo-32k");

            assertEquals(32000, engine.outputSampleRate());
            assertEquals(2, engine.outputChannels());
            assertEquals(32000, engine.totalOutputFrames()); // 0.5s + 0.5s at 32kHz

            PcmFrameSource merged = engine.asFrameSource();
            float[] out = new float[32000 * 2];
            assertEquals(32000, merged.readFrames(0, out, 32000));
            // Clip 1 upmixed to stereo
            assertEquals(0.4f, out[1000 * 2], 1e-3f);
            assertEquals(0.4f, out[1000 * 2 + 1], 1e-3f);
            // Clip 2 preserved in stereo
            assertEquals(0.2f, out[20000 * 2], 1e-3f);
            assertEquals(-0.3f, out[20000 * 2 + 1], 1e-3f);
        }
    }

    @Test
    public void renderWithMasterGainFadeAndPeakNormalization() throws Exception {
        try (AudioWorkbenchEngine engine = new AudioWorkbenchEngine()) {
            PcmTrackStore store = PcmTrackStore.create(tempDir, 24000, 2, 0L);
            float[] buf = new float[24000 * 2];
            for (int i = 0; i < 24000; i++) {
                float s = (float) (0.1 * Math.sin(2.0 * Math.PI * 330.0 * i / 24000.0));
                buf[i * 2] = s;
                buf[i * 2 + 1] = s;
            }
            store.appendInterleavedFloats(buf, 24000);
            engine.addClip(store, "quiet");

            DspVoiceProcessor dsp = new DspVoiceProcessor();
            PcmTrackStore rendered = engine.render(dsp,
                    new VoiceProcessor.Params(VoiceProcessor.Preset.ORIGINAL, 0f, 1.0f),
                    new DspNodes.MasterSettings(0f, 0.1f, 0.1f, DspNodes.FadeCurve.EQUAL_POWER, true),
                    tempDir, null, () -> false);
            try {
                assertEquals(24000, rendered.totalFrames());
                assertEquals(2, rendered.channels());
                // Peak normalization should boost 0.1 peak up near 0.90-0.98
                assertTrue("Expected normalized peak > 0.85, got " + rendered.globalPeak(),
                        rendered.globalPeak() > 0.85f && rendered.globalPeak() <= 1.0f);
                // First sample should be faded to ~0
                float[] first = new float[2];
                rendered.readFrames(0, first, 1);
                assertTrue(Math.abs(first[0]) < 0.02f);
            } finally {
                rendered.close();
            }
        }
    }

    @Test
    public void closeDuringActiveRenderDefersStoreClosureUntilRenderExits() throws Exception {
        AudioWorkbenchEngine engine = new AudioWorkbenchEngine();
        PcmTrackStore store = PcmTrackStore.create(tempDir, 16000, 1, 0L);
        float[] buf = new float[32000];
        for (int i = 0; i < buf.length; i++) {
            buf[i] = (float) (0.25 * Math.sin(2.0 * Math.PI * 440.0 * i / 16000.0));
        }
        store.appendInterleavedFloats(buf, buf.length);
        engine.addClip(store, "active");

        CountDownLatch renderInProgress = new CountDownLatch(1);
        CountDownLatch allowRenderFinish = new CountDownLatch(1);
        AtomicReference<Throwable> renderError = new AtomicReference<>();
        AtomicReference<PcmTrackStore> renderedRef = new AtomicReference<>();

        Thread renderThread = new Thread(() -> {
            try {
                DspVoiceProcessor dsp = new DspVoiceProcessor();
                PcmTrackStore rendered = engine.render(
                        dsp,
                        new VoiceProcessor.Params(VoiceProcessor.Preset.ORIGINAL, 0f, 1.0f),
                        DspNodes.MasterSettings.neutral(),
                        tempDir,
                        (done, total) -> {
                            renderInProgress.countDown();
                            try {
                                allowRenderFinish.await(5, TimeUnit.SECONDS);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                        },
                        () -> false);
                renderedRef.set(rendered);
            } catch (Throwable t) {
                renderError.set(t);
            }
        });
        renderThread.start();

        assertTrue("render should start streaming", renderInProgress.await(5, TimeUnit.SECONDS));

        long t0 = System.nanoTime();
        engine.close();
        long closeMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0);

        assertTrue("close() must not block waiting for render; took " + closeMs + "ms", closeMs < 200);
        assertTrue("engine should report closed", engine.isClosed());
        assertFalse("owned store must stay open while render is active", store.isClosed());

        // Post-close mutations and renders must be rejected so late workers cannot attach new stores.
        PcmTrackStore lateStore = PcmTrackStore.create(tempDir, 16000, 1, 0L);
        try {
            lateStore.appendInterleavedFloats(new float[]{0.1f, 0.2f}, 2);
            try {
                engine.addClip(lateStore, "late");
                fail("addClip should fail after close");
            } catch (IllegalStateException expected) {}
            try {
                engine.replaceWithSingleClip(lateStore, "late");
                fail("replaceWithSingleClip should fail after close");
            } catch (IllegalStateException expected) {}
            try {
                engine.render(new DspVoiceProcessor(),
                        new VoiceProcessor.Params(VoiceProcessor.Preset.ORIGINAL, 0f, 1.0f),
                        DspNodes.MasterSettings.neutral(), tempDir, null, () -> false);
                fail("render should fail after close");
            } catch (IllegalStateException expected) {}
        } finally {
            lateStore.close();
        }

        allowRenderFinish.countDown();
        renderThread.join(5000);
        assertFalse("render thread should exit cleanly", renderThread.isAlive());
        assertNull("render should succeed without store-closed error: " + renderError.get(), renderError.get());
        assertTrue("owned store must be closed once active render finishes", store.isClosed());

        PcmTrackStore rendered = renderedRef.get();
        assertNotNull(rendered);
        assertEquals(32000, rendered.totalFrames());
        rendered.close();
    }

    private static void deleteRecursively(File f) {
        if (f == null || !f.exists()) return;
        File[] children = f.listFiles();
        if (children != null) for (File c : children) deleteRecursively(c);
        f.delete();
    }
}
