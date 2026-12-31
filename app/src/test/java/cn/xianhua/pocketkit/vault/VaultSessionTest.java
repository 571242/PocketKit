package cn.xianhua.pocketkit.vault;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class VaultSessionTest {

    @Rule
    public final TemporaryFolder tempFolder = new TemporaryFolder();

    private VaultStore newFastStore(File dir) {
        return new VaultStore(
                VaultFileBackend.jvmAtomic(new File(dir, VaultStore.DEFAULT_FILE_NAME)),
                true,
                Pkv1Header.MIN_MEMORY_KIB,
                Pkv1Header.MIN_ITERATIONS,
                Pkv1Header.MIN_PARALLELISM);
    }

    @Test
    public void stageSecureNoteThenIncrementallyExtractWithMarkAndRemove() throws Exception {
        File dir = tempFolder.newFolder("vault-session-flow");
        VaultStore store = newFastStore(dir);
        AtomicLong clock = new AtomicLong(1_000_000L);
        VaultSession session = new VaultSession(store, 60_000L, clock::get);

        char[] masterPassword = "OwnerMasterPassword#2026".toCharArray();
        session.createVault(masterPassword);
        assertTrue(session.isUnlocked());

        // 1. Stage messy local document as single encrypted Secure Note
        String rawDoc = "GitHub\n"
                + "账号: dev@example.com\n"
                + "密码: GhPassword!99\n"
                + "\n"
                + "公司VPN\n"
                + "user: vpn_user\n"
                + "pass: VpnSecret!88\n"
                + "\n"
                + "Wi-Fi备忘: Home-5G / 12345678";
        VaultDocumentImporter.StagedDocument staged =
                VaultDocumentImporter.decodeFile("messy.txt", rawDoc.getBytes(StandardCharsets.UTF_8));
        VaultDocument afterStage = session.stageSecureNote(
                staged.getSuggestedTitle(), "待整理", staged.getDecodedText(), staged.getSourceFormat());
        assertEquals(1, afterStage.getEntries().size());
        VaultEntry note = afterStage.getEntries().get(0);
        assertEquals(VaultEntry.Type.SECURE_NOTE, note.getType());

        // Verify zero plaintext leakage on disk
        String diskLatin = new String(Files.readAllBytes(store.getVaultFile().toPath()), StandardCharsets.ISO_8859_1);
        assertFalse(diskLatin.contains("GhPassword!99"));
        assertFalse(diskLatin.contains("VpnSecret!88"));
        assertFalse(diskLatin.contains("Home-5G"));

        // 2. Select lines 0..2, suggest fields, confirm extraction with MARK_EXTRACTED
        List<String> lines = SecureNoteLineEditor.splitLines(note.getNotes());
        Set<Integer> ghSelection = new HashSet<>(Arrays.asList(0, 1, 2));
        CredentialFieldSuggester.Suggestion ghSug =
                CredentialFieldSuggester.suggest(SecureNoteLineEditor.extractSelectedLines(lines, ghSelection));
        assertEquals("GitHub", ghSug.getTitle());
        assertEquals("dev@example.com", ghSug.getUsername());
        assertEquals("GhPassword!99", ghSug.getPassword());

        VaultEntry ghCred = VaultEntry.newCredential(ghSug.getTitle())
                .username(ghSug.getUsername())
                .password(ghSug.getPassword())
                .category("开发")
                .build();
        VaultDocument afterFirstExtract = session.confirmExtractCredential(
                note.getId(), ghSelection, ghCred, SecureNoteLineEditor.PostExtractAction.MARK_EXTRACTED);
        assertEquals(2, afterFirstExtract.getEntries().size());

        VaultEntry updatedNote = afterFirstExtract.findEntryById(note.getId());
        assertNotNull(updatedNote);
        assertTrue(updatedNote.getNotes().startsWith("[已提取] GitHub\n[已提取] 账号: dev@example.com\n[已提取] 密码: GhPassword!99"));
        assertTrue(updatedNote.getNotes().contains("Wi-Fi备忘: Home-5G / 12345678"));

        // 3. Select lines 4..6, confirm extraction with REMOVE_LINES
        Set<Integer> vpnSelection = new HashSet<>(Arrays.asList(4, 5, 6));
        VaultEntry vpnCred = VaultEntry.newCredential("公司VPN")
                .username("vpn_user")
                .password("VpnSecret!88")
                .build();
        VaultDocument afterSecondExtract = session.confirmExtractCredential(
                note.getId(), vpnSelection, vpnCred, SecureNoteLineEditor.PostExtractAction.REMOVE_LINES);
        assertEquals(3, afterSecondExtract.getEntries().size());

        VaultEntry noteAfterRemove = afterSecondExtract.findEntryById(note.getId());
        assertNotNull(noteAfterRemove);
        assertFalse(noteAfterRemove.getNotes().contains("VpnSecret!88"));
        assertTrue(noteAfterRemove.getNotes().contains("Wi-Fi备忘: Home-5G / 12345678"));

        // 4. Re-unlock from disk and verify persisted state matches
        session.lock();
        assertFalse(session.isUnlocked());
        VaultDocument reopened = session.unlock(masterPassword);
        assertEquals(3, reopened.getEntries().size());
        assertEquals(noteAfterRemove.getNotes(), reopened.findEntryById(note.getId()).getNotes());
    }

    @Test
    public void autoLockClearsSessionNotifiesListenerAndPreventsWrites() throws Exception {
        File dir = tempFolder.newFolder("vault-session-autolock");
        VaultStore store = newFastStore(dir);
        AtomicLong clock = new AtomicLong(5_000L);
        VaultSession session = new VaultSession(store, 30_000L, clock::get);

        AtomicBoolean lockNotified = new AtomicBoolean(false);
        session.addLockListener(() -> lockNotified.set(true));

        char[] masterPassword = "AutoLockPassword#1".toCharArray();
        session.createVault(masterPassword);
        session.stageSecureNote("Memo", "个人", "Recovery: 1111-2222", "PASTE");
        long revisionBeforeLock = session.getDocument().getRevision();

        // Advance clock past auto-lock timeout
        clock.addAndGet(31_000L);
        assertFalse(session.isUnlocked());
        assertTrue("Lock listener must be notified on auto-lock", lockNotified.get());

        // Attempting to write while locked must fail and leave vault unchanged
        try {
            session.confirmExtractCredential(
                    null,
                    null,
                    VaultEntry.newCredential("ShouldNotSave").password("nope").build(),
                    SecureNoteLineEditor.PostExtractAction.KEEP_UNCHANGED);
            fail("Write must fail when vault is auto-locked");
        } catch (VaultException expected) {
            assertEquals(VaultException.ErrorCode.AUTHENTICATION_FAILED, expected.getErrorCode());
        }

        // Verify vault on disk is untouched
        VaultDocument reopened = store.unlock(masterPassword);
        assertEquals(revisionBeforeLock, reopened.getRevision());
        assertEquals(1, reopened.getEntries().size());
    }
}
