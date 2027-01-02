package cn.xianhua.pocketkit.vault;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.Map;

import cn.xianhua.pocketkit.TestPaths;
import cn.xianhua.pocketkit.vault.totp.Base32Codec;
import cn.xianhua.pocketkit.vault.totp.OtpAuthUriParser;
import cn.xianhua.pocketkit.vault.totp.TotpAlgorithm;
import cn.xianhua.pocketkit.vault.totp.TotpSpec;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public final class TotpQrDecoderTest {

    private static final String SAMPLE_URI =
            "otpauth://totp/PocketKit:alice@example.com?secret=JBSWY3DPEHPK3PXP&issuer=PocketKit&algorithm=SHA256&digits=6&period=30";

    @Test
    public void decodesStandardAndInvertedDarkModeRgbQrImages() throws Exception {
        BitMatrix matrix = encodeQr(SAMPLE_URI, 320);
        int width = matrix.getWidth();
        int height = matrix.getHeight();
        TotpQrDecoder decoder = new TotpQrDecoder();

        int[] lightPixels = renderRgb(matrix, 0xFF000000, 0xFFFFFFFF);
        String lightDecoded = decoder.decodeRgbPixels(lightPixels, width, height);
        assertEquals(SAMPLE_URI, lightDecoded);

        // Dark-mode screenshot: light modules on dark background
        int[] darkPixels = renderRgb(matrix, 0xFFF2F5FA, 0xFF101B2B);
        String darkDecoded = decoder.decodeRgbPixels(darkPixels, width, height);
        assertEquals(SAMPLE_URI, darkDecoded);

        TotpSpec parsed = OtpAuthUriParser.parse(darkDecoded);
        assertEquals("PocketKit", parsed.getIssuer());
        assertEquals("alice@example.com", parsed.getAccountName());
        byte[] rawSecret = parsed.getSecret();
        try {
            assertEquals("JBSWY3DPEHPK3PXP", Base32Codec.encode(rawSecret, false));
        } finally {
            Base32Codec.wipe(rawSecret);
        }
        assertEquals(TotpAlgorithm.SHA256, parsed.getAlgorithm());
    }

    @Test
    public void decodesNv21PlanarYuvAcrossAllOrientationsAndInvertedScreens() throws Exception {
        BitMatrix matrix = encodeQr(SAMPLE_URI, 280);
        TotpQrDecoder decoder = new TotpQrDecoder();

        int[] rotations = {0, 90, 180, 270};
        for (int degrees : rotations) {
            int frameW = 640;
            int frameH = 480;
            byte[] nv21 = renderNv21(matrix, frameW, frameH, degrees, false);
            String decoded = decoder.decodeNv21(nv21, frameW, frameH);
            assertNotNull("Expected NV21 decode to succeed at " + degrees + " degrees", decoded);
            assertEquals("Decoded URI mismatch at " + degrees + " degrees", SAMPLE_URI, decoded);
        }

        // Inverted dark-mode monitor captured in NV21
        byte[] darkNv21 = renderNv21(matrix, 640, 480, 90, true);
        String darkDecoded = decoder.decodeNv21(darkNv21, 640, 480);
        assertEquals(SAMPLE_URI, darkDecoded);
    }

    @Test
    public void handlesBlankAndInvalidInputsGracefully() {
        TotpQrDecoder decoder = new TotpQrDecoder();
        byte[] blankNv21 = new byte[320 * 240 * 3 / 2];
        Arrays.fill(blankNv21, (byte) 0x80);
        assertNull(decoder.decodeNv21(blankNv21, 320, 240));
        assertNull(decoder.decodeNv21(null, 320, 240));
        assertNull(decoder.decodeNv21(new byte[10], 320, 240));

        int[] blankRgb = new int[200 * 200];
        Arrays.fill(blankRgb, 0xFFFFFFFF);
        assertNull(decoder.decodeRgbPixels(blankRgb, 200, 200));
        assertNull(decoder.decodeRgbPixels(null, 200, 200));
    }

    @Test
    public void verifiesZeroMlKitDependencyFlagSecureAndManifestGuardrails() throws Exception {
        Path root = TestPaths.repoRoot();
        String[] totpSources = {
                "app/src/main/java/cn/xianhua/pocketkit/vault/totp/TotpAlgorithm.java",
                "app/src/main/java/cn/xianhua/pocketkit/vault/totp/Base32Codec.java",
                "app/src/main/java/cn/xianhua/pocketkit/vault/totp/OtpAuthUriParser.java",
                "app/src/main/java/cn/xianhua/pocketkit/vault/totp/TotpSpec.java",
                "app/src/main/java/cn/xianhua/pocketkit/vault/TotpQrDecoder.java",
                "app/src/main/java/cn/xianhua/pocketkit/TotpQrScannerActivity.java",
                "app/src/main/java/cn/xianhua/pocketkit/totp/TotpActivity.java"
        };
        for (String rel : totpSources) {
            String src = readUtf8(root.resolve(rel));
            assertFalse("TOTP source must never reference com.google.mlkit: " + rel,
                    src.contains("com.google.mlkit"));
        }

        String scannerSrc = readUtf8(root.resolve("app/src/main/java/cn/xianhua/pocketkit/TotpQrScannerActivity.java"));
        String totpActSrc = readUtf8(root.resolve("app/src/main/java/cn/xianhua/pocketkit/totp/TotpActivity.java"));
        assertTrue("TotpQrScannerActivity must set FLAG_SECURE", scannerSrc.contains("FLAG_SECURE"));
        assertTrue("TotpActivity must set FLAG_SECURE", totpActSrc.contains("FLAG_SECURE"));
        assertTrue("TotpQrScannerActivity must use single-flight addCallbackBuffer", scannerSrc.contains("addCallbackBuffer"));
        assertFalse("TotpQrScannerActivity must never declare or transmit EXTRA_SECRET",
                scannerSrc.contains("EXTRA_SECRET") || scannerSrc.contains("totp_secret"));
        assertFalse("TotpActivity must never read EXTRA_SECRET from scanner result Intent",
                totpActSrc.contains("EXTRA_SECRET"));
        assertTrue("TotpQrScannerActivity must persist directly via VaultSessionManager.mutate",
                scannerSrc.contains("sessionManager.mutate("));

        String manifest = readUtf8(root.resolve("app/src/main/AndroidManifest.xml"));
        assertTrue("MlKitInitProvider removal must remain intact",
                manifest.contains("com.google.mlkit.common.internal.MlKitInitProvider")
                        && manifest.contains("tools:node=\"remove\""));
        assertTrue("TotpQrScannerActivity must be registered as exported=false",
                manifest.contains("android:name=\".TotpQrScannerActivity\"")
                        && manifest.contains("android:exported=\"false\""));

        String gradle = readUtf8(root.resolve("app/build.gradle"));
        assertTrue("Must reuse existing ZXing core dependency", gradle.contains("com.google.zxing:core:3.5.3"));
        assertFalse("Must not add CameraX dependency", gradle.contains("androidx.camera"));
    }

    private static BitMatrix encodeQr(String text, int size) throws Exception {
        Map<EncodeHintType, Object> hints = new EnumMap<>(EncodeHintType.class);
        hints.put(EncodeHintType.CHARACTER_SET, "UTF-8");
        hints.put(EncodeHintType.MARGIN, 4);
        return new QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, hints);
    }

    private static int[] renderRgb(BitMatrix matrix, int moduleColor, int backgroundColor) {
        int w = matrix.getWidth();
        int h = matrix.getHeight();
        int[] pixels = new int[w * h];
        for (int y = 0; y < h; y++) {
            int row = y * w;
            for (int x = 0; x < w; x++) {
                pixels[row + x] = matrix.get(x, y) ? moduleColor : backgroundColor;
            }
        }
        return pixels;
    }

    private static byte[] renderNv21(BitMatrix matrix, int frameW, int frameH, int rotateDegrees, boolean inverted) {
        byte[] nv21 = new byte[frameW * frameH * 3 / 2];
        byte bgY = (byte) (inverted ? 20 : 240);
        byte fgY = (byte) (inverted ? 240 : 16);
        Arrays.fill(nv21, 0, frameW * frameH, bgY);
        Arrays.fill(nv21, frameW * frameH, nv21.length, (byte) 128);

        int mw = matrix.getWidth();
        int mh = matrix.getHeight();
        int offsetX = (frameW - mw) / 2;
        int offsetY = (frameH - mh) / 2;
        for (int y = 0; y < mh; y++) {
            for (int x = 0; x < mw; x++) {
                int rx;
                int ry;
                switch (rotateDegrees) {
                    case 90:
                        rx = mh - 1 - y;
                        ry = x;
                        break;
                    case 180:
                        rx = mw - 1 - x;
                        ry = mh - 1 - y;
                        break;
                    case 270:
                        rx = y;
                        ry = mw - 1 - x;
                        break;
                    default:
                        rx = x;
                        ry = y;
                        break;
                }
                int fx = offsetX + rx;
                int fy = offsetY + ry;
                if (fx >= 0 && fx < frameW && fy >= 0 && fy < frameH) {
                    nv21[fy * frameW + fx] = matrix.get(x, y) ? fgY : bgY;
                }
            }
        }
        return nv21;
    }

    private static String readUtf8(Path path) throws Exception {
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }
}
