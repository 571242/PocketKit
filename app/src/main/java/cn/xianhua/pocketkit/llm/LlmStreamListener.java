package cn.xianhua.pocketkit.llm;

/**
 * Listener for incremental SSE streaming chat completion callbacks.
 *
 * <p>Callbacks are invoked on the streaming worker thread. Exactly one terminal callback
 * ({@link #onComplete}, {@link #onError}, or {@link #onCancelled}) is invoked per call.
 */
public interface LlmStreamListener {

    /** Invoked for each non-empty {@code choices[0].delta.content} chunk. */
    void onDelta(String textDelta);

    /** Invoked for each non-empty {@code choices[0].delta.reasoning_content} chunk. */
    default void onReasoningDelta(String reasoningDelta) {
    }

    /** Invoked once when the stream finishes normally. */
    void onComplete(LlmResponse response);

    /** Invoked once when the request or stream fails. */
    void onError(LlmError error);

    /** Invoked once when the stream is stopped via {@link LlmCall#cancel()}. */
    default void onCancelled() {
    }
}
