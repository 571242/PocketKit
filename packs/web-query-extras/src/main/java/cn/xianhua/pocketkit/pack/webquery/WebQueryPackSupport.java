package cn.xianhua.pocketkit.pack.webquery;

import cn.xianhua.pocketkit.device.Http;

/**
 * Shared HTTP formatting helpers for the web-query-extras optional pack.
 *
 * <p>Mirrors the package-private helpers in {@code cn.xianhua.pocketkit.device.WebQueryTools}
 * so pack classes loaded via a separate classloader never trigger cross-classloader
 * package-private access errors.
 */
public final class WebQueryPackSupport {

    private WebQueryPackSupport() {
    }

    /** 统一的失败描述：区分连接层失败与 HTTP 错误码，并附上服务端正文片段。 */
    public static String failureText(Http.Response response) {
        if (response.error != null) {
            return "网络错误：" + response.error;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("服务端返回 HTTP ").append(response.status);
        if (response.status == 404) {
            sb.append("（资源不存在）");
        } else if (response.status == 429) {
            sb.append("（请求过于频繁，被限流，请稍后再试）");
        } else if (response.status >= 500) {
            sb.append("（服务端故障）");
        }
        if (response.body != null && !response.body.isEmpty()) {
            String snippet = response.body.length() > 200 ? response.body.substring(0, 200) : response.body;
            sb.append("\n返回内容片段：").append(snippet);
        }
        return sb.toString();
    }

    public static String encode(String value) {
        try {
            return java.net.URLEncoder.encode(value, "UTF-8");
        } catch (java.io.UnsupportedEncodingException ex) {
            return value;
        }
    }
}
