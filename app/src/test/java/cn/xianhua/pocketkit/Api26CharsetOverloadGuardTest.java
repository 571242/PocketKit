package cn.xianhua.pocketkit;

import org.junit.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Static API 26 compatibility guard ensuring production sources do not call the Android API 33
 * {@code URLDecoder.decode(String, Charset)} or {@code URLEncoder.encode(String, Charset)}
 * overloads, which are not desugared by {@code desugar_jdk_libs:2.1.5} and throw
 * {@link NoSuchMethodError} on Android 8 through Android 12L.
 */
public final class Api26CharsetOverloadGuardTest {

    private static final Pattern CODEC_CALL =
            Pattern.compile("\\b(?:URLDecoder\\.decode|URLEncoder\\.encode)\\s*\\(");

    private static final Pattern UNSAFE_CHARSET_ARG = Pattern.compile(
            "\\bStandardCharsets\\.[A-Za-z0-9_]++\\b(?!\\s*\\.\\s*name\\s*\\()|\\bCharset\\.forName\\s*\\(");

    @Test
    public void productionSourcesDoNotUseApi33UrlCodecCharsetOverloads() throws IOException {
        Path repoRoot = TestPaths.repoRoot();
        Path mainJava = repoRoot.resolve("app/src/main/java");
        assertTrue("Expected production source directory at " + mainJava, Files.isDirectory(mainJava));

        List<String> violations = new ArrayList<>();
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
                for (String violation : findViolations(relPath, source)) {
                    violations.add(violation);
                }
            }
        }

        assertTrue("Expected to scan production .java files under " + mainJava, scannedFiles > 0);
        assertTrue(
                "Found API 33 URLDecoder/URLEncoder Charset overload(s) that crash on Android API 26-32 "
                        + "(pass StandardCharsets.UTF_8.name() instead):\n"
                        + String.join("\n", violations),
                violations.isEmpty());
    }

    @Test
    public void detectorCatchesUnsafeOverloadsAndAllowsApi26SafeCalls() {
        String sample =
                "String a = URLDecoder.decode(v, StandardCharsets.UTF_8.name());\n"
                        + "String b = URLEncoder.encode(v, \"UTF-8\");\n"
                        + "String c = URLDecoder.decode(v, StandardCharsets.UTF_8);\n"
                        + "String d = java.net.URLEncoder.encode(\n"
                        + "        foo(), StandardCharsets.UTF_8);\n"
                        + "// URLDecoder.decode(v, StandardCharsets.UTF_8);\n"
                        + "String e = URLEncoder.encode(v, \"UTF-8\") + new String(bytes, StandardCharsets.UTF_8);\n";

        List<String> violations = findViolations("Sample.java", sample);
        assertFalse("Expected detector to flag unsafe Charset overloads", violations.isEmpty());
        assertTrue("Expected exactly 2 violations, got: " + violations, violations.size() == 2);
        assertTrue(violations.get(0).startsWith("Sample.java:3:"));
        assertTrue(violations.get(1).startsWith("Sample.java:4:"));
    }

    static List<String> findViolations(String relPath, String source) {
        String stripped = stripComments(source);
        List<String> violations = new ArrayList<>();
        Matcher matcher = CODEC_CALL.matcher(stripped);
        while (matcher.find()) {
            int openParen = matcher.end() - 1;
            int closeParen = findMatchingParen(stripped, openParen);
            if (closeParen < 0) {
                continue;
            }
            String args = stripped.substring(openParen + 1, closeParen);
            if (UNSAFE_CHARSET_ARG.matcher(args).find()) {
                int line = lineNumberAt(stripped, matcher.start());
                String snippet = stripped.substring(matcher.start(), closeParen + 1)
                        .replaceAll("\\s+", " ")
                        .trim();
                violations.add(relPath + ":" + line + ": " + snippet);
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
