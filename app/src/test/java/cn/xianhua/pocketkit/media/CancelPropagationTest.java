package cn.xianhua.pocketkit.media;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

import cn.xianhua.pocketkit.media.video.PcmTimeStretcher;

import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class CancelPropagationTest {

    @Test
    public void cancelStopsMediaIoCopyAndReportsProgressBeforeCancel() throws Exception {
        byte[] data = new byte[256 * 1024];
        Cancel cancel = new Cancel();
        List<Long> reported = new ArrayList<>();

        try {
            MediaIo.copy(
                    new ByteArrayInputStream(data),
                    new ByteArrayOutputStream(),
                    cancel,
                    data.length,
                    total -> {
                        reported.add(total);
                        if (total >= 64 * 1024) {
                            cancel.cancel();
                        }
                    });
            fail("Expected Cancel.Stop");
        } catch (Cancel.Stop expected) {
            assertTrue("Expected at least one progress callback before cancel", !reported.isEmpty());
            assertTrue("Should stop before reading entire stream", reported.get(reported.size() - 1) < data.length);
        }
    }

    @Test
    public void cancelStopsPcmTimeStretcherPromptly() {
        Cancel cancel = new Cancel();
        cancel.cancel();
        PcmTimeStretcher stretcher = new PcmTimeStretcher(44100, 2, 1.5f);
        try {
            stretcher.feed(new short[4096], 0, 2048, cancel);
            fail("Expected Cancel.Stop");
        } catch (Cancel.Stop expected) {
            // Expected
        }
    }
}
