package cn.xianhua.pocketkit;

import android.app.Activity;
import cn.xianhua.pocketkit.totp.TotpActivity;
import java.nio.file.Path;
import org.junit.Test;

/** Pure JVM regression tests for the Security tab Vault & TOTP launcher hub contracts. */
public final class SecurityHubSheetTest {

    @Test
    public void verifyDefaultVaultLauncherExtensionSlot() {
        SecurityHubSheet.VaultLauncher launcher = SecurityHubSheet.defaultVaultLauncher();
        require(launcher != null, "defaultVaultLauncher must not be null");
        require(!launcher.isAvailable(), "default pending vault launcher must report unavailable until PR 67/63 plugs in");
        require(launcher.statusBadge() != null && !launcher.statusBadge().trim().isEmpty(),
                "default vault launcher must provide a non-empty status badge");
        require(launcher.summary() != null && !launcher.summary().trim().isEmpty(),
                "default vault launcher must provide a non-empty summary");
    }

    @Test
    public void verifyCustomVaultLauncherContract() {
        boolean[] launched = {false};
        SecurityHubSheet.VaultLauncher custom = new SecurityHubSheet.VaultLauncher() {
            @Override public boolean isAvailable() { return true; }
            @Override public void launch(Activity activity) { launched[0] = true; }
            @Override public String statusBadge() { return "已就绪"; }
            @Override public String summary() { return "打开加密密码保险库"; }
        };
        require(custom.isAvailable(), "custom vault launcher should report available");
        custom.launch(null);
        require(launched[0], "custom vault launcher should execute launch callback");
    }

    @Test
    public void verifyTotpActivityReflectionContract() {
        require(TotpActivity.supports("T01"), "TotpActivity.supports must return true for T01");
        require(!TotpActivity.supports("D03"), "TotpActivity.supports must return false for unrelated IDs");
        require(!TotpActivity.supports(null), "TotpActivity.supports must handle null safely");
        require("".equals(TotpActivity.limitation("T01")), "TotpActivity.limitation must return empty string");
    }

    @Test
    public void verifyMainActivitySecurityHubWiring() throws Exception {
        Path root = TestPaths.repoRoot();
        String main = TestPaths.readUtf8(root.resolve("app/src/main/java/cn/xianhua/pocketkit/MainActivity.java"));
        require(!main.contains("PKV1 加密保险库与 TOTP 入口已预留于安全与隐私中心"),
                "MainActivity must not retain the placeholder Security hero Toast");
        require(main.contains("this::openSecurityHub"), "Security hero card must invoke openSecurityHub()");
        require(main.contains("new SecurityHubSheet("), "openSecurityHub must instantiate SecurityHubSheet");
        require(main.contains("openId(\"T01\")"), "Security hub must launch T01 TOTP Authenticator");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
