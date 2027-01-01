package cn.xianhua.pocketkit.vault;

import org.junit.Test;

import java.util.Arrays;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class CredentialFieldSuggesterTest {

    @Test
    public void suggestsFieldsFromChineseLabels() {
        CredentialFieldSuggester.Suggestion s = CredentialFieldSuggester.suggest(Arrays.asList(
                "【招商银行网银】",
                "网址：https://cmbchina.com/login",
                "账号：6225880123456789",
                "登录密码：Cmb:Pass#2026",
                "交易密码：889900",
                "分类：金融",
                "备注：U盾在书房抽屉",
                "客服电话：95555"
        ));

        assertEquals("招商银行网银", s.getTitle());
        assertEquals("https://cmbchina.com/login", s.getUrl());
        assertEquals("6225880123456789", s.getUsername());
        assertEquals("Cmb:Pass#2026", s.getPassword());
        assertEquals("金融", s.getCategory());
        assertEquals("U盾在书房抽屉", s.getNotes());
        assertEquals("889900", s.getCustomFields().get("交易密码"));
        assertEquals("95555", s.getCustomFields().get("客服电话"));
        assertFalse("toString must never leak password", s.toString().contains("Cmb:Pass#2026"));
    }

    @Test
    public void suggestsFieldsFromEnglishLabelsAndMarkdown() {
        CredentialFieldSuggester.Suggestion s = CredentialFieldSuggester.suggest(Arrays.asList(
                "## GitHub Enterprise",
                "- URL: https://github.example.com:8443/login",
                "- Username: dev-user@example.com",
                "- Password: gh_My=Complex:Password!",
                "- Category: Work",
                "- 2FA Recovery: ABCD-EFGH-1234",
                "SSH key stored on YubiKey"
        ));

        assertEquals("GitHub Enterprise", s.getTitle());
        assertEquals("https://github.example.com:8443/login", s.getUrl());
        assertEquals("dev-user@example.com", s.getUsername());
        assertEquals("gh_My=Complex:Password!", s.getPassword());
        assertEquals("Work", s.getCategory());
        assertEquals("ABCD-EFGH-1234", s.getCustomFields().get("2FA Recovery"));
        assertEquals("SSH key stored on YubiKey", s.getNotes());
    }

    @Test
    public void handlesBareUrlEmailAndStripsExtractedMarker() {
        CredentialFieldSuggester.Suggestion s = CredentialFieldSuggester.suggest(Arrays.asList(
                "[已提取] https://mail.proton.me/u/0/inbox",
                "[已提取] alice@proton.me",
                "pwd = SuperSecret99"
        ));

        assertEquals("mail.proton.me", s.getTitle());
        assertEquals("https://mail.proton.me/u/0/inbox", s.getUrl());
        assertEquals("alice@proton.me", s.getUsername());
        assertEquals("SuperSecret99", s.getPassword());
        assertTrue(s.getCustomFields().isEmpty());
    }

    @Test
    public void handlesEmptySelectionGracefully() {
        CredentialFieldSuggester.Suggestion s = CredentialFieldSuggester.suggest("");
        assertEquals("", s.getTitle());
        assertEquals("", s.getUsername());
        assertEquals("", s.getPassword());
        assertEquals("", s.getUrl());
        assertEquals("", s.getNotes());
        assertTrue(s.getCustomFields().isEmpty());
    }
}
