# 拾用 0.14.2：分流规则云端直连更新修复与界面清理

这一版针对 0.14.1 上线的 Mihomo Geo（`.srs`）分流规则库无法云端更新及「分流与诊断」页冗余版本观察行问题进行定点修复：

- 版本：0.14.2 / versionCode 42，`minSdk 26`（Android 8 及以上）、`targetSdk 36`
- 安装包：`PocketKit-0.14.2.apk`，282,176,465 字节
- SHA-256：`4af2b1d45f48bc8380c8f5dba798e072d00cb5c73b3cd7a57dfbc585f8485824`
- 签名与 0.14.1 / 0.14.0 相同（同一 debug keystore，证书 SHA-256 `016b9bee…8561`），**直接覆盖安装即可**，已装订阅、节点与本地数据保留

## 核心修复

1. **修复分流规则库无法更新（云端暂不可达）**：
   - 原因定位：0.14.1 仍强依赖旧免费主机 `9876-agqvov42zisdyuvnzmi23lrrw4.instabox.tech/api/check-update` 下发 V2 `.srs` 清单，但该主机未部署 V2 清单且在移动端网络常不可达；同时 `ProxyRulesStore.fetchWithFallback()` 仅对部分 Socket/SSL 异常回退 VPN 通道，且检测到清单无更新时未清理历史失败状态。
   - 修复方案：在 `ProxyRulesStore` 与 `UpdateManager` 新增直连官方上游 `MetaCubeX/meta-rules-dat`（`sing` 分支）的同步通道——先通过 `github.com/MetaCubeX/meta-rules-dat.git/info/refs?service=git-upload-pack`（备用 `api.github.com/.../git/ref/heads/sing`）探测最新 commit；若与本地一致则零下载短路；否则依次通过 `cdn.jsdelivr.net`、`fastly.jsdelivr.net`、`raw.githubusercontent.com` 多镜像拉取 5 个核心 `.srs` 包（GitHub 探测受阻时自动回退 `@sing` 镜像）。每次请求对非安全拒绝类 `IOException`（含 `UnknownHostException` 等）自动在物理网卡与 VPN 通道间回退一次，校验 `SrsRuleSet.parse`、最小条目数与 `PocketVpnService.candidateAccepted` 后原子切换。
   - 旧主机仅保留用于应用启动时的可选节点同步（静默忽略失败），不再影响手动「更新规则」或 VPN 15 分钟定时规则同步。
2. **移除「上游观察」展示行**：
   - 从 `ProxyRulesStore.statusLine()` 与 `UpdateManager` 彻底删除 `上游观察：FlClash ... · Mihomo ... · sing-box ...（协议变更需升级 APK）` 文本拼接及展示，并在重置/提交/记错时自动清理旧版本遗留的 `rules_upstream_summary` 缓存键。
3. **新增长期维护档案**：
   - 在项目根目录新增 [POCKETKIT_UPDATE_ARCHIVE.md](../POCKETKIT_UPDATE_ARCHIVE.md)，归档架构地图、核心约束、离线构建命令、回归门禁与标准发版流程。

## 校验

- `aapt2 dump badging`：`versionCode='42' versionName='0.14.2'`，包名 `cn.xianhua.pocketkit`
- `apksigner verify`：签名证书 SHA-256 `016b9bee48e3a935c672f352d3a8fc72c8509424ccf065121f303bb0910d8561`，与 0.14.1 一致
- `tools/release-coverage.py`：117/117 工具入口编译反射通过
- `tools/release-verify.py --version-name 0.14.2 --version-code 42`：目录一致性、DEX、ABI、16KiB 对齐、归档成员检查全部通过
- `tools/verify-proxy-apk.py`：ARM 双架构 ABI、`libbox.so` 核心、6 个 ARM64 ELF 16KiB 对齐与开源许可检查通过
- `tools/verify-manager-release.py`：文件管理器 DEX、路由别名与共享 Provider 契约通过
- `tools/proxy-selftest/run.ps1`：`ProxyConfigSelfTest`（171 checks）、`NodePersistenceSelfTest`（43 checks）、`SubscriptionCompatibilitySelfTest`（38 checks）、`ProxyRulesSelfTest`（241 checks）、`CloudTransportSelfTest`（40 checks，含直连 `MetaCubeX/meta-rules-dat@sing` 镜像与无「上游观察」断言）、`schema-check.py`（6 configs）及原生 `sing-box.exe check`（6 configs）全部通过
- 其他无设备回归：`tools/proxy-bypass-selftest/run.ps1`（10 checks）、`tools/startup-selftest/run.py`（12 assertions）、`tools/update-server/rules-selftest.py`（11 tests）全部通过

## 已知边界

这是 **debug 构建**（沿用历次发布的签名），不是 release 签名；未做真机安装验收。
