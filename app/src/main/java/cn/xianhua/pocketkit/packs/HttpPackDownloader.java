package cn.xianhua.pocketkit.packs;

import android.content.Context;
import cn.xianhua.pocketkit.update.RepositoryUpdater;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.TimeUnit;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * 基于 OkHttp 的应用内静默扩展包下载器。
 *
 * <p>全部下载均在应用内有界后台线程池中直接流式写入 {@link PackStore} 临时文件并校验 SHA-256，
 * 不通过外部浏览器或系统外部下载意图分发。
 */
public final class HttpPackDownloader implements PackInstallCoordinator.PackDownloader {
    private static final int TIMEOUT_SECONDS = 20;

    private final Context appContext;
    private final OkHttpClient client;

    public HttpPackDownloader(Context context) {
        this.appContext = context.getApplicationContext();
        this.client = new OkHttpClient.Builder()
                .connectTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .readTimeout(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .followRedirects(true)
                .build();
    }

    public String resolveDownloadUrl(PackCatalog.PackSpec spec) {
        if (spec == null) return "";
        if (spec.downloadUrl != null && spec.downloadUrl.startsWith("https://")) {
            return spec.downloadUrl;
        }
        String repo = RepositoryUpdater.repository(appContext);
        return "https://github.com/" + repo + "/releases/download/tool-packs-v"
                + spec.version + "/" + spec.assetFileName();
    }

    @Override
    public PackStore.PackSource open(PackCatalog.PackSpec spec) throws IOException {
        String url = resolveDownloadUrl(spec);
        if (!url.startsWith("https://")) {
            throw new IOException("仅允许通过 HTTPS 下载扩展包");
        }
        return () -> {
            Request request = new Request.Builder()
                    .url(url)
                    .header("User-Agent", "PocketKit-PackManager/1.0")
                    .build();
            Response response = client.newCall(request).execute();
            if (!response.isSuccessful()) {
                int code = response.code();
                response.close();
                if (code == 404) {
                    throw new IOException("当前仓库尚未发布该扩展包资产（HTTP 404）");
                }
                throw new IOException("扩展包下载失败（HTTP " + code + "）");
            }
            ResponseBody body = response.body();
            if (body == null) {
                response.close();
                throw new IOException("服务器返回了空的扩展包内容");
            }
            InputStream raw = body.byteStream();
            return new FilterInputStream(raw) {
                @Override
                public void close() throws IOException {
                    try {
                        super.close();
                    } finally {
                        response.close();
                    }
                }
            };
        };
    }
}
