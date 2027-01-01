package cn.xianhua.pocketkit.vault;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public final class VaultImportParserTest {

    @Test
    public void parsesStructuredAndUnstructuredBlocksIntoEditableDrafts() {
        String raw = "GitHub\n"
                + "账号: alice@example.com\n"
                + "密码: SuperSecret#2026\n"
                + "网址: https://github.com\n"
                + "分类: 开发\n"
                + "备注: 开启了硬件密钥\n"
                + "\n"
                + "---\n"
                + "路由器恢复记录\n"
                + "LAN IP 192.168.50.1\n"
                + "PPPoE 宽带编号 021-8899\n";

        List<VaultImportParser.Candidate> drafts = VaultImportParser.parseDrafts(raw);
        assertEquals(2, drafts.size());

        VaultImportParser.Candidate first = drafts.get(0);
        assertTrue(first.selected);
        assertEquals(VaultEntry.Type.CREDENTIAL, first.type);
        assertEquals("GitHub", first.title);
        assertEquals("alice@example.com", first.username);
        assertEquals("SuperSecret#2026", first.password);
        assertEquals("https://github.com", first.url);
        assertEquals("开发", first.category);
        assertEquals("开启了硬件密钥", first.notes);

        // User edits candidate before confirming conversion
        first.category = "工作开发";
        VaultEntry entry1 = first.toVaultEntry();
        assertEquals("工作开发", entry1.getCategory());
        assertEquals(VaultEntry.Type.CREDENTIAL, entry1.getType());

        VaultImportParser.Candidate second = drafts.get(1);
        assertEquals(VaultEntry.Type.SECURE_NOTE, second.type);
        assertEquals("路由器恢复记录", second.title);
        assertTrue(second.notes.contains("192.168.50.1"));
    }

    @Test
    public void blankInputReturnsEmptyDraftList() {
        assertTrue(VaultImportParser.parseDrafts("   \n\n  ").isEmpty());
        assertTrue(VaultImportParser.parseDrafts(null).isEmpty());
    }
}
