package cn.xianhua.pocketkit.vault;

import org.junit.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public final class VaultFilterTest {

    @Test
    public void filtersByScopeCategoryAndInstantSearchAcrossAllFields() {
        VaultEntry github = VaultEntry.newCredential("GitHub")
                .username("alice@example.com")
                .password("s3cr3t!")
                .url("https://github.com")
                .category("开发")
                .notes("主仓库账号")
                .customField("org", "PocketKit")
                .updatedAtEpochMs(2000L)
                .build();
        VaultEntry bank = VaultEntry.newCredential("招商银行")
                .username("6225****")
                .password("998877")
                .category("金融")
                .updatedAtEpochMs(3000L)
                .build();
        VaultEntry wifi = VaultEntry.newSecureNote("家庭网络备忘")
                .notes("SSID: Home-5G\nRouter IP: 192.168.1.1")
                .updatedAtEpochMs(1000L)
                .build();

        List<VaultEntry> all = Arrays.asList(github, bank, wifi);

        assertEquals(Arrays.asList("开发", "金融", VaultFilter.UNCATEGORIZED_LABEL),
                VaultFilter.extractCategories(all));

        // Scope filtering
        assertEquals(2, VaultFilter.filter(all, VaultFilter.Scope.CREDENTIALS, "", "").size());
        assertEquals(1, VaultFilter.filter(all, VaultFilter.Scope.SECURE_NOTES, "", "").size());
        assertEquals(1, VaultFilter.filter(all, VaultFilter.Scope.CATEGORY, "开发", "").size());
        assertEquals(1, VaultFilter.filter(all, VaultFilter.Scope.CATEGORY, VaultFilter.UNCATEGORIZED_LABEL, "").size());

        // Instant search across title, username, url, notes, and custom field values
        assertEquals(1, VaultFilter.filter(all, VaultFilter.Scope.ALL, "", "pocketkit").size());
        assertEquals(1, VaultFilter.filter(all, VaultFilter.Scope.ALL, "", "192.168.1.1").size());
        assertEquals(1, VaultFilter.filter(all, VaultFilter.Scope.ALL, "", "alice@example").size());
        assertTrue(VaultFilter.filter(all, VaultFilter.Scope.ALL, "", "nonexistent-xyz").isEmpty());

        // Sorted by updatedAtEpochMs descending
        List<VaultEntry> ordered = VaultFilter.filter(all, VaultFilter.Scope.ALL, "", "");
        assertEquals("招商银行", ordered.get(0).getTitle());
        assertEquals("GitHub", ordered.get(1).getTitle());
        assertEquals("家庭网络备忘", ordered.get(2).getTitle());
    }

    @Test
    public void filtersTotpScopeAndSearchesByIssuerAccountAndCategory() throws Exception {
        VaultEntry cred = VaultEntry.newCredential("Mail")
                .username("user@mail.example")
                .category("个人")
                .updatedAtEpochMs(1000L)
                .build();
        VaultEntry totpGithub = VaultEntry.newTotp(
                        "GitHub",
                        "dev-ops@company.example",
                        TotpConfig.ofDefault("GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ"))
                .title("")
                .category("开发")
                .updatedAtEpochMs(3000L)
                .build();
        VaultEntry totpAws = VaultEntry.newTotp(
                        "AWS Console",
                        "root-admin@aws.example",
                        TotpConfig.ofDefault("JBSWY3DPEHPK3PXP"))
                .category("云服务")
                .updatedAtEpochMs(2000L)
                .build();

        List<VaultEntry> all = Arrays.asList(cred, totpGithub, totpAws);

        // Scope.TOTP returns only TOTP entries sorted by updatedAt descending
        List<VaultEntry> totpOnly = VaultFilter.filter(all, VaultFilter.Scope.TOTP, "", "");
        assertEquals(2, totpOnly.size());
        assertEquals("GitHub", totpOnly.get(0).getIssuer());
        assertEquals("AWS Console", totpOnly.get(1).getIssuer());

        // Search matches issuer and account case-insensitively even when title is empty
        List<VaultEntry> byIssuer = VaultFilter.filter(all, VaultFilter.Scope.ALL, "", "github");
        assertEquals(1, byIssuer.size());
        assertEquals("dev-ops@company.example", byIssuer.get(0).getAccount());

        List<VaultEntry> byAccount = VaultFilter.filter(all, VaultFilter.Scope.TOTP, "", "root-admin@aws");
        assertEquals(1, byAccount.size());
        assertEquals("AWS Console", byAccount.get(0).getIssuer());

        // Category scope includes categorized TOTP entries
        List<VaultEntry> byCategory = VaultFilter.filter(all, VaultFilter.Scope.CATEGORY, "云服务", "");
        assertEquals(1, byCategory.size());
        assertEquals("AWS Console", byCategory.get(0).getIssuer());
    }
}
