package cn.xianhua.pocketkit.media;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

public class MediaRoutingTest {

    private static MediaRouting.CodecCapabilities encoders(String... mimes) {
        Set<String> set = new HashSet<>(Arrays.asList(mimes));
        return set::contains;
    }

    @Test
    public void aacExtractsLosslesslyToM4aAcrossApis() {
        MediaRouting.CodecCapabilities codecs = encoders(MediaRouting.MIME_AAC);
        for (int api : new int[]{26, 28, 29, 36}) {
            MediaRouting.RoutePlan plan = MediaRouting.planAudioExtraction(
                    MediaRouting.MIME_AAC,
                    MediaRouting.AudioExtractPreference.AUTO_LOSSLESS_OR_M4A,
                    api,
                    codecs);
            assertEquals(MediaRouting.RouteMode.LOSSLESS_REMUX, plan.mode);
            assertEquals(MediaRouting.ContainerFormat.M4A, plan.container);
            assertEquals(".m4a", plan.extension());
            assertEquals("audio/mp4", plan.outputMime());
            assertFalse(plan.fallbackApplied);
        }
    }

    @Test
    public void opusExtractsToOggOnApi29PlusAndWebmOnApi26To28() {
        MediaRouting.CodecCapabilities codecs = encoders(MediaRouting.MIME_AAC);

        MediaRouting.RoutePlan api28 = MediaRouting.planAudioExtraction(
                MediaRouting.MIME_OPUS,
                MediaRouting.AudioExtractPreference.AUTO_LOSSLESS_OR_M4A,
                28,
                codecs);
        assertEquals(MediaRouting.RouteMode.LOSSLESS_REMUX, api28.mode);
        assertEquals(MediaRouting.ContainerFormat.WEBM_AUDIO, api28.container);
        assertEquals(".webm", api28.extension());
        assertEquals("audio/webm", api28.outputMime());
        assertTrue(api28.fallbackApplied);

        MediaRouting.RoutePlan api29 = MediaRouting.planAudioExtraction(
                MediaRouting.MIME_OPUS,
                MediaRouting.AudioExtractPreference.AUTO_LOSSLESS_OR_M4A,
                29,
                codecs);
        assertEquals(MediaRouting.RouteMode.LOSSLESS_REMUX, api29.mode);
        assertEquals(MediaRouting.ContainerFormat.OGG, api29.container);
        assertEquals(".ogg", api29.extension());
        assertEquals("audio/ogg", api29.outputMime());
        assertFalse(api29.fallbackApplied);
    }

    @Test
    public void vorbisExtractsLosslesslyToWebm() {
        MediaRouting.RoutePlan plan = MediaRouting.planAudioExtraction(
                MediaRouting.MIME_VORBIS,
                MediaRouting.AudioExtractPreference.AUTO_LOSSLESS_OR_M4A,
                29,
                encoders(MediaRouting.MIME_AAC));
        assertEquals(MediaRouting.RouteMode.LOSSLESS_REMUX, plan.mode);
        assertEquals(MediaRouting.ContainerFormat.WEBM_AUDIO, plan.container);
        assertEquals(".webm", plan.extension());
        assertEquals("audio/webm", plan.outputMime());
    }

    @Test
    public void mp3AndPcmNeverRemuxToMismatchedContainer() {
        MediaRouting.CodecCapabilities withAac = encoders(MediaRouting.MIME_AAC);
        for (String src : new String[]{MediaRouting.MIME_MP3, MediaRouting.MIME_PCM, "audio/flac"}) {
            MediaRouting.RoutePlan plan = MediaRouting.planAudioExtraction(
                    src,
                    MediaRouting.AudioExtractPreference.AUTO_LOSSLESS_OR_M4A,
                    30,
                    withAac);
            assertEquals(MediaRouting.RouteMode.TRANSCODE_AAC, plan.mode);
            assertEquals(MediaRouting.ContainerFormat.M4A, plan.container);
            assertEquals(".m4a", plan.extension());
            assertEquals("audio/mp4", plan.outputMime());
            assertTrue(plan.fallbackApplied);
        }

        // When AAC encoder is missing, falls back to 16-bit PCM WAV.
        MediaRouting.RoutePlan noAac = MediaRouting.planAudioExtraction(
                MediaRouting.MIME_MP3,
                MediaRouting.AudioExtractPreference.AUTO_LOSSLESS_OR_M4A,
                30,
                encoders());
        assertEquals(MediaRouting.RouteMode.TRANSCODE_WAV, noAac.mode);
        assertEquals(MediaRouting.ContainerFormat.WAV, noAac.container);
        assertEquals(".wav", noAac.extension());
        assertEquals("audio/wav", noAac.outputMime());
    }

    @Test
    public void forceM4aTranscodesNonAacAndRemuxesAac() {
        MediaRouting.CodecCapabilities codecs = encoders(MediaRouting.MIME_AAC);
        MediaRouting.RoutePlan opusToM4a = MediaRouting.planAudioExtraction(
                MediaRouting.MIME_OPUS,
                MediaRouting.AudioExtractPreference.FORCE_M4A,
                33,
                codecs);
        assertEquals(MediaRouting.RouteMode.TRANSCODE_AAC, opusToM4a.mode);
        assertEquals(MediaRouting.ContainerFormat.M4A, opusToM4a.container);

        MediaRouting.RoutePlan aacToM4a = MediaRouting.planAudioExtraction(
                MediaRouting.MIME_AAC,
                MediaRouting.AudioExtractPreference.FORCE_M4A,
                33,
                codecs);
        assertEquals(MediaRouting.RouteMode.LOSSLESS_REMUX, aacToM4a.mode);
        assertEquals(MediaRouting.ContainerFormat.M4A, aacToM4a.container);
    }

    @Test
    public void conversionPresetsRespectApiLevelAndCodecProbing() {
        MediaRouting.CodecCapabilities all = encoders(
                MediaRouting.MIME_AAC, MediaRouting.MIME_OPUS,
                MediaRouting.MIME_AVC, MediaRouting.MIME_HEVC,
                MediaRouting.MIME_VP8, MediaRouting.MIME_VP9);

        // OGG/Opus on API 29+ -> OGG
        MediaRouting.RoutePlan ogg29 = MediaRouting.planConversion(
                MediaRouting.ConversionPreset.OGG_OPUS, 29, all);
        assertEquals(MediaRouting.ContainerFormat.OGG, ogg29.container);
        assertFalse(ogg29.fallbackApplied);

        // OGG/Opus on API 28 with Opus encoder -> WebM/Opus fallback
        MediaRouting.RoutePlan ogg28 = MediaRouting.planConversion(
                MediaRouting.ConversionPreset.OGG_OPUS, 28, all);
        assertEquals(MediaRouting.ContainerFormat.WEBM_AUDIO, ogg28.container);
        assertTrue(ogg28.fallbackApplied);

        // OGG/Opus without Opus encoder -> M4A/AAC fallback
        MediaRouting.RoutePlan noOpus = MediaRouting.planConversion(
                MediaRouting.ConversionPreset.OGG_OPUS, 33, encoders(MediaRouting.MIME_AAC));
        assertEquals(MediaRouting.ContainerFormat.M4A, noOpus.container);
        assertTrue(noOpus.fallbackApplied);

        // HEVC without HEVC encoder -> H.264 fallback
        MediaRouting.RoutePlan noHevc = MediaRouting.planConversion(
                MediaRouting.ConversionPreset.MP4_HEVC, 33,
                encoders(MediaRouting.MIME_AVC, MediaRouting.MIME_AAC));
        assertEquals(MediaRouting.MIME_AVC, noHevc.targetVideoMime);
        assertTrue(noHevc.fallbackApplied);

        // VP9 without VP9 encoder -> VP8 fallback when VP8 + Opus exist
        MediaRouting.RoutePlan noVp9 = MediaRouting.planConversion(
                MediaRouting.ConversionPreset.WEBM_VP9, 33,
                encoders(MediaRouting.MIME_VP8, MediaRouting.MIME_OPUS));
        assertEquals(MediaRouting.ContainerFormat.WEBM_VIDEO, noVp9.container);
        assertEquals(MediaRouting.MIME_VP8, noVp9.targetVideoMime);
        assertTrue(noVp9.fallbackApplied);

        // VP9 without Opus encoder -> MP4 H.264 fallback
        MediaRouting.RoutePlan noWebmAudio = MediaRouting.planConversion(
                MediaRouting.ConversionPreset.WEBM_VP9, 33,
                encoders(MediaRouting.MIME_VP9, MediaRouting.MIME_AVC, MediaRouting.MIME_AAC));
        assertEquals(MediaRouting.ContainerFormat.MP4, noWebmAudio.container);
        assertEquals(MediaRouting.MIME_AVC, noWebmAudio.targetVideoMime);
        assertTrue(noWebmAudio.fallbackApplied);
    }

    @Test
    public void opusSampleRateNormalizesToSupportedRates() {
        assertEquals(8_000, MediaRouting.normalizeOpusSampleRate(8_000));
        assertEquals(16_000, MediaRouting.normalizeOpusSampleRate(16_000));
        assertEquals(24_000, MediaRouting.normalizeOpusSampleRate(22_050));
        assertEquals(48_000, MediaRouting.normalizeOpusSampleRate(44_100));
        assertEquals(48_000, MediaRouting.normalizeOpusSampleRate(48_000));
    }

    @Test
    public void containerSafeExtensionAndMimeForMp3ReturnsM4a() {
        assertEquals(".m4a", MediaRouting.extensionFor(MediaRouting.MIME_MP3, 30));
        assertEquals("audio/mp4", MediaRouting.mimeFor(MediaRouting.MIME_MP3, 30));
        assertEquals(".ogg", MediaRouting.extensionFor(MediaRouting.MIME_OPUS, 30));
        assertEquals(".webm", MediaRouting.extensionFor(MediaRouting.MIME_OPUS, 28));
    }
}
