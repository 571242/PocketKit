# 拾用 0.14.5：代理模块 P0 + P1 性能优化、毫秒级热切换、urltest 自动选优与快捷磁贴

这一版合入代理模块 P0 + P1 专项性能优化与交互升级，彻底解决网络信号波动断流循环与 DNS 阻塞延迟，新增节点/模式毫秒级热切换、内核原生 `urltest`「自动选优」及系统下拉快捷磁贴：

- 版本：0.14.5 / versionCode 45，`minSdk 26`（Android 8 及以上）、`targetSdk 36`
- 安装包：`PocketKit-0.14.5.apk`，282,279,809 字节
- SHA-256：`4de2336c1b7f4e3fcbd52dee327290dc6bdb6c1e8c24f72e0dded7301b4e7458`
- 签名与 0.14.4 / 0.14.3 一致（同一 debug keystore，证书 SHA-256 `016b9bee…8561`），**直接覆盖安装即可**；原有订阅、节点与本地数据全部保留。

## 核心变更

详细架构与排查归档见 [proxy-opt-0.14.4-p0p1.md](proxy-opt-0.14.4-p0p1.md)。

1. **P0：延迟与断流根治**
   - **信号波动不再触发无限 `resetNetwork()` 断流循环**（`ProxyPlatform.java`）：`clearDNSCache()` 仅记录时间戳，不再清空 `lastNetHandle` / `lastIfName` / `lastIfIndex`；`onCapabilitiesChanged()` 过滤 `VALIDATED` 与 `NOT_METERED` 未变化的 RSSI/带宽波动回调。
   - **DNS 链路升级**（`ProxyConfig.java`、`ProxyRules.java`）：启用 sing-box 1.14 原生 `fakeip`（`198.18.0.0/15`）+ `experimental.cache_file`（`cache.db`，`store_fakeip: true`）；`geosite-private`、`geosite-cn` 及局域网/NTP/连通性检测后缀走 `direct-dns`（`223.5.5.5` 直连 DoH）；移除 `geoip-cn` 前阻塞性 `resolve(direct-dns)`。
   - **0ms QUIC 拦截与精简 TUN 路由**（`ProxyConfig.java`、`PocketVpnService.java`）：`route.rules` 顶部增加 QUIC reject；TUN 默认仅配 IPv4（`172.19.0.1/30`，MTU `9000`）并按 `TunOptions.getInet4RouteRange()` / `getDNSServerAddress()` 排除局域网/组播路由。
   - **测速口径对齐**（`ProxyNodeTester.java`）：统一切至 `http://www.gstatic.com/generate_204`，批量并发单次采样、单节点详测保留双采样算抖动。

2. **P1：毫秒级热切换、自动选优与系统快捷磁贴**
   - **统一 `selector("proxy")` + `urltest("auto")` 配置与热切换**（`ProxyConfig.java`、`PocketVpnService.java`、`ProxyState.java`、`ProxyActivity.java`）：新增 `buildUnifiedRuntimeConfig()`，通过本机回环 HTTP/1.1 直发 `PATCH /configs` / `PUT /proxies/proxy` 实现不拆 TUN 的模式与节点热切换；可用节点 ≥ 2 且未搜索过滤时列表顶部展示「自动选优」卡片（修复 `ProxyActivity.java` 中 `searchKeyword` 编译符号笔误为 `searchQuery`）。
   - **内存上限、规则快启与协议兼容**（`PocketVpnService.java`、`ProxyRulesStore.java`、`ProxyConfig.java`、`ProxyProfileManager.java`）：启用 `libbox` `OomKillerEnabled(true)`（`128 MiB`）；`ProxyRulesStore` 增加进程内 `.srs` 验签指纹缓存；VLESS 默认补齐 `packet_encoding: "xudp"`，对 `xtls-rprx-vision` 自动剥离冲突 `multiplex`，订阅拉取 UA 优先 `Clash.Meta/1.19.0`。
   - **系统控制中心快捷磁贴**（`ProxyTileService.java`、`AndroidManifest.xml`）：新增「拾用代理」QuickSettings Tile，支持下拉一键启停与副标题同步。

## 校验

- `aapt2 dump badging`：`versionCode='45' versionName='0.14.5'`，包名 `cn.xianhua.pocketkit`
- `apksigner verify`：签名证书 SHA-256 `016b9bee48e3a935c672f352d3a8fc72c8509424ccf065121f303bb0910d8561`，与 0.14.4 一致
- `tools/release-coverage.py`：118/118 工具入口编译反射通过
- `tools/release-verify.py --version-name 0.14.5 --version-code 45`：目录一致性、DEX、ABI、16KiB 对齐、归档成员检查全部通过
- `tools/verify-proxy-apk.py` & `tools/verify-manager-release.py`：全部通过（并确认 `ProxyTileService` 进入合并 Manifest 与 DEX）
- `tools/proxy-selftest/run.ps1`：`ProxyConfig`（193 项）、`NodePersistence`（43 项）、`SubscriptionCompatibility`（38 项）、`ProxyRules`（241 项）、`CloudTransport`（40 项）、`schema-check.py`（8 份配置）与原生 `sing-box.exe check`（8 份配置）全部通过
- `tools/proxy-bypass-selftest/run.ps1`（10 checks）、`tools/startup-selftest/run.py`（12 assertions）、`tools/browser-selftest/run.py`（41+9+36+135+9 checks）全部通过

## 已知边界

这是 **debug 构建**（沿用历次发布的签名），非 release 签名；本机无 `adb` 在线设备，真机覆盖安装、VPN 隧道及下拉磁贴实机交互尚未上机验收。
