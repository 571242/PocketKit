package cn.xianhua.pocketkit.device;


import cn.xianhua.pocketkit.UiLifecycle;
import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.SystemClock;
import android.text.InputType;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.Spinner;
import android.widget.TextView;

import cn.xianhua.pocketkit.ToolUi;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * N06 局域网唤醒与子网计算（Wake-on-LAN + IPv4/IPv6 CIDR 计算器）。
 *
 * <p>纯 Java 17 原生 Android View，离线可用，不新增任何清单权限或第三方依赖。
 */
public final class WolSubnetTool {

    private static final String PREFS_NAME = "pocketkit_wol_subnet_v1";
    private static final String KEY_PROFILES = "device_profiles";
    private static final String KEY_HISTORY = "wake_history";
    private static final int[] WAKE_PROBE_PORTS = {22, 80, 443, 445, 3389, 5000, 8080};
    private static final Object HISTORY_LOCK = new Object();

    private WolSubnetTool() {
    }

    public static boolean supports(String id) {
        return "N06".equals(id);
    }

    public static String limitation(String id) {
        return "N06".equals(id)
                ? "Wake-on-LAN 仅在同一局域网发送标准 102 字节 UDP 魔术包，目标主机需在 BIOS 与网卡设置中开启 WoL；CIDR 子网计算与拆分完全离线运行。"
                : "";
    }

    public static void build(Ui ui) {
        Activity activity = ui.activity();
        SharedPreferences prefs = activity.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);

        final AtomicBoolean cancelFlag = new AtomicBoolean(false);
        Runnable stopProbe = () -> cancelFlag.set(true);
        ui.onStopAction(stopProbe);
        ui.addCleanup(stopProbe);

        ui.note("离线局域网运维工具：支持保存设备档案一键发送 Wake-on-LAN 魔术包、唤醒后在线探测与历史记录，以及 IPv4/IPv6 CIDR 子网计算与网段拆分。");

        // ==================== 一、Wake-on-LAN 局域网唤醒 ====================
        sectionHeader(ui, "一、Wake-on-LAN 局域网唤醒");

        final List<WolSubnetCore.DeviceProfile> profiles = new ArrayList<>(
                WolSubnetCore.decodeProfilesJson(prefs.getString(KEY_PROFILES, "[]")));

        Spinner profileSpinner = ui.select("已保存设备（选择后自动填充表单）", "（新建 / 手动输入）");
        EditText nameField = ui.field("设备名称（用于保存档案）", "例如：书房台式机 / 客厅 NAS");
        EditText macField = ui.field("目标 MAC 地址（支持冒号、连字符、点号或 12 位无分隔符）", "AA:BB:CC:DD:EE:FF");
        EditText ipField = ui.field("目标主机 IP（可选，用于唤醒后在线检测）", "例如：192.168.1.100");
        EditText broadcastField = ui.field("广播地址（自动推导当前 Wi-Fi 定向广播，无 Wi-Fi 时回退 255.255.255.255）",
                WolSubnetCore.DEFAULT_BROADCAST);
        EditText portField = ui.field("UDP 端口（默认 9，也常用 7，范围 1–65535）", "9");
        portField.setInputType(InputType.TYPE_CLASS_NUMBER);
        portField.setText(String.valueOf(WolSubnetCore.DEFAULT_WOL_PORT));

        WifiSubnetInfo wifiInfo = detectWifiSubnet(activity);
        broadcastField.setText(wifiInfo != null ? wifiInfo.broadcast : WolSubnetCore.DEFAULT_BROADCAST);

        final boolean[] suppressSelection = {false};
        Runnable refreshSpinner = () -> {
            List<String> labels = new ArrayList<>(profiles.size() + 1);
            labels.add("（新建 / 手动输入）");
            for (WolSubnetCore.DeviceProfile p : profiles) {
                labels.add(p.displayLabel());
            }
            ArrayAdapter<String> adapter = new ArrayAdapter<>(activity, android.R.layout.simple_spinner_item, labels) {
                @Override
                public View getView(int position, View convertView, ViewGroup parent) {
                    TextView tv = (TextView) super.getView(position, convertView, parent);
                    ToolUi.text(tv, ui.ink(), 15);
                    return tv;
                }
            };
            adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
            suppressSelection[0] = true;
            profileSpinner.setAdapter(adapter);
            suppressSelection[0] = false;
        };
        refreshSpinner.run();

        profileSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (suppressSelection[0]) return;
                if (position <= 0 || position > profiles.size()) return;
                WolSubnetCore.DeviceProfile p = profiles.get(position - 1);
                nameField.setText(p.name);
                macField.setText(p.mac);
                ipField.setText(p.ip);
                broadcastField.setText(p.broadcast);
                portField.setText(String.valueOf(p.port));
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });

        ui.button("发送 Wake-on-LAN 魔术包", () -> {
            String deviceName = textOf(nameField);
            String normalizedMac = WolSubnetCore.normalizeMac(textOf(macField));
            String broadcast = resolveBroadcastInput(textOf(broadcastField), textOf(ipField), activity);
            int port = WolSubnetCore.parsePort(textOf(portField), WolSubnetCore.DEFAULT_WOL_PORT);
            macField.setText(normalizedMac);
            broadcastField.setText(broadcast);
            portField.setText(String.valueOf(port));

            ui.background(() -> {
                try {
                    byte[] packet = WolSubnetCore.sendMagicPacket(normalizedMac, broadcast, port);
                    recordHistory(prefs, new WolSubnetCore.WakeRecord(
                            System.currentTimeMillis(), deviceName, normalizedMac, broadcast, port, true, "已发送 102B 魔术包"));
                    StringBuilder sb = new StringBuilder();
                    sb.append("【Wake-on-LAN 魔术包已发送】\n");
                    if (!deviceName.isEmpty()) sb.append("目标设备：").append(deviceName).append('\n');
                    sb.append("目标 MAC：").append(normalizedMac).append('\n');
                    sb.append("广播地址：").append(broadcast).append(':').append(port).append('\n');
                    sb.append("数据包长：").append(packet.length).append(" 字节（6×0xFF + 16×MAC）\n");
                    sb.append("报文预览：").append(WolSubnetCore.magicPacketPreviewHex(packet));
                    UiLifecycle.runIfAlive(activity, () -> ui.show(sb.toString()));
                } catch (Exception ex) {
                    recordHistory(prefs, new WolSubnetCore.WakeRecord(
                            System.currentTimeMillis(), deviceName, normalizedMac, broadcast, port, false,
                            ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage()));
                    throw ex;
                }
            });
        });

        ui.button("唤醒并检测设备上线", () -> {
            String deviceName = textOf(nameField);
            String normalizedMac = WolSubnetCore.normalizeMac(textOf(macField));
            String targetIp = textOf(ipField);
            if (targetIp.isEmpty()) {
                ui.fail(new IllegalArgumentException("请先填写目标主机 IP，才能在发送魔术包后检测设备是否上线。"));
                return;
            }
            String broadcast = resolveBroadcastInput(textOf(broadcastField), targetIp, activity);
            int port = WolSubnetCore.parsePort(textOf(portField), WolSubnetCore.DEFAULT_WOL_PORT);
            macField.setText(normalizedMac);
            broadcastField.setText(broadcast);
            portField.setText(String.valueOf(port));

            cancelFlag.set(false);
            ui.background(() -> {
                byte[] packet = WolSubnetCore.sendMagicPacket(normalizedMac, broadcast, port);
                UiLifecycle.runIfAlive(activity, () -> ui.show("已向 " + broadcast + ":" + port + " 发送 102 字节魔术包（"
                        + normalizedMac + "），正在探测 " + targetIp + " 是否上线…"));

                ProbeOutcome outcome = waitForHostOnline(targetIp, cancelFlag);
                String statusNote = outcome.online
                        ? "上线成功（" + outcome.detail + "）"
                        : (cancelFlag.get() ? "已取消在线探测" : "未在 10 秒内响应");
                recordHistory(prefs, new WolSubnetCore.WakeRecord(
                        System.currentTimeMillis(), deviceName, normalizedMac, broadcast, port, true, statusNote));

                StringBuilder sb = new StringBuilder();
                sb.append("【Wake-on-LAN 唤醒与上线检测】\n");
                if (!deviceName.isEmpty()) sb.append("目标设备：").append(deviceName).append('\n');
                sb.append("目标 MAC：").append(normalizedMac).append('\n');
                sb.append("广播地址：").append(broadcast).append(':').append(port).append('\n');
                sb.append("数据包长：").append(packet.length).append(" 字节\n");
                sb.append("探测目标：").append(targetIp).append('\n');
                sb.append("在线状态：").append(outcome.online ? "已上线" : (cancelFlag.get() ? "已中止" : "暂未响应")).append('\n');
                sb.append("探测详情：").append(outcome.detail);
                UiLifecycle.runIfAlive(activity, () -> ui.show(sb.toString()));
            });
        });

        ui.button("保存 / 更新当前设备档案", () -> {
            String rawName = textOf(nameField);
            String normalizedMac = WolSubnetCore.normalizeMac(textOf(macField));
            String ip = textOf(ipField);
            String broadcast = resolveBroadcastInput(textOf(broadcastField), ip, activity);
            int port = WolSubnetCore.parsePort(textOf(portField), WolSubnetCore.DEFAULT_WOL_PORT);
            String finalName = rawName.isEmpty() ? "设备-" + normalizedMac.substring(12) : rawName;

            WolSubnetCore.DeviceProfile profile = new WolSubnetCore.DeviceProfile(
                    finalName, normalizedMac, ip, broadcast, port);
            List<WolSubnetCore.DeviceProfile> updated = WolSubnetCore.upsertProfile(profiles, profile);
            profiles.clear();
            profiles.addAll(updated);
            prefs.edit().putString(KEY_PROFILES, WolSubnetCore.encodeProfilesJson(profiles)).apply();

            nameField.setText(finalName);
            macField.setText(normalizedMac);
            broadcastField.setText(broadcast);
            portField.setText(String.valueOf(port));
            refreshSpinner.run();

            int idx = findProfileIndex(profiles, normalizedMac);
            if (idx >= 0) {
                suppressSelection[0] = true;
                profileSpinner.setSelection(idx + 1);
                suppressSelection[0] = false;
            }
            ui.show("已保存设备档案：「" + finalName + "」(" + normalizedMac + ") → " + broadcast + ":" + port
                    + "\n当前共保存 " + profiles.size() + " 台设备。");
        });

        ui.button("删除当前选中设备", () -> {
            int pos = profileSpinner.getSelectedItemPosition();
            if (pos <= 0 || pos > profiles.size()) {
                ui.fail(new IllegalArgumentException("请先在上方「已保存设备」下拉框中选择要删除的设备。"));
                return;
            }
            WolSubnetCore.DeviceProfile removed = profiles.remove(pos - 1);
            prefs.edit().putString(KEY_PROFILES, WolSubnetCore.encodeProfilesJson(profiles)).apply();
            refreshSpinner.run();
            ui.show("已删除设备档案：「" + removed.name + "」(" + removed.mac + ")，剩余 " + profiles.size() + " 台设备。");
        });

        ui.button("查看唤醒历史", () -> {
            List<WolSubnetCore.WakeRecord> history;
            synchronized (HISTORY_LOCK) {
                history = WolSubnetCore.decodeHistoryJson(prefs.getString(KEY_HISTORY, "[]"));
            }
            if (history.isEmpty()) {
                ui.show("暂无 Wake-on-LAN 唤醒历史记录。");
                return;
            }
            SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);
            StringBuilder sb = new StringBuilder();
            sb.append("【Wake-on-LAN 唤醒历史（最近 ").append(history.size()).append(" 条）】\n\n");
            for (int i = 0; i < history.size(); i++) {
                WolSubnetCore.WakeRecord r = history.get(i);
                String ts = r.timestampMs > 0 ? fmt.format(new Date(r.timestampMs)) : "未知时间";
                String title = r.deviceName.isEmpty() ? r.mac : r.deviceName + " (" + r.mac + ")";
                sb.append(i + 1).append(". [").append(ts).append("] ")
                        .append(r.success ? "成功" : "失败").append(" · ").append(title).append('\n')
                        .append("   目标：").append(r.broadcast).append(':').append(r.port);
                if (!r.note.isEmpty()) sb.append(" · ").append(r.note);
                sb.append('\n');
            }
            ui.show(sb.toString().trim());
        });

        ui.button("清空唤醒历史", () -> {
            synchronized (HISTORY_LOCK) {
                prefs.edit().remove(KEY_HISTORY).apply();
            }
            ui.show("已清空 Wake-on-LAN 唤醒历史记录。");
        });

        // ==================== 二、CIDR 子网计算与拆分 ====================
        sectionHeader(ui, "二、IPv4 / IPv6 CIDR 子网计算与拆分");

        EditText cidrField = ui.field("CIDR 网段（支持 IPv4 如 192.168.10.25/24 或 IPv6 如 2001:db8::/64）",
                "192.168.10.25/24 或 2001:db8::/64");
        if (wifiInfo != null) {
            cidrField.setText(wifiInfo.cidr);
        }
        EditText splitPrefixField = ui.field("子网拆分目标前缀（可选，如 IPv4 填 26、IPv6 填 68）", "例如：26");
        splitPrefixField.setInputType(InputType.TYPE_CLASS_NUMBER);

        ui.button("计算 CIDR 子网详情", () -> {
            String report = WolSubnetCore.calculateCidrReport(textOf(cidrField));
            ui.show(report);
        });

        ui.button("按目标前缀拆分网段", () -> {
            String cidr = textOf(cidrField);
            int targetPrefix = WolSubnetCore.parseTargetPrefix(textOf(splitPrefixField));
            WolSubnetCore.SubnetSplitResult split = WolSubnetCore.splitSubnets(
                    cidr, targetPrefix, WolSubnetCore.DEFAULT_SPLIT_LIMIT);
            ui.show(split.formatReport());
        });

        ui.button("填入当前 Wi-Fi 网段与广播地址", () -> {
            WifiSubnetInfo latest = detectWifiSubnet(activity);
            if (latest == null) {
                broadcastField.setText(WolSubnetCore.DEFAULT_BROADCAST);
                ui.show("未检测到活动 Wi-Fi IPv4 链路，已将广播地址设为默认 255.255.255.255。");
                return;
            }
            broadcastField.setText(latest.broadcast);
            cidrField.setText(latest.cidr);
            ui.show("已读取当前 Wi-Fi 网段：" + latest.cidr + "\n定向子网广播地址：" + latest.broadcast);
        });

        ui.show("就绪：可选择已保存设备发送 Wake-on-LAN 魔术包，或在下方输入 IPv4/IPv6 CIDR 离线计算并点击右上角「复制结果」。");
    }

    private static void sectionHeader(Ui ui, String title) {
        TextView tv = new TextView(ui.activity());
        tv.setText(title);
        ToolUi.text(tv, ui.accent(), 16);
        tv.setTypeface(null, Typeface.BOLD);
        tv.setPadding(0, ui.dp(14), 0, ui.dp(4));
        ui.body().addView(tv);
    }

    private static String textOf(EditText field) {
        return field.getText() == null ? "" : field.getText().toString().trim();
    }

    private static int findProfileIndex(List<WolSubnetCore.DeviceProfile> profiles, String mac) {
        for (int i = 0; i < profiles.size(); i++) {
            if (profiles.get(i).mac.equalsIgnoreCase(mac)) return i;
        }
        return -1;
    }

    private static void recordHistory(SharedPreferences prefs, WolSubnetCore.WakeRecord record) {
        synchronized (HISTORY_LOCK) {
            List<WolSubnetCore.WakeRecord> existing = WolSubnetCore.decodeHistoryJson(prefs.getString(KEY_HISTORY, "[]"));
            List<WolSubnetCore.WakeRecord> updated = WolSubnetCore.prependHistory(existing, record);
            prefs.edit().putString(KEY_HISTORY, WolSubnetCore.encodeHistoryJson(updated)).apply();
        }
    }

    private static String resolveBroadcastInput(String rawBroadcast, String targetIp, Context ctx) {
        if (rawBroadcast != null && !rawBroadcast.trim().isEmpty()) {
            return rawBroadcast.trim();
        }
        WifiSubnetInfo wifi = detectWifiSubnet(ctx);
        if (wifi != null) {
            return wifi.broadcast;
        }
        if (targetIp != null && !targetIp.trim().isEmpty()) {
            return WolSubnetCore.suggestBroadcastFromCidr(targetIp);
        }
        return WolSubnetCore.DEFAULT_BROADCAST;
    }

    private static final class WifiSubnetInfo {
        final String cidr;
        final String broadcast;

        WifiSubnetInfo(String cidr, String broadcast) {
            this.cidr = cidr;
            this.broadcast = broadcast;
        }
    }

    private static WifiSubnetInfo detectWifiSubnet(Context context) {
        ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return null;
        if (Build.VERSION.SDK_INT >= 23) {
            for (Network network : cm.getAllNetworks()) {
                NetworkCapabilities caps = cm.getNetworkCapabilities(network);
                if (caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue;
                WifiSubnetInfo info = extractIpv4Subnet(cm.getLinkProperties(network));
                if (info != null) return info;
            }
        }
        return extractIpv4Subnet(cm.getLinkProperties(cm.getActiveNetwork()));
    }

    private static WifiSubnetInfo extractIpv4Subnet(LinkProperties props) {
        if (props == null) return null;
        WifiSubnetInfo fallback = null;
        for (LinkAddress la : props.getLinkAddresses()) {
            InetAddress addr = la.getAddress();
            if (!(addr instanceof Inet4Address) || addr.isLoopbackAddress()) continue;
            String ip = addr.getHostAddress();
            int prefix = la.getPrefixLength();
            if (ip == null || prefix < 0 || prefix > 32) continue;
            WifiSubnetInfo info = new WifiSubnetInfo(ip + "/" + prefix, WolSubnetCore.calculateBroadcastIpv4(ip, prefix));
            if (WifiAddress.isPrivate(addr)) {
                return info;
            }
            if (fallback == null) {
                fallback = info;
            }
        }
        return fallback;
    }

    private static final class ProbeOutcome {
        final boolean online;
        final String detail;

        ProbeOutcome(boolean online, String detail) {
            this.online = online;
            this.detail = detail;
        }
    }

    private static ProbeOutcome waitForHostOnline(String host, AtomicBoolean cancel) {
        String resolvedIp;
        try {
            resolvedIp = InetAddress.getByName(host).getHostAddress();
        } catch (Exception ex) {
            return new ProbeOutcome(false, "无法解析主机地址：" + host + "（" + ex.getMessage() + "）");
        }
        final int maxAttempts = 5;
        for (int attempt = 1; attempt <= maxAttempts && !cancel.get(); attempt++) {
            for (int port : WAKE_PROBE_PORTS) {
                if (cancel.get()) {
                    return new ProbeOutcome(false, "页面离开或用户中止探测");
                }
                long t0 = SystemClock.elapsedRealtime();
                try (Socket s = new Socket()) {
                    s.connect(new InetSocketAddress(resolvedIp, port), 350);
                    long ms = Math.max(1L, SystemClock.elapsedRealtime() - t0);
                    return new ProbeOutcome(true, "第 " + attempt + " 轮 TCP:" + port + " 握手成功（" + ms + " ms）");
                } catch (Exception ignored) {
                }
            }
            if (!cancel.get()) {
                long t0 = SystemClock.elapsedRealtime();
                try {
                    if (InetAddress.getByName(resolvedIp).isReachable(800)) {
                        long ms = Math.max(1L, SystemClock.elapsedRealtime() - t0);
                        return new ProbeOutcome(true, "第 " + attempt + " 轮 ICMP/Echo 可达（" + ms + " ms）");
                    }
                } catch (Exception ignored) {
                }
            }
            if (attempt < maxAttempts && !cancel.get()) {
                SystemClock.sleep(1000);
            }
        }
        if (cancel.get()) {
            return new ProbeOutcome(false, "页面离开或用户中止探测");
        }
        return new ProbeOutcome(false, "已完成 " + maxAttempts + " 轮探测，主机暂未响应（开机可能需要 15–40 秒，稍后可再次点击检测）。");
    }
}
