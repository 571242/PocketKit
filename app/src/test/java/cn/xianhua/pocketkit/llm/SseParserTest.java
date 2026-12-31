package cn.xianhua.pocketkit.llm;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.PipedReader;
import java.io.PipedWriter;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;

public final class SseParserTest {

    @Test
    public void parsesIncrementalDeltasReasoningCommentsAndDoneSentinel() throws Exception {
        String sse = "\uFEFF"
                + ": keep-alive\n\n"
                + "event: message\n"
                + "data: {\"id\":\"chatcmpl-1\",\"model\":\"gpt-4o-mini\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":null},\"finish_reason\":null}]}\n\n"
                + ": OPENROUTER PROCESSING\n"
                + "data: {\"id\":\"chatcmpl-1\",\"model\":\"gpt-4o-mini\",\"choices\":[{\"index\":0,\"delta\":{\"reasoning_content\":\"Thinking...\"},\"finish_reason\":null}]}\n\n"
                + "data: {\"id\":\"chatcmpl-1\",\"model\":\"gpt-4o-mini\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Hello\"},\"finish_reason\":null}]}\n\n"
                + "data:{\"id\":\"chatcmpl-1\",\"model\":\"gpt-4o-mini\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\", world!\"},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":4,\"total_tokens\":14}}\n\n"
                + "data: [DONE]\n\n"
                + "data: {not valid json after DONE should never be parsed}\n\n";

        List<String> deltas = new ArrayList<>();
        List<String> reasoning = new ArrayList<>();
        LlmStreamListener listener = new LlmStreamListener() {
            @Override
            public void onDelta(String textDelta) {
                deltas.add(textDelta);
            }

            @Override
            public void onReasoningDelta(String reasoningDelta) {
                reasoning.add(reasoningDelta);
            }

            @Override
            public void onComplete(LlmResponse response) {
            }

            @Override
            public void onError(LlmError error) {
            }
        };

        SseParser.ParseResult result = SseParser.parse(
                new BufferedReader(new StringReader(sse)),
                listener,
                () -> false,
                "sk-test-secret");

        assertFalse(result.isCancelled());
        assertNull(result.getError());
        assertNotNull(result.getResponse());
        assertEquals(Arrays.asList("Hello", ", world!"), deltas);
        assertEquals(Collections.singletonList("Thinking..."), reasoning);
        assertEquals("chatcmpl-1", result.getResponse().getId());
        assertEquals("gpt-4o-mini", result.getResponse().getModel());
        assertEquals("Hello, world!", result.getResponse().getContent());
        assertEquals("Thinking...", result.getResponse().getReasoningContent());
        assertEquals("stop", result.getResponse().getFinishReason());
        assertEquals(new LlmUsage(10, 4, 14), result.getResponse().getUsage());
    }

    @Test
    public void emitsDeltasIncrementallyAcrossSplitChunksWithoutBufferingFullStream() throws Exception {
        PipedWriter writer = new PipedWriter();
        PipedReader pipedReader = new PipedReader(writer);
        CountDownLatch firstDeltaReceived = new CountDownLatch(1);
        CountDownLatch parserFinished = new CountDownLatch(1);
        List<String> deltas = Collections.synchronizedList(new ArrayList<>());
        AtomicReference<SseParser.ParseResult> resultRef = new AtomicReference<>();

        Thread readerThread = new Thread(() -> {
            try (BufferedReader br = new BufferedReader(pipedReader)) {
                resultRef.set(SseParser.parse(br, new LlmStreamListener() {
                    @Override
                    public void onDelta(String textDelta) {
                        deltas.add(textDelta);
                        firstDeltaReceived.countDown();
                    }

                    @Override
                    public void onComplete(LlmResponse response) {
                    }

                    @Override
                    public void onError(LlmError error) {
                    }
                }, () -> false, null));
            } catch (IOException ex) {
                throw new RuntimeException(ex);
            } finally {
                parserFinished.countDown();
            }
        });
        readerThread.setDaemon(true);
        readerThread.start();

        // Write first event split across two writes before the stream closes.
        writer.write("data: {\"choices\":[{\"delta\":");
        writer.flush();
        writer.write("{\"content\":\"part-1\"}}]}\n\n");
        writer.flush();

        assertTrue("First delta should be emitted before stream finishes",
                firstDeltaReceived.await(2, TimeUnit.SECONDS));
        assertEquals(Collections.singletonList("part-1"), deltas);

        // Now send second multi-line data event and [DONE].
        writer.write("data: {\"choices\":[{\"delta\":\n");
        writer.write("data: {\"content\":\"part-2\"}}]}\n\n");
        writer.write("data: [DONE]\n\n");
        writer.flush();
        writer.close();

        assertTrue(parserFinished.await(2, TimeUnit.SECONDS));
        SseParser.ParseResult result = resultRef.get();
        assertNotNull(result);
        assertNull(result.getError());
        assertEquals("part-1part-2", result.getResponse().getContent());
    }

    @Test
    public void stopsWhenCancelledMidStream() throws Exception {
        String sse = "data: {\"choices\":[{\"delta\":{\"content\":\"one\"}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{\"content\":\"two\"}}]}\n\n"
                + "data: [DONE]\n\n";

        AtomicBoolean cancelled = new AtomicBoolean(false);
        List<String> deltas = new ArrayList<>();
        SseParser.ParseResult result = SseParser.parse(
                new BufferedReader(new StringReader(sse)),
                new LlmStreamListener() {
                    @Override
                    public void onDelta(String textDelta) {
                        deltas.add(textDelta);
                        cancelled.set(true);
                    }

                    @Override
                    public void onComplete(LlmResponse response) {
                    }

                    @Override
                    public void onError(LlmError error) {
                    }
                },
                cancelled::get,
                null);

        assertTrue(result.isCancelled());
        assertEquals(Collections.singletonList("one"), deltas);
    }

    @Test
    public void redactsApiKeyFromInStreamErrorPayload() throws Exception {
        String secret = "sk-live-super-secret-987654";
        String sse = "data: {\"error\":{\"message\":\"Invalid key " + secret + "\",\"code\":\"invalid_api_key\"}}\n\n";

        SseParser.ParseResult result = SseParser.parse(
                new BufferedReader(new StringReader(sse)),
                null,
                () -> false,
                secret);

        assertFalse(result.isCancelled());
        assertNotNull(result.getError());
        assertEquals("invalid_api_key", result.getError().getProviderCode());
        assertFalse("API key must never appear in error message",
                result.getError().getMessage().contains(secret));
        assertTrue(result.getError().getMessage().contains("[REDACTED]"));
    }
}
