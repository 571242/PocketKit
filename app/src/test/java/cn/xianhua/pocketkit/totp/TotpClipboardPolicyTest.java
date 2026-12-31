package cn.xianhua.pocketkit.totp;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Verifies {@link TotpClipboardPolicy} across API levels and Android 10+ background restrictions.
 */
public class TotpClipboardPolicyTest {

    @Test
    public void sensitivityExtraEnabledOnlyOnApi33AndAbove() {
        assertFalse(TotpClipboardPolicy.shouldMarkSensitive(26));
        assertFalse(TotpClipboardPolicy.shouldMarkSensitive(32));
        assertTrue(TotpClipboardPolicy.shouldMarkSensitive(33));
        assertTrue(TotpClipboardPolicy.shouldMarkSensitive(36));
    }

    @Test
    public void matchingClipUsesClearPrimaryClipOnApi28Plus() {
        assertEquals(
                TotpClipboardPolicy.ClearAction.CLEAR_PRIMARY_CLIP,
                TotpClipboardPolicy.decideClearAction("287082", "287082", 28));
        assertEquals(
                TotpClipboardPolicy.ClearAction.CLEAR_PRIMARY_CLIP,
                TotpClipboardPolicy.decideClearAction("287082", "287082", 36));
    }

    @Test
    public void matchingClipUsesEmptyTextFallbackOnApi26To27() {
        assertEquals(
                TotpClipboardPolicy.ClearAction.OVERWRITE_EMPTY_TEXT,
                TotpClipboardPolicy.decideClearAction("287082", "287082", 26));
        assertEquals(
                TotpClipboardPolicy.ClearAction.OVERWRITE_EMPTY_TEXT,
                TotpClipboardPolicy.decideClearAction("287082", "287082", 27));
    }

    @Test
    public void nonMatchingClipIsPreserved() {
        assertEquals(
                TotpClipboardPolicy.ClearAction.SKIP_MISMATCH,
                TotpClipboardPolicy.decideClearAction("user copied something else", "287082", 34));
    }

    @Test
    public void nullClipOnBackgroundApi29PlusSkipsWithoutOverwriting() {
        assertEquals(
                TotpClipboardPolicy.ClearAction.SKIP_UNVERIFIABLE,
                TotpClipboardPolicy.decideClearAction(null, "287082", 29));
        assertEquals(
                TotpClipboardPolicy.ClearAction.SKIP_UNVERIFIABLE,
                TotpClipboardPolicy.decideClearAction(null, "287082", 36));
    }
}
