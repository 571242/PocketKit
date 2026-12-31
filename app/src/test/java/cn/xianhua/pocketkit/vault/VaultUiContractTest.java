package cn.xianhua.pocketkit.vault;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import cn.xianhua.pocketkit.TestPaths;
import cn.xianhua.pocketkit.ToolCatalog;
import cn.xianhua.pocketkit.VaultActivity;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Contract tests verifying FLAG_SECURE enforcement, zero Logcat plaintext leakage,
 * and catalog/manifest registration for VaultActivity (K01).
 */
public class VaultUiContractTest {

    @Test
    public void vaultActivityCatalogAndManifestRegistration() throws Exception {
        assertTrue(VaultActivity.supports("K01"));
        assertFalse(VaultActivity.supports("D04"));
        assertTrue(VaultActivity.limitation("K01").contains("Argon2id"));

        assertEquals("安全与隐私", ToolCatalog.category("K01", "UNMAPPED"));
        assertEquals("离线密码保险库", ToolCatalog.name("K01", ""));
        assertTrue(ToolCatalog.keywords("K01").contains("安全笔记"));
        assertTrue(ToolCatalog.keywords("K01").contains("vault"));

        Path root = TestPaths.repoRoot();
        String manifest = Files.readString(root.resolve("app/src/main/AndroidManifest.xml"), StandardCharsets.UTF_8);
        assertTrue("VaultActivity must be registered in AndroidManifest.xml",
                manifest.contains("android:name=\".VaultActivity\""));
        assertTrue("VaultActivity must be non-exported",
                manifest.contains("android:name=\".VaultActivity\" android:label=\"拾用·离线密码保险库\" android:exported=\"false\""));

        String catalogJson = Files.readString(root.resolve("app/src/main/assets/selected-tools.json"), StandardCharsets.UTF_8);
        assertTrue(catalogJson.contains("\"id\": \"K01\""));
        assertTrue(catalogJson.contains("\"module\": \"VaultActivity\""));
    }

    @Test
    public void vaultActivityEnforcesFlagSecureAndZeroPlaintextLogging() throws Exception {
        Path root = TestPaths.repoRoot();
        String activitySrc = Files.readString(
                root.resolve("app/src/main/java/cn/xianhua/pocketkit/VaultActivity.java"), StandardCharsets.UTF_8);

        assertTrue("VaultActivity must apply FLAG_SECURE to Activity window",
                activitySrc.contains("getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE)"));
        assertTrue("VaultActivity must apply FLAG_SECURE to dialogs",
                activitySrc.contains("window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)"));
        assertFalse("VaultActivity must never call android.util.Log",
                activitySrc.contains("android.util.Log") || activitySrc.contains("Log.d(")
                        || activitySrc.contains("Log.i(") || activitySrc.contains("Log.e(")
                        || activitySrc.contains("Log.w("));
        assertFalse("VaultActivity must never create temp plaintext cache files",
                activitySrc.contains("createTempFile") || activitySrc.contains("getCacheDir"));
    }
}
