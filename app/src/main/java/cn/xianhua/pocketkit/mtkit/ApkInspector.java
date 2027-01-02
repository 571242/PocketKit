package cn.xianhua.pocketkit.mtkit;


import cn.xianhua.pocketkit.UiLifecycle;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.Intent;
import android.net.Uri;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import cn.xianhua.pocketkit.ManagerShareProvider;
import cn.xianhua.pocketkit.ToolUi;

/**
 * MT 风格 APK & 二进制 AXML 深度透视仪控制器。
 * 支持查看概览与包体结构、V1/V2/V3 签名证书详情、权限清单、四大组件列表，
 * 并支持一键反编译 AndroidManifest.xml 高亮查看、浏览包内虚拟目录、导出图标或安装。
 */
public final class ApkInspector {
    private ApkInspector() {}

    /** 打开本地 APK 文件深度透视仪 */
    public static void open(Activity host, File apkFile, MtKit.ApkHostActions actions) {
        if (!MtTheme.alive(host) || apkFile == null) return;
        openAsync(host, apkFile.getName(), () -> ApkMetaParser.parseApkFile(host, apkFile, false), actions);
    }

    /** 打开通用流式 APK 数据源深度透视仪（若底层非本地文件，自动安全缓存到临时文件后解析） */
    public static void open(Activity host, MtSource apkSource, MtKit.ApkHostActions actions) {
        if (!MtTheme.alive(host) || apkSource == null) return;
        File local = apkSource.asLocalFile();
        if (local != null && local.isFile()) {
            open(host, local, actions);
            return;
        }
        openAsync(host, apkSource.name(), () -> {
            File dir = new File(host.getCacheDir(), "mtkit-apk-stage");
            if (!dir.exists() && !dir.mkdirs()) {
                throw new IllegalStateException("无法创建 APK 解析缓存目录");
            }
            File staged = File.createTempFile("inspect-", ".apk", dir);
            try (InputStream in = apkSource.openRead();
                 OutputStream out = new FileOutputStream(staged)) {
                MtSources.copyBounded(in, out, 512L * 1024 * 1024);
            } catch (Exception ex) {
                //noinspection ResultOfMethodCallIgnored
                staged.delete();
                throw ex;
            }
            return ApkMetaParser.parseApkFile(host, staged, true);
        }, actions);
    }

    /** 打开本机已安装应用的深度 APK 透视仪 */
    public static void openInstalled(Activity host, String packageName, MtKit.ApkHostActions actions) {
        if (!MtTheme.alive(host) || packageName == null || packageName.trim().isEmpty()) return;
        openAsync(host, packageName, () -> ApkMetaParser.parseInstalled(host, packageName.trim()), actions);
    }

    /** 直接反编译任意二进制 XML 数据源并送入代码编辑器以只读高亮模式打开 */
    public static void openBinaryXml(Activity host, MtSource axmlSource, MtKit.SaveAsHandler exportHandler) {
        if (!MtTheme.alive(host) || axmlSource == null) return;
        final ExecutorService worker = Executors.newSingleThreadExecutor();
        MtTheme theme = MtTheme.of(host);
        Dialog loading = createLoadingDialog(host, theme, "正在反编译二进制 XML…", worker::shutdownNow);
        loading.show();
        worker.execute(() -> {
            try {
                byte[] raw = MtSources.readBounded(axmlSource, 16 * 1024 * 1024);
                final String xml = AxmlDecompiler.isBinaryXml(raw)
                        ? AxmlDecompiler.decompile(raw)
                        : new String(raw, StandardCharsets.UTF_8);
                UiLifecycle.runIfAlive(host, () -> {
                    if (loading.isShowing()) loading.dismiss();
                    if (!MtTheme.alive(host)) return;
                    byte[] utf8Bytes = xml.getBytes(StandardCharsets.UTF_8);
                    MtSource viewSource = MtSources.fromBytes(
                            axmlSource.name().endsWith(".xml") ? axmlSource.name() : (axmlSource.name() + ".xml"),
                            axmlSource.displayPath() + "（反编译视图）",
                            utf8Bytes
                    );
                    MtCodeEditor.open(host, viewSource, null, exportHandler);
                });
            } catch (Throwable ex) {
                UiLifecycle.runIfAlive(host, () -> {
                    if (loading.isShowing()) loading.dismiss();
                    MtTheme.showError(host, "二进制 XML 反编译失败", ex);
                });
            } finally {
                worker.shutdown();
            }
        });
    }

    private interface MetaLoader {
        ApkMetaParser.ApkMeta load() throws Exception;
    }

    private static void openAsync(Activity host, String targetLabel, MetaLoader loader, MtKit.ApkHostActions actions) {
        final ExecutorService worker = Executors.newSingleThreadExecutor();
        MtTheme theme = MtTheme.of(host);
        Dialog loading = createLoadingDialog(host, theme, "正在深度解析 APK：" + targetLabel, worker::shutdownNow);
        loading.show();
        worker.execute(() -> {
            try {
                ApkMetaParser.ApkMeta meta = loader.load();
                UiLifecycle.runIfAlive(host, () -> {
                    if (loading.isShowing()) loading.dismiss();
                    if (!MtTheme.alive(host)) {
                        cleanupTempIfNeeded(meta, false);
                        return;
                    }
                    showInspectorDialog(host, theme, meta, actions);
                });
            } catch (Throwable ex) {
                UiLifecycle.runIfAlive(host, () -> {
                    if (loading.isShowing()) loading.dismiss();
                    MtTheme.showError(host, "APK 透视解析未完成", ex);
                });
            } finally {
                worker.shutdown();
            }
        });
    }

    private static Dialog createLoadingDialog(Activity host, MtTheme theme, String message, Runnable onCancel) {
        LinearLayout box = new LinearLayout(host);
        box.setOrientation(LinearLayout.HORIZONTAL);
        box.setGravity(Gravity.CENTER_VERTICAL);
        box.setPadding(MtTheme.dp(host, 20), MtTheme.dp(host, 18), MtTheme.dp(host, 20), MtTheme.dp(host, 18));
        box.setBackground(ToolUi.fill(theme.surface, MtTheme.dp(host, 16), theme.outline, MtTheme.dp(host, 1)));

        ProgressBar pb = new ProgressBar(host);
        box.addView(pb, new LinearLayout.LayoutParams(MtTheme.dp(host, 32), MtTheme.dp(host, 32)));

        TextView tv = new TextView(host);
        tv.setText(message);
        ToolUi.text(tv, theme.ink, 14.5f);
        tv.setPadding(MtTheme.dp(host, 14), 0, 0, 0);
        box.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        AlertDialog dialog = new AlertDialog.Builder(host)
                .setView(box)
                .setNegativeButton("取消", (d, w) -> {
                    if (onCancel != null) onCancel.run();
                })
                .create();
        dialog.setCanceledOnTouchOutside(false);
        return dialog;
    }

    private static void cleanupTempIfNeeded(ApkMetaParser.ApkMeta meta, boolean handedToHost) {
        if (meta != null && meta.temporaryStaged && !handedToHost && meta.apkFile != null) {
            //noinspection ResultOfMethodCallIgnored
            meta.apkFile.delete();
        }
    }

    private static void showInspectorDialog(Activity host, MtTheme theme, ApkMetaParser.ApkMeta meta,
                                            MtKit.ApkHostActions actions) {
        final boolean[] handedArchiveToHost = {false};
        LinearLayout root = new LinearLayout(host);
        root.setOrientation(LinearLayout.VERTICAL);

        final Dialog[] dialogRef = {null};
        MtTheme.TopBar topBar = theme.buildTopBar(host,
                "APK 深度透视仪",
                meta.apkFile.getAbsolutePath(),
                () -> {
                    if (dialogRef[0] != null) dialogRef[0].dismiss();
                });
        Button copyReportBtn = theme.actionButton(host, "复制报告", false,
                () -> MtTheme.copyText(host, "APK 完整透视报告", buildPlainTextReport(meta)));
        topBar.actions.addView(copyReportBtn);
        root.addView(topBar.container);
        root.addView(theme.divider(host));

        // 顶部应用头卡片
        LinearLayout appHeader = new LinearLayout(host);
        appHeader.setOrientation(LinearLayout.HORIZONTAL);
        appHeader.setGravity(Gravity.CENTER_VERTICAL);
        appHeader.setBackgroundColor(theme.surface);
        int pad14 = MtTheme.dp(host, 14);
        appHeader.setPadding(pad14, MtTheme.dp(host, 12), pad14, MtTheme.dp(host, 12));

        ImageView iconView = new ImageView(host);
        iconView.setContentDescription((meta.appName != null && !meta.appName.isEmpty() ? meta.appName : "应用") + " 图标");
        if (meta.icon != null) {
            iconView.setImageDrawable(meta.icon);
        } else {
            iconView.setBackground(ToolUi.fill(theme.surfaceAlt, MtTheme.dp(host, 12), theme.outline, 1));
        }
        int iconPx = MtTheme.dp(host, 56);
        appHeader.addView(iconView, new LinearLayout.LayoutParams(iconPx, iconPx));

        LinearLayout headerMeta = new LinearLayout(host);
        headerMeta.setOrientation(LinearLayout.VERTICAL);
        headerMeta.setPadding(MtTheme.dp(host, 12), 0, 0, 0);

        TextView appTitle = new TextView(host);
        appTitle.setText(meta.appName);
        ToolUi.text(appTitle, theme.ink, 17);
        appTitle.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        headerMeta.addView(appTitle);

        TextView pkgLine = new TextView(host);
        pkgLine.setText(meta.packageName.isEmpty() ? "未知包名" : meta.packageName);
        ToolUi.text(pkgLine, theme.accent, 13);
        pkgLine.setOnClickListener(v -> MtTheme.copyText(host, "包名", meta.packageName));
        headerMeta.addView(pkgLine);

        TextView verLine = new TextView(host);
        verLine.setText("版本 " + meta.versionName + " (" + meta.versionCode + ") · " + meta.installedComparison);
        ToolUi.text(verLine, theme.muted, 12);
        headerMeta.addView(verLine);

        appHeader.addView(headerMeta, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(appHeader);
        root.addView(theme.divider(host));

        // 四大分区切换标签栏
        int totalComps = meta.activities.size() + meta.services.size() + meta.receivers.size() + meta.providers.size();
        String[] tabNames = {
                "概览与结构",
                "签名证书 (" + meta.signature.certificates.size() + ")",
                "权限 (" + meta.permissions.size() + ")",
                "四大组件 (" + totalComps + ")"
        };
        HorizontalScrollView tabScroll = new HorizontalScrollView(host);
        tabScroll.setHorizontalScrollBarEnabled(false);
        tabScroll.setBackgroundColor(theme.surface);
        LinearLayout tabRow = new LinearLayout(host);
        tabRow.setPadding(MtTheme.dp(host, 10), MtTheme.dp(host, 6), MtTheme.dp(host, 10), MtTheme.dp(host, 6));
        tabScroll.addView(tabRow);
        root.addView(tabScroll);
        root.addView(theme.divider(host));

        // 搜索过滤栏（在权限/组件标签页显示）
        LinearLayout filterBox = new LinearLayout(host);
        filterBox.setBackgroundColor(theme.surface);
        filterBox.setPadding(pad14, MtTheme.dp(host, 6), pad14, MtTheme.dp(host, 6));
        EditText filterInput = new EditText(host);
        filterInput.setHint("输入关键字过滤权限或组件类名…");
        filterInput.setHintTextColor(theme.muted);
        ToolUi.text(filterInput, theme.ink, 13.5f);
        filterInput.setSingleLine(true);
        filterInput.setPadding(MtTheme.dp(host, 12), MtTheme.dp(host, 8), MtTheme.dp(host, 12), MtTheme.dp(host, 8));
        filterInput.setBackground(ToolUi.fill(theme.base, MtTheme.dp(host, 10), theme.outline, 1));
        filterBox.addView(filterInput, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        filterBox.setVisibility(View.GONE);
        root.addView(filterBox);

        // 内容滚动区
        ScrollView bodyScroll = new ScrollView(host);
        bodyScroll.setFillViewport(true);
        LinearLayout bodyContent = new LinearLayout(host);
        bodyContent.setOrientation(LinearLayout.VERTICAL);
        bodyContent.setPadding(pad14, MtTheme.dp(host, 12), pad14, MtTheme.dp(host, 18));
        bodyScroll.addView(bodyContent);
        root.addView(bodyScroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        final int[] currentTab = {0};
        final Button[] tabButtons = new Button[tabNames.length];
        Runnable renderTab = () -> {
            for (int i = 0; i < tabButtons.length; i++) {
                boolean sel = (i == currentTab[0]);
                ToolUi.text(tabButtons[i], sel ? (theme.dark ? theme.base : android.graphics.Color.WHITE) : theme.ink, 13);
                tabButtons[i].setBackground(ToolUi.ripple(host,
                        sel ? theme.accent : theme.surfaceAlt,
                        MtTheme.dp(host, 10), sel ? android.graphics.Color.TRANSPARENT : theme.outline, 1));
            }
            filterBox.setVisibility(currentTab[0] >= 2 ? View.VISIBLE : View.GONE);
            bodyContent.removeAllViews();
            String kw = filterInput.getText().toString().trim().toLowerCase(Locale.ROOT);
            switch (currentTab[0]) {
                case 0:
                    populateOverview(host, theme, bodyContent, meta);
                    break;
                case 1:
                    populateSignatures(host, theme, bodyContent, meta);
                    break;
                case 2:
                    populatePermissions(host, theme, bodyContent, meta, kw);
                    break;
                case 3:
                    populateComponents(host, theme, bodyContent, meta, kw);
                    break;
            }
            bodyScroll.scrollTo(0, 0);
        };

        for (int i = 0; i < tabNames.length; i++) {
            final int idx = i;
            Button b = theme.chipButton(host, tabNames[i], () -> {
                currentTab[0] = idx;
                renderTab.run();
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, MtTheme.dp(host, 36));
            if (i > 0) lp.leftMargin = MtTheme.dp(host, 8);
            tabRow.addView(b, lp);
            tabButtons[i] = b;
        }

        filterInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                if (currentTab[0] >= 2) renderTab.run();
            }
            @Override public void afterTextChanged(Editable s) {}
        });

        // 底部 MT 灵魂操作栏
        root.addView(theme.divider(host));
        HorizontalScrollView bottomScroll = new HorizontalScrollView(host);
        bottomScroll.setHorizontalScrollBarEnabled(false);
        bottomScroll.setBackgroundColor(theme.surface);
        LinearLayout bottomRow = new LinearLayout(host);
        bottomRow.setGravity(Gravity.CENTER_VERTICAL);
        bottomRow.setPadding(MtTheme.dp(host, 10), MtTheme.dp(host, 8), MtTheme.dp(host, 10), MtTheme.dp(host, 8));
        bottomScroll.addView(bottomRow);
        root.addView(bottomRow.getParent() == bottomScroll ? bottomScroll : bottomRow);

        addBottomBtn(host, theme, bottomRow, "查看 Manifest (AXML)", true, () -> {
            if (meta.decompiledManifest == null || meta.decompiledManifest.isEmpty()) {
                Toast.makeText(host, "该包内未提取到 AndroidManifest.xml", Toast.LENGTH_SHORT).show();
                return;
            }
            byte[] xmlBytes = meta.decompiledManifest.getBytes(StandardCharsets.UTF_8);
            MtSource xmlSource = MtSources.fromBytes(
                    meta.packageName.isEmpty() ? "AndroidManifest.xml" : (meta.packageName + "_AndroidManifest.xml"),
                    meta.apkFile.getName() + "!/AndroidManifest.xml（反编译）",
                    xmlBytes
            );
            MtCodeEditor.open(host, xmlSource, null, (suggestedName, data, onDone) -> {
                exportBytes(host, actions, suggestedName, data, "image/png".equals(suggestedName) ? "image/png" : "text/xml");
                if (onDone != null) onDone.run();
            });
        });

        if (actions != null) {
            addBottomBtn(host, theme, bottomRow, "浏览包内文件", false, () -> {
                handedArchiveToHost[0] = true;
                if (dialogRef[0] != null) dialogRef[0].dismiss();
                actions.onBrowseArchive(meta.apkFile);
            });
        }

        addBottomBtn(host, theme, bottomRow, "导出图标 / XML", false, () -> showExportMenu(host, meta, actions));

        addBottomBtn(host, theme, bottomRow, meta.installedTarget ? "系统应用详情" : "调起安装", false, () -> {
            if (meta.installedTarget && !meta.packageName.isEmpty()) {
                try {
                    host.startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:" + meta.packageName)));
                } catch (Exception ex) {
                    MtTheme.showError(host, "无法打开系统详情", ex);
                }
            } else {
                launchSystemInstaller(host, meta.apkFile);
            }
        });

        renderTab.run();

        Dialog dialog = theme.createFullscreenDialog(host, root,
                () -> cleanupTempIfNeeded(meta, handedArchiveToHost[0]));
        dialogRef[0] = dialog;
        dialog.show();
    }

    private static void addBottomBtn(Activity host, MtTheme theme, LinearLayout row,
                                     String text, boolean primary, Runnable onClick) {
        Button b = primary ? theme.actionButton(host, text, true, onClick) : theme.chipButton(host, text, onClick);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, MtTheme.dp(host, 40));
        if (row.getChildCount() > 0) lp.leftMargin = MtTheme.dp(host, 8);
        row.addView(b, lp);
    }

    private static void populateOverview(Activity host, MtTheme theme, LinearLayout box, ApkMetaParser.ApkMeta meta) {
        addSectionHeader(host, theme, box, "基础信息（点击任意行即可复制）");
        LinearLayout card1 = createCard(host, theme);
        addKeyValueRow(host, theme, card1, "应用名称", meta.appName);
        addKeyValueRow(host, theme, card1, "应用包名", meta.packageName);
        addKeyValueRow(host, theme, card1, "版本名称", meta.versionName);
        addKeyValueRow(host, theme, card1, "内部版本号", Long.toString(meta.versionCode));
        addKeyValueRow(host, theme, card1, "最低 SDK (minSdk)", ApkMetaParser.formatSdk(meta.minSdk));
        addKeyValueRow(host, theme, card1, "目标 SDK (targetSdk)", ApkMetaParser.formatSdk(meta.targetSdk));
        if (meta.compileSdk > 0) {
            addKeyValueRow(host, theme, card1, "编译 SDK (compileSdk)", ApkMetaParser.formatSdk(meta.compileSdk));
        }
        addKeyValueRow(host, theme, card1, "本机状态", meta.installedComparison);
        if (!meta.installTimeInfo.isEmpty()) {
            addKeyValueRow(host, theme, card1, "安装时间", meta.installTimeInfo);
        }
        box.addView(card1);

        addSectionHeader(host, theme, box, "包体架构与 Native ABI");
        LinearLayout card2 = createCard(host, theme);
        addKeyValueRow(host, theme, card2, "文件大小", MtTheme.formatSize(meta.fileSize));
        addKeyValueRow(host, theme, card2, "签名方案", meta.signature.schemeSummary());
        addKeyValueRow(host, theme, card2, "DEX 字节码",
                meta.dexCount + " 个 DEX 文件（共 " + MtTheme.formatSize(meta.dexTotalBytes) + "）");
        String abiText;
        if (meta.abiSoCounts.isEmpty()) {
            abiText = "无 lib/ 原生库（纯 Java / 跨架构通用）";
        } else {
            StringBuilder sb = new StringBuilder();
            for (Map.Entry<String, Integer> e : meta.abiSoCounts.entrySet()) {
                if (sb.length() > 0) sb.append(" · ");
                sb.append(e.getKey()).append(" (").append(e.getValue()).append(" 个 .so)");
            }
            abiText = sb.toString();
        }
        addKeyValueRow(host, theme, card2, "Native ABI 架构", abiText);
        addKeyValueRow(host, theme, card2, "ZIP 总条目数",
                meta.totalEntries + " 项" + (meta.hasResourcesArsc ? "（含 resources.arsc）" : ""));
        addKeyValueRow(host, theme, card2, "四大组件统计",
                String.format(Locale.ROOT, "Activity %d · Service %d · Receiver %d · Provider %d",
                        meta.activities.size(), meta.services.size(), meta.receivers.size(), meta.providers.size()));
        box.addView(card2);

        addSectionHeader(host, theme, box, "安装包完整性校验值");
        LinearLayout card3 = createCard(host, theme);
        addKeyValueRow(host, theme, card3, "MD5", meta.md5);
        addKeyValueRow(host, theme, card3, "SHA-1", meta.sha1);
        addKeyValueRow(host, theme, card3, "SHA-256", meta.sha256);
        addKeyValueRow(host, theme, card3, "文件路径", meta.apkFile.getAbsolutePath());
        box.addView(card3);
    }

    private static void populateSignatures(Activity host, MtTheme theme, LinearLayout box, ApkMetaParser.ApkMeta meta) {
        addSectionHeader(host, theme, box, "签名方案检测");
        LinearLayout schemeCard = createCard(host, theme);
        addKeyValueRow(host, theme, schemeCard, "已启用方案", meta.signature.schemeSummary());
        addKeyValueRow(host, theme, schemeCard, "V1 (JAR 签名)", meta.signature.hasV1 ? "✓ 支持" : "— 未包含");
        addKeyValueRow(host, theme, schemeCard, "V2 (整包签名块)", meta.signature.hasV2 ? "✓ 支持" : "— 未包含");
        addKeyValueRow(host, theme, schemeCard, "V3 (密钥轮换签名)", meta.signature.hasV3 ? "✓ 支持" : "— 未包含");
        if (meta.signature.hasV31) {
            addKeyValueRow(host, theme, schemeCard, "V3.1 (高版本目标轮换)", "✓ 支持");
        }
        if (!meta.signature.note.isEmpty()) {
            addKeyValueRow(host, theme, schemeCard, "诊断备注", meta.signature.note);
        }
        box.addView(schemeCard);

        if (meta.signature.certificates.isEmpty()) {
            TextView empty = new TextView(host);
            empty.setText("未在此 APK 中提取到 X.509 签名证书（可能是未签名调试包）。");
            ToolUi.text(empty, theme.muted, 14);
            empty.setPadding(0, MtTheme.dp(host, 12), 0, 0);
            box.addView(empty);
            return;
        }

        for (int i = 0; i < meta.signature.certificates.size(); i++) {
            ApkSignatureVerifier.CertInfo cert = meta.signature.certificates.get(i);
            addSectionHeader(host, theme, box, "签名证书 #" + (i + 1) + "（点击任意指纹直接复制）");
            LinearLayout certCard = createCard(host, theme);
            addKeyValueRow(host, theme, certCard, "证书持有者 (Subject)", cert.subject);
            addKeyValueRow(host, theme, certCard, "证书颁发者 (Issuer)", cert.issuer);
            addKeyValueRow(host, theme, certCard, "SHA-256 指纹", cert.sha256Colon);
            addKeyValueRow(host, theme, certCard, "SHA-256 (无冒号)", cert.sha256Plain);
            addKeyValueRow(host, theme, certCard, "SHA-1 指纹", cert.sha1Colon);
            addKeyValueRow(host, theme, certCard, "MD5 指纹", cert.md5Colon);
            addKeyValueRow(host, theme, certCard, "签名算法", cert.sigAlgorithm);
            addKeyValueRow(host, theme, certCard, "公钥类型", cert.keyAlgorithm);
            addKeyValueRow(host, theme, certCard, "序列号 (Hex)", cert.serialHex);
            addKeyValueRow(host, theme, certCard, "有效期限", cert.validFrom + " 至 " + cert.validUntil);
            box.addView(certCard);
        }
    }

    private static void populatePermissions(Activity host, MtTheme theme, LinearLayout box,
                                            ApkMetaParser.ApkMeta meta, String keyword) {
        if (meta.permissions.isEmpty()) {
            addEmptyHint(host, theme, box, "此应用未声明任何权限。");
            return;
        }
        LinearLayout card = createCard(host, theme);
        int count = 0;
        for (String perm : meta.permissions) {
            String desc = ApkMetaParser.describePermission(perm);
            if (!keyword.isEmpty()
                    && !perm.toLowerCase(Locale.ROOT).contains(keyword)
                    && !desc.toLowerCase(Locale.ROOT).contains(keyword)) {
                continue;
            }
            count++;
            boolean sensitive = desc.contains("[高危]") || desc.contains("[敏感]");
            LinearLayout item = new LinearLayout(host);
            item.setOrientation(LinearLayout.VERTICAL);
            item.setPadding(MtTheme.dp(host, 12), MtTheme.dp(host, 9), MtTheme.dp(host, 12), MtTheme.dp(host, 9));
            item.setBackground(ToolUi.ripple(host, android.graphics.Color.TRANSPARENT, MtTheme.dp(host, 8),
                    android.graphics.Color.TRANSPARENT, 0));
            item.setOnClickListener(v -> MtTheme.copyText(host, "权限名称", perm));

            TextView pName = new TextView(host);
            pName.setText(perm);
            pName.setTypeface(android.graphics.Typeface.MONOSPACE);
            ToolUi.text(pName, sensitive ? theme.warn : theme.ink, 12.5f);
            item.addView(pName);

            if (!desc.isEmpty()) {
                TextView pDesc = new TextView(host);
                pDesc.setText(desc);
                ToolUi.text(pDesc, sensitive ? theme.danger : theme.muted, 11.5f);
                item.addView(pDesc);
            }
            if (card.getChildCount() > 0) card.addView(theme.divider(host));
            card.addView(item);
        }
        if (count == 0) {
            addEmptyHint(host, theme, box, "没有匹配「" + keyword + "」的权限声明。");
        } else {
            addSectionHeader(host, theme, box, "共匹配 " + count + " / " + meta.permissions.size() + " 项权限（点击复制）");
            box.addView(card);
        }
    }

    private static void populateComponents(Activity host, MtTheme theme, LinearLayout box,
                                           ApkMetaParser.ApkMeta meta, String keyword) {
        addComponentGroup(host, theme, box, "Activity 界面组件", meta.activities, keyword);
        addComponentGroup(host, theme, box, "Service 后台服务", meta.services, keyword);
        addComponentGroup(host, theme, box, "BroadcastReceiver 广播接收器", meta.receivers, keyword);
        addComponentGroup(host, theme, box, "ContentProvider 内容提供器", meta.providers, keyword);
    }

    private static void addComponentGroup(Activity host, MtTheme theme, LinearLayout box,
                                          String groupTitle, List<String> items, String keyword) {
        LinearLayout card = createCard(host, theme);
        int matched = 0;
        for (String cls : items) {
            if (!keyword.isEmpty() && !cls.toLowerCase(Locale.ROOT).contains(keyword)) {
                continue;
            }
            matched++;
            TextView row = new TextView(host);
            row.setText(cls);
            row.setTypeface(android.graphics.Typeface.MONOSPACE);
            ToolUi.text(row, theme.ink, 12.5f);
            row.setPadding(MtTheme.dp(host, 12), MtTheme.dp(host, 9), MtTheme.dp(host, 12), MtTheme.dp(host, 9));
            row.setBackground(ToolUi.ripple(host, android.graphics.Color.TRANSPARENT, MtTheme.dp(host, 8),
                    android.graphics.Color.TRANSPARENT, 0));
            row.setOnClickListener(v -> MtTheme.copyText(host, "组件类名", cls));
            if (card.getChildCount() > 0) card.addView(theme.divider(host));
            card.addView(row);
        }
        addSectionHeader(host, theme, box, groupTitle + "（" + matched + " / " + items.size() + "）");
        if (matched == 0) {
            TextView none = new TextView(host);
            none.setText(items.isEmpty() ? "未声明此类组件" : "无匹配项");
            ToolUi.text(none, theme.muted, 12.5f);
            none.setPadding(MtTheme.dp(host, 4), MtTheme.dp(host, 2), 0, MtTheme.dp(host, 6));
            box.addView(none);
        } else {
            box.addView(card);
        }
    }

    private static LinearLayout createCard(Activity host, MtTheme theme) {
        LinearLayout card = new LinearLayout(host);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(ToolUi.fill(theme.surface, MtTheme.dp(host, 14), theme.outline, MtTheme.dp(host, 1)));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = MtTheme.dp(host, 10);
        card.setLayoutParams(lp);
        return card;
    }

    private static void addSectionHeader(Activity host, MtTheme theme, LinearLayout box, String title) {
        TextView tv = new TextView(host);
        tv.setText(title);
        ToolUi.text(tv, theme.accent, 13);
        tv.setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD));
        tv.setPadding(MtTheme.dp(host, 2), MtTheme.dp(host, 8), MtTheme.dp(host, 2), MtTheme.dp(host, 6));
        box.addView(tv);
    }

    private static void addKeyValueRow(Activity host, MtTheme theme, LinearLayout card, String key, String value) {
        if (card.getChildCount() > 0) {
            card.addView(theme.divider(host));
        }
        LinearLayout row = new LinearLayout(host);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(MtTheme.dp(host, 12), MtTheme.dp(host, 8), MtTheme.dp(host, 12), MtTheme.dp(host, 8));
        row.setBackground(ToolUi.ripple(host, android.graphics.Color.TRANSPARENT, MtTheme.dp(host, 8),
                android.graphics.Color.TRANSPARENT, 0));
        final String safeVal = value == null || value.isEmpty() ? "—" : value;
        row.setOnClickListener(v -> MtTheme.copyText(host, key, safeVal));

        TextView kView = new TextView(host);
        kView.setText(key);
        ToolUi.text(kView, theme.muted, 11.5f);
        row.addView(kView);

        TextView vView = new TextView(host);
        vView.setText(safeVal);
        ToolUi.text(vView, theme.ink, 13.5f);
        if (key.contains("MD5") || key.contains("SHA") || key.contains("包名") || key.contains("路径") || key.contains("序列号")) {
            vView.setTypeface(android.graphics.Typeface.MONOSPACE);
        }
        row.addView(vView);
        card.addView(row);
    }

    private static void addEmptyHint(Activity host, MtTheme theme, LinearLayout box, String text) {
        TextView tv = new TextView(host);
        tv.setText(text);
        ToolUi.text(tv, theme.muted, 14);
        tv.setPadding(0, MtTheme.dp(host, 16), 0, 0);
        box.addView(tv);
    }

    private static void showExportMenu(Activity host, ApkMetaParser.ApkMeta meta, MtKit.ApkHostActions actions) {
        String baseName = meta.packageName.isEmpty() ? "apk" : meta.packageName;
        String[] options = {
                "导出高清应用图标 (" + baseName + "_icon.png)",
                "导出反编译 AndroidManifest.xml",
                "复制完整 APK 透视体检文本"
        };
        new AlertDialog.Builder(host)
                .setTitle("导出与提取")
                .setItems(options, (d, which) -> {
                    try {
                        if (which == 0) {
                            byte[] png = ApkMetaParser.renderIconPng(meta.icon);
                            exportBytes(host, actions, baseName + "_icon.png", png, "image/png");
                        } else if (which == 1) {
                            if (meta.decompiledManifest == null || meta.decompiledManifest.isEmpty()) {
                                Toast.makeText(host, "没有可导出的 Manifest 内容", Toast.LENGTH_SHORT).show();
                                return;
                            }
                            byte[] xml = meta.decompiledManifest.getBytes(StandardCharsets.UTF_8);
                            exportBytes(host, actions, baseName + "_AndroidManifest.xml", xml, "text/xml");
                        } else {
                            MtTheme.copyText(host, "APK 完整透视报告", buildPlainTextReport(meta));
                        }
                    } catch (Exception ex) {
                        MtTheme.showError(host, "导出未完成", ex);
                    }
                })
                .show();
    }

    static void exportBytes(Activity host, MtKit.ApkHostActions actions, String fileName, byte[] data, String mime) {
        if (actions != null) {
            actions.onExportToOppositePane(fileName, data);
            Toast.makeText(host, "已发送导出请求：" + fileName, Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            File exportDir = new File(host.getCacheDir(), "manager-exports");
            if (!exportDir.exists() && !exportDir.mkdirs()) {
                throw new IllegalStateException("无法创建导出缓存目录");
            }
            String safe = fileName.replaceAll("[\\\\/:*?\"<>|]", "_");
            File target = new File(exportDir, safe);
            try (FileOutputStream out = new FileOutputStream(target, false)) {
                out.write(data);
            }
            Uri shareUri = ManagerShareProvider.uri(host, target);
            Intent send = new Intent(Intent.ACTION_SEND)
                    .setType(mime)
                    .putExtra(Intent.EXTRA_STREAM, shareUri)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            host.startActivity(Intent.createChooser(send, "保存或分享 " + safe));
        } catch (Exception ex) {
            MtTheme.showError(host, "导出失败", ex);
        }
    }

    private static void launchSystemInstaller(Activity host, File apkFile) {
        try {
            File exportDir = new File(host.getCacheDir(), "manager-exports");
            if (!exportDir.exists() && !exportDir.mkdirs()) {
                throw new IllegalStateException("无法创建安装暂存目录");
            }
            File staged = new File(exportDir, "install-" + apkFile.getName().replaceAll("[^a-zA-Z0-9._-]", "_"));
            try (InputStream in = new java.io.FileInputStream(apkFile);
                 OutputStream out = new FileOutputStream(staged, false)) {
                MtSources.copyBounded(in, out, 512L * 1024 * 1024);
            }
            Uri uri = ManagerShareProvider.uri(host, staged);
            Intent install = new Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            host.startActivity(install);
        } catch (Exception ex) {
            MtTheme.showError(host, "调起系统安装器失败", ex);
        }
    }

    private static String buildPlainTextReport(ApkMetaParser.ApkMeta meta) {
        StringBuilder sb = new StringBuilder(1024);
        sb.append("【APK 深度透视报告】\n");
        sb.append("应用名称：").append(meta.appName).append('\n');
        sb.append("应用包名：").append(meta.packageName).append('\n');
        sb.append("版本信息：").append(meta.versionName).append(" (").append(meta.versionCode).append(")\n");
        sb.append("SDK 要求：minSdk ").append(ApkMetaParser.formatSdk(meta.minSdk))
                .append(" / targetSdk ").append(ApkMetaParser.formatSdk(meta.targetSdk)).append('\n');
        sb.append("文件大小：").append(MtTheme.formatSize(meta.fileSize)).append('\n');
        sb.append("MD5：").append(meta.md5).append('\n');
        sb.append("SHA-1：").append(meta.sha1).append('\n');
        sb.append("SHA-256：").append(meta.sha256).append('\n');
        sb.append("DEX 统计：").append(meta.dexCount).append(" 个 (").append(MtTheme.formatSize(meta.dexTotalBytes)).append(")\n");
        sb.append("Native ABI：").append(meta.abiSoCounts.isEmpty() ? "无本地库" : meta.abiSoCounts.toString()).append('\n');
        sb.append("签名方案：").append(meta.signature.schemeSummary()).append('\n');
        for (int i = 0; i < meta.signature.certificates.size(); i++) {
            ApkSignatureVerifier.CertInfo c = meta.signature.certificates.get(i);
            sb.append("证书 #").append(i + 1).append(" Subject：").append(c.subject).append('\n');
            sb.append("证书 #").append(i + 1).append(" SHA-256：").append(c.sha256Colon).append('\n');
            sb.append("证书 #").append(i + 1).append(" SHA-1：").append(c.sha1Colon).append('\n');
        }
        sb.append("组件统计：Activity=").append(meta.activities.size())
                .append(", Service=").append(meta.services.size())
                .append(", Receiver=").append(meta.receivers.size())
                .append(", Provider=").append(meta.providers.size())
                .append(", 权限=").append(meta.permissions.size());
        return sb.toString();
    }
}
