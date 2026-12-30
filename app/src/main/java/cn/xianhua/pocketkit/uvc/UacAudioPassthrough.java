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
import android.os.Process;

import java.util.Arrays;

/**
 * Low-latency UAC (USB Audio Class) passthrough from {@link AudioRecord} to {@link AudioTrack}
 * on a dedicated urgent-audio worker thread.
 *
 * <p>Only captures when a USB audio input device ({@link AudioDeviceInfo#TYPE_USB_DEVICE} or
 * {@link AudioDeviceInfo#TYPE_USB_HEADSET}) is present, preventing acoustic feedback from the
 * phone's built-in microphone on video-only capture cards.
 */
public final class UacAudioPassthrough {
    public enum Status {
        STOPPED,
        MUTED,
        NEED_PERMISSION,
        NO_USB_AUDIO,
        STREAMING,
        ERROR
    }

    public interface StatusListener {
        void onAudioStatusChanged(Status status, String detail);
    }

    private static final int[] SAMPLE_RATES = {48000, 44100};
    private static final int[] CHANNEL_MASKS_IN = {
            AudioFormat.CHANNEL_IN_STEREO,
            AudioFormat.CHANNEL_IN_MONO
    };

    private final Context appContext;
    private final StatusListener listener;
    private final Object lock = new Object();

    private volatile boolean running;
    private volatile boolean muted;
    private Thread worker;
    private AudioRecord activeRecord;
    private AudioTrack activeTrack;

    public UacAudioPassthrough(Context context, StatusListener listener) {
        this.appContext = context.getApplicationContext();
        this.listener = listener;
    }

    public boolean isMuted() {
        return muted;
    }

    public void setMuted(boolean muted) {
        this.muted = muted;
        if (muted) {
            stop();
            notifyStatus(Status.MUTED, "已静音");
        }
    }

    public static boolean hasRecordPermission(Context context) {
        return context != null
                && context.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
    }

    public static AudioDeviceInfo findUsbAudioInput(Context context) {
        if (context == null) return null;
        AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return null;
        AudioDeviceInfo[] inputs = am.getDevices(AudioManager.GET_DEVICES_INPUTS);
        if (inputs == null) return null;
        for (AudioDeviceInfo info : inputs) {
            int type = info.getType();
            if (type == AudioDeviceInfo.TYPE_USB_DEVICE || type == AudioDeviceInfo.TYPE_USB_HEADSET) {
                return info;
            }
        }
        return null;
    }

    public void start() {
        if (muted) {
            notifyStatus(Status.MUTED, "已静音");
            return;
        }
        if (!hasRecordPermission(appContext)) {
            notifyStatus(Status.NEED_PERMISSION, "需要录音权限以透传采集卡音频");
            return;
        }
        AudioDeviceInfo usbInput = findUsbAudioInput(appContext);
        if (usbInput == null) {
            notifyStatus(Status.NO_USB_AUDIO, "未检测到 USB 音频输入，仅显示视频");
            return;
        }
        synchronized (lock) {
            if (running) return;
            running = true;
            Thread t = new Thread(() -> runLoop(usbInput), "PocketKit-UAC-Audio");
            worker = t;
            t.start();
        }
    }

    public void stop() {
        Thread toJoin;
        AudioRecord rec;
        AudioTrack trk;
        synchronized (lock) {
            running = false;
            toJoin = worker;
            worker = null;
            rec = activeRecord;
            trk = activeTrack;
        }
        // Unblock any pending read/write immediately.
        if (rec != null) {
            try {
                rec.stop();
            } catch (RuntimeException ignored) {
            }
        }
        if (trk != null) {
            try {
                trk.pause();
                trk.flush();
                trk.stop();
            } catch (RuntimeException ignored) {
            }
        }
        if (toJoin != null && toJoin != Thread.currentThread()) {
            toJoin.interrupt();
            try {
                toJoin.join(500);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        synchronized (lock) {
            releaseAudioLocked();
        }
    }

    private void runLoop(AudioDeviceInfo usbInput) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        AudioRecord record = null;
        AudioTrack track = null;
        int bufferBytes = 0;
        int sampleRate = 48000;
        boolean stereo = true;

        try {
            outer:
            for (int rate : SAMPLE_RATES) {
                for (int inMask : CHANNEL_MASKS_IN) {
                    int outMask = (inMask == AudioFormat.CHANNEL_IN_STEREO)
                            ? AudioFormat.CHANNEL_OUT_STEREO
                            : AudioFormat.CHANNEL_OUT_MONO;
                    int minRec = AudioRecord.getMinBufferSize(rate, inMask, AudioFormat.ENCODING_PCM_16BIT);
                    int minTrk = AudioTrack.getMinBufferSize(rate, outMask, AudioFormat.ENCODING_PCM_16BIT);
                    if (minRec <= 0 || minTrk <= 0) continue;

                    int recBuf = Math.max(minRec * 2, 4096);
                    int trkBuf = Math.max(minTrk * 2, 4096);

                    AudioRecord candidateRec = buildRecord(rate, inMask, recBuf, usbInput);
                    if (candidateRec == null) continue;

                    AudioTrack candidateTrk = buildTrack(rate, outMask, trkBuf);
                    if (candidateTrk == null) {
                        candidateRec.release();
                        continue;
                    }

                    record = candidateRec;
                    track = candidateTrk;
                    sampleRate = rate;
                    stereo = (inMask == AudioFormat.CHANNEL_IN_STEREO);
                    bufferBytes = Math.min(Math.max(minRec, 1920), 4096);
                    break outer;
                }
            }

            if (record == null || track == null) {
                notifyStatus(Status.ERROR, "音频采集通道初始化失败");
                return;
            }

            synchronized (lock) {
                if (!running) {
                    record.release();
                    track.release();
                    return;
                }
                activeRecord = record;
                activeTrack = track;
            }

            record.startRecording();
            track.play();
            notifyStatus(Status.STREAMING, (sampleRate / 1000) + "kHz " + (stereo ? "立体声" : "单声道"));

            byte[] pcm = new byte[bufferBytes];
            while (running && !Thread.currentThread().isInterrupted()) {
                int read = record.read(pcm, 0, pcm.length);
                if (read <= 0) {
                    if (read == AudioRecord.ERROR_INVALID_OPERATION
                            || read == AudioRecord.ERROR_DEAD_OBJECT) {
                        break;
                    }
                    continue;
                }
                if (muted) {
                    Arrays.fill(pcm, 0, read, (byte) 0);
                }
                int written = track.write(pcm, 0, read);
                if (written < 0) {
                    break;
                }
            }
        } catch (SecurityException sec) {
            notifyStatus(Status.NEED_PERMISSION, "缺少录音权限");
        } catch (RuntimeException ex) {
            if (running) {
                notifyStatus(Status.ERROR, "音频透传异常：" + ex.getMessage());
            }
        } finally {
            synchronized (lock) {
                if (activeRecord == null && record != null) activeRecord = record;
                if (activeTrack == null && track != null) activeTrack = track;
                releaseAudioLocked();
                if (worker == Thread.currentThread()) {
                    worker = null;
                }
                running = false;
            }
        }
    }

    private static AudioRecord buildRecord(int rate, int inMask, int bufSize, AudioDeviceInfo usbInput) {
        int[] sources = {MediaRecorder.AudioSource.UNPROCESSED, MediaRecorder.AudioSource.DEFAULT};
        for (int source : sources) {
            AudioRecord rec = null;
            try {
                AudioFormat format = new AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(rate)
                        .setChannelMask(inMask)
                        .build();
                rec = new AudioRecord.Builder()
                        .setAudioSource(source)
                        .setAudioFormat(format)
                        .setBufferSizeInBytes(bufSize)
                        .build();
                if (rec.getState() == AudioRecord.STATE_INITIALIZED) {
                    rec.setPreferredDevice(usbInput);
                    return rec;
                }
                rec.release();
            } catch (RuntimeException ex) {
                if (rec != null) {
                    try {
                        rec.release();
                    } catch (RuntimeException ignored) {
                    }
                }
            }
        }
        return null;
    }

    private static AudioTrack buildTrack(int rate, int outMask, int bufSize) {
        AudioTrack trk = null;
        try {
            AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build();
            AudioFormat format = new AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(rate)
                    .setChannelMask(outMask)
                    .build();
            trk = new AudioTrack.Builder()
                    .setAudioAttributes(attrs)
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(bufSize)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                    .build();
            if (trk.getState() == AudioTrack.STATE_INITIALIZED) {
                return trk;
            }
            trk.release();
        } catch (RuntimeException ex) {
            if (trk != null) {
                try {
                    trk.release();
                } catch (RuntimeException ignored) {
                }
            }
        }
        return null;
    }

    private void releaseAudioLocked() {
        if (activeRecord != null) {
            try {
                if (activeRecord.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) {
                    activeRecord.stop();
                }
            } catch (RuntimeException ignored) {
            }
            try {
                activeRecord.release();
            } catch (RuntimeException ignored) {
            }
            activeRecord = null;
        }
        if (activeTrack != null) {
            try {
                if (activeTrack.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) {
                    activeTrack.stop();
                }
            } catch (RuntimeException ignored) {
            }
            try {
                activeTrack.release();
            } catch (RuntimeException ignored) {
            }
            activeTrack = null;
        }
    }

    private void notifyStatus(Status status, String detail) {
        if (listener != null) {
            listener.onAudioStatusChanged(status, detail);
        }
    }
}
