package cn.xianhua.pocketkit.pack.api;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.res.Resources;
import android.net.Uri;
import android.view.LayoutInflater;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.TextView;
import java.util.List;

/**
 * 宿主 Activity（{@code PackHostActivity}）向独立 `.apk` 插件暴露的稳定桥接接口。
 *
 * <p>对齐 {@code device/Ui.java} 与 {@code media/Host.java} 的界面构建、后台任务、
 * 生命周期、运行时权限和 SAF 文档读写能力，同时提供 {@link #pluginContext()} 以访问插件自身
 * 编译后的 Android XML 资源（layout / string / drawable / assets）。
 */
public interface PackHostBridge {

    Activity activity();

    /** 返回绑定到插件 APK 资源与类加载器的 {@code PackResourceContext}。 */
    Context pluginContext();

    /** 返回插件编译后的 {@link Resources}（使用独立非 {@code 0x7f} 包 ID）。 */
    Resources pluginResources();

    /** 返回绑定到 {@link #pluginContext()} 的 {@link LayoutInflater}，可直接加载插件 XML 布局。 */
    LayoutInflater pluginLayoutInflater();

    LinearLayout body();

    int dp(float n);

    /** 与宿主 {@code BaseToolActivity} 一致的深浅色配色令牌。 */
    int ink();

    int accent();

    int muted();

    int surface();

    boolean isDark();

    TextView note(String text);

    EditText field(String label, String hint);

    Spinner select(String label, String... choices);

    CheckBox checkbox(String label, boolean checkedByDefault);

    Button button(String label, Runnable action);

    void show(String text);

    void fail(Throwable ex);

    interface Work {
        void run() throws Exception;
    }

    /** 在宿主共享后台线程执行任务，自动更新状态并隔离异常。 */
    void background(Work job);

    /** 在主线程安全执行界面更新。 */
    void post(Runnable action);

    /** 注册当前后台任务的取消回调；宿主在用户点击「取消当前任务」时触发。 */
    void onCancel(Runnable canceller);

    /** 显示或隐藏宿主取消按钮。 */
    void setRunning(boolean running);

    /** 注册在宿主 Activity 销毁时执行的资源释放动作。 */
    void addCleanup(Runnable cleanup);

    /** 注册在页面离开可见状态（onStop）时执行的停止动作。 */
    void onStopAction(Runnable action);

    /** 注册在页面重新可见（onStart）时执行的恢复动作。 */
    void onStartAction(Runnable action);

    /** 确保已获得运行时权限后再在主线程执行 {@code action}。 */
    void ensurePermission(String permission, String why, Runnable action);

    interface ResultCallback {
        void onResult(int resultCode, Intent data);
    }

    /** 发起通用 ActivityResult 请求（SAF 选目录 / 选文件 / 外部协作等）。 */
    void requestActivityResult(Intent intent, ResultCallback callback);

    interface UriCallback {
        void onResult(Uri uri);
    }

    interface MultiUriCallback {
        void onResult(List<Uri> uris);
    }

    void pickDocument(String mimeType, UriCallback onResult);

    void pickDocuments(String mimeType, MultiUriCallback onResult);

    void createDocument(String suggestedName, String mimeType, UriCallback onResult);
}
