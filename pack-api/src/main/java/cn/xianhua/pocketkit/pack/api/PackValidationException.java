package cn.xianhua.pocketkit.pack.api;

/**
 * 插件清单（{@code assets/pack-manifest.json}）解析或兼容性校验失败异常。
 */
public final class PackValidationException extends Exception {
    public enum Code {
        MALFORMED_JSON,
        MISSING_FIELD,
        INVALID_PACK_ID,
        INVALID_PACK_VERSION,
        UNSUPPORTED_API_VERSION,
        BASE_VERSION_TOO_OLD,
        EMPTY_TOOLS,
        DUPLICATE_TOOL_ID,
        INVALID_ENTRY_CLASS
    }

    public final Code code;

    public PackValidationException(Code code, String message) {
        super(message);
        this.code = code;
    }

    public PackValidationException(Code code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }
}
