package cn.xianhua.pocketkit.uvc;

import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.MediaRecorder;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Pure-JVM unit tests for {@link UacAudioPassthrough}, verifying USB input filtering,
 * PCM format negotiation (MS2109/MS2130), AudioSource fallback order, strict routing guards,
 * hot-plug attach/detach, one-tap mute/unmute, silent degradation, and lifecycle resource release.
 */
public final class UacAudioPassthroughTest {

    @Test
    public void allowedUsbInputTypesAcceptOnlyUsbDeviceAndUsbHeadset() {
        assertTrue(UacAudioPassthrough.isAllowedUsbInputType(AudioDeviceInfo.TYPE_USB_DEVICE));
        assertTrue(UacAudioPassthrough.isAllowedUsbInputType(AudioDeviceInfo.TYPE_USB_HEADSET));
        assertFalse(UacAudioPassthrough.isAllowedUsbInputType(AudioDeviceInfo.TYPE_BUILTIN_MIC));
        assertFalse(UacAudioPassthrough.isAllowedUsbInputType(AudioDeviceInfo.TYPE_BLUETOOTH_SCO));
        assertFalse(UacAudioPassthrough.isAllowedUsbInputType(AudioDeviceInfo.TYPE_WIRED_HEADSET));

        // Sink (non-source) USB devices must not be accepted as audio inputs.
        UacAudioPassthrough.UsbInputDevice usbSink = new UacAudioPassthrough.UsbInputDevice(
                10, AudioDeviceInfo.TYPE_USB_DEVICE, false, new int[]{48000}, new int[]{2}, null);
        assertFalse(UacAudioPassthrough.isAllowedUsbInput(usbSink));

        // Prefer TYPE_USB_DEVICE over TYPE_USB_HEADSET when both are present.
        UacAudioPassthrough.UsbInputDevice headset = usbInput(1, AudioDeviceInfo.TYPE_USB_HEADSET, new int[]{48000}, new int[]{2});
        UacAudioPassthrough.UsbInputDevice captureCard = usbInput(2, AudioDeviceInfo.TYPE_USB_DEVICE, new int[]{48000}, new int[]{2});
        UacAudioPassthrough.UsbInputDevice mic = usbInput(3, AudioDeviceInfo.TYPE_BUILTIN_MIC, new int[]{48000}, new int[]{1});
        UacAudioPassthrough.UsbInputDevice picked = UacAudioPassthrough.pickPreferredUsbInput(
                Arrays.asList(mic, headset, captureCard));
        assertNotNull(picked);
        assertEquals(2, picked.id);
    }

    @Test
    public void negotiateFormatsPrefers48kStereoAndFallsBackForMs2109() {
        // MS2130 / full capability: 48kHz stereo first.
        List<UacAudioPassthrough.PcmFormat> ms2130 = UacAudioPassthrough.negotiateFormats(
                new int[]{44100, 48000, 96000}, new int[]{1, 2});
        assertEquals(new UacAudioPassthrough.PcmFormat(48000, 2), ms2130.get(0));
        assertEquals(new UacAudioPassthrough.PcmFormat(48000, 1), ms2130.get(1));
        assertEquals(new UacAudioPassthrough.PcmFormat(44100, 2), ms2130.get(2));
        assertEquals(new UacAudioPassthrough.PcmFormat(44100, 1), ms2130.get(3));

        // MS2109 mono-only card at 48kHz.
        List<UacAudioPassthrough.PcmFormat> ms2109Mono = UacAudioPassthrough.negotiateFormats(
                new int[]{48000}, new int[]{1});
        assertEquals(Collections.singletonList(new UacAudioPassthrough.PcmFormat(48000, 1)), ms2109Mono);
        assertEquals(AudioFormat.CHANNEL_IN_MONO, ms2109Mono.get(0).channelInMask());
        assertEquals(AudioFormat.CHANNEL_OUT_MONO, ms2109Mono.get(0).channelOutMask());

        // MS2109 44.1kHz-only mono card.
        List<UacAudioPassthrough.PcmFormat> ms2109441 = UacAudioPassthrough.negotiateFormats(
                new int[]{44100}, new int[]{1});
        assertEquals(Collections.singletonList(new UacAudioPassthrough.PcmFormat(44100, 1)), ms2109441);

        // Empty capability arrays (unspecified per Android AudioDeviceInfo contract).
        List<UacAudioPassthrough.PcmFormat> unspecified = UacAudioPassthrough.negotiateFormats(
                new int[0], new int[0]);
        assertEquals(new UacAudioPassthrough.PcmFormat(48000, 2), unspecified.get(0));
        assertEquals(new UacAudioPassthrough.PcmFormat(48000, 1), unspecified.get(1));
        assertEquals(new UacAudioPassthrough.PcmFormat(44100, 2), unspecified.get(2));
        assertEquals(new UacAudioPassthrough.PcmFormat(44100, 1), unspecified.get(3));
    }

    @Test
    public void audioSourcesNeverIncludeBuiltInMicAndFallbackFromUnprocessedToDefault() throws Exception {
        for (int source : UacAudioPassthrough.AUDIO_SOURCES) {
            assertFalse("MIC audio source must never be used", source == MediaRecorder.AudioSource.MIC);
        }
        assertEquals(MediaRecorder.AudioSource.UNPROCESSED, UacAudioPassthrough.AUDIO_SOURCES[0]);
        assertEquals(MediaRecorder.AudioSource.DEFAULT, UacAudioPassthrough.AUDIO_SOURCES[1]);

        FakeBackend backend = new FakeBackend();
        backend.failUnprocessedInit = true;
        UacAudioPassthrough.UsbInputDevice card = usbInput(42, AudioDeviceInfo.TYPE_USB_DEVICE,
                new int[]{48000, 44100}, new int[]{2});
        backend.devices.add(card);

        UacAudioPassthrough engine = new UacAudioPassthrough(backend, null);
        try {
            engine.start();
            assertTrue(engine.isStreaming());
            assertEquals(UacAudioPassthrough.State.STREAMING, engine.getState());
            assertEquals(new UacAudioPassthrough.PcmFormat(48000, 2), engine.getActiveFormat());
            assertEquals(Arrays.asList(MediaRecorder.AudioSource.UNPROCESSED, MediaRecorder.AudioSource.DEFAULT),
                    backend.attemptedSources);
            assertNotNull(backend.lastInput);
            assertTrue("setPreferredDevice must be called before startRecording",
                    backend.lastInput.preferredSetBeforeStart);
            assertEquals(42, backend.lastInput.preferredDevice.id);
        } finally {
            engine.stop();
        }
    }

    @Test
    public void autoStartsWhenUsbDeviceAttachesAndStopsOnDetach() throws Exception {
        FakeBackend backend = new FakeBackend();
        // Start with only built-in mic (simulates video-only capture card).
        backend.devices.add(usbInput(1, AudioDeviceInfo.TYPE_BUILTIN_MIC, new int[]{48000}, new int[]{1}));

        List<UacAudioPassthrough.State> states = new CopyOnWriteArrayList<>();
        UacAudioPassthrough engine = new UacAudioPassthrough(backend, (state, fmt) -> states.add(state));
        try {
            engine.start();
            assertEquals(UacAudioPassthrough.State.WAITING_FOR_USB_AUDIO, engine.getState());
            assertFalse(engine.isStreaming());
            assertNull(backend.lastInput);
            assertTrue(backend.callbackRegistered);

            // Attach an MS2109 card (44.1 kHz mono).
            UacAudioPassthrough.UsbInputDevice ms2109 = usbInput(77, AudioDeviceInfo.TYPE_USB_DEVICE,
                    new int[]{44100}, new int[]{1});
            backend.devices.add(ms2109);
            backend.hotplugListener.onDevicesAdded(Collections.singletonList(ms2109));

            assertEquals(UacAudioPassthrough.State.STREAMING, engine.getState());
            assertTrue(engine.isStreaming());
            assertEquals(new UacAudioPassthrough.PcmFormat(44100, 1), engine.getActiveFormat());
            assertTrue(backend.audioPrioritySetLatch.await(1, TimeUnit.SECONDS));

            FakeInputStream input = backend.lastInput;
            FakeOutputStream output = backend.lastOutput;
            assertTrue(output.firstWriteLatch.await(1, TimeUnit.SECONDS));

            // Detach the capture card -> must stop and release immediately.
            backend.devices.remove(ms2109);
            backend.hotplugListener.onDevicesRemoved(Collections.singletonList(ms2109));

            assertEquals(UacAudioPassthrough.State.WAITING_FOR_USB_AUDIO, engine.getState());
            assertFalse(engine.isStreaming());
            assertTrue(input.released.get());
            assertTrue(output.released.get());
            assertTrue(input.routingListenerRemoved.get());
        } finally {
            engine.stop();
        }
        assertFalse(backend.callbackRegistered);
    }

    @Test
    public void startupRoutingGuardBlocksBuiltInMicWithoutPlayingAudioTrack() {
        FakeBackend backend = new FakeBackend();
        UacAudioPassthrough.UsbInputDevice card = usbInput(5, AudioDeviceInfo.TYPE_USB_DEVICE,
                new int[]{48000}, new int[]{2});
        backend.devices.add(card);
        // Simulate Android routing AudioRecord to built-in mic despite setPreferredDevice(card).
        backend.initialRoutedDevice = usbInput(99, AudioDeviceInfo.TYPE_BUILTIN_MIC, new int[]{48000}, new int[]{1});

        AtomicInteger blockedType = new AtomicInteger(-1);
        UacAudioPassthrough engine = new UacAudioPassthrough(backend, new UacAudioPassthrough.Listener() {
            @Override
            public void onStateChanged(UacAudioPassthrough.State state, UacAudioPassthrough.PcmFormat activeFormat) {
            }

            @Override
            public void onRoutingFallbackBlocked(int routedDeviceType) {
                blockedType.set(routedDeviceType);
            }
        });
        try {
            engine.start();
            assertFalse(engine.isStreaming());
            assertEquals(UacAudioPassthrough.State.WAITING_FOR_USB_AUDIO, engine.getState());
            assertEquals(AudioDeviceInfo.TYPE_BUILTIN_MIC, blockedType.get());
            assertNotNull(backend.lastOutput);
            assertFalse("AudioTrack.play() must never be called if startup routing fell back to built-in mic",
                    backend.lastOutput.played.get());
            assertTrue(backend.lastInput.released.get());
            assertTrue(backend.lastOutput.released.get());
        } finally {
            engine.stop();
        }
    }

    @Test
    public void midStreamRoutingChangeToBuiltInMicHaltsPlaybackImmediately() throws Exception {
        FakeBackend backend = new FakeBackend();
        UacAudioPassthrough.UsbInputDevice card = usbInput(12, AudioDeviceInfo.TYPE_USB_DEVICE,
                new int[]{48000}, new int[]{2});
        backend.devices.add(card);

        CountDownLatch blockedLatch = new CountDownLatch(1);
        AtomicInteger blockedType = new AtomicInteger(-1);
        UacAudioPassthrough engine = new UacAudioPassthrough(backend, new UacAudioPassthrough.Listener() {
            @Override
            public void onStateChanged(UacAudioPassthrough.State state, UacAudioPassthrough.PcmFormat activeFormat) {
            }

            @Override
            public void onRoutingFallbackBlocked(int routedDeviceType) {
                blockedType.set(routedDeviceType);
                blockedLatch.countDown();
            }
        });

        try {
            engine.start();
            assertTrue(engine.isStreaming());
            FakeInputStream input = backend.lastInput;
            FakeOutputStream output = backend.lastOutput;
            assertTrue(output.firstWriteLatch.await(1, TimeUnit.SECONDS));

            // Simulate unplugging capture card causing Android to reroute AudioRecord to TYPE_BUILTIN_MIC.
            UacAudioPassthrough.UsbInputDevice builtInMic = usbInput(
                    99, AudioDeviceInfo.TYPE_BUILTIN_MIC, new int[]{48000}, new int[]{1});
            input.triggerRoutingChange(builtInMic);

            assertTrue(blockedLatch.await(1, TimeUnit.SECONDS));
            assertTrue("AudioTrack must be released", output.releasedLatch.await(1, TimeUnit.SECONDS));
            assertTrue("AudioRecord must be released", input.releasedLatch.await(1, TimeUnit.SECONDS));
            assertEquals(AudioDeviceInfo.TYPE_BUILTIN_MIC, blockedType.get());
            assertFalse(engine.isStreaming());
            assertEquals(UacAudioPassthrough.State.WAITING_FOR_USB_AUDIO, engine.getState());
            assertTrue("AudioTrack must be stopped immediately", output.stopped.get());
            assertTrue("AudioTrack must be released", output.released.get());
            assertTrue("AudioRecord must be released", input.released.get());
            assertTrue("Routing listener must be removed", input.routingListenerRemoved.get());
        } finally {
            engine.stop();
        }
    }

    @Test
    public void muteSilencesOutputWithoutTearingDownUsbSessionAndUnmuteRestoresAudio() throws Exception {
        FakeBackend backend = new FakeBackend();
        UacAudioPassthrough.UsbInputDevice card = usbInput(21, AudioDeviceInfo.TYPE_USB_DEVICE,
                new int[]{48000}, new int[]{2});
        backend.devices.add(card);

        UacAudioPassthrough engine = new UacAudioPassthrough(backend, null);
        try {
            engine.start();
            assertTrue(engine.isStreaming());
            FakeInputStream input = backend.lastInput;
            FakeOutputStream output = backend.lastOutput;
            assertTrue(output.firstWriteLatch.await(1, TimeUnit.SECONDS));

            // Unmuted audio writes non-zero PCM frames.
            assertTrue("Expected non-zero PCM write while unmuted", output.nonZeroWriteLatch.await(1, TimeUnit.SECONDS));
            assertEquals(1.0f, output.lastVolume, 0.0001f);

            // Toggle mute -> immediate silence, zeroed frames, USB capture session stays alive.
            assertTrue(engine.toggleMute());
            assertTrue(engine.isMuted());
            assertEquals(0.0f, output.lastVolume, 0.0001f);
            assertTrue(output.zeroWriteLatch.await(1, TimeUnit.SECONDS));
            assertTrue("USB session must remain active while muted", engine.isStreaming());
            assertFalse("AudioRecord must not be released on mute", input.released.get());
            assertFalse("AudioTrack must not be released on mute", output.released.get());

            // Toggle unmute -> volume restored and non-zero PCM resumes.
            output.resetNonZeroAfterUnmuteLatch();
            assertFalse(engine.toggleMute());
            assertFalse(engine.isMuted());
            assertEquals(1.0f, output.lastVolume, 0.0001f);
            assertTrue("Expected live non-zero PCM after unmute", output.nonZeroAfterUnmuteLatch.await(1, TimeUnit.SECONDS));
            assertEquals(1, backend.openInputCount.get());
        } finally {
            engine.stop();
        }
    }

    @Test
    public void deniedPermissionDegradesSilentlyWithoutExceptions() {
        FakeBackend backend = new FakeBackend();
        backend.permissionGranted = false;
        backend.devices.add(usbInput(33, AudioDeviceInfo.TYPE_USB_DEVICE, new int[]{48000}, new int[]{2}));

        UacAudioPassthrough engine = new UacAudioPassthrough(backend, null);
        engine.start();
        assertEquals(UacAudioPassthrough.State.PERMISSION_DENIED, engine.getState());
        assertFalse(engine.isStreaming());
        assertNull(backend.lastInput);
        assertNull(backend.lastOutput);

        // Grant permission later and call start() again -> streams cleanly.
        backend.permissionGranted = true;
        engine.start();
        assertEquals(UacAudioPassthrough.State.STREAMING, engine.getState());
        assertTrue(engine.isStreaming());

        engine.stop();
        assertEquals(UacAudioPassthrough.State.STOPPED, engine.getState());
        assertFalse(backend.callbackRegistered);
        assertTrue(backend.lastInput.released.get());
        assertTrue(backend.lastOutput.released.get());
        // Calling stop() a second time is a safe no-op.
        engine.stop();
        assertEquals(UacAudioPassthrough.State.STOPPED, engine.getState());
    }

    @Test
    public void runtimeFormatFallbackWhenStereoOpenFailsAndSecurityExceptionDegradesSilently() {
        FakeBackend backend = new FakeBackend();
        backend.rejectStereo = true;
        backend.devices.add(usbInput(55, AudioDeviceInfo.TYPE_USB_HEADSET, new int[0], new int[0]));

        UacAudioPassthrough engine = new UacAudioPassthrough(backend, null);
        try {
            engine.start();
            assertTrue(engine.isStreaming());
            assertEquals(new UacAudioPassthrough.PcmFormat(48000, 1), engine.getActiveFormat());
        } finally {
            engine.stop();
        }

        // SecurityException from AudioRecord open degrades silently to PERMISSION_DENIED.
        FakeBackend deniedBackend = new FakeBackend();
        deniedBackend.throwSecurityOnOpen = true;
        deniedBackend.devices.add(usbInput(56, AudioDeviceInfo.TYPE_USB_DEVICE, new int[]{48000}, new int[]{2}));
        UacAudioPassthrough deniedEngine = new UacAudioPassthrough(deniedBackend, null);
        try {
            deniedEngine.start();
            assertEquals(UacAudioPassthrough.State.PERMISSION_DENIED, deniedEngine.getState());
            assertFalse(deniedEngine.isStreaming());
        } finally {
            deniedEngine.stop();
        }
    }

    @Test
    public void inLoopRoutingGuardCatchesSilentFallbackWithoutCallback() throws Exception {
        FakeBackend backend = new FakeBackend();
        UacAudioPassthrough.UsbInputDevice card = usbInput(61, AudioDeviceInfo.TYPE_USB_DEVICE,
                new int[]{48000}, new int[]{2});
        backend.devices.add(card);

        CountDownLatch blockedLatch = new CountDownLatch(1);
        AtomicInteger blockedType = new AtomicInteger(-1);
        UacAudioPassthrough engine = new UacAudioPassthrough(backend, new UacAudioPassthrough.Listener() {
            @Override
            public void onStateChanged(UacAudioPassthrough.State state, UacAudioPassthrough.PcmFormat activeFormat) {
            }

            @Override
            public void onRoutingFallbackBlocked(int routedDeviceType) {
                blockedType.set(routedDeviceType);
                blockedLatch.countDown();
            }
        });

        try {
            engine.start();
            assertTrue(engine.isStreaming());
            FakeInputStream input = backend.lastInput;
            FakeOutputStream output = backend.lastOutput;
            assertTrue(output.firstWriteLatch.await(1, TimeUnit.SECONDS));

            // Change routed device silently WITHOUT firing OnRoutingChangedListener.
            input.routed.set(usbInput(99, AudioDeviceInfo.TYPE_BUILTIN_MIC, new int[]{48000}, new int[]{1}));

            assertTrue(blockedLatch.await(1, TimeUnit.SECONDS));
            assertTrue("AudioTrack must be released", output.releasedLatch.await(1, TimeUnit.SECONDS));
            assertTrue("AudioRecord must be released", input.releasedLatch.await(1, TimeUnit.SECONDS));
            assertEquals(AudioDeviceInfo.TYPE_BUILTIN_MIC, blockedType.get());
            assertFalse(engine.isStreaming());
            assertTrue(output.released.get());
            assertTrue(input.released.get());
        } finally {
            engine.stop();
        }
    }

    private static UacAudioPassthrough.UsbInputDevice usbInput(int id, int type, int[] rates, int[] channels) {
        return new UacAudioPassthrough.UsbInputDevice(id, type, true, rates, channels, new Object());
    }

    private static final class FakeBackend implements UacAudioPassthrough.AudioBackend {
        boolean permissionGranted = true;
        boolean failUnprocessedInit = false;
        boolean rejectStereo = false;
        boolean throwSecurityOnOpen = false;
        boolean callbackRegistered = false;
        UacAudioPassthrough.UsbInputDevice initialRoutedDevice = null;
        final List<UacAudioPassthrough.UsbInputDevice> devices = new CopyOnWriteArrayList<>();
        final List<Integer> attemptedSources = new CopyOnWriteArrayList<>();
        final AtomicInteger openInputCount = new AtomicInteger(0);
        final CountDownLatch audioPrioritySetLatch = new CountDownLatch(1);
        volatile UacAudioPassthrough.DeviceHotplugListener hotplugListener;
        volatile FakeInputStream lastInput;
        volatile FakeOutputStream lastOutput;

        @Override
        public boolean hasRecordAudioPermission() {
            return permissionGranted;
        }

        @Override
        public List<UacAudioPassthrough.UsbInputDevice> getInputDevices() {
            return new ArrayList<>(devices);
        }

        @Override
        public void registerDeviceCallback(UacAudioPassthrough.DeviceHotplugListener listener) {
            this.hotplugListener = listener;
            this.callbackRegistered = true;
        }

        @Override
        public void unregisterDeviceCallback(UacAudioPassthrough.DeviceHotplugListener listener) {
            this.callbackRegistered = false;
        }

        @Override
        public int getMinInputBufferSize(UacAudioPassthrough.PcmFormat format) {
            return 2048;
        }

        @Override
        public int getMinOutputBufferSize(UacAudioPassthrough.PcmFormat format) {
            return 2048;
        }

        @Override
        public UacAudioPassthrough.InputStream openInput(int audioSource, UacAudioPassthrough.PcmFormat format, int bufferBytes) {
            attemptedSources.add(audioSource);
            if (throwSecurityOnOpen) {
                throw new SecurityException("RECORD_AUDIO denied");
            }
            if (rejectStereo && format.channelCount == 2) {
                return null;
            }
            if (failUnprocessedInit && audioSource == MediaRecorder.AudioSource.UNPROCESSED) {
                return null;
            }
            openInputCount.incrementAndGet();
            FakeInputStream stream = new FakeInputStream(initialRoutedDevice);
            lastInput = stream;
            return stream;
        }

        @Override
        public UacAudioPassthrough.OutputStream openOutput(UacAudioPassthrough.PcmFormat format, int bufferBytes) {
            FakeOutputStream stream = new FakeOutputStream();
            lastOutput = stream;
            return stream;
        }

        @Override
        public void setAudioThreadPriority() {
            audioPrioritySetLatch.countDown();
        }
    }

    private static final class FakeInputStream implements UacAudioPassthrough.InputStream {
        private final UacAudioPassthrough.UsbInputDevice overrideInitialRouted;
        final AtomicBoolean recording = new AtomicBoolean(false);
        final AtomicBoolean stopped = new AtomicBoolean(false);
        final AtomicBoolean released = new AtomicBoolean(false);
        final CountDownLatch releasedLatch = new CountDownLatch(1);
        final AtomicBoolean routingListenerRemoved = new AtomicBoolean(false);
        final AtomicReference<UacAudioPassthrough.UsbInputDevice> routed = new AtomicReference<>();
        volatile UacAudioPassthrough.UsbInputDevice preferredDevice;
        volatile boolean preferredSetBeforeStart;
        volatile UacAudioPassthrough.RoutingChangeCallback routingCallback;

        FakeInputStream(UacAudioPassthrough.UsbInputDevice overrideInitialRouted) {
            this.overrideInitialRouted = overrideInitialRouted;
        }

        @Override
        public boolean setPreferredDevice(UacAudioPassthrough.UsbInputDevice device) {
            this.preferredDevice = device;
            if (!recording.get()) {
                this.preferredSetBeforeStart = true;
            }
            return true;
        }

        @Override
        public void addRoutingChangedListener(UacAudioPassthrough.RoutingChangeCallback callback) {
            this.routingCallback = callback;
        }

        @Override
        public void removeRoutingChangedListener(UacAudioPassthrough.RoutingChangeCallback callback) {
            this.routingCallback = null;
            this.routingListenerRemoved.set(true);
        }

        @Override
        public boolean startRecording() {
            recording.set(true);
            routed.set(overrideInitialRouted != null ? overrideInitialRouted : preferredDevice);
            return true;
        }

        @Override
        public UacAudioPassthrough.UsbInputDevice getRoutedDevice() {
            return routed.get();
        }

        void triggerRoutingChange(UacAudioPassthrough.UsbInputDevice newDevice) {
            routed.set(newDevice);
            UacAudioPassthrough.RoutingChangeCallback cb = routingCallback;
            if (cb != null) {
                cb.onRoutingChanged(newDevice);
            }
        }

        @Override
        public int read(byte[] buffer, int offset, int length) {
            if (!recording.get() || stopped.get() || released.get()) {
                return -1;
            }
            // Produce deterministic non-zero PCM signal.
            Arrays.fill(buffer, offset, offset + length, (byte) 0x2A);
            try {
                Thread.sleep(2);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return -1;
            }
            return length;
        }

        @Override
        public void stop() {
            stopped.set(true);
            recording.set(false);
        }

        @Override
        public void release() {
            released.set(true);
            recording.set(false);
            releasedLatch.countDown();
        }
    }

    private static final class FakeOutputStream implements UacAudioPassthrough.OutputStream {
        final AtomicBoolean played = new AtomicBoolean(false);
        final AtomicBoolean stopped = new AtomicBoolean(false);
        final AtomicBoolean released = new AtomicBoolean(false);
        final CountDownLatch releasedLatch = new CountDownLatch(1);
        final CountDownLatch firstWriteLatch = new CountDownLatch(1);
        final CountDownLatch nonZeroWriteLatch = new CountDownLatch(1);
        final CountDownLatch zeroWriteLatch = new CountDownLatch(1);
        volatile CountDownLatch nonZeroAfterUnmuteLatch;
        volatile float lastVolume = 1.0f;

        void resetNonZeroAfterUnmuteLatch() {
            nonZeroAfterUnmuteLatch = new CountDownLatch(1);
        }

        @Override
        public void setVolume(float gain) {
            lastVolume = gain;
        }

        @Override
        public void play() {
            played.set(true);
        }

        @Override
        public int write(byte[] buffer, int offset, int length) {
            if (stopped.get() || released.get()) {
                return -1;
            }
            firstWriteLatch.countDown();
            boolean allZero = true;
            for (int i = offset; i < offset + length; i++) {
                if (buffer[i] != 0) {
                    allZero = false;
                    break;
                }
            }
            if (allZero) {
                zeroWriteLatch.countDown();
            } else {
                nonZeroWriteLatch.countDown();
                CountDownLatch after = nonZeroAfterUnmuteLatch;
                if (after != null) {
                    after.countDown();
                }
            }
            return length;
        }

        @Override
        public void pause() {
        }

        @Override
        public void flush() {
        }

        @Override
        public void stop() {
            stopped.set(true);
        }

        @Override
        public void release() {
            released.set(true);
            releasedLatch.countDown();
        }
    }
}
