package cn.xianhua.pocketkit.vault;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class VaultStoreTest {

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
    public void createUnlockSaveAndChangePasswordLifecycle() throws Exception {
        File dir = tempFolder.newFolder("vault-lifecycle");
        VaultStore store = newFastStore(dir);
        char[] password = "MasterPassword-v1-主密码".toCharArray();

        VaultEntry cred = VaultEntry.newCredential("GitHub")
                .username("xianhua")
                .password("ghp_SecretToken123456")
                .url("https://github.com")
                .category("Dev")
                .notes("2FA enabled")
                .customField("org", "PocketKit")
                .build();
        VaultDocument created = store.create(VaultDocument.of(Arrays.asList(cred)), password);
        assertEquals(1L, created.getRevision());
        assertTrue(store.exists());

        byte[] rawAfterCreate = Files.readAllBytes(store.getVaultFile().toPath());
        Pkv1Header header1 = Pkv1Envelope.inspectHeader(rawAfterCreate);
        // Verify zero plaintext leakage on disk
        String rawLatin = new String(rawAfterCreate, StandardCharsets.ISO_8859_1);
        assertFalse(rawLatin.contains("ghp_SecretToken123456"));
        assertFalse(rawLatin.contains("xianhua"));

        VaultDocument unlocked = store.unlock(password);
        assertEquals(created, unlocked);

        // Consecutive save: monotonic revision increment, distinct 12-byte nonce, distinct ciphertext
        VaultEntry note = VaultEntry.newSecureNote("Wi-Fi 备忘")
                .notes("SSID: Home-5G / Pass: 99887766")
                .build();
        VaultDocument saved = store.save(unlocked.withAddedEntry(note), password);
        assertEquals(2L, saved.getRevision());

        byte[] rawAfterSave = Files.readAllBytes(store.getVaultFile().toPath());
        Pkv1Header header2 = Pkv1Envelope.inspectHeader(rawAfterSave);
        assertFalse("Consecutive save must use a fresh 32-byte random salt",
                Arrays.equals(header1.getSalt(), header2.getSalt()));
        assertFalse("Consecutive save must use a fresh 12-byte nonce",
                Arrays.equals(header1.getNonce(), header2.getNonce()));
        assertFalse("Consecutive save must produce distinct ciphertext",
                Arrays.equals(rawAfterCreate, rawAfterSave));

        // Change master password: fresh 32-byte salt, fresh nonce, old password rejected
        char[] newPassword = "MasterPassword-v2-新密码".toCharArray();
        VaultDocument rekeyed = store.changeMasterPassword(password, newPassword);
        assertEquals(3L, rekeyed.getRevision());

        Pkv1Header header3 = store.inspectLocalHeader();
        assertFalse("Password change must rotate 32-byte salt",
                Arrays.equals(header2.getSalt(), header3.getSalt()));
        assertFalse("Password change must rotate 12-byte nonce",
                Arrays.equals(header2.getNonce(), header3.getNonce()));

        try {
            store.unlock(password);
            fail("Old password must be rejected after password change");
        } catch (VaultException ex) {
            assertEquals(VaultException.ErrorCode.AUTHENTICATION_FAILED, ex.getErrorCode());
        }
        assertEquals(rekeyed, store.unlock(newPassword));
    }

    @Test
    public void failedAtomicWritePreservesPreviousValidVaultFile() throws Exception {
        File dir = tempFolder.newFolder("vault-atomic");
        File target = new File(dir, VaultStore.DEFAULT_FILE_NAME);
        VaultFileBackend delegate = VaultFileBackend.jvmAtomic(target);
        AtomicBoolean failNextWrite = new AtomicBoolean(false);

        VaultFileBackend faultInjectingBackend = new VaultFileBackend() {
            @Override
            public File targetFile() {
                return delegate.targetFile();
            }

            @Override
            public boolean exists() {
                return delegate.exists();
            }

            @Override
            public byte[] read() throws IOException {
                return delegate.read();
            }

            @Override
            public void write(byte[] data) throws IOException {
                if (failNextWrite.get()) {
                    throw new IOException("Simulated disk full during atomic write");
                }
                delegate.write(data);
            }

            @Override
            public void delete() throws IOException {
                delegate.delete();
            }
        };

        VaultStore store = new VaultStore(
                faultInjectingBackend,
                true,
                Pkv1Header.MIN_MEMORY_KIB,
                Pkv1Header.MIN_ITERATIONS,
                Pkv1Header.MIN_PARALLELISM);

        char[] password = "atomic-test-password".toCharArray();
        VaultEntry initialEntry = VaultEntry.newCredential("InitialEntry")
                .username("user1")
                .password("pass1")
                .build();
        VaultDocument initialDoc = store.create(VaultDocument.of(Arrays.asList(initialEntry)), password);
        byte[] validBytesBeforeFailure = Files.readAllBytes(target.toPath());

        // Trigger write failure on second save
        failNextWrite.set(true);
        try {
            store.save(
                    initialDoc.withAddedEntry(VaultEntry.newSecureNote("ShouldNotPersist").notes("x").build()),
                    password);
            fail("Expected VaultException on simulated write failure");
        } catch (VaultException ex) {
            assertEquals(VaultException.ErrorCode.IO_ERROR, ex.getErrorCode());
        }

        // Previous valid vault file must be byte-for-byte intact and still unlockable
        assertArrayEquals(validBytesBeforeFailure, Files.readAllBytes(target.toPath()));
        assertEquals(initialDoc, store.unlock(password));
    }

    @Test
    public void encryptedBackupExportAndImportIntoFreshStore() throws Exception {
        File deviceADir = tempFolder.newFolder("device-a");
        File deviceBDir = tempFolder.newFolder("device-b");
        File backupFile = new File(tempFolder.newFolder("backups"), "pocketkit-backup.pkv1");

        VaultStore deviceA = newFastStore(deviceADir);
        char[] masterPassword = "CrossDeviceMasterPassword!2026".toCharArray();

        VaultEntry cred = VaultEntry.newCredential("Email")
                .username("me@example.com")
                .password("EmailSecret#42")
                .url("https://mail.example.com")
                .category("Personal")
                .notes("Backup test")
                .customField("IMAP", "imap.example.com:993")
                .build();
        VaultEntry note = VaultEntry.newSecureNote("License Key")
                .notes("XXXX-YYYY-ZZZZ")
                .build();
        VaultDocument docA = deviceA.create(VaultDocument.of(Arrays.asList(cred, note)), masterPassword);
        Pkv1Header localHeaderA = deviceA.inspectLocalHeader();

        // Export encrypted backup to file (never writes plaintext)
        deviceA.exportBackup(masterPassword, backupFile);
        assertTrue(backupFile.isFile());
        byte[] backupBytes = Files.readAllBytes(backupFile.toPath());
        Pkv1Header backupHeader = Pkv1Envelope.inspectHeader(backupBytes);
        assertFalse("Exported backup must use a fresh 32-byte salt",
                Arrays.equals(localHeaderA.getSalt(), backupHeader.getSalt()));
        assertFalse("Exported backup must use a fresh 12-byte nonce",
                Arrays.equals(localHeaderA.getNonce(), backupHeader.getNonce()));
        String backupRaw = new String(backupBytes, StandardCharsets.ISO_8859_1);
        assertFalse(backupRaw.contains("EmailSecret#42"));
        assertFalse(backupRaw.contains("XXXX-YYYY-ZZZZ"));

        // Import into a completely fresh VaultStore (new device) using only the master password
        VaultStore deviceB = newFastStore(deviceBDir);
        assertFalse(deviceB.exists());
        VaultDocument importedOnB = deviceB.importBackup(backupFile, masterPassword);
        assertEquals(docA, importedOnB);
        assertTrue(deviceB.exists());
        assertEquals(docA, deviceB.unlock(masterPassword));

        // Stream export + tampered import must NOT overwrite existing valid vault on device B
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        deviceA.exportBackup(masterPassword, baos);
        byte[] tamperedBackup = baos.toByteArray();
        tamperedBackup[tamperedBackup.length - 1] ^= 0x01;
        try {
            deviceB.importBackup(new ByteArrayInputStream(tamperedBackup), masterPassword);
            fail("Tampered backup must be rejected");
        } catch (VaultException ex) {
            assertEquals(VaultException.ErrorCode.AUTHENTICATION_FAILED, ex.getErrorCode());
        }
        // Existing vault on device B must remain completely intact
        assertEquals(docA, deviceB.unlock(masterPassword));
    }
}
