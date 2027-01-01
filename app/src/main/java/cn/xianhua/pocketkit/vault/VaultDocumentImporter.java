package cn.xianhua.pocketkit.vault;

import java.io.IOException;
import java.util.List;
import java.util.Objects;

import cn.xianhua.pocketkit.reader.DocumentFormat;
import cn.xianhua.pocketkit.reader.DocxBook;
import cn.xianhua.pocketkit.reader.ReaderDocument;
import cn.xianhua.pocketkit.reader.ReaderText;

/**
 * Offline, in-memory document decoder for secure-note-first staging.
 *
 * <p>Supports {@code .txt}, {@code .md}, and {@code .docx} files (plus direct pasted text)
 * by reusing {@link ReaderText} for strict UTF-8/UTF-16/GB18030 decoding and {@link DocxBook}
 * for pure-Java in-memory DOCX text extraction.
 *
 * <p>Never writes plaintext to disk, never logs document contents, and never auto-splits
 * or auto-saves entries without explicit user confirmation.
 */
public final class VaultDocumentImporter {

    /** Bounded in-memory limit for staging a document into a single encrypted Secure Note. */
    public static final int MAX_IMPORT_BYTES = 4 * 1024 * 1024;
    public static final String DEFAULT_STAGED_CATEGORY = "待整理笔记";
    public static final String DEFAULT_PASTE_TITLE = "粘贴的安全笔记";

    private VaultDocumentImporter() {
    }

    /**
     * MIME types offered to {@code ACTION_OPEN_DOCUMENT} for selecting local text, Markdown,
     * or DOCX documents. Includes {@code *}{@code /*} because Android providers frequently mislabel
     * {@code .md} and legacy GB18030 {@code .txt} files; actual format is verified by content sniffing.
     */
    public static String[] pickerMimeTypes() {
        return new String[] {
                "text/plain",
                "text/markdown",
                "text/x-markdown",
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                "application/octet-stream",
                "*/*"
        };
    }

    /**
     * Decodes a local {@code .txt}, {@code .md}, or {@code .docx} file strictly in memory.
     *
     * @param fileName Display name from SAF or file path (used for fallback title & extension hint).
     * @param rawBytes Raw bytes read in memory; caller should wipe this array after calling.
     * @return An immutable {@link StagedDocument} ready for mandatory user preview & confirmation.
     */
    public static StagedDocument decodeFile(String fileName, byte[] rawBytes) throws IOException {
        if (rawBytes == null || rawBytes.length == 0) {
            throw new IOException("文件内容为空，无法导入。");
        }
        if (rawBytes.length > MAX_IMPORT_BYTES) {
            throw new IOException("文件超过 4 MiB 暂存上限，请先拆分后再导入。");
        }

        String safeName = (fileName == null || fileName.isBlank()) ? "未命名文档.txt" : fileName.trim();
        String suggestedTitle = titleOf(safeName);
        DocumentFormat.Kind kind = DocumentFormat.sniff(safeName, rawBytes);

        String decodedText;
        String sourceFormat;
        String detectedCharset;

        switch (kind) {
            case TEXT: {
                ReaderText.Decoded decoded = ReaderText.decode(rawBytes);
                decodedText = normalizeLineEndings(decoded.text());
                sourceFormat = "TXT";
                detectedCharset = decoded.charset();
                break;
            }
            case MARKDOWN: {
                ReaderText.Decoded decoded = ReaderText.decode(rawBytes);
                decodedText = normalizeLineEndings(decoded.text());
                sourceFormat = "MD";
                detectedCharset = decoded.charset();
                break;
            }
            case ZIP: {
                DocumentFormat.Archive archive = DocumentFormat.openZip(safeName, rawBytes);
                if (archive.format() != ReaderDocument.Format.DOCX) {
                    throw new IOException("仅支持导入 TXT、Markdown 和 DOCX 文档，暂不支持 " + archive.format() + "。");
                }
                ReaderDocument docx = DocxBook.parse(suggestedTitle, archive.entries());
                decodedText = normalizeLineEndings(joinSections(docx.sections()));
                sourceFormat = "DOCX";
                detectedCharset = "DOCX (UTF-8 XML)";
                break;
            }
            default:
                throw new IOException("仅支持导入 TXT、Markdown (.md) 和 DOCX 文档。");
        }

        if (decodedText.trim().isEmpty()) {
            throw new IOException("解析后的文档内容为空，无法保存为安全笔记。");
        }

        return new StagedDocument(
                suggestedTitle,
                sourceFormat,
                detectedCharset,
                decodedText,
                decodedText.length(),
                SecureNoteLineEditor.splitLines(decodedText).size());
    }

    /**
     * Stages directly pasted plaintext in memory for mandatory preview & confirmation.
     */
    public static StagedDocument fromPastedText(String title, String rawText) throws IOException {
        if (rawText == null || rawText.trim().isEmpty()) {
            throw new IOException("粘贴内容为空，无法导入。");
        }
        String normalized = normalizeLineEndings(rawText);
        if (normalized.length() > MAX_IMPORT_BYTES) {
            throw new IOException("粘贴内容超过长度上限，请分段导入。");
        }
        String resolvedTitle = (title == null || title.trim().isEmpty())
                ? DEFAULT_PASTE_TITLE
                : title.trim();
        return new StagedDocument(
                resolvedTitle,
                "PASTE",
                "UTF-8",
                normalized,
                normalized.length(),
                SecureNoteLineEditor.splitLines(normalized).size());
    }

    /**
     * Builds an encrypted-vault {@link VaultEntry} of type {@link VaultEntry.Type#SECURE_NOTE}
     * after the user has explicitly reviewed and confirmed the staged preview.
     */
    public static VaultEntry buildSecureNoteEntry(
            String title,
            String category,
            String decodedText,
            String sourceFormat) {
        Objects.requireNonNull(decodedText, "decodedText");
        String finalTitle = (title == null || title.trim().isEmpty())
                ? "未命名安全笔记"
                : title.trim();
        String finalCategory = (category == null || category.trim().isEmpty())
                ? DEFAULT_STAGED_CATEGORY
                : category.trim();
        VaultEntry.Builder builder = VaultEntry.newSecureNote(finalTitle)
                .category(finalCategory)
                .notes(normalizeLineEndings(decodedText));
        if (sourceFormat != null && !sourceFormat.trim().isEmpty()) {
            builder.customField("source_format", sourceFormat.trim());
        }
        return builder.build();
    }

    private static String titleOf(String displayName) {
        if (displayName == null) {
            return "未命名文档";
        }
        String name = displayName;
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }
        int dot = name.lastIndexOf('.');
        if (dot > 0) {
            name = name.substring(0, dot);
        }
        return name.isBlank() ? "未命名文档" : name.trim();
    }

    private static String joinSections(List<ReaderDocument.Section> sections) {
        StringBuilder sb = new StringBuilder();
        for (ReaderDocument.Section section : sections) {
            if (section == null || section.plainText() == null || section.plainText().isBlank()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append("\n\n");
            }
            sb.append(section.plainText().trim());
        }
        return sb.toString();
    }

    static String normalizeLineEndings(String text) {
        if (text == null) {
            return "";
        }
        return text.replace("\r\n", "\n").replace('\r', '\n');
    }

    /**
     * Immutable in-memory representation of a decoded document awaiting mandatory user review.
     *
     * <p>{@link #toString()} intentionally omits {@code decodedText} so secrets never leak to logs.
     */
    public static final class StagedDocument {
        private final String suggestedTitle;
        private final String sourceFormat;
        private final String detectedCharset;
        private final String decodedText;
        private final int characterCount;
        private final int lineCount;

        StagedDocument(
                String suggestedTitle,
                String sourceFormat,
                String detectedCharset,
                String decodedText,
                int characterCount,
                int lineCount) {
            this.suggestedTitle = suggestedTitle;
            this.sourceFormat = sourceFormat;
            this.detectedCharset = detectedCharset;
            this.decodedText = decodedText;
            this.characterCount = characterCount;
            this.lineCount = lineCount;
        }

        public String getSuggestedTitle() {
            return suggestedTitle;
        }

        public String getSourceFormat() {
            return sourceFormat;
        }

        public String getDetectedCharset() {
            return detectedCharset;
        }

        public String getDecodedText() {
            return decodedText;
        }

        public int getCharacterCount() {
            return characterCount;
        }

        public int getLineCount() {
            return lineCount;
        }

        @Override
        public String toString() {
            return "StagedDocument{sourceFormat='" + sourceFormat
                    + "', detectedCharset='" + detectedCharset
                    + "', characterCount=" + characterCount
                    + ", lineCount=" + lineCount
                    + ", redacted=true}";
        }
    }
}
