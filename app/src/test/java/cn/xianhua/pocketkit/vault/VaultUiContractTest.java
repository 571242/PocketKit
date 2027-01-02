package cn.xianhua.pocketkit.vault;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import cn.xianhua.pocketkit.TestPaths;
import cn.xianhua.pocketkit.VaultActivity;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Contract & deduplication checks for the unified canonical {@link VaultActivity} ({@code D06}).
 */
public final class VaultUiContractTest {

    @Test
    public void canonicalVaultActivityContractAndDeduplication() throws Exception {
        assertTrue(VaultActivity.supports("D06"));
        assertFalse(VaultActivity.supports("D05"));
        assertFalse(VaultActivity.supports("K01"));
        assertFalse(VaultActivity.limitation("D06").isEmpty());

        Path root = TestPaths.repoRoot();
        String vaultActivitySrc = readUtf8(root.resolve("app/src/main/java/cn/xianhua/pocketkit/VaultActivity.java"));
        assertTrue("VaultActivity must set FLAG_SECURE", vaultActivitySrc.contains("FLAG_SECURE"));
        assertTrue("VaultActivity must use VaultSessionManager", vaultActivitySrc.contains("VaultSessionManager"));
        assertTrue("VaultActivity must use SensitiveClipboardHelper", vaultActivitySrc.contains("SensitiveClipboardHelper"));
        assertTrue("VaultActivity must use VaultBiometricPrompt", vaultActivitySrc.contains("VaultBiometricPrompt"));
        assertTrue("VaultActivity must use VaultDocumentImporter", vaultActivitySrc.contains("VaultDocumentImporter"));
        assertTrue("VaultActivity must use SecureNoteLineEditor", vaultActivitySrc.contains("SecureNoteLineEditor"));
        assertTrue("VaultActivity must instantiate VaultGitHubSyncCoordinator",
                vaultActivitySrc.contains("new VaultGitHubSyncCoordinator"));
        assertTrue("VaultActivity must instantiate VaultGitHubCredentialStore",
                vaultActivitySrc.contains("new VaultGitHubCredentialStore"));
        assertTrue("VaultActivity must instantiate VaultSyncConfigStore",
                vaultActivitySrc.contains("new VaultSyncConfigStore"));
        assertTrue("VaultActivity must use VaultWebDavSyncCoordinator",
                vaultActivitySrc.contains("VaultWebDavSyncCoordinator"));
        assertTrue("VaultActivity must use VaultSyncUiHelper",
                vaultActivitySrc.contains("VaultSyncUiHelper"));
        assertFalse("VaultActivity must not call android.util.Log", vaultActivitySrc.contains("android.util.Log"));

        String helperSrc = readUtf8(root.resolve("app/src/main/java/cn/xianhua/pocketkit/vault/VaultSyncUiHelper.java"));
        assertTrue("VaultSyncUiHelper must enforce verifyPrivateRepository",
                helperSrc.contains("verifyPrivateRepository"));
        assertTrue("VaultSyncUiHelper must refresh VaultSessionManager after restore/pull/merge",
                helperSrc.contains("reloadFromStore"));

        // Existing transports and engine must remain intact (no unapproved deletions)
        assertTrue(Files.exists(root.resolve("app/src/main/java/cn/xianhua/pocketkit/vault/GitHubVaultSyncTransport.java")));
        assertTrue(Files.exists(root.resolve("app/src/main/java/cn/xianhua/pocketkit/vault/WebDavVaultSyncTransport.java")));
        assertTrue(Files.exists(root.resolve("app/src/main/java/cn/xianhua/pocketkit/vault/VaultSyncEngine.java")));

        // Verify zero duplicate classes from PRs #67/#69/#60/#64 exist
        assertFalse(Files.exists(root.resolve("app/src/main/java/cn/xianhua/pocketkit/vault/VaultSyncClient.java")));
        assertFalse(Files.exists(root.resolve("app/src/main/java/cn/xianhua/pocketkit/vault/VaultSessionGuard.java")));
        assertFalse(Files.exists(root.resolve("app/src/main/java/cn/xianhua/pocketkit/vault/VaultSyncHttpClient.java")));
        assertFalse(Files.exists(root.resolve("app/src/main/java/cn/xianhua/pocketkit/vault/TotpAlgorithm.java")));
        assertFalse(Files.exists(root.resolve("app/src/main/java/cn/xianhua/pocketkit/vault/TotpUriParser.java")));
        assertFalse(Files.exists(root.resolve("app/src/main/java/cn/xianhua/pocketkit/vault/TotpEnrollmentData.java")));
        assertFalse(Files.exists(root.resolve("app/src/main/java/cn/xianhua/pocketkit/vault/TotpParseException.java")));
        assertFalse(Files.exists(root.resolve("app/src/main/java/cn/xianhua/pocketkit/TotpEnrollmentActivity.java")));
    }

    private static String readUtf8(Path path) throws Exception {
        return new String(Files.readAllBytes(path), StandardCharsets.UTF_8);
    }
}
