package cn.xianhua.pocketkit.device;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;

import cn.xianhua.pocketkit.TestPaths;

public class AnimeSearchToolTest {

    @Test
    public void detectImageMimeRecognizesMagicBytes() {
        byte[] png = new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00};
        byte[] jpeg = new byte[]{(byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0};
        byte[] webp = new byte[]{'R', 'I', 'F', 'F', 0x24, 0x00, 0x00, 0x00, 'W', 'E', 'B', 'P', 'V', 'P', '8', ' '};
        byte[] gif89 = new byte[]{'G', 'I', 'F', '8', '9', 'a', 0x01, 0x00};
        byte[] gif87 = new byte[]{'G', 'I', 'F', '8', '7', 'a', 0x01, 0x00};

        assertEquals("image/png", AnimeSearchTool.detectImageMime(png, null));
        assertEquals("image/jpeg", AnimeSearchTool.detectImageMime(jpeg, "image/png"));
        assertEquals("image/webp", AnimeSearchTool.detectImageMime(webp, null));
        assertEquals("image/gif", AnimeSearchTool.detectImageMime(gif89, null));
        assertEquals("image/gif", AnimeSearchTool.detectImageMime(gif87, null));
    }

    @Test
    public void detectImageMimeFallsBackToUriMetadataThenImageJpeg() {
        byte[] unknown = new byte[]{0x00, 0x01, 0x02, 0x03};
        byte[] truncated = new byte[]{(byte) 0x89, 0x50};

        assertEquals("image/avif", AnimeSearchTool.detectImageMime(unknown, "image/avif"));
        assertEquals("image/png", AnimeSearchTool.detectImageMime(truncated, " IMAGE/PNG "));
        assertEquals("image/jpeg", AnimeSearchTool.detectImageMime(unknown, "image/*"));
        assertEquals("image/jpeg", AnimeSearchTool.detectImageMime(unknown, "application/octet-stream"));
        assertEquals("image/jpeg", AnimeSearchTool.detectImageMime(unknown, null));
        assertEquals("image/jpeg", AnimeSearchTool.detectImageMime(new byte[0], null));
        assertEquals("image/jpeg", AnimeSearchTool.detectImageMime(null, null));
    }

    @Test
    public void formatSizeLimitMessageFormatsChineseMessageWithAndWithoutActualSize() {
        long max = AnimeSearchTool.MAX_UPLOAD_BYTES;
        String withActual = AnimeSearchTool.formatSizeLimitMessage(10L * 1024 * 1024, max);
        assertTrue(withActual.contains("图片太大（10.0 MB）"));
        assertTrue(withActual.contains("超过单次上传上限 8.0 MB"));
        assertTrue(withActual.contains("请先裁剪或压缩后再试"));

        String withoutActual = AnimeSearchTool.formatSizeLimitMessage(-1L, max);
        assertTrue(withoutActual.contains("图片太大，超过单次上传上限 8.0 MB"));
        assertTrue(withoutActual.contains("请先裁剪或压缩后再试"));
    }

    @Test
    public void readBytesBoundedStopsReadingEarlyOnOversizedStream() throws Exception {
        byte[] exact = new byte[]{1, 2, 3, 4};
        assertArrayEquals(exact,
                AnimeSearchTool.readBytesBounded(new ByteArrayInputStream(exact), 4, 4));

        // Stream claiming to have 10 MB of data with a 1024-byte limit must stop early.
        final AtomicInteger totalRead = new AtomicInteger();
        InputStream huge = new InputStream() {
            private int remaining = 10 * 1024 * 1024;

            @Override
            public int read() {
                if (remaining <= 0) return -1;
                remaining--;
                totalRead.incrementAndGet();
                return 0x2A;
            }

            @Override
            public int read(byte[] b, int off, int len) {
                if (remaining <= 0) return -1;
                int n = Math.min(len, Math.min(remaining, 1024));
                remaining -= n;
                totalRead.addAndGet(n);
                return n;
            }
        };

        try {
            AnimeSearchTool.readBytesBounded(huge, 1024, -1L);
            fail("Expected ImageTooLargeException");
        } catch (AnimeSearchTool.ImageTooLargeException ex) {
            assertEquals(1024L, ex.maxBytes);
            assertTrue("Must stop reading early instead of draining 10 MB", totalRead.get() <= 2048);
            assertTrue(ex.getMessage().contains("超过单次上传上限"));
        }
    }

    @Test
    public void readBytesBoundedFailsFastWhenDeclaredSizeExceedsLimit() throws Exception {
        final AtomicInteger calls = new AtomicInteger();
        InputStream neverRead = new InputStream() {
            @Override
            public int read() throws IOException {
                calls.incrementAndGet();
                return -1;
            }
        };
        try {
            AnimeSearchTool.readBytesBounded(neverRead, 1024, 2048L);
            fail("Expected ImageTooLargeException");
        } catch (AnimeSearchTool.ImageTooLargeException ex) {
            assertEquals(2048L, ex.actualBytes);
            assertEquals(1024L, ex.maxBytes);
            assertEquals(0, calls.get());
        }
    }

    @Test
    public void animeSearchToolAndBaseToolActivityContractsHold() throws Exception {
        Path root = TestPaths.repoRoot();
        String animeSrc = new String(Files.readAllBytes(
                root.resolve("app/src/main/java/cn/xianhua/pocketkit/device/AnimeSearchTool.java")),
                StandardCharsets.UTF_8);
        assertTrue("Must guard dialog and UI callbacks with isFinishing/isDestroyed",
                animeSrc.contains("isFinishing() || activity.isDestroyed()"));
        assertTrue("Must wrap response InputStream in try-with-resources",
                animeSrc.contains("try (InputStream in = status >= 400"));
        assertFalse("Must not call ui.note on cancel/pick callbacks",
                animeSrc.contains("ui.note(\"已取消选择"));

        String baseSrc = new String(Files.readAllBytes(
                root.resolve("app/src/main/java/cn/xianhua/pocketkit/BaseToolActivity.java")),
                StandardCharsets.UTF_8);
        assertTrue("BaseToolActivity must keep output text selectable",
                baseSrc.contains("output.setTextIsSelectable(true)"));
        assertTrue("BaseToolActivity must linkify web URLs on output",
                baseSrc.contains("Linkify.WEB_URLS"));
        assertTrue("BaseToolActivity must subclass ArrowKeyMovementMethod for selectable links",
                baseSrc.contains("extends ArrowKeyMovementMethod"));
        assertTrue("BaseToolActivity must guard link clicks against ActivityNotFoundException",
                baseSrc.contains("catch (ActivityNotFoundException noBrowser)"));
        assertTrue("BaseToolActivity must verify horizontal line bounds before opening links",
                baseSrc.contains("layout.getLineLeft(line)") && baseSrc.contains("layout.getLineRight(line)"));
        assertFalse("BaseToolActivity must not overwrite movement method with LinkMovementMethod.getInstance()",
                baseSrc.contains("LinkMovementMethod.getInstance()"));
        assertTrue("BaseToolActivity must preserve copyOutputBtn full-text copy",
                baseSrc.contains("copyOutputToClipboard()"));
    }
}
