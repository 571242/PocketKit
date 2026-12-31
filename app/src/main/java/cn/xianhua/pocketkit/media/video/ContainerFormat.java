package cn.xianhua.pocketkit.media.video;

/**
 * Selects the {@link android.media.MediaMuxer.OutputFormat} and file metadata for audio/video
 * remuxing without pulling Android runtime classes into host JVM unit tests.
 */
public final class ContainerFormat {

    /** Matches {@link android.media.MediaMuxer.OutputFormat#MUXER_OUTPUT_MPEG_4}. */
    public static final int MUXER_MPEG_4 = 0;
    /** Matches {@link android.media.MediaMuxer.OutputFormat#MUXER_OUTPUT_WEBM}. */
    public static final int MUXER_WEBM = 1;
    /** Matches {@link android.media.MediaMuxer.OutputFormat#MUXER_OUTPUT_OGG} (API 29+). */
    public static final int MUXER_OGG = 4;

    private ContainerFormat() {
    }

    /**
     * Picks the right {@link android.media.MediaMuxer} container format for an extracted audio
     * track MIME type on the given Android SDK level.
     *
     * @param trackMime MIME type from {@code MediaFormat.KEY_MIME}
     * @param sdkInt current {@code Build.VERSION.SDK_INT}
     * @return one of {@link #MUXER_MPEG_4}, {@link #MUXER_WEBM}, or {@link #MUXER_OGG}
     */
    public static int muxerFormatForAudio(String trackMime, int sdkInt) {
        if (trackMime == null) {
            return MUXER_MPEG_4;
        }
        String lower = trackMime.toLowerCase(java.util.Locale.US);
        if (lower.contains("opus")) {
            return sdkInt >= 29 ? MUXER_OGG : MUXER_WEBM;
        }
        if (lower.contains("vorbis")) {
            return MUXER_WEBM;
        }
        return MUXER_MPEG_4;
    }

    public static String extensionForAudio(String trackMime, int sdkInt) {
        if (trackMime == null) {
            return ".m4a";
        }
        String lower = trackMime.toLowerCase(java.util.Locale.US);
        if (lower.contains("aac") || lower.contains("mp4a")) {
            return ".m4a";
        }
        if (lower.contains("mpeg")) {
            return ".mp3";
        }
        if (lower.contains("opus")) {
            return sdkInt >= 29 ? ".opus" : ".webm";
        }
        if (lower.contains("vorbis")) {
            return ".webm";
        }
        return ".m4a";
    }

    public static String mimeForAudio(String trackMime, int sdkInt) {
        String ext = extensionForAudio(trackMime, sdkInt);
        switch (ext) {
            case ".mp3":
                return "audio/mpeg";
            case ".opus":
                return "audio/opus";
            case ".ogg":
                return "audio/ogg";
            case ".webm":
                return "audio/webm";
            default:
                return "audio/mp4";
        }
    }
}
