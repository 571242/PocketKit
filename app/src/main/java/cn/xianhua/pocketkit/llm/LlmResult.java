package cn.xianhua.pocketkit.llm;

import java.util.Objects;

/** Immutable result wrapper holding either a value or a typed {@link LlmError}. */
public final class LlmResult<T> {

    private final T value;
    private final LlmError error;

    private LlmResult(T value, LlmError error) {
        this.value = value;
        this.error = error;
    }

    public static <T> LlmResult<T> ok(T value) {
        return new LlmResult<>(Objects.requireNonNull(value, "value"), null);
    }

    public static <T> LlmResult<T> failure(LlmError error) {
        return new LlmResult<>(null, Objects.requireNonNull(error, "error"));
    }

    public boolean isOk() {
        return error == null;
    }

    public T getValue() {
        return value;
    }

    public LlmError getError() {
        return error;
    }

    @Override
    public String toString() {
        return isOk() ? "LlmResult{ok=" + value + '}' : "LlmResult{error=" + error + '}';
    }
}
