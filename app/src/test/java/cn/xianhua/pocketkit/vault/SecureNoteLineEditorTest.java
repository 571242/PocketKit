package cn.xianhua.pocketkit.vault;

import org.junit.Test;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class SecureNoteLineEditorTest {

    @Test
    public void splitsAndExtractsSelectedLinesInOrder() {
        String note = "Line 0\r\nLine 1\r\nLine 2\nLine 3";
        List<String> lines = SecureNoteLineEditor.splitLines(note);
        assertEquals(4, lines.size());

        Set<Integer> selection = new HashSet<>(Arrays.asList(3, 1));
        assertEquals("Line 1\nLine 3", SecureNoteLineEditor.extractSelectedText(lines, selection));
    }

    @Test
    public void markExtractedIsIdempotentAndSkipsBlankLines() {
        String note = "GitHub\nuser: alice\n\npass: secret\nWi-Fi: Home";
        Set<Integer> selection = new HashSet<>(Arrays.asList(0, 1, 2, 3));

        String marked = SecureNoteLineEditor.applyPostExtractAction(
                note, selection, SecureNoteLineEditor.PostExtractAction.MARK_EXTRACTED);
        assertEquals("[已提取] GitHub\n[已提取] user: alice\n\n[已提取] pass: secret\nWi-Fi: Home", marked);

        // Applying again does not double-prefix
        String markedAgain = SecureNoteLineEditor.applyPostExtractAction(
                marked, selection, SecureNoteLineEditor.PostExtractAction.MARK_EXTRACTED);
        assertEquals(marked, markedAgain);

        List<String> markedLines = SecureNoteLineEditor.splitLines(marked);
        assertEquals(3, SecureNoteLineEditor.countMarkedLines(markedLines));
        assertTrue(SecureNoteLineEditor.isLineMarkedExtracted(markedLines.get(0)));
        assertFalse(SecureNoteLineEditor.isLineMarkedExtracted(markedLines.get(4)));
    }

    @Test
    public void removeLinesDeletesOnlySelectedLines() {
        String note = "A\nB\nC\nD";
        Set<Integer> selection = new HashSet<>(Arrays.asList(1, 2));

        String removed = SecureNoteLineEditor.applyPostExtractAction(
                note, selection, SecureNoteLineEditor.PostExtractAction.REMOVE_LINES);
        assertEquals("A\nD", removed);
    }

    @Test
    public void keepUnchangedReturnsOriginal() {
        String note = "A\nB\nC";
        Set<Integer> selection = new HashSet<>(Arrays.asList(0, 1));
        assertEquals(note, SecureNoteLineEditor.applyPostExtractAction(
                note, selection, SecureNoteLineEditor.PostExtractAction.KEEP_UNCHANGED));
    }
}
