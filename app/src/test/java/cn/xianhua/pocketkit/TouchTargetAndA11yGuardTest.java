package cn.xianhua.pocketkit;

import org.junit.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Pure-JVM unit tests for {@link ToolUi} 48dp touch-target helpers and static accessibility
 * regression guards across production sources under {@code app/src/main/java}.
 */
public final class TouchTargetAndA11yGuardTest {

    private static final Pattern MIN_TOUCH_CALL = Pattern.compile(
            "\\b(?:ToolUi\\.touch|setMinHeight|setMinimumHeight)\\s*\\(");

    private static final Pattern DP_LITERAL = Pattern.compile(
            "\\b(?:ToolUi\\.dp|MtTheme\\.dp|ui\\.dp|activity\\.dp|host\\.uiDp|dpInt|dp)\\s*\\((?:[^,()]*,\\s*)?(\\d+(?:\\.\\d+)?)\\s*[fFdD]?\\s*\\)");

    private static final Pattern TOGGLE_NEW = Pattern.compile(
            "\\bnew\\s+(?:android\\.widget\\.)?(Switch|CheckBox)\\s*\\(");

    private static final Pattern IMAGE_VIEW_NEW = Pattern.compile(
            "\\bnew\\s+(?:android\\.widget\\.)?ImageView\\s*\\(");

    @Test
    public void toolUiEnforces48dpFloorAcrossDensities() {
        assertEquals(48, ToolUi.enforceTouchPx(32, 1.0f));
        assertEquals(48, ToolUi.enforceTouchPx(48, 1.0f));
        assertEquals(60, ToolUi.enforceTouchPx(60, 1.0f));

        assertEquals(96, ToolUi.enforceTouchPx(72, 2.0f));
        assertEquals(112, ToolUi.enforceTouchPx(112, 2.0f));

        assertEquals(144, ToolUi.enforceTouchPx(90, 3.0f));
        assertEquals(144, ToolUi.enforceTouchPx(0, 3.0f));
    }

    @Test
    public void expandHitRectExpandsCompactControlsAndClampsToParent() {
        // 24x24dp tabCount badge centered vertically in a 48dp-tall, 360dp-wide toolbar (at 1x density)
        ToolUi.HitRect tabExpanded = ToolUi.expandHitRect(290, 12, 314, 36, 48, 48, 360, 48);
        assertEquals(48, tabExpanded.width());
        assertEquals(48, tabExpanded.height());
        assertEquals(0, tabExpanded.top);
        assertEquals(48, tabExpanded.bottom);
        assertEquals(278, tabExpanded.left);
        assertEquals(326, tabExpanded.right);

        // Edge-adjacent 34x34dp button at x=0 clamps cleanly without losing 48dp width
        ToolUi.HitRect edgeExpanded = ToolUi.expandHitRect(0, 7, 34, 41, 48, 48, 360, 48);
        assertEquals(0, edgeExpanded.left);
        assertEquals(48, edgeExpanded.right);
        assertEquals(0, edgeExpanded.top);
        assertEquals(48, edgeExpanded.bottom);

        // Right-edge 32x48dp menu button clamps inside parent width
        ToolUi.HitRect rightExpanded = ToolUi.expandHitRect(328, 0, 360, 48, 48, 48, 360, 48);
        assertEquals(312, rightExpanded.left);
        assertEquals(360, rightExpanded.right);
        assertEquals(48, rightExpanded.width());
    }

    @Test
    public void compositeSelectionHandlesMultipleSiblingsAndOverlapTieBreaking() {
        // Two compact adjacent siblings: scriptGlyph (x:256..286) and tabCount (x:290..314)
        ToolUi.HitRect scriptVisual = new ToolUi.HitRect(256, 6, 286, 42);
        ToolUi.HitRect tabVisual = new ToolUi.HitRect(290, 12, 314, 36);
        ToolUi.HitRect menuVisual = new ToolUi.HitRect(320, 0, 352, 48);

        ToolUi.HitRect scriptHit = ToolUi.expandHitRect(256, 6, 286, 42, 48, 48, 360, 48);
        ToolUi.HitRect tabHit = ToolUi.expandHitRect(290, 12, 314, 36, 48, 48, 360, 48);
        ToolUi.HitRect menuHit = ToolUi.expandHitRect(320, 0, 352, 48, 48, 48, 360, 48);

        List<ToolUi.HitRect> hits = Arrays.asList(scriptHit, tabHit, menuHit);
        List<ToolUi.HitRect> visuals = Arrays.asList(scriptVisual, tabVisual, menuVisual);

        // Direct hits
        assertEquals(0, ToolUi.selectTargetIndex(hits, visuals, 270, 24));
        assertEquals(1, ToolUi.selectTargetIndex(hits, visuals, 302, 24));
        assertEquals(2, ToolUi.selectTargetIndex(hits, visuals, 340, 24));

        // Expanded vertical hit above tabCount (y=2 is outside visual 12..36, inside expanded 0..48)
        assertEquals(1, ToolUi.selectTargetIndex(hits, visuals, 302, 2));

        // Overlap zone between scriptGlyph (center 271) and tabCount (center 302)
        assertEquals(0, ToolUi.selectTargetIndex(hits, visuals, 284, 24));
        assertEquals(1, ToolUi.selectTargetIndex(hits, visuals, 290, 24));

        // Outside all hit rects
        assertEquals(-1, ToolUi.selectTargetIndex(hits, visuals, 50, 24));
    }

    @Test
    public void productionSourcesMeet48dpMinimumTouchFloorAndLabelControls() throws IOException {
        Path repoRoot = TestPaths.repoRoot();
        Path mainJava = repoRoot.resolve("app/src/main/java");
        assertTrue("Expected production source directory at " + mainJava, Files.isDirectory(mainJava));

        List<String> sizeViolations = new ArrayList<>();
        List<String> toggleViolations = new ArrayList<>();
        List<String> imageViolations = new ArrayList<>();
        int scannedFiles = 0;

        try (Stream<Path> paths = Files.walk(mainJava)) {
            List<Path> javaFiles = new ArrayList<>();
            paths.filter(p -> Files.isRegularFile(p) && p.toString().endsWith(".java"))
                    .sorted()
                    .forEach(javaFiles::add);

            for (Path file : javaFiles) {
                scannedFiles++;
                String source = TestPaths.readUtf8(file);
                String relPath = repoRoot.relativize(file).toString().replace('\\', '/');
                sizeViolations.addAll(findSub48MinTouchViolations(relPath, source));
                toggleViolations.addAll(findUnlabeledToggleViolations(relPath, source));
                imageViolations.addAll(findUnlabeledImageViewViolations(relPath, source));
            }
        }

        assertTrue("Expected to scan production .java files under " + mainJava, scannedFiles > 0);
        assertTrue(
                "Found ToolUi.touch / setMinHeight / setMinimumHeight calls below 48dp:\n"
                        + String.join("\n", sizeViolations),
                sizeViolations.isEmpty());
        assertTrue(
                "Found Switch / CheckBox controls without setText or setContentDescription:\n"
                        + String.join("\n", toggleViolations),
                toggleViolations.isEmpty());
        assertTrue(
                "Found ImageView controls without setContentDescription or IMPORTANT_FOR_ACCESSIBILITY_NO:\n"
                        + String.join("\n", imageViolations),
                imageViolations.isEmpty());
    }

    @Test
    public void staticDetectorsCatchRegressionsAndAllowCompliantCode() {
        String sample =
                "ToolUi.touch(btn, dp(48));\n"
                        + "btn.setMinHeight(dp(48));\n"
                        + "btn.setMinimumHeight(0);\n"
                        + "ToolUi.touch(bad1, dp(36));\n"
                        + "bad2.setMinHeight(ui.dp(42));\n"
                        + "bad3.setMinimumHeight(MtTheme.dp(host, 34));\n"
                        + "// badComment.setMinHeight(dp(24));\n"
                        + "Switch okSw = new Switch(this);\n"
                        + "okSw.setContentDescription(\"开关\");\n"
                        + "CheckBox badCb = new CheckBox(this);\n"
                        + "badCb.setChecked(true);\n"
                        + "ImageView badIv = new ImageView(this);\n"
                        + "badIv.setScaleType(ImageView.ScaleType.FIT_CENTER);\n";

        List<String> sizeHits = findSub48MinTouchViolations("Sample.java", sample);
        assertEquals("Expected 3 sub-48dp violations, got: " + sizeHits, 3, sizeHits.size());
        assertTrue(sizeHits.get(0).startsWith("Sample.java:4:"));
        assertTrue(sizeHits.get(1).startsWith("Sample.java:5:"));
        assertTrue(sizeHits.get(2).startsWith("Sample.java:6:"));

        List<String> toggleHits = findUnlabeledToggleViolations("Sample.java", sample);
        assertEquals("Expected 1 unlabeled toggle violation, got: " + toggleHits, 1, toggleHits.size());
        assertTrue(toggleHits.get(0).startsWith("Sample.java:10:"));

        List<String> imageHits = findUnlabeledImageViewViolations("Sample.java", sample);
        assertEquals("Expected 1 unlabeled ImageView violation, got: " + imageHits, 1, imageHits.size());
        assertTrue(imageHits.get(0).startsWith("Sample.java:12:"));
    }

    @Test
    public void auditedControlsExposeDynamicAndDescriptiveChineseLabels() throws IOException {
        Path root = TestPaths.repoRoot();

        String priv = TestPaths.readUtf8(root.resolve("app/src/main/java/cn/xianhua/pocketkit/PrivateBrowserActivity.java"));
        assertTrue(priv.contains("actionGlyph.setContentDescription(\"清除地址\")"));
        assertTrue(priv.contains("actionGlyph.setContentDescription(\"停止加载\")"));
        assertTrue(priv.contains("actionGlyph.setContentDescription(\"刷新页面\")"));
        assertTrue(priv.contains("close.setContentDescription(\"关闭标签页\")"));
        assertTrue(priv.contains("ToolUi.expandTouchTarget(row, tabCount"));

        String script = TestPaths.readUtf8(root.resolve("app/src/main/java/cn/xianhua/pocketkit/ScriptBrowserActivity.java"));
        assertTrue(script.contains("actionGlyph.setContentDescription(\"清除地址\")"));
        assertTrue(script.contains("actionGlyph.setContentDescription(\"停止加载\")"));
        assertTrue(script.contains("actionGlyph.setContentDescription(\"刷新页面\")"));
        assertTrue(script.contains("close.setContentDescription(\"关闭标签页\")"));
        assertTrue(script.contains("ToolUi.expandTouchTarget(row, tabCount"));

        String quickPanel = TestPaths.readUtf8(root.resolve("app/src/main/java/cn/xianhua/pocketkit/proxy/ProxyQuickPanel.java"));
        assertTrue(quickPanel.contains("toggleSwitch.setContentDescription("));

        String proxy = TestPaths.readUtf8(root.resolve("app/src/main/java/cn/xianhua/pocketkit/proxy/ProxyActivity.java"));
        assertTrue(proxy.contains("swDnsFilter.setContentDescription("));
        assertTrue(proxy.contains("swTrafficAlert.setContentDescription("));

        String clean = TestPaths.readUtf8(root.resolve("app/src/main/java/cn/xianhua/pocketkit/device/StorageCleanTool.java"));
        assertTrue(clean.contains("cb.setContentDescription("));
        assertTrue(clean.contains("item.relativePath"));

        String ledger = TestPaths.readUtf8(root.resolve("app/src/main/java/cn/xianhua/pocketkit/local/LedgerWorkbenchUi.java"));
        assertTrue(ledger.contains("removeBtn.setContentDescription("));

        String aiChat = TestPaths.readUtf8(root.resolve("app/src/main/java/cn/xianhua/pocketkit/local/AiApiChatTool.java"));
        assertTrue(aiChat.contains("ToolUi.touch(copyBtn,"));
        assertTrue(aiChat.contains("copyBtn.setMinWidth("));
        assertTrue(aiChat.contains("copyBtn.setMinimumWidth("));
        assertTrue(aiChat.contains("copyBtn.setContentDescription("));
    }

    static List<String> findSub48MinTouchViolations(String relPath, String source) {
        String stripped = stripComments(source);
        List<String> violations = new ArrayList<>();
        Matcher matcher = MIN_TOUCH_CALL.matcher(stripped);
        while (matcher.find()) {
            int openParen = matcher.end() - 1;
            int closeParen = findMatchingParen(stripped, openParen);
            if (closeParen < 0) continue;
            String args = stripped.substring(openParen + 1, closeParen);
            Matcher dpMatcher = DP_LITERAL.matcher(args);
            while (dpMatcher.find()) {
                double val = Double.parseDouble(dpMatcher.group(1));
                if (val > 0 && val < ToolUi.MIN_TOUCH_DP) {
                    int line = lineNumberAt(stripped, matcher.start());
                    String snippet = stripped.substring(matcher.start(), closeParen + 1)
                            .replaceAll("\\s+", " ")
                            .trim();
                    violations.add(relPath + ":" + line + ": " + snippet);
                    break;
                }
            }
        }
        return violations;
    }

    static List<String> findUnlabeledToggleViolations(String relPath, String source) {
        String stripped = stripComments(source);
        String[] lines = stripped.split("\n", -1);
        List<String> violations = new ArrayList<>();
        for (int i = 0; i < lines.length; i++) {
            if (!TOGGLE_NEW.matcher(lines[i]).find()) continue;
            int end = Math.min(lines.length, i + 16);
            StringBuilder window = new StringBuilder();
            for (int j = i; j < end; j++) {
                window.append(lines[j]).append('\n');
            }
            String ctx = window.toString();
            if (!ctx.contains(".setText(") && !ctx.contains(".setContentDescription(")) {
                violations.add(relPath + ":" + (i + 1) + ": " + lines[i].trim());
            }
        }
        return violations;
    }

    static List<String> findUnlabeledImageViewViolations(String relPath, String source) {
        String stripped = stripComments(source);
        String[] lines = stripped.split("\n", -1);
        List<String> violations = new ArrayList<>();
        for (int i = 0; i < lines.length; i++) {
            if (!IMAGE_VIEW_NEW.matcher(lines[i]).find()) continue;
            int end = Math.min(lines.length, i + 16);
            StringBuilder window = new StringBuilder();
            for (int j = i; j < end; j++) {
                window.append(lines[j]).append('\n');
            }
            String ctx = window.toString();
            if (!ctx.contains(".setContentDescription(")
                    && !ctx.contains("IMPORTANT_FOR_ACCESSIBILITY_NO")) {
                violations.add(relPath + ":" + (i + 1) + ": " + lines[i].trim());
            }
        }
        return violations;
    }

    private static int findMatchingParen(String text, int openParenIndex) {
        int depth = 0;
        boolean inString = false;
        boolean inChar = false;
        for (int i = openParenIndex; i < text.length(); i++) {
            char c = text.charAt(i);
            if (inString) {
                if (c == '\\' && i + 1 < text.length()) {
                    i++;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            if (inChar) {
                if (c == '\\' && i + 1 < text.length()) {
                    i++;
                } else if (c == '\'') {
                    inChar = false;
                }
                continue;
            }
            if (c == '"') {
                inString = true;
            } else if (c == '\'') {
                inChar = true;
            } else if (c == '(') {
                depth++;
            } else if (c == ')') {
                depth--;
                if (depth == 0) return i;
            }
        }
        return -1;
    }

    private static String stripComments(String source) {
        StringBuilder out = new StringBuilder(source.length());
        int n = source.length();
        boolean inString = false;
        boolean inChar = false;
        boolean inLineComment = false;
        boolean inBlockComment = false;
        for (int i = 0; i < n; i++) {
            char c = source.charAt(i);
            char next = (i + 1 < n) ? source.charAt(i + 1) : '\0';
            if (inLineComment) {
                if (c == '\n') {
                    inLineComment = false;
                    out.append('\n');
                } else {
                    out.append(' ');
                }
                continue;
            }
            if (inBlockComment) {
                if (c == '*' && next == '/') {
                    inBlockComment = false;
                    out.append("  ");
                    i++;
                } else {
                    out.append(c == '\n' ? '\n' : ' ');
                }
                continue;
            }
            if (inString) {
                out.append(c);
                if (c == '\\' && i + 1 < n) {
                    out.append(next);
                    i++;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            if (inChar) {
                out.append(c);
                if (c == '\\' && i + 1 < n) {
                    out.append(next);
                    i++;
                } else if (c == '\'') {
                    inChar = false;
                }
                continue;
            }
            if (c == '/' && next == '/') {
                inLineComment = true;
                out.append("  ");
                i++;
            } else if (c == '/' && next == '*') {
                inBlockComment = true;
                out.append("  ");
                i++;
            } else {
                if (c == '"') {
                    inString = true;
                } else if (c == '\'') {
                    inChar = true;
                }
                out.append(c);
            }
        }
        return out.toString();
    }

    private static int lineNumberAt(String text, int offset) {
        int line = 1;
        for (int i = 0; i < offset && i < text.length(); i++) {
            if (text.charAt(i) == '\n') line++;
        }
        return line;
    }
}
