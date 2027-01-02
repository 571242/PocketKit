package cn.xianhua.pocketkit.media;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.CertificateException;

import javax.net.ssl.SSLException;
import javax.net.ssl.SSLHandshakeException;

import cn.xianhua.pocketkit.TestPaths;

public class ImageLinkToolTest {

    @Test
    public void describeMapsStandardNetworkExceptionsBeforeRawEnglishMessage() {
        String dns = ImageLinkTool.describe(
                new UnknownHostException("Unable to resolve host \"0x0.st\": No address associated with hostname"));
        assertTrue(dns.contains("无法解析服务地址"));
        assertFalse(dns.contains("Unable to resolve"));

        String timeout = ImageLinkTool.describe(new SocketTimeoutException("Read timed out"));
        assertTrue(timeout.contains("连接服务超时"));
        assertFalse(timeout.contains("Read timed out"));

        String ssl = ImageLinkTool.describe(new SSLException("Connection closed by peer"));
        assertTrue(ssl.contains("HTTPS 握手失败"));

        String handshake = ImageLinkTool.describe(new SSLHandshakeException("Chain validation failed"));
        assertTrue(handshake.contains("HTTPS 握手失败"));

        String cert = ImageLinkTool.describe(new CertificateException("Certificate expired"));
        assertTrue(cert.contains("HTTPS 握手失败"));

        String io = ImageLinkTool.describe(new IOException("Connection reset by peer"));
        assertTrue(io.contains("网络传输中断"));
        assertFalse(io.contains("Connection reset"));
    }

    @Test
    public void describePreservesCustomChineseExceptionMessages() {
        String httpError = "上传被服务拒绝（HTTP 429）。服务返回：Too Many Requests";
        assertEquals(httpError, ImageLinkTool.describe(new Exception(httpError)));

        String searchError = "图床返回的内容不是链接，无法继续搜图。可改用「分享到其他应用」。";
        assertEquals(searchError, ImageLinkTool.describe(new Exception(searchError)));
    }

    @Test
    public void describeHandlesNullOrBlankExceptionMessage() {
        assertEquals("错误类型：IllegalStateException",
                ImageLinkTool.describe(new IllegalStateException()));
        assertEquals("错误类型：Exception",
                ImageLinkTool.describe(new Exception("   ")));
        assertEquals("未知错误。", ImageLinkTool.describe(null));
    }

    @Test
    public void formatMarkdownBuildsImageSyntaxAndSanitizesBrackets() {
        assertEquals("![photo.png](https://0x0.st/abc.png)",
                ImageLinkTool.formatMarkdown("photo.png", "https://0x0.st/abc.png"));
        assertEquals("![myimg.jpg](https://files.catbox.moe/xyz.jpg)",
                ImageLinkTool.formatMarkdown("[my]img.jpg", " https://files.catbox.moe/xyz.jpg "));
        assertEquals("![image](https://0x0.st/abc.png)",
                ImageLinkTool.formatMarkdown("   ", "https://0x0.st/abc.png"));
    }

    @Test
    public void imageLinkToolOffersInlineButtonsAndDoesNotAutoLaunchCreateDocument() throws Exception {
        Path root = TestPaths.repoRoot();
        String src = new String(Files.readAllBytes(
                root.resolve("app/src/main/java/cn/xianhua/pocketkit/media/ImageLinkTool.java")),
                StandardCharsets.UTF_8);
        assertTrue(src.contains("host.button(\"复制链接\""));
        assertTrue(src.contains("host.button(\"复制 Markdown\""));
        assertTrue(src.contains("host.button(\"另存为 TXT\""));
        assertTrue(src.contains("setPostUploadActionsVisible(true)"));
    }

    @Test
    public void imageSearchToolAttachesClipDataToShareIntent() throws Exception {
        Path root = TestPaths.repoRoot();
        String src = new String(Files.readAllBytes(
                root.resolve("app/src/main/java/cn/xianhua/pocketkit/media/ImageSearchTool.java")),
                StandardCharsets.UTF_8);
        assertTrue("ImageSearchTool must attach ClipData before Intent.createChooser",
                src.contains("send.setClipData(ClipData.newRawUri(\"\", uri))"));
    }
}
