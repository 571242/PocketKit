package cn.xianhua.pocketkit.mtkit;

import android.app.Activity;

import java.io.File;

/**
 * MT 内置极客工具套件统一公开静态门面。
 * 供文件管理器双窗核心（ManagerActivity / manager 子包）及应用管理等模块直接调用，
 * 零 AndroidManifest.xml 侵入，自适应深浅色主题。
 */
public final class MtKit {
    private MtKit() {}

    /** 文件原位保存成功后的回调通知 */
    public interface OnSavedListener {
        void onSaved(long newByteSize);
    }

    /** 只读来源导出或另存为回调（例如直接输出到双窗管理器的对侧目录） */
    public interface SaveAsHandler {
        void saveAs(String suggestedName, byte[] data, Runnable onDone);
    }

    /** APK 透视仪与宿主双窗口管理器的联动回调 */
    public interface ApkHostActions {
        /** 点击「浏览包内文件」时，通知宿主在当前激活窗口直接进入该 APK 虚拟目录 */
        default void onBrowseArchive(File apkFile) {}

        /** 点击导出图标或反编译 XML 时，通知宿主写入对侧窗口目录 */
        default void onExportToOppositePane(String suggestedName, byte[] data) {}
    }

    // ==================== 1. APK & 二进制 AXML 深度透视仪 ====================

    /** 打开本地 .apk 文件深度透视卡片 */
    public static void openApkInspector(Activity host, File apkFile, ApkHostActions actions) {
        ApkInspector.open(host, apkFile, actions);
    }

    /** 打开任意通用数据源 .apk 深度透视卡片 */
    public static void openApkInspector(Activity host, MtSource apkSource, ApkHostActions actions) {
        ApkInspector.open(host, apkSource, actions);
    }

    /** 打开本机已安装应用的深度 APK 透视卡片 */
    public static void openInstalledAppInspector(Activity host, String packageName, ApkHostActions actions) {
        ApkInspector.openInstalled(host, packageName, actions);
    }

    /** 嗅探文件头字节是否属于 Android 二进制 XML (AXML) 格式 */
    public static boolean isBinaryXml(byte[] headerBytes) {
        return AxmlDecompiler.isBinaryXml(headerBytes);
    }

    /** 直接反编译二进制 AXML 数据源并打开 XML 语法高亮只读查看器 */
    public static void openBinaryXmlViewer(Activity host, MtSource axmlSource, SaveAsHandler exportHandler) {
        ApkInspector.openBinaryXml(host, axmlSource, exportHandler);
    }

    // ==================== 2. MT 风格代码/文本编辑器 ====================

    /** 打开本地文件代码/文本编辑器（支持原位写回与可选 .bak 备份） */
    public static void openCodeEditor(Activity host, File file, OnSavedListener onSaved) {
        if (file == null) return;
        MtCodeEditor.open(host, MtSources.fromFile(file), onSaved, null);
    }

    /** 打开通用数据源代码/文本编辑器（若检测到二进制 AXML 自动反编译预览） */
    public static void openCodeEditor(Activity host, MtSource source, OnSavedListener onSaved, SaveAsHandler saveAs) {
        MtCodeEditor.open(host, source, onSaved, saveAs);
    }

    // ==================== 3. 增强型 Hex 十六进制查看/编辑器 ====================

    /** 打开本地文件十六进制查看/编辑器（RandomAccessFile 按需分页与原位补丁写回） */
    public static void openHexEditor(Activity host, File file, OnSavedListener onSaved) {
        if (file == null) return;
        MtHexEditor.open(host, MtSources.fromFile(file), onSaved, null);
    }

    /** 打开通用数据源十六进制查看/编辑器 */
    public static void openHexEditor(Activity host, MtSource source, OnSavedListener onSaved, SaveAsHandler saveAs) {
        MtHexEditor.open(host, source, onSaved, saveAs);
    }

    // ==================== 4. 双窗文件对比查看器 ====================

    /** 对比两个本地文件 */
    public static void openDiffViewer(Activity host, File leftFile, File rightFile) {
        if (leftFile == null || rightFile == null) return;
        MtDiffViewer.open(host, MtSources.fromFile(leftFile), MtSources.fromFile(rightFile));
    }

    /** 对比任意两个通用数据源（支持本地文件、SAF、ZIP 内条目混搭对比） */
    public static void openDiffViewer(Activity host, MtSource leftSource, MtSource rightSource) {
        MtDiffViewer.open(host, leftSource, rightSource);
    }

    /** 直接对比两段内存文本 */
    public static void openTextDiff(Activity host, String leftTitle, String leftText,
                                    String rightTitle, String rightText) {
        MtDiffViewer.openText(host, leftTitle, leftText, rightTitle, rightText);
    }
}
