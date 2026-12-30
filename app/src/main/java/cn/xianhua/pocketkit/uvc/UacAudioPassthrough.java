package cn.xianhua.pocketkit.uvc;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Process;

import java.util.Arrays;

/**
 * Pure-Java UAC USB audio passthrough ({@link AudioRecord} -> {@link AudioTrack}).
 *
 * <p>Routes audio from an attached {@link AudioDeviceInfo#TYPE_USB_DEVICE} input to the phone's
 * speaker or headphones with instant mute control and silent degradation when no USB audio input
 * or {@code RECORD_AUDIO} permission is available.
 */
public final class UacAudioPassthrough {

    private static final int SAMPLE_RATE = 48000;
    private static final int CHANNEL_IN = AudioFormat.CHANNEL_IN_STEREO;
    private static final int CHANNEL_OUT = AudioFormat.CHANNEL_OUT_STEREO;
    private static final int ENCODING = AudioFormat.ENCODING_PCM_16BIT;

    private final Context appContext;
    private volatile boolean muted = false;
    private volatile boolean running = false;
    private Thread worker;
    private AudioRecord recorder;
    private AudioTrack player;

    public UacAudioPassthrough(Context context) {
        this.appContext = context.getApplicationContext();
    }

    public boolean isMuted() {
        return muted;
    }

    public void setMuted(boolean muted) {
        this.muted = muted;
        AudioTrack track = player;
        if (track != null) {
            try {
                track.setVolume(muted ? 0f : 1f);
            } catch (IllegalStateException ignored) {
                // Track may already be releasing.
            }
        }
    }

    public boolean isRunning() {
        return running;
    }

    /** Finds an attached USB audio input device, or {@code null} if none is present. */
    public AudioDeviceInfo findUsbAudioInput() {
        AudioManager am = (AudioManager) appContext.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) {
            return null;
        }
        AudioDeviceInfo[] inputs = am.getDevices(AudioManager.GET_DEVICES_INPUTS);
        if (inputs == null) {
            return null;
        }
        for (AudioDeviceInfo info : inputs) {
            int type = info.getType();
            if (type == AudioDeviceInfo.TYPE_USB_DEVICE || type == AudioDeviceInfo.TYPE_USB_HEADSET) {
                return info;
            }
        }
        return null;
    }

    /**
     * Attempts to start USB audio passthrough.
     *
     * @return {@code true} if a USB audio input was found and passthrough started; {@code false}
     *         if degraded silently (missing permission or no USB audio device).
     */
    public synchronized boolean startIfAvailable() {
        if (running) {
            return true;
        }
        if (appContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return false;
        }
        AudioDeviceInfo usbInput = findUsbAudioInput();
        if (usbInput == null) {
            return false;
        }

        int minIn = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_IN, ENCODING);
        int minOut = AudioTrack.getMinBufferSize(SAMPLE_RATE, CHANNEL_OUT, ENCODING);
        if (minIn <= 0 || minOut <= 0) {
            return false;
        }
        int bufferBytes = Math.max(minIn, minOut) * 2;

        AudioRecord rec = null;
        AudioTrack trk = null;
        try {
            rec = new AudioRecord.Builder()
                    .setAudioSource(MediaRecorder.AudioSource.UNPROCESSED)
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(ENCODING)
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(CHANNEL_IN)
                            .build())
                    .setBufferSizeInBytes(bufferBytes)
                    .build();
            if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
                rec.release();
                return false;
            }
            rec.setPreferredDevice(usbInput);

            AudioTrack.Builder trackBuilder = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                            .build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(ENCODING)
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(CHANNEL_OUT)
                            .build())
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setBufferSizeInBytes(bufferBytes);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                trackBuilder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY);
            }
            trk = trackBuilder.build();
            if (trk.getState() != AudioTrack.STATE_INITIALIZED) {
                rec.release();
                trk.release();
                return false;
            }
            trk.setVolume(muted ? 0f : 1f);

            recorder = rec;
            player = trk;
            running = true;

            final AudioRecord activeRec = rec;
            final AudioTrack activeTrk = trk;
            worker = new Thread(() -> pumpLoop(activeRec, activeTrk, Math.max(1024, minIn)), "uac-audio-passthrough");
            worker.start();
            return true;
        } catch (SecurityException | IllegalArgumentException | IllegalStateException ex) {
            if (rec != null) {
                try { rec.release(); } catch (Exception ignored) { }
            }
            if (trk != null) {
                try { trk.release(); } catch (Exception ignored) { }
            }
            return false;
        }
    }

    private void pumpLoop(AudioRecord rec, AudioTrack trk, int chunkBytes) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
        byte[] pcm = new byte[chunkBytes];
        try {
            rec.startRecording();
            trk.play();
            while (running) {
                int read = rec.read(pcm, 0, pcm.length);
                if (read <= 0) {
                    if (read < 0) {
                        break;
                    }
                    continue;
                }
                if (muted) {
                    Arrays.fill(pcm, 0, read, (byte) 0);
                }
                trk.write(pcm, 0, read);
            }
        } catch (Exception ignored) {
            // Device unplugged or stopped; exit cleanly.
        } finally {
            running = false;
            try { rec.stop(); } catch (Exception ignored) { }
            try { trk.stop(); } catch (Exception ignored) { }
        }
    }

    /** Stops and releases all audio resources safely. */
    public synchronized void stop() {
        running = false;
        Thread t = worker;
        worker = null;
        if (t != null) {
            t.interrupt();
            try {
                t.join(250);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        AudioRecord rec = recorder;
        recorder = null;
        if (rec != null) {
            try { rec.release(); } catch (Exception ignored) { }
        }
        AudioTrack trk = player;
        player = null;
        if (trk != null) {
            try { trk.release(); } catch (Exception ignored) { }
        }
    }
}
