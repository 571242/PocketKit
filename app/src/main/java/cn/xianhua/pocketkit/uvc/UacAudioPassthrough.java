package cn.xianhua.pocketkit.uvc;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioRouting;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Pure-Java UAC (USB Audio Class) passthrough engine for HDMI-to-USB capture cards
 * (such as MS2109 and MS2130) with strict USB input routing guards.
 *
 * <p>Key guarantees:
 * <ul>
 *   <li>Accepts only {@link AudioDeviceInfo#TYPE_USB_DEVICE} and
 *       {@link AudioDeviceInfo#TYPE_USB_HEADSET} input sources.</li>
 *   <li>Negotiates 48 kHz 16-bit PCM stereo first, with clean fallbacks to mono
 *       and 44.1 kHz for MS2109 cards.</li>
 *   <li>Opens {@link AudioRecord} with {@link MediaRecorder.AudioSource#UNPROCESSED},
 *       falling back only to {@link MediaRecorder.AudioSource#DEFAULT} (never {@code MIC}).</li>
 *   <li>Verifies {@link AudioRecord#getRoutedDevice()} after startup and monitors
 *       {@link AudioRouting.OnRoutingChangedListener}, halting playback immediately if
 *       routing falls back to {@link AudioDeviceInfo#TYPE_BUILTIN_MIC} or any non-USB device.</li>
 *   <li>Supports instant one-tap mute without tearing down the USB capture session.</li>
 *   <li>Degrades silently when {@code RECORD_AUDIO} is denied or no USB audio device is present,
 *       and releases all resources cleanly on {@link #stop()}.</li>
 * </ul>
 */
public final class UacAudioPassthrough {

    /**
     * Audio sources attempted in priority order.
     * {@link MediaRecorder.AudioSource#MIC} is intentionally excluded to avoid built-in mic capture.
     */
    public static final int[] AUDIO_SOURCES = {
            MediaRecorder.AudioSource.UNPROCESSED,
            MediaRecorder.AudioSource.DEFAULT
    };

    private static final int[] PREFERRED_SAMPLE_RATES = {48000, 44100};
    private static final int[] FALLBACK_EXTRA_RATES = {96000, 32000, 16000};
    private static final int[] PREFERRED_CHANNEL_COUNTS = {2, 1};
    private static final long WORKER_JOIN_TIMEOUT_MS = 1000L;

    public enum State {
        STOPPED,
        PERMISSION_DENIED,
        WAITING_FOR_USB_AUDIO,
        STREAMING
    }

    public interface Listener {
        void onStateChanged(State state, PcmFormat activeFormat);

        default void onRoutingFallbackBlocked(int routedDeviceType) {
        }
    }

    /** Negotiated 16-bit PCM stream format. */
    public static final class PcmFormat {
        public final int sampleRate;
        public final int channelCount;
        public final int encoding;

        public PcmFormat(int sampleRate, int channelCount) {
            if (sampleRate <= 0) {
                throw new IllegalArgumentException("sampleRate must be positive: " + sampleRate);
            }
            if (channelCount != 1 && channelCount != 2) {
                throw new IllegalArgumentException("channelCount must be 1 or 2: " + channelCount);
            }
            this.sampleRate = sampleRate;
            this.channelCount = channelCount;
            this.encoding = AudioFormat.ENCODING_PCM_16BIT;
        }

        public int channelInMask() {
            return channelCount == 2 ? AudioFormat.CHANNEL_IN_STEREO : AudioFormat.CHANNEL_IN_MONO;
        }

        public int channelOutMask() {
            return channelCount == 2 ? AudioFormat.CHANNEL_OUT_STEREO : AudioFormat.CHANNEL_OUT_MONO;
        }

        public int frameSizeBytes() {
            return channelCount * 2;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof PcmFormat)) return false;
            PcmFormat that = (PcmFormat) o;
            return sampleRate == that.sampleRate
                    && channelCount == that.channelCount
                    && encoding == that.encoding;
        }

        @Override
        public int hashCode() {
            return Objects.hash(sampleRate, channelCount, encoding);
        }

        @Override
        public String toString() {
            return sampleRate + "Hz/" + (channelCount == 2 ? "stereo" : "mono") + "/PCM16";
        }
    }

    /** Lightweight descriptor of an Android audio input device, testable without Android runtime. */
    static final class UsbInputDevice {
        final int id;
        final int type;
        final boolean source;
        final int[] sampleRates;
        final int[] channelCounts;
        final Object platformDevice;

        UsbInputDevice(int id, int type, boolean source, int[] sampleRates, int[] channelCounts, Object platformDevice) {
            this.id = id;
            this.type = type;
            this.source = source;
            this.sampleRates = sampleRates == null ? new int[0] : sampleRates.clone();
            this.channelCounts = channelCounts == null ? new int[0] : channelCounts.clone();
            this.platformDevice = platformDevice;
        }
    }

    interface DeviceHotplugListener {
        void onDevicesAdded(List<UsbInputDevice> added);

        void onDevicesRemoved(List<UsbInputDevice> removed);
    }

    interface RoutingChangeCallback {
        void onRoutingChanged(UsbInputDevice routedDevice);
    }

    interface InputStream {
        boolean setPreferredDevice(UsbInputDevice device);

        void addRoutingChangedListener(RoutingChangeCallback callback);

        void removeRoutingChangedListener(RoutingChangeCallback callback);

        boolean startRecording();

        UsbInputDevice getRoutedDevice();

        int read(byte[] buffer, int offset, int length);

        void stop();

        void release();
    }

    interface OutputStream {
        void setVolume(float gain);

        void play();

        int write(byte[] buffer, int offset, int length);

        void pause();

        void flush();

        void stop();

        void release();
    }

    interface AudioBackend {
        boolean hasRecordAudioPermission();

        List<UsbInputDevice> getInputDevices();

        void registerDeviceCallback(DeviceHotplugListener listener);

        void unregisterDeviceCallback(DeviceHotplugListener listener);

        int getMinInputBufferSize(PcmFormat format);

        int getMinOutputBufferSize(PcmFormat format);

        InputStream openInput(int audioSource, PcmFormat format, int bufferBytes);

        OutputStream openOutput(PcmFormat format, int bufferBytes);

        void setAudioThreadPriority();
    }

    private final AudioBackend backend;
    private final Object lock = new Object();
    private final AtomicBoolean muted = new AtomicBoolean(false);

    private Listener listener;
    private boolean started;
    private boolean deviceCallbackRegistered;
    private State state = State.STOPPED;
    private Session activeSession;

    private final DeviceHotplugListener hotplugListener = new DeviceHotplugListener() {
        @Override
        public void onDevicesAdded(List<UsbInputDevice> added) {
            handleDevicesAdded(added);
        }

        @Override
        public void onDevicesRemoved(List<UsbInputDevice> removed) {
            handleDevicesRemoved(removed);
        }
    };

    public UacAudioPassthrough(Context context) {
        this(context, null);
    }

    public UacAudioPassthrough(Context context, Listener listener) {
        this(new AndroidAudioBackend(Objects.requireNonNull(context, "context").getApplicationContext()), listener);
    }

    UacAudioPassthrough(AudioBackend backend, Listener listener) {
        this.backend = Objects.requireNonNull(backend, "backend");
        this.listener = listener;
    }

    /** Returns true only for USB audio input device types allowed for capture card passthrough. */
    public static boolean isAllowedUsbInputType(int deviceType) {
        return deviceType == AudioDeviceInfo.TYPE_USB_DEVICE
                || deviceType == AudioDeviceInfo.TYPE_USB_HEADSET;
    }

    static boolean isAllowedUsbInput(UsbInputDevice device) {
        return device != null && device.source && isAllowedUsbInputType(device.type);
    }

    /**
     * Negotiates candidate 16-bit PCM formats in priority order from {@link AudioDeviceInfo} capabilities.
     *
     * <p>Prefers 48 kHz stereo, then 48 kHz mono, 44.1 kHz stereo, and 44.1 kHz mono.
     * Empty or null capability arrays are treated as unspecified per Android's
     * {@link AudioDeviceInfo#getSampleRates()} and {@link AudioDeviceInfo#getChannelCounts()} contract.
     */
    public static List<PcmFormat> negotiateFormats(int[] supportedSampleRates, int[] supportedChannelCounts) {
        List<Integer> rates = selectSampleRates(supportedSampleRates);
        List<Integer> channels = selectChannelCounts(supportedChannelCounts);

        List<PcmFormat> formats = new ArrayList<>(rates.size() * channels.size());
        for (int rate : rates) {
            for (int ch : channels) {
                formats.add(new PcmFormat(rate, ch));
            }
        }
        return Collections.unmodifiableList(formats);
    }

    private static List<Integer> selectSampleRates(int[] supported) {
        List<Integer> result = new ArrayList<>();
        if (supported == null || supported.length == 0) {
            for (int rate : PREFERRED_SAMPLE_RATES) {
                result.add(rate);
            }
            return result;
        }
        for (int rate : PREFERRED_SAMPLE_RATES) {
            if (containsInt(supported, rate)) {
                result.add(rate);
            }
        }
        for (int rate : FALLBACK_EXTRA_RATES) {
            if (containsInt(supported, rate) && !result.contains(rate)) {
                result.add(rate);
            }
        }
        if (result.isEmpty()) {
            for (int rate : supported) {
                if (rate > 0 && !result.contains(rate)) {
                    result.add(rate);
                }
            }
        }
        if (result.isEmpty()) {
            for (int rate : PREFERRED_SAMPLE_RATES) {
                result.add(rate);
            }
        }
        return result;
    }

    private static List<Integer> selectChannelCounts(int[] supported) {
        List<Integer> result = new ArrayList<>();
        if (supported == null || supported.length == 0) {
            for (int ch : PREFERRED_CHANNEL_COUNTS) {
                result.add(ch);
            }
            return result;
        }
        for (int ch : PREFERRED_CHANNEL_COUNTS) {
            if (containsInt(supported, ch)) {
                result.add(ch);
            }
        }
        if (result.isEmpty()) {
            for (int ch : PREFERRED_CHANNEL_COUNTS) {
                result.add(ch);
            }
        }
        return result;
    }

    private static boolean containsInt(int[] array, int target) {
        for (int value : array) {
            if (value == target) {
                return true;
            }
        }
        return false;
    }

    static UsbInputDevice pickPreferredUsbInput(List<UsbInputDevice> devices) {
        if (devices == null || devices.isEmpty()) {
            return null;
        }
        UsbInputDevice headsetFallback = null;
        for (UsbInputDevice device : devices) {
            if (!isAllowedUsbInput(device)) {
                continue;
            }
            if (device.type == AudioDeviceInfo.TYPE_USB_DEVICE) {
                return device;
            }
            if (headsetFallback == null && device.type == AudioDeviceInfo.TYPE_USB_HEADSET) {
                headsetFallback = device;
            }
        }
        return headsetFallback;
    }

    static int alignToFrame(int bytes, int frameSize) {
        int safeFrame = Math.max(2, frameSize);
        int safeBytes = Math.max(safeFrame, bytes);
        int remainder = safeBytes % safeFrame;
        return remainder == 0 ? safeBytes : safeBytes + (safeFrame - remainder);
    }

    public void setListener(Listener listener) {
        synchronized (lock) {
            this.listener = listener;
        }
    }

    public State getState() {
        synchronized (lock) {
            return state;
        }
    }

    public boolean isStreaming() {
        synchronized (lock) {
            return state == State.STREAMING && activeSession != null && activeSession.active.get();
        }
    }

    public PcmFormat getActiveFormat() {
        synchronized (lock) {
            return activeSession != null ? activeSession.format : null;
        }
    }

    public boolean isMuted() {
        return muted.get();
    }

    /**
     * Instantly mutes or unmutes output without tearing down the USB capture session.
     */
    public void setMuted(boolean mute) {
        muted.set(mute);
        Session session;
        synchronized (lock) {
            session = activeSession;
        }
        if (session != null && session.active.get()) {
            session.applyMute(mute);
        }
    }

    /** Toggles mute state and returns the new muted state. */
    public boolean toggleMute() {
        boolean next = !muted.get();
        setMuted(next);
        return next;
    }

    /**
     * Starts monitoring USB audio devices and begins passthrough immediately if a UAC input
     * is attached and {@code RECORD_AUDIO} is granted. Safe to call repeatedly.
     */
    public void start() {
        boolean shouldProbe = false;
        StateTransition transition = null;
        synchronized (lock) {
            started = true;
            if (!backend.hasRecordAudioPermission()) {
                transition = setStateLocked(State.PERMISSION_DENIED, null);
            } else {
                if (!deviceCallbackRegistered) {
                    try {
                        backend.registerDeviceCallback(hotplugListener);
                        deviceCallbackRegistered = true;
                    } catch (RuntimeException ignored) {
                        // Degrade silently if AudioManager is unavailable.
                    }
                }
                if (activeSession == null || !activeSession.active.get()) {
                    shouldProbe = true;
                }
            }
        }
        if (transition != null) {
            transition.dispatch();
        }
        if (shouldProbe) {
            probeAndStartIfAvailable();
        }
    }

    /**
     * Stops streaming, unregisters {@link AudioDeviceCallback}, and releases {@link AudioRecord},
     * {@link AudioTrack}, and the audio worker thread. Safe to call repeatedly.
     */
    public void stop() {
        Session sessionToStop;
        boolean unregisterCallback;
        StateTransition transition;
        synchronized (lock) {
            started = false;
            sessionToStop = activeSession;
            activeSession = null;
            unregisterCallback = deviceCallbackRegistered;
            deviceCallbackRegistered = false;
            transition = setStateLocked(State.STOPPED, null);
        }
        if (unregisterCallback) {
            try {
                backend.unregisterDeviceCallback(hotplugListener);
            } catch (RuntimeException ignored) {
            }
        }
        if (sessionToStop != null) {
            sessionToStop.stopAndJoin();
        }
        if (transition != null) {
            transition.dispatch();
        }
    }

    private void handleDevicesAdded(List<UsbInputDevice> added) {
        boolean shouldProbe;
        synchronized (lock) {
            shouldProbe = started && (activeSession == null || !activeSession.active.get());
        }
        if (!shouldProbe) {
            return;
        }
        if (pickPreferredUsbInput(added) != null) {
            probeAndStartIfAvailable();
        }
    }

    private void handleDevicesRemoved(List<UsbInputDevice> removed) {
        if (removed == null || removed.isEmpty()) {
            return;
        }
        Session sessionToStop = null;
        StateTransition transition = null;
        boolean stillStarted;
        synchronized (lock) {
            stillStarted = started;
            if (activeSession != null) {
                int activeId = activeSession.usbDevice.id;
                for (UsbInputDevice dev : removed) {
                    if (dev != null && dev.id == activeId) {
                        sessionToStop = activeSession;
                        activeSession = null;
                        transition = setStateLocked(started ? State.WAITING_FOR_USB_AUDIO : State.STOPPED, null);
                        break;
                    }
                }
            }
        }
        if (sessionToStop != null) {
            sessionToStop.stopAndJoin();
        }
        if (transition != null) {
            transition.dispatch();
        }
        if (sessionToStop != null && stillStarted) {
            // If another valid USB audio input remains attached, pick it up automatically.
            probeAndStartIfAvailable();
        }
    }

    private void probeAndStartIfAvailable() {
        synchronized (lock) {
            if (!started) {
                return;
            }
        }
        if (!backend.hasRecordAudioPermission()) {
            StateTransition transition;
            synchronized (lock) {
                if (!started) return;
                transition = setStateLocked(State.PERMISSION_DENIED, null);
            }
            if (transition != null) {
                transition.dispatch();
            }
            return;
        }

        List<UsbInputDevice> inputs;
        try {
            inputs = backend.getInputDevices();
        } catch (RuntimeException ignored) {
            inputs = Collections.emptyList();
        }

        UsbInputDevice usbInput = pickPreferredUsbInput(inputs);
        if (usbInput == null) {
            StateTransition transition;
            synchronized (lock) {
                if (!started || activeSession != null) return;
                transition = setStateLocked(State.WAITING_FOR_USB_AUDIO, null);
            }
            if (transition != null) {
                transition.dispatch();
            }
            return;
        }

        startSessionForDevice(usbInput);
    }

    private void startSessionForDevice(UsbInputDevice usbInput) {
        synchronized (lock) {
            if (!started) return;
            if (activeSession != null && activeSession.active.get()) {
                return;
            }
        }

        List<PcmFormat> candidates = negotiateFormats(usbInput.sampleRates, usbInput.channelCounts);
        boolean permissionDenied = false;
        int blockedDeviceType = -1;

        for (PcmFormat format : candidates) {
            int minIn = backend.getMinInputBufferSize(format);
            int minOut = backend.getMinOutputBufferSize(format);
            if (minIn <= 0 || minOut <= 0) {
                continue;
            }
            int frameSize = format.frameSizeBytes();
            int inBufferBytes = alignToFrame(Math.max(minIn * 2, frameSize * (format.sampleRate / 25)), frameSize);
            int outBufferBytes = alignToFrame(Math.max(minOut, frameSize * (format.sampleRate / 50)), frameSize);
            int chunkBytes = alignToFrame(
                    Math.max(frameSize * 64, Math.min(inBufferBytes / 2, frameSize * (format.sampleRate / 100))),
                    frameSize);

            for (int audioSource : AUDIO_SOURCES) {
                InputStream input = null;
                OutputStream output = null;
                Session session = null;
                try {
                    input = backend.openInput(audioSource, format, inBufferBytes);
                    if (input == null) {
                        continue;
                    }
                    if (!input.setPreferredDevice(usbInput)) {
                        safeReleaseInput(input);
                        continue;
                    }

                    output = backend.openOutput(format, outBufferBytes);
                    if (output == null) {
                        safeReleaseInput(input);
                        continue;
                    }

                    session = new Session(usbInput, format, input, output, chunkBytes);
                    // Register routing listener BEFORE startRecording so no early fallback is missed.
                    input.addRoutingChangedListener(session.routingCallback);

                    if (!input.startRecording()) {
                        session.releaseUnstarted();
                        continue;
                    }

                    // Strict routing guard: verify routed device BEFORE starting AudioTrack playback.
                    UsbInputDevice routed = input.getRoutedDevice();
                    if (!isAllowedUsbInput(routed)) {
                        blockedDeviceType = routed != null ? routed.type : AudioDeviceInfo.TYPE_UNKNOWN;
                        session.routingTripped.set(true);
                        session.releaseUnstarted();
                        break;
                    }

                    // Commit session under lock before launching worker thread.
                    StateTransition transition;
                    synchronized (lock) {
                        if (!started || activeSession != null) {
                            session.releaseUnstarted();
                            return;
                        }
                        activeSession = session;
                        transition = setStateLocked(State.STREAMING, format);
                    }

                    output.setVolume(muted.get() ? 0f : 1f);
                    output.play();
                    session.startWorker();

                    if (transition != null) {
                        transition.dispatch();
                    }
                    return;
                } catch (SecurityException denied) {
                    permissionDenied = true;
                    if (session != null) {
                        session.releaseUnstarted();
                    } else {
                        safeReleaseInput(input);
                        safeReleaseOutput(output);
                    }
                    break;
                } catch (RuntimeException ignored) {
                    if (session != null) {
                        session.releaseUnstarted();
                    } else {
                        safeReleaseInput(input);
                        safeReleaseOutput(output);
                    }
                }
            }

            if (permissionDenied || blockedDeviceType >= 0) {
                break;
            }
        }

        StateTransition transition;
        Listener currentListener;
        synchronized (lock) {
            currentListener = listener;
            if (!started) {
                return;
            }
            if (activeSession != null) {
                return;
            }
            transition = setStateLocked(
                    permissionDenied ? State.PERMISSION_DENIED : State.WAITING_FOR_USB_AUDIO,
                    null);
        }
        if (blockedDeviceType >= 0 && currentListener != null) {
            currentListener.onRoutingFallbackBlocked(blockedDeviceType);
        }
        if (transition != null) {
            transition.dispatch();
        }
    }

    private void onRoutingFallbackDetected(Session session, int routedDeviceType) {
        if (!session.routingTripped.compareAndSet(false, true)) {
            return;
        }
        // Immediately silence and halt AudioTrack/AudioRecord with zero lock wait.
        session.haltStreamsImmediately();

        StateTransition transition = null;
        Listener currentListener;
        boolean detachMatched = false;
        synchronized (lock) {
            currentListener = listener;
            if (activeSession == session) {
                activeSession = null;
                detachMatched = true;
                transition = setStateLocked(started ? State.WAITING_FOR_USB_AUDIO : State.STOPPED, null);
            }
        }
        if (detachMatched) {
            session.stopAndJoin();
        }
        if (currentListener != null) {
            currentListener.onRoutingFallbackBlocked(routedDeviceType);
        }
        if (transition != null) {
            transition.dispatch();
        }
    }

    private void onWorkerTerminated(Session session) {
        StateTransition transition = null;
        synchronized (lock) {
            if (activeSession == session) {
                activeSession = null;
                transition = setStateLocked(started ? State.WAITING_FOR_USB_AUDIO : State.STOPPED, null);
            }
        }
        if (transition != null) {
            transition.dispatch();
        }
    }

    private StateTransition setStateLocked(State nextState, PcmFormat nextFormat) {
        if (state == nextState && Objects.equals(activeSession != null ? activeSession.format : null, nextFormat)) {
            return null;
        }
        state = nextState;
        return listener != null ? new StateTransition(listener, nextState, nextFormat) : null;
    }

    private static void safeReleaseInput(InputStream input) {
        if (input == null) return;
        try { input.stop(); } catch (RuntimeException ignored) {}
        try { input.release(); } catch (RuntimeException ignored) {}
    }

    private static void safeReleaseOutput(OutputStream output) {
        if (output == null) return;
        try { output.stop(); } catch (RuntimeException ignored) {}
        try { output.release(); } catch (RuntimeException ignored) {}
    }

    private static final class StateTransition {
        final Listener listener;
        final State state;
        final PcmFormat format;

        StateTransition(Listener listener, State state, PcmFormat format) {
            this.listener = listener;
            this.state = state;
            this.format = format;
        }

        void dispatch() {
            listener.onStateChanged(state, format);
        }
    }

    private final class Session {
        final UsbInputDevice usbDevice;
        final PcmFormat format;
        final InputStream input;
        final OutputStream output;
        final int chunkBytes;
        final AtomicBoolean active = new AtomicBoolean(true);
        final AtomicBoolean routingTripped = new AtomicBoolean(false);
        final AtomicBoolean streamsHalted = new AtomicBoolean(false);
        final AtomicBoolean released = new AtomicBoolean(false);
        volatile Thread workerThread;

        final RoutingChangeCallback routingCallback = routed -> {
            if (!active.get()) {
                return;
            }
            if (!isAllowedUsbInput(routed)) {
                int type = routed != null ? routed.type : AudioDeviceInfo.TYPE_UNKNOWN;
                onRoutingFallbackDetected(this, type);
            }
        };

        Session(UsbInputDevice usbDevice, PcmFormat format, InputStream input, OutputStream output, int chunkBytes) {
            this.usbDevice = usbDevice;
            this.format = format;
            this.input = input;
            this.output = output;
            this.chunkBytes = chunkBytes;
        }

        void applyMute(boolean mute) {
            if (streamsHalted.get() || released.get()) {
                return;
            }
            try {
                output.setVolume(mute ? 0f : 1f);
            } catch (RuntimeException ignored) {
            }
        }

        void startWorker() {
            Thread thread = new Thread(this::runLoop, "UacAudioPassthrough");
            this.workerThread = thread;
            thread.start();
        }

        void haltStreamsImmediately() {
            active.set(false);
            if (!streamsHalted.compareAndSet(false, true)) {
                return;
            }
            try { output.setVolume(0f); } catch (RuntimeException ignored) {}
            try { output.pause(); } catch (RuntimeException ignored) {}
            try { output.flush(); } catch (RuntimeException ignored) {}
            try { output.stop(); } catch (RuntimeException ignored) {}
            try { input.stop(); } catch (RuntimeException ignored) {}
        }

        void releaseUnstarted() {
            haltStreamsImmediately();
            releaseOnce();
        }

        void stopAndJoin() {
            haltStreamsImmediately();
            Thread thread = workerThread;
            if (thread != null && thread != Thread.currentThread()) {
                thread.interrupt();
                try {
                    thread.join(WORKER_JOIN_TIMEOUT_MS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
            if (thread == null || !thread.isAlive()) {
                releaseOnce();
            }
        }

        void releaseOnce() {
            if (!released.compareAndSet(false, true)) {
                return;
            }
            try { input.removeRoutingChangedListener(routingCallback); } catch (RuntimeException ignored) {}
            try { output.stop(); } catch (RuntimeException ignored) {}
            try { output.release(); } catch (RuntimeException ignored) {}
            try { input.stop(); } catch (RuntimeException ignored) {}
            try { input.release(); } catch (RuntimeException ignored) {}
        }

        private void runLoop() {
            try {
                backend.setAudioThreadPriority();
                byte[] buffer = new byte[chunkBytes];
                while (active.get() && !routingTripped.get() && !Thread.currentThread().isInterrupted()) {
                    int bytesRead = input.read(buffer, 0, buffer.length);
                    if (bytesRead < 0) {
                        break;
                    }
                    if (bytesRead == 0) {
                        continue;
                    }
                    if (!active.get() || routingTripped.get()) {
                        break;
                    }
                    // Defense-in-depth routing check before writing PCM to AudioTrack.
                    UsbInputDevice routed = input.getRoutedDevice();
                    if (!isAllowedUsbInput(routed)) {
                        int type = routed != null ? routed.type : AudioDeviceInfo.TYPE_UNKNOWN;
                        onRoutingFallbackDetected(this, type);
                        break;
                    }
                    if (muted.get()) {
                        Arrays.fill(buffer, 0, bytesRead, (byte) 0);
                    }
                    int written = output.write(buffer, 0, bytesRead);
                    if (written < 0) {
                        break;
                    }
                }
            } catch (RuntimeException ignored) {
                // Device disconnect or AudioRecord/AudioTrack shutdown can throw RuntimeException.
            } finally {
                haltStreamsImmediately();
                releaseOnce();
                onWorkerTerminated(this);
            }
        }
    }

    /** Production Android API 26+ backend backed by AudioManager, AudioRecord, and AudioTrack. */
    private static final class AndroidAudioBackend implements AudioBackend {
        private final Context appContext;
        private final AudioManager audioManager;
        private final Handler mainHandler;
        private AudioDeviceCallback activeDeviceCallback;

        AndroidAudioBackend(Context appContext) {
            this.appContext = appContext;
            this.audioManager = appContext.getSystemService(AudioManager.class);
            this.mainHandler = new Handler(Looper.getMainLooper());
        }

        @Override
        public boolean hasRecordAudioPermission() {
            return appContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                    == PackageManager.PERMISSION_GRANTED;
        }

        @Override
        public List<UsbInputDevice> getInputDevices() {
            if (audioManager == null) {
                return Collections.emptyList();
            }
            AudioDeviceInfo[] devices = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS);
            return wrapDevices(devices);
        }

        @Override
        public synchronized void registerDeviceCallback(DeviceHotplugListener listener) {
            if (audioManager == null || activeDeviceCallback != null) {
                return;
            }
            AudioDeviceCallback callback = new AudioDeviceCallback() {
                @Override
                public void onAudioDevicesAdded(AudioDeviceInfo[] addedDevices) {
                    listener.onDevicesAdded(wrapDevices(addedDevices));
                }

                @Override
                public void onAudioDevicesRemoved(AudioDeviceInfo[] removedDevices) {
                    listener.onDevicesRemoved(wrapDevices(removedDevices));
                }
            };
            activeDeviceCallback = callback;
            audioManager.registerAudioDeviceCallback(callback, mainHandler);
        }

        @Override
        public synchronized void unregisterDeviceCallback(DeviceHotplugListener listener) {
            if (audioManager == null || activeDeviceCallback == null) {
                return;
            }
            audioManager.unregisterAudioDeviceCallback(activeDeviceCallback);
            activeDeviceCallback = null;
        }

        @Override
        public int getMinInputBufferSize(PcmFormat format) {
            return AudioRecord.getMinBufferSize(format.sampleRate, format.channelInMask(), format.encoding);
        }

        @Override
        public int getMinOutputBufferSize(PcmFormat format) {
            return AudioTrack.getMinBufferSize(format.sampleRate, format.channelOutMask(), format.encoding);
        }

        @SuppressLint("MissingPermission")
        @Override
        public InputStream openInput(int audioSource, PcmFormat format, int bufferBytes) {
            AudioRecord record = new AudioRecord.Builder()
                    .setAudioSource(audioSource)
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(format.encoding)
                            .setSampleRate(format.sampleRate)
                            .setChannelMask(format.channelInMask())
                            .build())
                    .setBufferSizeInBytes(bufferBytes)
                    .build();
            if (record.getState() != AudioRecord.STATE_INITIALIZED) {
                record.release();
                return null;
            }
            return new AndroidInputStream(record, mainHandler);
        }

        @Override
        public OutputStream openOutput(PcmFormat format, int bufferBytes) {
            AudioTrack track = buildAudioTrack(format, bufferBytes, AudioTrack.PERFORMANCE_MODE_LOW_LATENCY);
            if (track == null) {
                track = buildAudioTrack(format, bufferBytes, AudioTrack.PERFORMANCE_MODE_NONE);
            }
            if (track == null) {
                return null;
            }
            return new AndroidOutputStream(track);
        }

        private static AudioTrack buildAudioTrack(PcmFormat format, int bufferBytes, int performanceMode) {
            try {
                AudioTrack track = new AudioTrack.Builder()
                        .setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                                .build())
                        .setAudioFormat(new AudioFormat.Builder()
                                .setEncoding(format.encoding)
                                .setSampleRate(format.sampleRate)
                                .setChannelMask(format.channelOutMask())
                                .build())
                        .setBufferSizeInBytes(bufferBytes)
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .setPerformanceMode(performanceMode)
                        .build();
                if (track.getState() != AudioTrack.STATE_INITIALIZED) {
                    track.release();
                    return null;
                }
                return track;
            } catch (RuntimeException ignored) {
                return null;
            }
        }

        @Override
        public void setAudioThreadPriority() {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
        }

        private static List<UsbInputDevice> wrapDevices(AudioDeviceInfo[] devices) {
            if (devices == null || devices.length == 0) {
                return Collections.emptyList();
            }
            List<UsbInputDevice> wrapped = new ArrayList<>(devices.length);
            for (AudioDeviceInfo info : devices) {
                if (info != null) {
                    wrapped.add(wrapDevice(info));
                }
            }
            return wrapped;
        }

        private static UsbInputDevice wrapDevice(AudioDeviceInfo info) {
            if (info == null) {
                return null;
            }
            return new UsbInputDevice(
                    info.getId(),
                    info.getType(),
                    info.isSource(),
                    info.getSampleRates(),
                    info.getChannelCounts(),
                    info);
        }

        private static final class AndroidInputStream implements InputStream {
            private final AudioRecord record;
            private final Handler handler;
            private AudioRouting.OnRoutingChangedListener platformListener;

            AndroidInputStream(AudioRecord record, Handler handler) {
                this.record = record;
                this.handler = handler;
            }

            @Override
            public boolean setPreferredDevice(UsbInputDevice device) {
                if (device == null || !(device.platformDevice instanceof AudioDeviceInfo)) {
                    return false;
                }
                return record.setPreferredDevice((AudioDeviceInfo) device.platformDevice);
            }

            @Override
            public synchronized void addRoutingChangedListener(RoutingChangeCallback callback) {
                if (platformListener != null) {
                    return;
                }
                platformListener = router -> callback.onRoutingChanged(wrapDevice(router.getRoutedDevice()));
                record.addOnRoutingChangedListener(platformListener, handler);
            }

            @Override
            public synchronized void removeRoutingChangedListener(RoutingChangeCallback callback) {
                if (platformListener == null) {
                    return;
                }
                record.removeOnRoutingChangedListener(platformListener);
                platformListener = null;
            }

            @Override
            public boolean startRecording() {
                record.startRecording();
                return record.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING;
            }

            @Override
            public UsbInputDevice getRoutedDevice() {
                return wrapDevice(record.getRoutedDevice());
            }

            @Override
            public int read(byte[] buffer, int offset, int length) {
                return record.read(buffer, offset, length, AudioRecord.READ_BLOCKING);
            }

            @Override
            public void stop() {
                if (record.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
                    record.stop();
                }
            }

            @Override
            public void release() {
                record.release();
            }
        }

        private static final class AndroidOutputStream implements OutputStream {
            private final AudioTrack track;

            AndroidOutputStream(AudioTrack track) {
                this.track = track;
            }

            @Override
            public void setVolume(float gain) {
                track.setVolume(gain);
            }

            @Override
            public void play() {
                track.play();
            }

            @Override
            public int write(byte[] buffer, int offset, int length) {
                return track.write(buffer, offset, length, AudioTrack.WRITE_BLOCKING);
            }

            @Override
            public void pause() {
                if (track.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) {
                    track.pause();
                }
            }

            @Override
            public void flush() {
                track.flush();
            }

            @Override
            public void stop() {
                if (track.getPlayState() != AudioTrack.PLAYSTATE_STOPPED) {
                    track.stop();
                }
            }

            @Override
            public void release() {
                track.release();
            }
        }
    }
}
