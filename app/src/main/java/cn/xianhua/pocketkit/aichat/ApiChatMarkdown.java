package cn.xianhua.pocketkit.aichat;

import java.util.List;
import org.commonmark.Extension;
import org.commonmark.ext.gfm.tables.TablesExtension;
import org.commonmark.node.Node;
import org.commonmark.parser.Parser;
import org.commonmark.renderer.html.HtmlRenderer;

/**
 * Lightweight CommonMark 0.24.0 renderer for assistant replies with raw HTML escaping enabled.
 *
 * <p>Uses the bundled {@code org.commonmark:commonmark:0.24.0} and
 * {@code commonmark-ext-gfm-tables:0.24.0} dependencies already declared in {@code app/build.gradle}.
 */
public final class ApiChatMarkdown {

    private static final List<Extension> EXTENSIONS = List.of(TablesExtension.create());
    private static final Parser PARSER = Parser.builder().extensions(EXTENSIONS).build();
    private static final HtmlRenderer RENDERER = HtmlRenderer.builder()
            .extensions(EXTENSIONS)
            .escapeHtml(true)
            .softbreak("<br/>")
            .build();

    private ApiChatMarkdown() { }

    /**
     * Converts Markdown to safe escaped HTML suitable for {@code Html.fromHtml(...)}.
     * Raw HTML tags in the assistant output are escaped rather than interpreted.
     */
    public static String toSafeHtml(String markdown) {
        if (markdown == null || markdown.isEmpty()) {
            return "";
        }
        Node doc = PARSER.parse(markdown);
        String html = RENDERER.render(doc);
        return html == null ? "" : html.trim();
    }
}
