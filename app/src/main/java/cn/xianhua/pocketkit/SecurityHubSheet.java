package cn.xianhua.pocketkit;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Color;
import android.graphics.Typeface;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/**
 * 统一安全中心启动弹窗（纯 Java 17 原生 Android Views，零 XML）。
 *
 * <p>为「安全与隐私」标签页顶部 PKV1 英雄卡片提供统一启动枢纽：
 * <ul>
 *   <li>立即启动已就绪的离线 TOTP 动态口令验证器（{@code T01} / {@link cn.xianhua.pocketkit.totp.TotpActivity}）。</li>
 *   <li>通过 {@link VaultLauncher} 扩展槽位为后续密码保险库界面分支（PR #67 / PR #63）预留零侵入接入点。</li>
 * </ul>
 */
public final class SecurityHubSheet {

    /**
     * 密码保险库 UI 扩展槽位接口（纯 Java，便于宿主 JVM 单测与后续 PR 接入）。
     */
    public interface VaultLauncher {
        /** 当完整密码保险库界面已接入时返回 {@code true}。 */
        boolean isAvailable();

        /** 启动完整密码保险库界面（仅在 {@link #isAvailable()} 为 {@code true} 时触发主跳转）。 */
        void launch(Activity activity);

        /** 卡片右上角状态标签（例如「已就绪」或「即将接入」）。 */
        String statusBadge();

        /** 卡片简介文案。 */
        String summary();
    }

    public interface Listener {
        void onLaunchTotp();
    }

    private static final VaultLauncher DEFAULT_VAULT_LAUNCHER = new PendingVaultLauncher();

    private final Activity activity;
    private final int ink, muted, surface, accent;
    private final VaultLauncher vaultLauncher;
    private final Listener listener;

    public SecurityHubSheet(Activity activity, int ink, int muted, int surface, int accent,
                            VaultLauncher vaultLauncher, Listener listener) {
        this.activity = activity;
        this.ink = ink;
        this.muted = muted;
        this.surface = surface;
        this.accent = accent;
        this.vaultLauncher = vaultLauncher != null ? vaultLauncher : DEFAULT_VAULT_LAUNCHER;
        this.listener = listener;
    }

    /** 返回默认的待接入密码保险库槽位实现，供后续密码管理分支替换。 */
    public static VaultLauncher defaultVaultLauncher() {
        return DEFAULT_VAULT_LAUNCHER;
    }

    public void show() {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            return;
        }

        LinearLayout body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(20), dp(8), dp(20), dp(12));

        body.addView(caption(
                "PKV1 本地安全域使用 Argon2id 密钥派生与 AES-256-GCM 认证加密，所有敏感数据仅保存在本机，不上传云端。",
                muted, 13, false));

        final AlertDialog[] dialogRef = new AlertDialog[1];

        // 1. 已就绪：TOTP 验证器入口
        LinearLayout totpCard = buildActionCard(
                "TOTP 动态口令验证器",
                "已就绪",
                accent,
                "离线管理 2FA 两步验证密钥，支持防截屏保护、超时自动锁定与剪贴板 30 秒自动清除。",
                true,
                () -> {
                    if (dialogRef[0] != null) dialogRef[0].dismiss();
                    if (listener != null) listener.onLaunchTotp();
                });
        body.addView(totpCard, gapTop(14));

        // 2. 扩展槽位：PKV1 密码保险库入口（预留给 PR #67 / PR #63）
        boolean vaultReady = vaultLauncher.isAvailable();
        LinearLayout vaultCard = buildActionCard(
                "PKV1 加密密码保险库",
                vaultLauncher.statusBadge(),
                vaultReady ? accent : muted,
                vaultLauncher.summary(),
                vaultReady,
                () -> {
                    if (vaultLauncher.isAvailable()) {
                        if (dialogRef[0] != null) dialogRef[0].dismiss();
                        vaultLauncher.launch(activity);
                    } else {
                        Toast.makeText(activity, "密码保险库界面正在独立分支收口，当前可先使用 TOTP 验证器", Toast.LENGTH_SHORT).show();
                    }
                });
        body.addView(vaultCard, gapTop(10));

        ScrollView scroll = new ScrollView(activity);
        scroll.addView(body);
        dialogRef[0] = new AlertDialog.Builder(activity)
                .setTitle("PKV1 安全中心")
                .setView(scroll)
                .setPositiveButton("关闭", null)
                .show();
    }

    private LinearLayout buildActionCard(String title, String badgeText, int badgeColor,
                                         String description, boolean active, Runnable onClick) {
        LinearLayout card = new LinearLayout(activity);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(14), dp(13), dp(14), dp(13));
        card.setFocusable(true);
        card.setBackground(ToolUi.ripple(activity, surface, dp(14), Color.TRANSPARENT, 0));

        LinearLayout header = new LinearLayout(activity);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        TextView titleView = caption(title, active ? ink : muted, 15, true);
        header.addView(titleView, new LinearLayout.LayoutParams(0, -2, 1));

        TextView badgeView = caption(badgeText, badgeColor, 12, true);
        badgeView.setPadding(dp(8), 0, 0, 0);
        header.addView(badgeView);
        card.addView(header);

        TextView descView = caption(description, muted, 12, false);
        descView.setPadding(0, dp(5), 0, 0);
        card.addView(descView);

        card.setContentDescription(title + "，" + badgeText + "，" + description);
        card.setOnClickListener(v -> onClick.run());
        return card;
    }

    private int dp(float value) {
        return ToolUi.dp(activity, value);
    }

    private LinearLayout.LayoutParams gapTop(int gap) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(gap);
        return lp;
    }

    private TextView caption(String text, int color, float size, boolean bold) {
        TextView view = new TextView(activity);
        view.setText(text);
        ToolUi.text(view, color, size);
        view.setLineSpacing(dp(2), 1f);
        if (bold) view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return view;
    }

    private static final class PendingVaultLauncher implements VaultLauncher {
        @Override
        public boolean isAvailable() {
            return false;
        }

        @Override
        public void launch(Activity activity) {
            if (activity != null && !activity.isFinishing() && !activity.isDestroyed()) {
                Toast.makeText(activity, "密码保险库界面即将接入，底层 PKV1 加密存储已就绪", Toast.LENGTH_SHORT).show();
            }
        }

        @Override
        public String statusBadge() {
            return "即将接入";
        }

        @Override
        public String summary() {
            return "离线密码与凭据管理界面正在独立分支收口，底层 PKV1 加密存储已就绪，完成后将直接在此启动。";
        }
    }
}
