package cn.xianhua.pocketkit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.Test;

/**
 * Static source-scanning regression guard ensuring production sources do not introduce:
 * <ol>
 *   <li>Unguarded {@code runOnUiThread(...)} callbacks that omit {@code isFinishing()}/{@code isDestroyed()}
 *       or {@link UiLifecycle#runIfAlive(android.app.Activity, Runnable)}.</li>
 *   <li>Uncaught external {@code startActivityForResult(...)} calls that can crash with
 *       {@code ActivityNotFoundException} on restricted Android devices.</li>
 * </ol>
 */
public final class UiLifecycleGuardTest {

    private static final String UI_LIFECYCLE_REL_PATH =
            "app/src/main/java/cn/xianhua/pocketkit/UiLifecycle.java";

    private static final Pattern RUN_ON_UI_THREAD_CALL =
            Pattern.compile("\\brunOnUiThread\\s*\\(");

    private static final Pattern START_ACTIVITY_FOR_RESULT_CALL =
            Pattern.compile("\\bstartActivityForResult\\s*\\(");

    private static final Pattern SIMPLE_IDENTIFIER =
            Pattern.compile("^[A-Za-z_][A-Za-z0-9_]*$");

    private static final Pattern IN_APP_INTENT_CLASS =
            Pattern.compile("\\bnew\\s+(?:android\\.content\\.)?Intent\\s*\\([^;{}]*\\.class\\s*\\)");

    private static final Pattern CATCH_ACTIVITY_LAUNCH_ERROR =
            Pattern.compile("^\\s*catch\\s*\\([^)]*\\b(?:ActivityNotFoundException|RuntimeException|Exception|Throwable)\\b");

    @Test
    public void productionSourcesHaveNoUnguardedRunOnUiThreadOrUncaughtExternalPickers() throws IOException {
        Path repoRoot = TestPaths.repoRoot();
        Path mainJava = repoRoot.resolve("app/src/main/java");
        assertTrue("Expected production source directory at " + mainJava, Files.isDirectory(mainJava));

        List<String> uiViolations = new ArrayList<>();
        List<String> intentViolations = new ArrayList<>();
        int scannedFiles = 0;

        try (Stream<Path> paths = Files.walk(mainJava)) {
            List<Path> javaFiles = new ArrayList<>();
            paths.filter(p -> Files.isRegularFile(p) && p.toString().endsWith(".java"))
                    .sorted()
                    .forEach(javaFiles::add);

            for (Path file : javaFiles) {
                scannedFiles++;
                String relPath = repoRoot.relativize(file).toString().replace('\\', '/');
                if (UI_LIFECYCLE_REL_PATH.equals(relPath)) {
                    continue;
                }
                String source = TestPaths.readUtf8(file);
                uiViolations.addAll(findUnguardedRunOnUiThreadViolations(relPath, source));
                intentViolations.addAll(findUncaughtExternalStartActivityForResultViolations(relPath, source));
            }
        }

        assertTrue("Expected to scan production .java files under " + mainJava, scannedFiles > 0);
        assertTrue(
                "Found unguarded runOnUiThread(...) call(s); use UiLifecycle.runIfAlive(activity, action):\n"
                        + String.join("\n", uiViolations),
                uiViolations.isEmpty());
        assertTrue(
                "Found uncaught external startActivityForResult(...) call(s); use UiLifecycle.startActivityForResultSafe(...):\n"
                        + String.join("\n", intentViolations),
                intentViolations.isEmpty());
    }

    @Test
    public void hostActivitiesAndAutomationExecutorContractsHold() throws IOException {
        String mediaSrc = TestPaths.readRepoFile("app/src/main/java/cn/xianhua/pocketkit/MediaToolsActivity.java");
        assertTrue("MediaToolsActivity.post must delegate to UiLifecycle.runIfAlive",
                mediaSrc.contains("UiLifecycle.runIfAlive(this, action)"));

        String fileSrc = TestPaths.readRepoFile("app/src/main/java/cn/xianhua/pocketkit/filetools/FileToolsActivity.java");
        assertTrue("FileToolsActivity.post must delegate to UiLifecycle.runIfAlive",
                fileSrc.contains("UiLifecycle.runIfAlive(this, action)"));

        String autoSrc = TestPaths.readRepoFile("app/src/main/java/cn/xianhua/pocketkit/AutomationToolsActivity.java");
        int onResultIdx = autoSrc.indexOf("onActivityResult(");
        assertTrue("Expected onActivityResult in AutomationToolsActivity", onResultIdx > 0);
        String onResultTail = autoSrc.substring(onResultIdx, Math.min(autoSrc.length(), onResultIdx + 1600));
        assertFalse("AutomationToolsActivity.onActivityResult must not spawn a raw new Thread",
                onResultTail.contains("new Thread("));
        assertTrue("AutomationToolsActivity.onActivityResult must use inherited workers executor",
                onResultTail.contains("workers.execute("));
    }

    @Test
    public void detectorCatchesSyntheticUnguardedRunOnUiThreadAndAllowsGuardedForms() {
        String sample =
                "class Demo {\n"
                        + "  void ok1() { UiLifecycle.runIfAlive(this, () -> label.setText(\"ok\")); }\n"
                        + "  void ok2() { runOnUiThread(() -> { if (isFinishing() || isDestroyed()) return; label.setText(\"ok\"); }); }\n"
                        + "  void ok3() { /* runOnUiThread(() -> label.setText(\"comment\")); */ }\n"
                        + "  void bad1() { runOnUiThread(() -> label.setText(\"boom\")); }\n"
                        + "  void bad2() { host.runOnUiThread(this::refresh); }\n"
                        + "}\n";

        List<String> violations = findUnguardedRunOnUiThreadViolations("Demo.java", sample);
        assertEquals("Expected exactly 2 unguarded runOnUiThread violations, got: " + violations, 2, violations.size());
        assertTrue(violations.get(0).startsWith("Demo.java:5:"));
        assertTrue(violations.get(1).startsWith("Demo.java:6:"));
    }

    @Test
    public void detectorCatchesSyntheticUncaughtExternalIntentsAndAllowsSafeOrInternalForms() {
        String sample =
                "class Demo {\n"
                        + "  void prevMethodWithTry() { try { foo(); } catch (RuntimeException e) {} }\n"
                        + "  void okSafe() { UiLifecycle.startActivityForResultSafe(this, new Intent(Intent.ACTION_OPEN_DOCUMENT), 1, null, this::fail); }\n"
                        + "  void okCaught() { try { startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT), 2); } catch (ActivityNotFoundException e) {} }\n"
                        + "  void okInternal() {\n"
                        + "    Intent intent = new Intent(this, InnerToolActivity.class);\n"
                        + "    startActivityForResult(intent, 3);\n"
                        + "  }\n"
                        + "  void badSaf() { startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT), 4); }\n"
                        + "  void badVpn() {\n"
                        + "    Intent vpn = VpnService.prepare(this);\n"
                        + "    if (vpn != null) startActivityForResult(vpn, 5);\n"
                        + "  }\n"
                        + "}\n";

        List<String> violations = findUncaughtExternalStartActivityForResultViolations("Demo.java", sample);
        assertEquals("Expected exactly 2 uncaught external startActivityForResult violations, got: " + violations,
                2, violations.size());
        assertTrue(violations.get(0).startsWith("Demo.java:9:"));
        assertTrue(violations.get(1).startsWith("Demo.java:12:"));
    }

    static List<String> findUnguardedRunOnUiThreadViolations(String relPath, String source) {
        String stripped = stripComments(source);
        List<String> violations = new ArrayList<>();
        Matcher matcher = RUN_ON_UI_THREAD_CALL.matcher(stripped);
        while (matcher.find()) {
            int openParen = matcher.end() - 1;
            int closeParen = findMatchingParen(stripped, openParen);
            if (closeParen < 0) {
                continue;
            }
            String arg = stripped.substring(openParen + 1, closeParen);
            boolean guarded = (arg.contains("isFinishing()") && arg.contains("isDestroyed()"))
                    || arg.contains("UiLifecycle.isAlive(");
            if (!guarded) {
                int line = lineNumberAt(stripped, matcher.start());
                String snippet = stripped.substring(matcher.start(), Math.min(closeParen + 1, matcher.start() + 90))
                        .replaceAll("\\s+", " ")
                        .trim();
                violations.add(relPath + ":" + line + ": " + snippet);
            }
        }
        return violations;
    }

    static List<String> findUncaughtExternalStartActivityForResultViolations(String relPath, String source) {
        String stripped = stripComments(source);
        List<String> violations = new ArrayList<>();
        Matcher matcher = START_ACTIVITY_FOR_RESULT_CALL.matcher(stripped);
        while (matcher.find()) {
            int openParen = matcher.end() - 1;
            int closeParen = findMatchingParen(stripped, openParen);
            if (closeParen < 0) {
                continue;
            }
            String args = stripped.substring(openParen + 1, closeParen);
            if (isInternalInAppActivityLaunch(stripped, matcher.start(), args)) {
                continue;
            }
            if (!isInsideTryCatch(stripped, matcher.start())) {
                int line = lineNumberAt(stripped, matcher.start());
                String snippet = stripped.substring(matcher.start(), Math.min(closeParen + 1, matcher.start() + 100))
                        .replaceAll("\\s+", " ")
                        .trim();
                violations.add(relPath + ":" + line + ": " + snippet);
            }
        }
        return violations;
    }

    private static boolean isInternalInAppActivityLaunch(String stripped, int callOffset, String args) {
        String firstArg = extractFirstArgument(args).trim();
        if (IN_APP_INTENT_CLASS.matcher(firstArg).find()) {
            return true;
        }
        if (SIMPLE_IDENTIFIER.matcher(firstArg).matches()) {
            int lookbackStart = Math.max(0, callOffset - 1200);
            String before = stripped.substring(lookbackStart, callOffset);
            Pattern assignPat = Pattern.compile(
                    "\\b" + Pattern.quote(firstArg) + "\\s*=\\s*new\\s+(?:android\\.content\\.)?Intent\\s*\\([^;{}]*\\.class\\s*\\)");
            return assignPat.matcher(before).find();
        }
        return false;
    }

    private static String extractFirstArgument(String args) {
        int depth = 0;
        boolean inString = false;
        boolean inChar = false;
        for (int i = 0; i < args.length(); i++) {
            char c = args.charAt(i);
            if (inString) {
                if (c == '\\' && i + 1 < args.length()) i++;
                else if (c == '"') inString = false;
                continue;
            }
            if (inChar) {
                if (c == '\\' && i + 1 < args.length()) i++;
                else if (c == '\'') inChar = false;
                continue;
            }
            if (c == '"') inString = true;
            else if (c == '\'') inChar = true;
            else if (c == '(' || c == '[' || c == '{') depth++;
            else if (c == ')' || c == ']' || c == '}') depth--;
            else if (c == ',' && depth == 0) {
                return args.substring(0, i);
            }
        }
        return args;
    }

    private static boolean isInsideTryCatch(String stripped, int offset) {
        int depth = 0;
        boolean inString = false;
        boolean inChar = false;
        for (int i = offset - 1; i >= 0; i--) {
            char c = stripped.charAt(i);
            if (inString) {
                if (c == '"' && !isEscaped(stripped, i)) inString = false;
                continue;
            }
            if (inChar) {
                if (c == '\'' && !isEscaped(stripped, i)) inChar = false;
                continue;
            }
            if (c == '"') {
                inString = true;
            } else if (c == '\'') {
                inChar = true;
            } else if (c == '}') {
                depth++;
            } else if (c == '{') {
                if (depth > 0) {
                    depth--;
                } else {
                    if (precededByTryKeyword(stripped, i)) {
                        int matchingClose = findMatchingBrace(stripped, i);
                        if (matchingClose > offset) {
                            String afterTry = stripped.substring(matchingClose + 1,
                                    Math.min(stripped.length(), matchingClose + 200));
                            if (CATCH_ACTIVITY_LAUNCH_ERROR.matcher(afterTry).find()) {
                                return true;
                            }
                        }
                    }
                }
            }
        }
        return false;
    }

    private static boolean precededByTryKeyword(String text, int openBraceIndex) {
        int j = openBraceIndex - 1;
        while (j >= 0 && Character.isWhitespace(text.charAt(j))) {
            j--;
        }
        if (j >= 0 && text.charAt(j) == ')') {
            // try-with-resources: skip balanced (...)
            int depth = 0;
            while (j >= 0) {
                char c = text.charAt(j);
                if (c == ')') depth++;
                else if (c == '(') {
                    depth--;
                    if (depth == 0) {
                        j--;
                        break;
                    }
                }
                j--;
            }
            while (j >= 0 && Character.isWhitespace(text.charAt(j))) {
                j--;
            }
        }
        if (j < 2) {
            return false;
        }
        if (text.charAt(j) == 'y' && text.charAt(j - 1) == 'r' && text.charAt(j - 2) == 't') {
            return j - 3 < 0 || !Character.isJavaIdentifierPart(text.charAt(j - 3));
        }
        return false;
    }

    private static boolean isEscaped(String text, int index) {
        int backslashes = 0;
        for (int i = index - 1; i >= 0 && text.charAt(i) == '\\'; i--) {
            backslashes++;
        }
        return (backslashes & 1) == 1;
    }

    private static int findMatchingBrace(String text, int openBraceIndex) {
        int depth = 0;
        boolean inString = false;
        boolean inChar = false;
        for (int i = openBraceIndex; i < text.length(); i++) {
            char c = text.charAt(i);
            if (inString) {
                if (c == '\\' && i + 1 < text.length()) i++;
                else if (c == '"') inString = false;
                continue;
            }
            if (inChar) {
                if (c == '\\' && i + 1 < text.length()) i++;
                else if (c == '\'') inChar = false;
                continue;
            }
            if (c == '"') inString = true;
            else if (c == '\'') inChar = true;
            else if (c == '{') depth++;
            else if (c == '}') {
                depth--;
                if (depth == 0) return i;
            }
        }
        return -1;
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
                if (depth == 0) {
                    return i;
                }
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
            if (text.charAt(i) == '\n') {
                line++;
            }
        }
        return line;
    }
}
