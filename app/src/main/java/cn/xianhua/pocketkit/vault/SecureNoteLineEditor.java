package cn.xianhua.pocketkit.vault;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * Pure-Java line-selection and post-extraction annotation/removal helper for Secure Notes.
 */
public final class SecureNoteLineEditor {

    public static final String EXTRACTED_MARKER_ZH = "[已提取] ";
    public static final String EXTRACTED_MARKER_EN = "[EXTRACTED] ";

    public enum PostExtractAction {
        /** Leave the source Secure Note completely untouched. */
        KEEP_UNCHANGED,
        /** Prefix extracted lines with {@code [已提取] } to track migration progress. */
        MARK_EXTRACTED,
        /** Remove extracted lines from the source Secure Note. */
        REMOVE_LINES
    }

    private SecureNoteLineEditor() {
    }

    /**
     * Splits note text into lines while preserving empty lines and normalizing CRLF/CR to LF.
     */
    public static List<String> splitLines(String noteText) {
        if (noteText == null || noteText.isEmpty()) {
            return Collections.emptyList();
        }
        String normalized = noteText.replace("\r\n", "\n").replace('\r', '\n');
        String[] raw = normalized.split("\n", -1);
        List<String> lines = new ArrayList<>(raw.length);
        Collections.addAll(lines, raw);
        return Collections.unmodifiableList(lines);
    }

    /**
     * Extracts the selected line indices in ascending line order.
     */
    public static List<String> extractSelectedLines(List<String> lines, Set<Integer> selectedIndices) {
        if (lines == null || lines.isEmpty() || selectedIndices == null || selectedIndices.isEmpty()) {
            return Collections.emptyList();
        }
        TreeSet<Integer> sorted = new TreeSet<>(selectedIndices);
        List<String> selected = new ArrayList<>(sorted.size());
        for (Integer idx : sorted) {
            if (idx != null && idx >= 0 && idx < lines.size()) {
                selected.add(lines.get(idx));
            }
        }
        return Collections.unmodifiableList(selected);
    }

    /**
     * Joins selected lines with {@code \n} in ascending line order.
     */
    public static String extractSelectedText(List<String> lines, Set<Integer> selectedIndices) {
        return String.join("\n", extractSelectedLines(lines, selectedIndices));
    }

    /**
     * Applies the user-selected post-save action to the source Secure Note text.
     */
    public static String applyPostExtractAction(
            String originalNoteText,
            Set<Integer> selectedIndices,
            PostExtractAction action) {
        if (originalNoteText == null) {
            return "";
        }
        if (action == null || action == PostExtractAction.KEEP_UNCHANGED
                || selectedIndices == null || selectedIndices.isEmpty()) {
            return originalNoteText;
        }
        List<String> lines = splitLines(originalNoteText);
        if (lines.isEmpty()) {
            return originalNoteText;
        }
        List<String> result = new ArrayList<>(lines.size());
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            if (!selectedIndices.contains(i)) {
                result.add(line);
                continue;
            }
            if (action == PostExtractAction.REMOVE_LINES) {
                continue;
            }
            // MARK_EXTRACTED: idempotently mark non-blank lines
            if (line.trim().isEmpty() || isLineMarkedExtracted(line)) {
                result.add(line);
            } else {
                result.add(EXTRACTED_MARKER_ZH + line);
            }
        }
        return String.join("\n", result);
    }

    public static boolean isLineMarkedExtracted(String line) {
        if (line == null) {
            return false;
        }
        String trimmed = line.trim();
        return trimmed.startsWith("[已提取]") || trimmed.startsWith("[EXTRACTED]");
    }

    public static String stripExtractedMarker(String line) {
        if (line == null) {
            return "";
        }
        String trimmed = line.trim();
        if (trimmed.startsWith("[已提取]")) {
            return trimmed.substring("[已提取]".length()).trim();
        }
        if (trimmed.startsWith("[EXTRACTED]")) {
            return trimmed.substring("[EXTRACTED]".length()).trim();
        }
        return line;
    }

    public static int countMarkedLines(List<String> lines) {
        if (lines == null || lines.isEmpty()) {
            return 0;
        }
        int count = 0;
        for (String line : lines) {
            if (isLineMarkedExtracted(line)) {
                count++;
            }
        }
        return count;
    }
}
