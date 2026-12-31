package cn.xianhua.pocketkit;

import android.app.Activity;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Resources;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.TextView;
import cn.xianhua.pocketkit.pack.PackResourceContext;
import cn.xianhua.pocketkit.pack.PackRuntimeManager;
import cn.xianhua.pocketkit.pack.PackVerificationException;
import cn.xianhua.pocketkit.pack.api.PackHostBridge;
import java.util.ArrayList;
import java.util.List;

/**
 * 独立 `.apk` 插件的统一宿主 Activity。
 *
 * <p>在清单中仅声明这一个 {@code android:exported="false"} 的宿主入口，无需为每个插件修改基础
 * {@code AndroidManifest.xml} 或重装主包。内部隔离 {@link LinkageError}、
 * {@link Resources.NotFoundException}、反射异常与校验失败，保证损坏或不兼容的插件永不拖垮主程序。
 */
public class PackHostActivity extends BaseToolActivity implements PackHostBridge {
    private static final String TAG = "PocketKit.Pack";

    private static final int REQUEST_PERMISSION = 8301;
    private static final int REQUEST_ACTIVITY_RESULT = 8302;
    private static final int REQUEST_OPEN_DOC = 8303;
    private static final int REQUEST_OPEN_MULTI = 8304;
    private static final int REQUEST_CREATE_DOC = 8305;

    private final List<Runnable> cleanups = new ArrayList<>();
    private final List<Runnable> stopActions = new ArrayList<>();
    private final List<Runnable> startActions = new ArrayList<>();

    private PackResourceContext pluginContext;
    private String pendingPermission;
    private Runnable pendingPermissionAction;
    private PackHostBridge.ResultCallback pendingActivityResult;
    private PackHostBridge.UriCallback pendingOpenUri;
    private PackHostBridge.MultiUriCallback pendingMultiUri;
    private PackHostBridge.UriCallback pendingCreateUri;
    private Runnable canceller;
    private Button cancelButton;
    private boolean leftOnce;

    /** 供 ToolRegistry 反射调用：已注册的有效插件编号返回 true。 */
    public static boolean supports(String id) {
        return PackRuntimeManager.isToolRegistered(id);
    }

    /** 供 ToolRegistry 反射调用。 */
    public static String limitation(String id) {
        return supports(id) ? "" : "未找到对应的已安装插件包，请先安装或重新加载插件。";
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (toolId == null || toolId.trim().isEmpty()) {
            renderPluginFailure("缺少插件工具编号。", null);
            return;
        }
        try {
            PackRuntimeManager.LoadedTool loaded = PackRuntimeManager.loadTool(this, toolId);
            this.pluginContext = loaded.resourceContext;
            if (!loaded.tool.supports(toolId)) {
                String reason = loaded.tool.limitation(toolId);
                note("插件已加载，但暂不支持当前工具编号。");
                show(reason == null || reason.trim().isEmpty() ? "该插件功能暂不可用。" : reason);
                return;
            }
            loaded.tool.build(toolId, this);
            cancelButton = button("取消当前任务", () -> {
                Runnable current = canceller;
                if (current != null) {
                    try {
                        current.run();
                        show("已请求取消，正在停止…");
                    } catch (Throwable ex) {
                        Log.e(TAG, "Plugin cancel callback failed for " + toolId, ex);
                        fail(ex);
                    }
                }
            });
            cancelButton.setVisibility(View.GONE);
        } catch (PackVerificationException ex) {
            renderPluginFailure("插件加载被安全策略阻止（" + ex.code.name() + "）：" + ex.getMessage(), ex);
        } catch (Resources.NotFoundException ex) {
            renderPluginFailure("插件资源解析失败，请确认插件包已使用独立资源 ID 编译。", ex);
        } catch (LinkageError ex) {
            renderPluginFailure("插件与当前宿主二进制接口不兼容（" + ex.getClass().getSimpleName() + "），内置工具不受影响。", ex);
        } catch (SecurityException ex) {
            renderPluginFailure("系统安全策略拒绝加载插件代码：" + safeMessage(ex), ex);
        } catch (RuntimeException ex) {
            renderPluginFailure("插件初始化异常：" + safeMessage(ex), ex);
        }
    }

    private void renderPluginFailure(String message, Throwable ex) {
        if (ex != null) {
            Log.e(TAG, "Failed to host plugin tool " + toolId + ": " + message, ex);
        } else {
            Log.e(TAG, "Failed to host plugin tool " + toolId + ": " + message);
        }
        note("插件运行失败，已自动隔离故障，拾用其他内置工具可继续正常使用。");
        show(message);
    }

    private static String safeMessage(Throwable ex) {
        String msg = ex.getMessage();
        return (msg == null || msg.trim().isEmpty()) ? ex.getClass().getSimpleName() : msg;
    }

    @Override
    public Activity activity() {
        return this;
    }

    @Override
    public Context pluginContext() {
        return pluginContext != null ? pluginContext : this;
    }

    @Override
    public Resources pluginResources() {
        return pluginContext != null ? pluginContext.getResources() : getResources();
    }

    @Override
    public LayoutInflater pluginLayoutInflater() {
        return LayoutInflater.from(pluginContext());
    }

    @Override
    public LinearLayout body() {
        return body;
    }

    @Override
    public int dp(float n) {
        return super.dp(n);
    }

    @Override
    public int ink() {
        return ink;
    }

    @Override
    public int accent() {
        return accent;
    }

    @Override
    public int muted() {
        return muted;
    }

    @Override
    public int surface() {
        return surface;
    }

    @Override
    public boolean isDark() {
        return dark;
    }

    @Override
    public TextView note(String text) {
        return super.note(text);
    }

    @Override
    public EditText field(String label, String hint) {
        return super.field(label, hint);
    }

    @Override
    public Spinner select(String label, String... choices) {
        return super.select(label, choices);
    }

    @Override
    public CheckBox checkbox(String label, boolean checkedByDefault) {
        CheckBox box = new CheckBox(this);
        box.setText(label);
        box.setChecked(checkedByDefault);
        ToolUi.text(box, ink, 15);
        box.setPadding(dp(4), dp(8), dp(4), dp(8));
        body.addView(box, new LinearLayout.LayoutParams(-1, -2));
        return box;
    }

    @Override
    public Button button(String label, Runnable action) {
        return super.button(label, () -> {
            try {
                action.run();
            } catch (LinkageError | RuntimeException ex) {
                Log.e(TAG, "Plugin button action failed for " + toolId, ex);
                fail(ex);
            }
        });
    }

    @Override
    public void show(String text) {
        super.show(text);
    }

    @Override
    public void fail(Throwable ex) {
        super.fail(ex);
    }

    @Override
    public void background(PackHostBridge.Work job) {
        super.background(() -> {
            try {
                job.run();
            } catch (Resources.NotFoundException | LinkageError ex) {
                Log.e(TAG, "Plugin background job failed for " + toolId, ex);
                throw new IllegalStateException("插件后台任务失败：" + safeMessage(ex), ex);
            }
        });
    }

    @Override
    public void post(Runnable action) {
        if (isFinishing() || isDestroyed()) return;
        runOnUiThread(() -> {
            if (isFinishing() || isDestroyed()) return;
            try {
                action.run();
            } catch (LinkageError | RuntimeException ex) {
                Log.e(TAG, "Plugin UI callback failed for " + toolId, ex);
                fail(ex);
            }
        });
    }

    @Override
    public void onCancel(Runnable canceller) {
        this.canceller = canceller;
    }

    @Override
    public void setRunning(boolean running) {
        post(() -> {
            if (cancelButton != null) {
                cancelButton.setVisibility(running ? View.VISIBLE : View.GONE);
            }
        });
    }

    @Override
    public void addCleanup(Runnable cleanup) {
        if (cleanup != null) cleanups.add(cleanup);
    }

    @Override
    public void onStopAction(Runnable action) {
        if (action != null) stopActions.add(action);
    }

    @Override
    public void onStartAction(Runnable action) {
        if (action != null) startActions.add(action);
    }

    @Override
    public void ensurePermission(String permission, String why, Runnable action) {
        if (checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) {
            post(action);
            return;
        }
        note(why);
        pendingPermission = permission;
        pendingPermissionAction = action;
        if (Build.VERSION.SDK_INT >= 23) {
            requestPermissions(new String[]{permission}, REQUEST_PERMISSION);
        }
    }

    @Override
    public void requestActivityResult(Intent intent, PackHostBridge.ResultCallback callback) {
        pendingActivityResult = callback;
        try {
            startActivityForResult(intent, REQUEST_ACTIVITY_RESULT);
        } catch (android.content.ActivityNotFoundException ex) {
            pendingActivityResult = null;
            fail(new IllegalStateException("本机没有可以处理该操作的应用（" + safeMessage(ex) + "）。"));
        }
    }

    @Override
    public void pickDocument(String mimeType, PackHostBridge.UriCallback onResult) {
        pendingOpenUri = onResult;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType(mimeType == null || mimeType.isEmpty() ? "*/*" : mimeType);
        try {
            startActivityForResult(intent, REQUEST_OPEN_DOC);
        } catch (android.content.ActivityNotFoundException ex) {
            pendingOpenUri = null;
            fail(new IllegalStateException("无法打开系统文件选择器。"));
        }
    }

    @Override
    public void pickDocuments(String mimeType, PackHostBridge.MultiUriCallback onResult) {
        pendingMultiUri = onResult;
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        intent.setType(mimeType == null || mimeType.isEmpty() ? "*/*" : mimeType);
        try {
            startActivityForResult(intent, REQUEST_OPEN_MULTI);
        } catch (android.content.ActivityNotFoundException ex) {
            pendingMultiUri = null;
            fail(new IllegalStateException("无法打开系统多选文件选择器。"));
        }
    }

    @Override
    public void createDocument(String suggestedName, String mimeType, PackHostBridge.UriCallback onResult) {
        pendingCreateUri = onResult;
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType(mimeType == null || mimeType.isEmpty() ? "*/*" : mimeType);
        if (suggestedName != null && !suggestedName.isEmpty()) {
            intent.putExtra(Intent.EXTRA_TITLE, suggestedName);
        }
        try {
            startActivityForResult(intent, REQUEST_CREATE_DOC);
        } catch (android.content.ActivityNotFoundException ex) {
            pendingCreateUri = null;
            fail(new IllegalStateException("无法打开系统另存为对话框。"));
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode != REQUEST_PERMISSION) return;
        Runnable action = pendingPermissionAction;
        pendingPermissionAction = null;
        String permission = pendingPermission;
        pendingPermission = null;
        if (permissions.length == 0 || results.length == 0) return;
        if (results[0] == PackageManager.PERMISSION_GRANTED) {
            if (action != null) post(action);
        } else if (permission != null) {
            note("权限被拒绝，该插件功能无法继续。可以到系统设置中为「拾用」开启相应权限。");
            show("未获得权限：" + permission);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_ACTIVITY_RESULT) {
            PackHostBridge.ResultCallback cb = pendingActivityResult;
            pendingActivityResult = null;
            if (cb != null) {
                try {
                    cb.onResult(resultCode, data);
                } catch (RuntimeException | LinkageError ex) {
                    Log.e(TAG, "Plugin activity result callback failed", ex);
                    fail(ex);
                }
            }
            return;
        }
        if (requestCode == REQUEST_OPEN_DOC) {
            PackHostBridge.UriCallback cb = pendingOpenUri;
            pendingOpenUri = null;
            if (cb != null) {
                Uri uri = (resultCode == RESULT_OK && data != null) ? data.getData() : null;
                try {
                    cb.onResult(uri);
                } catch (RuntimeException | LinkageError ex) {
                    fail(ex);
                }
            }
            return;
        }
        if (requestCode == REQUEST_CREATE_DOC) {
            PackHostBridge.UriCallback cb = pendingCreateUri;
            pendingCreateUri = null;
            if (cb != null) {
                Uri uri = (resultCode == RESULT_OK && data != null) ? data.getData() : null;
                try {
                    cb.onResult(uri);
                } catch (RuntimeException | LinkageError ex) {
                    fail(ex);
                }
            }
            return;
        }
        if (requestCode == REQUEST_OPEN_MULTI) {
            PackHostBridge.MultiUriCallback cb = pendingMultiUri;
            pendingMultiUri = null;
            if (cb != null) {
                List<Uri> uris = new ArrayList<>();
                if (resultCode == RESULT_OK && data != null) {
                    ClipData clip = data.getClipData();
                    if (clip != null) {
                        for (int i = 0; i < clip.getItemCount(); i++) {
                            Uri u = clip.getItemAt(i).getUri();
                            if (u != null) uris.add(u);
                        }
                    } else if (data.getData() != null) {
                        uris.add(data.getData());
                    }
                }
                try {
                    cb.onResult(uris);
                } catch (RuntimeException | LinkageError ex) {
                    fail(ex);
                }
            }
        }
    }

    @Override
    protected void onStop() {
        super.onStop();
        leftOnce = true;
        for (Runnable action : stopActions) {
            try {
                action.run();
            } catch (RuntimeException | LinkageError ex) {
                Log.e(TAG, "Plugin onStopAction failed", ex);
            }
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (!leftOnce) return;
        for (Runnable action : startActions) {
            try {
                action.run();
            } catch (RuntimeException | LinkageError ex) {
                Log.e(TAG, "Plugin onStartAction failed", ex);
            }
        }
    }

    @Override
    protected void onDestroy() {
        for (Runnable cleanup : cleanups) {
            try {
                cleanup.run();
            } catch (RuntimeException | LinkageError ex) {
                Log.e(TAG, "Plugin cleanup failed", ex);
            }
        }
        cleanups.clear();
        stopActions.clear();
        startActions.clear();
        super.onDestroy();
    }
}
