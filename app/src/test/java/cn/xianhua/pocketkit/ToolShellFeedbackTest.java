package cn.xianhua.pocketkit;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

/**
 * Pure-JVM regression tests for shared tool shell progress/scroll/share feedback,
 * LinkExtractActivity clipboard toast confirmation, flagship D07/V04 icons,
 * and StampStudioActivity IME inset clearance.
 */
public final class ToolShellFeedbackTest {

    @Test
    public void baseToolActivityOutputAndProgressHelpersWork() {
        assertFalse(BaseToolActivity.isActionableOutput(null));
        assertFalse(BaseToolActivity.isActionableOutput(""));
        assertFalse(BaseToolActivity.isActionableOutput("   \n\t "));
        assertFalse(BaseToolActivity.isActionableOutput("正在处理…"));
        assertFalse(BaseToolActivity.isActionableOutput("  正在处理…  "));
        assertTrue(BaseToolActivity.isActionableOutput("转换完成"));
        assertTrue(BaseToolActivity.isActionableOutput("未完成：参数无效"));

        assertFalse(BaseToolActivity.shouldAutoScrollOutput(""));
        assertFalse(BaseToolActivity.shouldAutoScrollOutput("正在处理…"));
        assertTrue(BaseToolActivity.shouldAutoScrollOutput("结果输出"));
        assertTrue(BaseToolActivity.shouldAutoScrollOutput("未完成：超时"));

        assertEquals("", BaseToolActivity.buildShareText(null));
        assertEquals("", BaseToolActivity.buildShareText("正在处理…"));
        assertEquals("结果输出", BaseToolActivity.buildShareText("  结果输出  "));

        assertTrue(BaseToolActivity.shouldHideProgress(1L, 1L));
        assertFalse(BaseToolActivity.shouldHideProgress(2L, 1L));
        assertTrue(BaseToolActivity.shouldHideProgress(2L, 2L));

        assertTrue(BaseToolActivity.SelectableUrlMovementMethod.isTouchWithinLineBounds(10f, 0, 100, 0f, 80f));
        assertTrue(BaseToolActivity.SelectableUrlMovementMethod.isTouchWithinLineBounds(0f, 99, 100, 0f, 80f));
        assertTrue(BaseToolActivity.SelectableUrlMovementMethod.isTouchWithinLineBounds(80f, 50, 100, 0f, 80f));
        assertFalse("Trailing whitespace past lineRight must not open link",
                BaseToolActivity.SelectableUrlMovementMethod.isTouchWithinLineBounds(80.5f, 50, 100, 0f, 80f));
        assertFalse("Leading margin before lineLeft must not open link",
                BaseToolActivity.SelectableUrlMovementMethod.isTouchWithinLineBounds(-1f, 50, 100, 0f, 80f));
        assertFalse("Touch above layout top must not open link",
                BaseToolActivity.SelectableUrlMovementMethod.isTouchWithinLineBounds(10f, -1, 100, 0f, 80f));
        assertFalse("Touch below layout height must not open link",
                BaseToolActivity.SelectableUrlMovementMethod.isTouchWithinLineBounds(10f, 100, 100, 0f, 80f));
    }

    @Test
    public void baseToolActivityShellFeedbackContractsHold() throws Exception {
        Path root = TestPaths.repoRoot();
        String src = TestPaths.readUtf8(root.resolve("app/src/main/java/cn/xianhua/pocketkit/BaseToolActivity.java"));

        assertTrue("BaseToolActivity must create a horizontal indeterminate ProgressBar",
                src.contains("android.R.attr.progressBarStyleHorizontal")
                        && src.contains("progressBar.setIndeterminate(true)")
                        && src.contains("progressBar.setVisibility(View.GONE)"));
        assertTrue("BaseToolActivity must track active background job tokens",
                src.contains("activeJobToken.incrementAndGet()")
                        && src.contains("finishBackgroundJob(token)"));
        assertTrue("BaseToolActivity must keep a ScrollView field and smooth-scroll to output",
                src.contains("private ScrollView scrollView;")
                        && src.contains("scrollView.smoothScrollTo(0, targetY)"));
        assertTrue("BaseToolActivity must add a 48dp header share button using ACTION_SEND",
                src.contains("shareOutputBtn.setText(\"分享\")")
                        && src.contains("ToolUi.touch(shareOutputBtn, dp(48))")
                        && src.contains("Intent.ACTION_SEND")
                        && src.contains("send.setType(\"text/plain\")")
                        && src.contains("Intent.createChooser(send, \"分享结果\")"));
        assertTrue("BaseToolActivity must ellipsize the page title for narrow screens",
                src.contains("title.setMaxLines(1)")
                        && src.contains("TextUtils.TruncateAt.END"));
        assertTrue("BaseToolActivity must guard UI updates with lifecycle checks",
                src.contains("isFinishing() || isDestroyed()"));
    }

    @Test
    public void linkExtractCopyShowsToastFeedback() throws Exception {
        assertEquals("已复制网页文字", LinkExtractActivity.copyFeedbackMessage("网页文字"));
        assertEquals("已复制视频", LinkExtractActivity.copyFeedbackMessage(" 视频 "));
        assertEquals("已复制到剪贴板", LinkExtractActivity.copyFeedbackMessage(null));
        assertEquals("已复制到剪贴板", LinkExtractActivity.copyFeedbackMessage("   "));

        Path root = TestPaths.repoRoot();
        String src = TestPaths.readUtf8(root.resolve("app/src/main/java/cn/xianhua/pocketkit/LinkExtractActivity.java"));
        int copyIdx = src.indexOf("private void copy(String label, String text)");
        assertTrue("LinkExtractActivity.copy must exist", copyIdx >= 0);
        String copyBlock = src.substring(copyIdx, Math.min(src.length(), copyIdx + 360));
        assertTrue("LinkExtractActivity.copy must write to clipboard and display a short Toast",
                copyBlock.contains("setPrimaryClip(ClipData.newPlainText(label, text))")
                        && copyBlock.contains("Toast.makeText(this, copyFeedbackMessage(label), Toast.LENGTH_SHORT).show()"));
    }

    @Test
    public void flagshipToolsD07AndV04HaveDistinctIconsAndDrawPaths() throws Exception {
        String d07Key = ToolIconView.iconKeyFor("D07", "安全与隐私");
        assertEquals("totp", d07Key);
        assertNotEquals("安全与隐私", d07Key);

        Set<String> securityKeys = new HashSet<>();
        for (String id : Arrays.asList("A04", "D03", "D06", "D07", "N02")) {
            securityKeys.add(ToolIconView.iconKeyFor(id, "安全与隐私"));
        }
        assertEquals("All 5 安全与隐私 tools must have distinct icon keys", 5, securityKeys.size());

        String v04Key = ToolIconView.iconKeyFor("V04", "影音工作台");
        assertEquals("timeline", v04Key);
        assertNotEquals("影音工作台", v04Key);
        assertNotEquals(ToolIconView.iconKeyFor("V01", "影音工作台"), v04Key);
        assertNotEquals(ToolIconView.iconKeyFor("V03", "影音工作台"), v04Key);
        assertNotEquals(ToolIconView.iconKeyFor("A08", "影音工作台"), v04Key);

        Path root = TestPaths.repoRoot();
        String src = TestPaths.readUtf8(root.resolve("app/src/main/java/cn/xianhua/pocketkit/ToolIconView.java"));
        assertTrue("ToolIconView.onDraw must render dedicated totp glyph",
                src.contains("case \"totp\":"));
        assertTrue("ToolIconView.onDraw must render dedicated timeline glyph",
                src.contains("case \"timeline\":"));
    }

    @Test
    public void stampStudioEnablesImeInsetsAndAdjustResize() throws Exception {
        Path root = TestPaths.repoRoot();
        String stampSrc = TestPaths.readUtf8(root.resolve("app/src/main/java/cn/xianhua/pocketkit/StampStudioActivity.java"));
        assertTrue("StampStudioActivity must pass includeIme = true to WindowInsetsHelper.edgeInsets",
                stampSrc.contains("WindowInsetsHelper.edgeInsets(insets, true)"));
        assertFalse("StampStudioActivity must not zero out IME insets with includeIme = false",
                stampSrc.contains("WindowInsetsHelper.edgeInsets(insets, false)"));

        String manifest = TestPaths.readUtf8(root.resolve("app/src/main/AndroidManifest.xml"));
        Matcher m = Pattern.compile("<activity[^>]*android:name=\"\\.StampStudioActivity\"[^>]*>", Pattern.DOTALL)
                .matcher(manifest);
        assertTrue("StampStudioActivity declaration must exist in AndroidManifest.xml", m.find());
        assertTrue("StampStudioActivity must declare android:windowSoftInputMode=\"adjustResize\"",
                m.group().contains("android:windowSoftInputMode=\"adjustResize\""));
    }
}
