package cn.xianhua.pocketkit.vault;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

public class VaultGitHubConfigTest {

    @Test
    public void normalizesValidOwnerRepoAndGitHubUrls() {
        assertEquals("alice/my-vault", VaultGitHubConfig.normalizeRepository("alice/my-vault"));
        assertEquals("alice/my.vault_1", VaultGitHubConfig.normalizeRepository("  alice/my.vault_1  "));
        assertEquals("alice/my-vault", VaultGitHubConfig.normalizeRepository("https://github.com/alice/my-vault"));
        assertEquals("alice/my-vault", VaultGitHubConfig.normalizeRepository("https://github.com/alice/my-vault.git"));
        assertEquals("alice/my-vault", VaultGitHubConfig.normalizeRepository("https://www.github.com/alice/my-vault/"));
        assertEquals("alice/my-vault", VaultGitHubConfig.normalizeRepository("git@github.com:alice/my-vault.git"));
        assertEquals("alice/my-vault", VaultGitHubConfig.normalizeRepository("github.com/alice/my-vault"));
    }

    @Test
    public void rejectsNonGitHubHostsAndMalformedInputs() {
        String[] invalid = {
                null,
                "",
                "   ",
                "onlyowner",
                "owner/repo/extra",
                "https://gitlab.com/alice/vault",
                "https://enterprise.example.com/alice/vault",
                "git@gitlab.com:alice/vault.git",
                "evil.com/alice/vault",
                "alice/..",
                "alice/.",
                "-alice/vault",
                "alice-/vault",
                "ali--ce/vault",
                "alice/vault?ref=main",
                "alice/vault#frag",
                "alice/vault\\bad",
                "alice/vault name"
        };
        for (String input : invalid) {
            try {
                VaultGitHubConfig.normalizeRepository(input);
                fail("Expected IllegalArgumentException for repository input: " + input);
            } catch (IllegalArgumentException expected) {
                // expected
            }
        }
    }

    @Test
    public void normalizesAndValidatesBranchPathAndCommitSha() {
        VaultGitHubConfig cfg = new VaultGitHubConfig("https://github.com/alice/vault.git", "  main ", "/sync/vault.pkv1/");
        assertEquals("alice", cfg.getOwner());
        assertEquals("vault", cfg.getRepo());
        assertEquals("alice/vault", cfg.getRepository());
        assertEquals("main", cfg.getBranch());
        assertEquals("sync/vault.pkv1", cfg.getVaultPath());
        assertEquals("alice/vault@main:sync/vault.pkv1", cfg.fileTrackingKey());

        assertEquals("deadbeef0123456789abcdef0123456789abcdef",
                VaultGitHubConfig.validateCommitSha(" deadbeef0123456789abcdef0123456789abcdef "));

        String[] badPaths = {"", "/", "../vault.pkv1", "a/../vault.pkv1", "a\\b.pkv1", "vault.pkv1?x=1", "vault.pkv1#h"};
        for (String p : badPaths) {
            try {
                VaultGitHubConfig.normalizeVaultPath(p);
                fail("Expected IllegalArgumentException for path: " + p);
            } catch (IllegalArgumentException expected) {
                // expected
            }
        }

        String[] badShas = {null, "", "abc", "zzzzzzz", "deadbeef?ref=1", "../deadbeef"};
        for (String s : badShas) {
            try {
                VaultGitHubConfig.validateCommitSha(s);
                fail("Expected IllegalArgumentException for commit SHA: " + s);
            } catch (IllegalArgumentException expected) {
                // expected
            }
        }
    }
}
