package cn.xianhua.pocketkit.llm;

import java.io.BufferedReader;
import java.io.IOException;
import java.util.function.BooleanSupplier;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Incremental Server-Sent Events ({@code text/event-stream}) parser for OpenAI-compatible chat
 * completion streams.
 *
 * <p>Reads line by line from a {@link BufferedReader} without buffering the full HTTP response,
 * skips comment lines ({@code : ...}), extracts {@code choices[0].delta.content} and optional
 * {@code choices[0].delta.reasoning_content}, and terminates on {@code data: [DONE]}.
 */
public final class SseParser {

    /** Terminal outcome of parsing an SSE stream. */
    public static final class ParseResult {
        private final LlmResponse response;
        private final LlmError error;
        private final boolean cancelled;

        private ParseResult(LlmResponse response, LlmError error, boolean cancelled) {
            this.response = response;
            this.error = error;
            this.cancelled = cancelled;
        }

        static ParseResult completed(LlmResponse response) {
            return new ParseResult(response, null, false);
        }

        static ParseResult failed(LlmError error) {
            return new ParseResult(null, error, false);
        }

        static ParseResult cancelled() {
            return new ParseResult(null, null, true);
        }

        public LlmResponse getResponse() {
            return response;
        }

        public LlmError getError() {
            return error;
        }

        public boolean isCancelled() {
            return cancelled;
        }
    }

    private SseParser() {
    }

    /**
     * Parses an OpenAI-compatible SSE stream incrementally, emitting deltas to {@code listener} as
     * each event arrives.
     *
     * <p>This method invokes {@link LlmStreamListener#onDelta(String)} and
     * {@link LlmStreamListener#onReasoningDelta(String)} during parsing, and returns a
     * {@link ParseResult} so the caller can dispatch the single terminal callback cleanly.
     */
    public static ParseResult parse(
            BufferedReader reader,
            LlmStreamListener listener,
            BooleanSupplier isCancelled,
            String apiKey) throws IOException {
        if (reader == null) {
            return ParseResult.failed(LlmError.parseError("Response stream is null", apiKey));
        }

        BooleanSupplier cancelledCheck = isCancelled != null ? isCancelled : () -> false;
        StringBuilder eventData = new StringBuilder();
        StringBuilder contentBuilder = new StringBuilder();
        StringBuilder reasoningBuilder = new StringBuilder();
        StreamState state = new StreamState();

        boolean firstLine = true;
        String line;
        while (!cancelledCheck.getAsBoolean() && (line = reader.readLine()) != null) {
            if (firstLine) {
                firstLine = false;
                if (!line.isEmpty() && line.charAt(0) == '\uFEFF') {
                    line = line.substring(1);
                }
            }

            if (line.isEmpty()) {
                if (eventData.length() > 0) {
                    EventOutcome outcome = dispatchEvent(
                            eventData.toString(),
                            listener,
                            cancelledCheck,
                            contentBuilder,
                            reasoningBuilder,
                            state,
                            apiKey);
                    eventData.setLength(0);
                    if (outcome.stop) {
                        if (outcome.cancelled) {
                            return ParseResult.cancelled();
                        }
                        if (outcome.error != null) {
                            return ParseResult.failed(outcome.error);
                        }
                        return ParseResult.completed(state.toResponse(contentBuilder, reasoningBuilder));
                    }
                }
                continue;
            }

            // SSE comment / keep-alive line (starts with ':').
            if (line.charAt(0) == ':') {
                continue;
            }

            if (line.startsWith("data:")) {
                String value = line.substring(5);
                if (!value.isEmpty() && value.charAt(0) == ' ') {
                    value = value.substring(1);
                }
                if (eventData.length() > 0) {
                    eventData.append('\n');
                }
                eventData.append(value);
            }
            // Other SSE fields (event:, id:, retry:) are ignored.
        }

        if (cancelledCheck.getAsBoolean()) {
            return ParseResult.cancelled();
        }

        // Flush any trailing event that ended at EOF without a final blank line.
        if (eventData.length() > 0) {
            EventOutcome outcome = dispatchEvent(
                    eventData.toString(),
                    listener,
                    cancelledCheck,
                    contentBuilder,
                    reasoningBuilder,
                    state,
                    apiKey);
            if (outcome.cancelled) {
                return ParseResult.cancelled();
            }
            if (outcome.error != null) {
                return ParseResult.failed(outcome.error);
            }
        }

        return ParseResult.completed(state.toResponse(contentBuilder, reasoningBuilder));
    }

    private static EventOutcome dispatchEvent(
            String payload,
            LlmStreamListener listener,
            BooleanSupplier cancelledCheck,
            StringBuilder contentBuilder,
            StringBuilder reasoningBuilder,
            StreamState state,
            String apiKey) {
        if (cancelledCheck.getAsBoolean()) {
            return EventOutcome.cancelled();
        }

        String trimmed = payload.trim();
        if (trimmed.isEmpty()) {
            return EventOutcome.CONTINUE;
        }
        if ("[DONE]".equals(trimmed)) {
            return EventOutcome.DONE;
        }

        JSONObject json;
        try {
            json = new JSONObject(trimmed);
        } catch (JSONException ex) {
            return EventOutcome.error(LlmError.fromException(ex, apiKey));
        }

        JSONObject errorObj = json.optJSONObject("error");
        if (errorObj != null) {
            return EventOutcome.error(LlmError.fromProviderErrorJson(errorObj, 0, apiKey));
        }

        String id = JsonSupport.optNullableString(json, "id");
        if (id != null && !id.isEmpty()) {
            state.id = id;
        }
        String model = JsonSupport.optNullableString(json, "model");
        if (model != null && !model.isEmpty()) {
            state.model = model;
        }

        JSONObject usageObj = json.optJSONObject("usage");
        if (usageObj != null) {
            state.usage = LlmUsage.fromJson(usageObj);
        }

        JSONArray choices = json.optJSONArray("choices");
        if (choices != null && choices.length() > 0) {
            JSONObject firstChoice = choices.optJSONObject(0);
            if (firstChoice != null) {
                String finishReason = JsonSupport.optNullableString(firstChoice, "finish_reason");
                if (finishReason != null && !finishReason.isEmpty()) {
                    state.finishReason = finishReason;
                }

                JSONObject delta = firstChoice.optJSONObject("delta");
                if (delta != null) {
                    String reasoning = JsonSupport.optNullableString(delta, "reasoning_content");
                    if (reasoning != null && !reasoning.isEmpty()) {
                        reasoningBuilder.append(reasoning);
                        if (listener != null && !cancelledCheck.getAsBoolean()) {
                            listener.onReasoningDelta(reasoning);
                        }
                    }

                    String content = JsonSupport.optNullableString(delta, "content");
                    if (content != null && !content.isEmpty()) {
                        contentBuilder.append(content);
                        if (listener != null && !cancelledCheck.getAsBoolean()) {
                            listener.onDelta(content);
                        }
                    }
                }
            }
        }

        return cancelledCheck.getAsBoolean() ? EventOutcome.cancelled() : EventOutcome.CONTINUE;
    }

    private static final class StreamState {
        String id;
        String model;
        String finishReason;
        LlmUsage usage;

        LlmResponse toResponse(StringBuilder contentBuilder, StringBuilder reasoningBuilder) {
            return new LlmResponse(
                    id,
                    model,
                    contentBuilder.toString(),
                    reasoningBuilder.toString(),
                    finishReason,
                    usage);
        }
    }

    private static final class EventOutcome {
        static final EventOutcome CONTINUE = new EventOutcome(false, false, null);
        static final EventOutcome DONE = new EventOutcome(true, false, null);

        final boolean stop;
        final boolean cancelled;
        final LlmError error;

        private EventOutcome(boolean stop, boolean cancelled, LlmError error) {
            this.stop = stop;
            this.cancelled = cancelled;
            this.error = error;
        }

        static EventOutcome cancelled() {
            return new EventOutcome(true, true, null);
        }

        static EventOutcome error(LlmError error) {
            return new EventOutcome(true, false, error);
        }
    }
}
