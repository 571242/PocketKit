package cn.xianhua.pocketkit.vault;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class VaultDocumentImporterTest {

    @Test
    public void decodesUtf8TextAndBuildsSecureNote() throws Exception {
        String content = "公司账号\r\n账号: alice@example.com\r\n密码: S3cr3t!Pass\r\n";
        byte[] raw = content.getBytes(StandardCharsets.UTF_8);

        VaultDocumentImporter.StagedDocument staged = VaultDocumentImporter.decodeFile("passwords.txt", raw);
        assertEquals("passwords", staged.getSuggestedTitle());
        assertEquals("TXT", staged.getSourceFormat());
        assertEquals("UTF-8", staged.getDetectedCharset());
        assertEquals("公司账号\n账号: alice@example.com\n密码: S3cr3t!Pass\n", staged.getDecodedText());
        assertEquals(staged.getDecodedText().length(), staged.getCharacterCount());
        assertFalse("toString must never leak plaintext secrets", staged.toString().contains("S3cr3t!Pass"));

        VaultEntry entry = VaultDocumentImporter.buildSecureNoteEntry(
                staged.getSuggestedTitle(),
                "个人备份",
                staged.getDecodedText(),
                staged.getSourceFormat());
        assertEquals(VaultEntry.Type.SECURE_NOTE, entry.getType());
        assertEquals("passwords", entry.getTitle());
        assertEquals("个人备份", entry.getCategory());
        assertEquals(staged.getDecodedText(), entry.getNotes());
        assertEquals("TXT", entry.getCustomFields().get("source_format"));
    }

    @Test
    public void decodesGb18030LegacyChineseDocument() throws Exception {
        String content = "家庭备忘\n宽带账号：13800138000\n宽带密码：HomePass99\n";
        byte[] gbBytes = content.getBytes(Charset.forName("GB18030"));

        VaultDocumentImporter.StagedDocument staged = VaultDocumentImporter.decodeFile("legacy_passwords.txt", gbBytes);
        assertEquals("TXT", staged.getSourceFormat());
        assertEquals("GB18030", staged.getDetectedCharset());
        assertEquals(content, staged.getDecodedText());
    }

    @Test
    public void decodesUtf16LeWithBom() throws Exception {
        String content = "GitHub\nPassword: Utf16Password!\n";
        byte[] body = content.getBytes(StandardCharsets.UTF_16LE);
        byte[] withBom = new byte[2 + body.length];
        withBom[0] = (byte) 0xFF;
        withBom[1] = (byte) 0xFE;
        System.arraycopy(body, 0, withBom, 2, body.length);

        VaultDocumentImporter.StagedDocument staged = VaultDocumentImporter.decodeFile("utf16.txt", withBom);
        assertEquals("UTF-16LE", staged.getDetectedCharset());
        assertEquals(content, staged.getDecodedText());
    }

    @Test
    public void decodesMarkdownFile() throws Exception {
        String md = "# My Accounts\n\n- Site: GitLab\n- Password: GlSecret123\n";
        VaultDocumentImporter.StagedDocument staged =
                VaultDocumentImporter.decodeFile("accounts.md", md.getBytes(StandardCharsets.UTF_8));
        assertEquals("MD", staged.getSourceFormat());
        assertEquals("accounts", staged.getSuggestedTitle());
        assertEquals(md, staged.getDecodedText());
    }

    @Test
    public void decodesInMemoryDocxFile() throws Exception {
        String docXml = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
                + "<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\">"
                + "<w:body>"
                + "<w:p><w:r><w:t>银行与邮箱清单</w:t></w:r></w:p>"
                + "<w:p><w:r><w:t>邮箱: bob@example.org</w:t></w:r></w:p>"
                + "<w:p><w:r><w:t>密码: DocxSecret#42</w:t></w:r></w:p>"
                + "</w:body></w:document>";
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(baos, StandardCharsets.UTF_8)) {
            zip.putNextEntry(new ZipEntry("word/document.xml"));
            zip.write(docXml.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }

        VaultDocumentImporter.StagedDocument staged =
                VaultDocumentImporter.decodeFile("my-vault.docx", baos.toByteArray());
        assertEquals("DOCX", staged.getSourceFormat());
        assertEquals("my-vault", staged.getSuggestedTitle());
        assertTrue(staged.getDecodedText().contains("银行与邮箱清单"));
        assertTrue(staged.getDecodedText().contains("邮箱: bob@example.org"));
        assertTrue(staged.getDecodedText().contains("密码: DocxSecret#42"));
    }

    @Test
    public void stagesDirectPasteText() throws Exception {
        VaultDocumentImporter.StagedDocument staged =
                VaultDocumentImporter.fromPastedText("", "Wi-Fi: Studio5G\r\nKey: 88776655");
        assertEquals("PASTE", staged.getSourceFormat());
        assertEquals(VaultDocumentImporter.DEFAULT_PASTE_TITLE, staged.getSuggestedTitle());
        assertEquals("Wi-Fi: Studio5G\nKey: 88776655", staged.getDecodedText());
        assertEquals(2, staged.getLineCount());
    }

    @Test
    public void rejectsUnsupportedAndEmptyFiles() {
        try {
            VaultDocumentImporter.decodeFile("secret.pdf", "%PDF-1.7\n...".getBytes(StandardCharsets.US_ASCII));
            fail("PDF should be rejected for secure-note staging");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("TXT"));
        }

        try {
            VaultDocumentImporter.decodeFile("empty.txt", new byte[0]);
            fail("Empty file should be rejected");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("空"));
        }

        try {
            VaultDocumentImporter.fromPastedText("Note", "   \n  ");
            fail("Blank pasted text should be rejected");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("空"));
        }
    }
}
