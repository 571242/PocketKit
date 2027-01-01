package cn.xianhua.pocketkit.media;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;

/** Pure-Java JUnit 4 tests for {@link MediaIo#copy} and {@link Cancel}. */
public final class MediaIoTest {

    @Test
    public void copyTransfersBytesReportsProgressAndIgnoresZeroByteReads() throws Exception {
        byte[] payload = new byte[128];
        for (int i = 0; i < payload.length; i++) payload[i] = (byte) (i * 3);

        // Stream that returns 0 bytes between chunks (legal for InputStream, must not be treated as EOF).
        InputStream flaky = new InputStream() {
            int pos;
            int calls;

            @Override
            public int read() {
                return pos < payload.length ? (payload[pos++] & 0xff) : -1;
            }

            @Override
            public int read(byte[] b, int off, int len) {
                if (pos >= payload.length) return -1;
                if ((calls++ % 2) == 0) return 0;
                int n = Math.min(32, Math.min(len, payload.length - pos));
                System.arraycopy(payload, pos, b, off, n);
                pos += n;
                return n;
            }
        };

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        List<Long> totals = new ArrayList<>();
        Cancel cancel = new Cancel();

        long copied = MediaIo.copy(flaky, out, cancel, 1024, totals::add);

        assertEquals(payload.length, copied);
        assertArrayEquals(payload, out.toByteArray());
        assertEquals(4, totals.size());
        assertEquals(Long.valueOf(128L), totals.get(totals.size() - 1));
        assertFalse(cancel.isCancelled());
    }

    @Test
    public void copyEnforcesByteLimit() {
        byte[] payload = new byte[2048];
        try {
            MediaIo.copy(new ByteArrayInputStream(payload), new ByteArrayOutputStream(),
                    new Cancel(), 1024, null);
            fail("Expected IOException when exceeding limit");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("上限"));
        }
    }

    @Test
    public void copyAbortsCooperativelyOnCancel() {
        byte[] payload = new byte[128];
        Cancel cancel = new Cancel();
        cancel.cancel();
        assertTrue(cancel.isCancelled());
        try {
            MediaIo.copy(new ByteArrayInputStream(payload), new ByteArrayOutputStream(),
                    cancel, 1024, null);
            fail("Expected Cancel.Stop");
        } catch (Cancel.Stop expected) {
            assertTrue(expected.getMessage().contains("取消"));
        } catch (IOException other) {
            fail("Expected Cancel.Stop, got " + other);
        }
    }
}
