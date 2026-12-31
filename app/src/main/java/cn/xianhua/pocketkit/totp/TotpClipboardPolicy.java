package cn.xianhua.pocketkit.totp;

/**
 * Pure-Java decision policy for sensitive TOTP clipboard writes and conditional auto-clearing.
 *
 * <p>Accounts for:
 * <ul>
 *   <li>API 33+ {@code ClipDescription.EXTRA_IS_SENSITIVE = true}</li>
 *   <li>API 28+ {@code ClipboardManager.clearPrimaryClip()} vs API 26-27 empty plain-text fallback</li>
 *   <li>Android 10+ (API 29+) background clipboard restriction where {@code getPrimaryClip()}
 *       returns {@code null} when unfocused — never overwriting an unverifiable user clip.</li>
 * </ul>
 */
public final class TotpClipboardPolicy {

    public static final long DEFAULT_CLEAR_DELAY_MS = 30_000L;
    public static final int API_CLEAR_PRIMARY_CLIP = 28;
    public static final int API_EXTRA_IS_SENSITIVE = 33;

    public enum ClearAction {
        /** Clipboard could not be read (e.g. API 29+ unfocused background); do not overwrite. */
        SKIP_UNVERIFIABLE,
        /** Clipboard currently holds a different value; preserve the user's newer clip. */
        SKIP_MISMATCH,
        /** Clipboard still matches the copied TOTP code on API 28+; call clearPrimaryClip(). */
        CLEAR_PRIMARY_CLIP,
        /** Clipboard still matches the copied TOTP code on API 26-27; overwrite with empty text. */
        OVERWRITE_EMPTY_TEXT
    }

    private TotpClipboardPolicy() {
    }

    /**
     * Returns {@code true} on API 33+ where {@code ClipDescription.EXTRA_IS_SENSITIVE} is supported.
     */
    public static boolean shouldMarkSensitive(int sdkInt) {
        return sdkInt >= API_EXTRA_IS_SENSITIVE;
    }

    /**
     * Decides whether and how to clear the clipboard when the 30-second timer fires.
     *
     * @param currentClipText text from {@code getPrimaryClip().getItemAt(0).getText()}, or {@code null}
     *                        if the clipboard is empty or unreadable (e.g. API 29+ background restriction).
     * @param expectedCode    the TOTP code that was copied by this Activity.
     * @param sdkInt          current Android {@code Build.VERSION.SDK_INT}.
     */
    public static ClearAction decideClearAction(
            CharSequence currentClipText,
            String expectedCode,
            int sdkInt) {
        if (expectedCode == null || expectedCode.isEmpty()) {
            return ClearAction.SKIP_MISMATCH;
        }
        if (currentClipText == null) {
            return ClearAction.SKIP_UNVERIFIABLE;
        }
        if (!expectedCode.contentEquals(currentClipText)) {
            return ClearAction.SKIP_MISMATCH;
        }
        return sdkInt >= API_CLEAR_PRIMARY_CLIP
                ? ClearAction.CLEAR_PRIMARY_CLIP
                : ClearAction.OVERWRITE_EMPTY_TEXT;
    }
}
