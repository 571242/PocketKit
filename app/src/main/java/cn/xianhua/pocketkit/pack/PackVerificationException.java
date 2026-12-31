package cn.xianhua.pocketkit.pack;

/**
 * 独立 `.apk` 插件校验、暂存、类加载或资源桥接失败异常（fail-closed）。
 */
public final class PackVerificationException extends Exception {
    public enum Code {
        FILE_MISSING,
        INVALID_ARCHIVE,
        SIGNATURE_MISSING,
        SIGNATURE_UNTRUSTED,
        SHA256_MISMATCH,
        MANIFEST_MISSING,
        MANIFEST_INVALID,
        STAGING_FAILED,
        CLASSLOADER_FAILED,
        RESOURCE_LOAD_FAILED,
        TOOL_NOT_FOUND
    }

    public final Code code;

    public PackVerificationException(Code code, String message) {
        super(message);
        this.code = code;
    }

    public PackVerificationException(Code code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }
}
