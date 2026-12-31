package cn.xianhua.pocketkit.media;

import java.util.Locale;

/**
 * Pure-Java container/codec routing and fallback planner for audio extraction and offline media
 * conversion.
 *
 * <p>Kept free of Android framework calls so routing rules and API-level fallbacks (API 26-28 vs
 * API 29+) are deterministically unit-testable on the host JVM without Robolectric.
 */
public final class MediaRouting {

    public static final int API_OGG_MUXER = 29;

    public static final String MIME_AAC = "audio/mp4a-latm";
    public static final String MIME_OPUS = "audio/opus";
    public static final String MIME_VORBIS = "audio/vorbis";
    public static final String MIME_MP3 = "audio/mpeg";
    public static final String MIME_PCM = "audio/raw";
    public static final String MIME_AVC = "video/avc";
    public static final String MIME_HEVC = "video/hevc";
    public static final String MIME_VP8 = "video/x-vnd.on2.vp8";
    public static final String MIME_VP9 = "video/x-vnd.on2.vp9";

    public enum ContainerFormat {
        MP4(".mp4", "video/mp4"),
        M4A(".m4a", "audio/mp4"),
        WEBM_AUDIO(".webm", "audio/webm"),
        WEBM_VIDEO(".webm", "video/webm"),
        OGG(".ogg", "audio/ogg"),
        WAV(".wav", "audio/wav");

        public final String extension;
        public final String mimeType;

        ContainerFormat(String extension, String mimeType) {
            this.extension = extension;
            this.mimeType = mimeType;
        }
    }

    public enum RouteMode {
        LOSSLESS_REMUX,
        TRANSCODE_AAC,
        TRANSCODE_WAV,
        TRANSCODE_OPUS,
        TRANSCODE_VIDEO
    }

    public enum AudioExtractPreference {
        AUTO_LOSSLESS_OR_M4A,
        FORCE_M4A,
        FORCE_WAV
    }

    public enum ConversionPreset {
        WAV("WAV（16-bit PCM 无损）", true),
        M4A_AAC("M4A（AAC 音频）", true),
        OGG_OPUS("OGG（Opus 音频，API 29+）", true),
        MP4_H264("MP4（H.264 + AAC 视频）", false),
        MP4_HEVC("MP4（HEVC + AAC 视频）", false),
        WEBM_VP8("WebM（VP8 + Opus 视频）", false),
        WEBM_VP9("WebM（VP9 + Opus 视频）", false);

        public final String label;
        public final boolean audioOnly;

        ConversionPreset(String label, boolean audioOnly) {
            this.label = label;
            this.audioOnly = audioOnly;
        }
    }

    /** Abstraction over {@code MediaCodecList} so encoder availability can be tested on JVM. */
    public interface CodecCapabilities {
        boolean hasEncoder(String mimeType);
    }

    public static final class RoutePlan {
        public final RouteMode mode;
        public final ContainerFormat container;
        public final String targetAudioMime;
        public final String targetVideoMime;
        public final boolean fallbackApplied;
        public final String note;

        public RoutePlan(RouteMode mode,
                         ContainerFormat container,
                         String targetAudioMime,
                         String targetVideoMime,
                         boolean fallbackApplied,
                         String note) {
            this.mode = mode;
            this.container = container;
            this.targetAudioMime = targetAudioMime;
            this.targetVideoMime = targetVideoMime;
            this.fallbackApplied = fallbackApplied;
            this.note = note == null ? "" : note;
        }

        public String extension() {
            return container.extension;
        }

        public String outputMime() {
            return container.mimeType;
        }

        public boolean isLosslessRemux() {
            return mode == RouteMode.LOSSLESS_REMUX;
        }
    }

    private MediaRouting() {
    }

    public static String normalizeMime(String mime) {
        if (mime == null) {
            return "";
        }
        return mime.trim().toLowerCase(Locale.US);
    }

    public static boolean isAac(String mime) {
        String m = normalizeMime(mime);
        return m.equals(MIME_AAC) || m.contains("aac") || m.contains("mp4a");
    }

    public static boolean isOpus(String mime) {
        return normalizeMime(mime).contains("opus");
    }

    public static boolean isVorbis(String mime) {
        return normalizeMime(mime).contains("vorbis");
    }

    /**
     * Plans container-safe audio extraction for a given source audio track MIME type.
     *
     * <p>Lossless remux is selected ONLY for valid Android {@code MediaMuxer} codec/container pairs:
     * <ul>
     *   <li>AAC -> M4A ({@code MUXER_OUTPUT_MPEG_4})</li>
     *   <li>Opus -> OGG ({@code MUXER_OUTPUT_OGG}) on API 29+, or WebM ({@code MUXER_OUTPUT_WEBM}) on API 26-28</li>
     *   <li>Vorbis -> WebM ({@code MUXER_OUTPUT_WEBM})</li>
     * </ul>
     * All other tracks (MP3, PCM, FLAC, AMR, etc.) transcode cleanly to AAC/M4A or 16-bit PCM WAV.
     */
    public static RoutePlan planAudioExtraction(String sourceAudioMime,
                                                AudioExtractPreference preference,
                                                int sdkInt,
                                                CodecCapabilities codecs) {
        AudioExtractPreference pref = preference == null
                ? AudioExtractPreference.AUTO_LOSSLESS_OR_M4A
                : preference;
        String mime = normalizeMime(sourceAudioMime);

        if (pref == AudioExtractPreference.FORCE_WAV) {
            return new RoutePlan(
                    RouteMode.TRANSCODE_WAV,
                    ContainerFormat.WAV,
                    MIME_PCM,
                    null,
                    false,
                    "已按要求解码并导出为 16-bit PCM WAV");
        }

        if (pref == AudioExtractPreference.FORCE_M4A) {
            if (isAac(mime)) {
                return new RoutePlan(
                        RouteMode.LOSSLESS_REMUX,
                        ContainerFormat.M4A,
                        MIME_AAC,
                        null,
                        false,
                        "源音轨为 AAC，直接无损封装为 M4A");
            }
            if (hasEncoder(codecs, MIME_AAC)) {
                return new RoutePlan(
                        RouteMode.TRANSCODE_AAC,
                        ContainerFormat.M4A,
                        MIME_AAC,
                        null,
                        true,
                        "源音轨（" + describeMime(mime) + "）与 MP4/M4A 容器不兼容，已自动转码为 AAC/M4A");
            }
            return new RoutePlan(
                    RouteMode.TRANSCODE_WAV,
                    ContainerFormat.WAV,
                    MIME_PCM,
                    null,
                    true,
                    "设备缺少 AAC 编码器，已自动回退导出为 16-bit PCM WAV");
        }

        // AUTO_LOSSLESS_OR_M4A
        if (isAac(mime)) {
            return new RoutePlan(
                    RouteMode.LOSSLESS_REMUX,
                    ContainerFormat.M4A,
                    MIME_AAC,
                    null,
                    false,
                    "源音轨为 AAC，无损封装为 M4A");
        }
        if (isOpus(mime)) {
            if (sdkInt >= API_OGG_MUXER) {
                return new RoutePlan(
                        RouteMode.LOSSLESS_REMUX,
                        ContainerFormat.OGG,
                        MIME_OPUS,
                        null,
                        false,
                        "源音轨为 Opus，无损封装为 OGG（API 29+）");
            }
            return new RoutePlan(
                    RouteMode.LOSSLESS_REMUX,
                    ContainerFormat.WEBM_AUDIO,
                    MIME_OPUS,
                    null,
                    true,
                    "当前系统低于 Android 10（API 29）不支持 OGG 封装，已无损封装为 WebM");
        }
        if (isVorbis(mime)) {
            return new RoutePlan(
                    RouteMode.LOSSLESS_REMUX,
                    ContainerFormat.WEBM_AUDIO,
                    MIME_VORBIS,
                    null,
                    false,
                    "源音轨为 Vorbis，无损封装为 WebM");
        }

        if (hasEncoder(codecs, MIME_AAC)) {
            return new RoutePlan(
                    RouteMode.TRANSCODE_AAC,
                    ContainerFormat.M4A,
                    MIME_AAC,
                    null,
                    true,
                    "源音轨（" + describeMime(mime) + "）不支持直接封装，已自动解码并转码为 AAC/M4A");
        }
        return new RoutePlan(
                RouteMode.TRANSCODE_WAV,
                ContainerFormat.WAV,
                MIME_PCM,
                null,
                true,
                "源音轨（" + describeMime(mime) + "）不支持直接封装且设备缺少 AAC 编码器，已自动导出为 PCM WAV");
    }

    /**
     * Plans offline format conversion for the chosen preset, probing encoder availability and
     * applying API-level fallbacks cleanly with a user-readable reason.
     */
    public static RoutePlan planConversion(ConversionPreset preset,
                                           int sdkInt,
                                           CodecCapabilities codecs) {
        ConversionPreset target = preset == null ? ConversionPreset.M4A_AAC : preset;
        switch (target) {
            case WAV:
                return new RoutePlan(
                        RouteMode.TRANSCODE_WAV,
                        ContainerFormat.WAV,
                        MIME_PCM,
                        null,
                        false,
                        "导出为 16-bit PCM WAV");

            case M4A_AAC:
                if (hasEncoder(codecs, MIME_AAC)) {
                    return new RoutePlan(
                            RouteMode.TRANSCODE_AAC,
                            ContainerFormat.M4A,
                            MIME_AAC,
                            null,
                            false,
                            "转码为 AAC/M4A");
                }
                return new RoutePlan(
                        RouteMode.TRANSCODE_WAV,
                        ContainerFormat.WAV,
                        MIME_PCM,
                        null,
                        true,
                        "设备缺少 AAC 编码器，已自动回退导出为 16-bit PCM WAV");

            case OGG_OPUS:
                if (sdkInt >= API_OGG_MUXER && hasEncoder(codecs, MIME_OPUS)) {
                    return new RoutePlan(
                            RouteMode.TRANSCODE_OPUS,
                            ContainerFormat.OGG,
                            MIME_OPUS,
                            null,
                            false,
                            "转码为 OGG/Opus");
                }
                if (hasEncoder(codecs, MIME_OPUS)) {
                    return new RoutePlan(
                            RouteMode.TRANSCODE_OPUS,
                            ContainerFormat.WEBM_AUDIO,
                            MIME_OPUS,
                            null,
                            true,
                            "系统低于 Android 10 不支持 OGG 封装，已自动回退为 WebM/Opus");
                }
                if (hasEncoder(codecs, MIME_AAC)) {
                    return new RoutePlan(
                            RouteMode.TRANSCODE_AAC,
                            ContainerFormat.M4A,
                            MIME_AAC,
                            null,
                            true,
                            sdkInt < API_OGG_MUXER
                                    ? "系统低于 Android 10 且缺少 Opus 编码器，已自动回退为 AAC/M4A"
                                    : "设备缺少 Opus 编码器，已自动回退为 AAC/M4A");
                }
                return new RoutePlan(
                        RouteMode.TRANSCODE_WAV,
                        ContainerFormat.WAV,
                        MIME_PCM,
                        null,
                        true,
                        "设备缺少 Opus 与 AAC 编码器，已自动回退为 16-bit PCM WAV");

            case MP4_H264:
                return new RoutePlan(
                        RouteMode.TRANSCODE_VIDEO,
                        ContainerFormat.MP4,
                        hasEncoder(codecs, MIME_AAC) ? MIME_AAC : null,
                        MIME_AVC,
                        false,
                        "转码为 MP4（H.264 + AAC）");

            case MP4_HEVC:
                if (hasEncoder(codecs, MIME_HEVC)) {
                    return new RoutePlan(
                            RouteMode.TRANSCODE_VIDEO,
                            ContainerFormat.MP4,
                            hasEncoder(codecs, MIME_AAC) ? MIME_AAC : null,
                            MIME_HEVC,
                            false,
                            "转码为 MP4（HEVC + AAC）");
                }
                return new RoutePlan(
                        RouteMode.TRANSCODE_VIDEO,
                        ContainerFormat.MP4,
                        hasEncoder(codecs, MIME_AAC) ? MIME_AAC : null,
                        MIME_AVC,
                        true,
                        "设备缺少 HEVC 编码器，已自动回退为 MP4（H.264 + AAC）");

            case WEBM_VP8:
                if (hasEncoder(codecs, MIME_VP8) && hasEncoder(codecs, MIME_OPUS)) {
                    return new RoutePlan(
                            RouteMode.TRANSCODE_VIDEO,
                            ContainerFormat.WEBM_VIDEO,
                            MIME_OPUS,
                            MIME_VP8,
                            false,
                            "转码为 WebM（VP8 + Opus）");
                }
                if (hasEncoder(codecs, MIME_VP8)) {
                    return new RoutePlan(
                            RouteMode.TRANSCODE_VIDEO,
                            ContainerFormat.MP4,
                            hasEncoder(codecs, MIME_AAC) ? MIME_AAC : null,
                            MIME_AVC,
                            true,
                            "设备缺少 Opus 音频编码器，已自动回退为 MP4（H.264 + AAC）");
                }
                return new RoutePlan(
                        RouteMode.TRANSCODE_VIDEO,
                        ContainerFormat.MP4,
                        hasEncoder(codecs, MIME_AAC) ? MIME_AAC : null,
                        MIME_AVC,
                        true,
                        "设备缺少 VP8 视频编码器，已自动回退为 MP4（H.264 + AAC）");

            case WEBM_VP9:
                if (hasEncoder(codecs, MIME_VP9) && hasEncoder(codecs, MIME_OPUS)) {
                    return new RoutePlan(
                            RouteMode.TRANSCODE_VIDEO,
                            ContainerFormat.WEBM_VIDEO,
                            MIME_OPUS,
                            MIME_VP9,
                            false,
                            "转码为 WebM（VP9 + Opus）");
                }
                if (hasEncoder(codecs, MIME_VP8) && hasEncoder(codecs, MIME_OPUS)) {
                    return new RoutePlan(
                            RouteMode.TRANSCODE_VIDEO,
                            ContainerFormat.WEBM_VIDEO,
                            MIME_OPUS,
                            MIME_VP8,
                            true,
                            "设备缺少 VP9 编码器，已自动回退为 WebM（VP8 + Opus）");
                }
                return new RoutePlan(
                        RouteMode.TRANSCODE_VIDEO,
                        ContainerFormat.MP4,
                        hasEncoder(codecs, MIME_AAC) ? MIME_AAC : null,
                        MIME_AVC,
                        true,
                        "设备缺少 VP9/Opus 编码器，已自动回退为 MP4（H.264 + AAC）");

            default:
                return new RoutePlan(
                        RouteMode.TRANSCODE_AAC,
                        ContainerFormat.M4A,
                        MIME_AAC,
                        null,
                        true,
                        "默认转码为 AAC/M4A");
        }
    }

    /**
     * Opus encoders only accept 8, 12, 16, 24, or 48 kHz. Snaps any requested sample rate to the
     * nearest supported Opus rate (preferring 48 kHz for 44.1 kHz music).
     */
    public static int normalizeOpusSampleRate(int requestedRate) {
        if (requestedRate <= 8_000) {
            return 8_000;
        }
        if (requestedRate <= 12_000) {
            return 12_000;
        }
        if (requestedRate <= 16_000) {
            return 16_000;
        }
        if (requestedRate <= 24_000) {
            return 24_000;
        }
        return 48_000;
    }

    /** Container-safe extension for a track MIME type at the given Android SDK level. */
    public static String extensionFor(String trackMime, int sdkInt) {
        RoutePlan plan = planAudioExtraction(
                trackMime,
                AudioExtractPreference.AUTO_LOSSLESS_OR_M4A,
                sdkInt,
                mime -> MIME_AAC.equals(mime));
        return plan.extension();
    }

    /** Container-safe MIME type for a track MIME type at the given Android SDK level. */
    public static String mimeFor(String trackMime, int sdkInt) {
        RoutePlan plan = planAudioExtraction(
                trackMime,
                AudioExtractPreference.AUTO_LOSSLESS_OR_M4A,
                sdkInt,
                mime -> MIME_AAC.equals(mime));
        return plan.outputMime();
    }

    private static boolean hasEncoder(CodecCapabilities codecs, String mime) {
        return codecs != null && codecs.hasEncoder(mime);
    }

    private static String describeMime(String mime) {
        return mime.isEmpty() ? "未知格式" : mime;
    }
}
