package cn.xianhua.pocketkit.vault;

import android.content.Context;
import android.graphics.Bitmap;
import android.net.Uri;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.LuminanceSource;
import com.google.zxing.MultiFormatReader;
import com.google.zxing.NotFoundException;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.RGBLuminanceSource;
import com.google.zxing.Result;
import com.google.zxing.common.GlobalHistogramBinarizer;
import com.google.zxing.common.HybridBinarizer;

import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.Map;

import cn.xianhua.pocketkit.media.Cancel;
import cn.xianhua.pocketkit.media.ImageIo;

/**
 * Fully offline ZXing QR code decoder isolated from ML Kit for TOTP vault enrollment.
 *
 * <p>Decodes both live camera NV21 frames (via {@link PlanarYUVLuminanceSource}) and
 * static images (via {@link ImageIo#decode} and {@link RGBLuminanceSource}), with automatic
 * luminance inversion fallback for dark-mode screens and screenshots.
 *
 * <p>Never invokes ML Kit barcode classes and contains no static Android API calls.
 */
public final class TotpQrDecoder {

    private final MultiFormatReader reader;

    public TotpQrDecoder() {
        this.reader = new MultiFormatReader();
        this.reader.setHints(createHints());
    }

    private static Map<DecodeHintType, Object> createHints() {
        Map<DecodeHintType, Object> hints = new EnumMap<>(DecodeHintType.class);
        hints.put(DecodeHintType.POSSIBLE_FORMATS, Collections.singletonList(BarcodeFormat.QR_CODE));
        hints.put(DecodeHintType.TRY_HARDER, Boolean.TRUE);
        hints.put(DecodeHintType.CHARACTER_SET, "UTF-8");
        return hints;
    }

    /**
     * Decodes a QR code from a camera NV21 planar YUV frame on a single background worker thread.
     * Returns the decoded text, or {@code null} if no QR code is detected in the frame.
     */
    public String decodeNv21(byte[] nv21, int width, int height) {
        if (nv21 == null || width <= 0 || height <= 0) {
            return null;
        }
        long yPlaneBytes = (long) width * (long) height;
        if (yPlaneBytes <= 0 || nv21.length < yPlaneBytes) {
            return null;
        }
        PlanarYUVLuminanceSource fullSource = new PlanarYUVLuminanceSource(
                nv21, width, height, 0, 0, width, height, false);
        String decoded = decodeLuminanceWithFallback(fullSource);
        if (decoded != null) {
            return decoded;
        }
        // If full frame missed due to busy surrounding edges, try a centered square crop.
        int side = Math.min(width, height);
        int cropSize = Math.max(1, (int) (side * 0.78f));
        if (cropSize < width || cropSize < height) {
            int left = (width - cropSize) / 2;
            int top = (height - cropSize) / 2;
            PlanarYUVLuminanceSource centerSource = new PlanarYUVLuminanceSource(
                    nv21, width, height, left, top, cropSize, cropSize, false);
            return decodeLuminanceWithFallback(centerSource);
        }
        return null;
    }

    /**
     * Decodes a QR code from ARGB_8888 pixel data, including dark-mode inverted screenshots.
     * Returns the decoded text, or {@code null} if no QR code is found.
     */
    public String decodeRgbPixels(int[] pixels, int width, int height) {
        if (pixels == null || width <= 0 || height <= 0) {
            return null;
        }
        long total = (long) width * (long) height;
        if (total <= 0 || pixels.length < total) {
            return null;
        }
        RGBLuminanceSource source = new RGBLuminanceSource(width, height, pixels);
        return decodeLuminanceWithFallback(source);
    }

    /**
     * Decodes a QR code from an Android {@link Bitmap} without recycling the caller's bitmap.
     * Zeroes the temporary pixel array in a {@code finally} block.
     */
    public String decodeBitmap(Bitmap bitmap) {
        if (bitmap == null || bitmap.isRecycled()) {
            return null;
        }
        int width = bitmap.getWidth();
        int height = bitmap.getHeight();
        if (width <= 0 || height <= 0) {
            return null;
        }
        int[] pixels = new int[width * height];
        try {
            bitmap.getPixels(pixels, 0, width, 0, 0, width, height);
            return decodeRgbPixels(pixels, width, height);
        } finally {
            Arrays.fill(pixels, 0);
        }
    }

    /**
     * Loads a user-picked SAF image URI bounded by {@link ImageIo#DEFAULT_MAX_PIXELS},
     * decodes any QR code offline via ZXing, and recycles the bitmap in {@code finally}.
     */
    public String decodeImageUri(Context context, Uri uri, Cancel cancel) throws IOException {
        Cancel effectiveCancel = cancel == null ? new Cancel() : cancel;
        Bitmap bitmap = null;
        try {
            bitmap = ImageIo.decode(
                    context,
                    uri,
                    ImageIo.DEFAULT_MAX_PIXELS,
                    true,
                    false,
                    effectiveCancel);
            effectiveCancel.check();
            return decodeBitmap(bitmap);
        } finally {
            if (bitmap != null && !bitmap.isRecycled()) {
                bitmap.recycle();
            }
        }
    }

    private String decodeLuminanceWithFallback(LuminanceSource source) {
        String text = tryDecode(new BinaryBitmap(new HybridBinarizer(source)));
        if (text != null) {
            return text;
        }
        // Fallback for dark-mode screenshots or inverted QR codes (light modules on dark background).
        LuminanceSource inverted = source.invert();
        text = tryDecode(new BinaryBitmap(new HybridBinarizer(inverted)));
        if (text != null) {
            return text;
        }
        // Secondary fallback with GlobalHistogramBinarizer for low-contrast captures.
        text = tryDecode(new BinaryBitmap(new GlobalHistogramBinarizer(source)));
        if (text != null) {
            return text;
        }
        return tryDecode(new BinaryBitmap(new GlobalHistogramBinarizer(inverted)));
    }

    private String tryDecode(BinaryBitmap bitmap) {
        try {
            Result result = reader.decodeWithState(bitmap);
            return result == null ? null : result.getText();
        } catch (NotFoundException ignored) {
            return null;
        } catch (RuntimeException ignored) {
            return null;
        } finally {
            reader.reset();
        }
    }
}
