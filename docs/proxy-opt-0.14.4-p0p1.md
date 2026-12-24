# PocketKit 0.14.4 代理模块 P0 + P1 性能优化归档

日期：2026-12-17  
范围：`app/src/main/java/cn/xianhua/pocketkit/proxy/`、`app/src/main/AndroidManifest.xml`、`tools/proxy-selftest/`

## 一、核心改动清单

### P0：延迟与断流根治
1. **修复信号波动触发无限 `resetNetwork()` 断流循环**（`ProxyPlatform.java`）
   - `clearDNSCache()` 仅记录时间戳，不再清空 `lastNetHandle` / `lastIfName` / `lastIfIndex`。
   - `onCapabilitiesChanged()` 过滤 `VALIDATED` 与 `NOT_METERED` 未变化的 RSSI/带宽波动回调。
2. **DNS 链路升级：Fake-IP + 持久化 `cache.db` + 国内 DoH + 去阻塞解析**（`ProxyConfig.java`、`ProxyRules.java`）
   - 启用 sing-box 1.14 原生 `fakeip`（`198.18.0.0/15`）+ `experimental.cache_file`（`path: "cache.db"`, `store_fakeip: true`），海外/未知域名 `A/AAAA` 本地 0ms 秒回、远端节点解析。
   - `geosite-private`、`geosite-cn` 及局域网/NTP/连通性检测后缀走 `direct-dns`（`223.5.5.5` IP 直连 DoH HTTPS）。
   - 移除 `geoip-cn` 前阻塞性的 `resolve(direct-dns)`，仅直接匹配 IP 字面量。
3. **本地 0ms QUIC 拦截 + IPv4 精简 TUN + 局域网路由直通**（`ProxyConfig.java`、`PocketVpnService.java`）
   - `route.rules` 顶部增加 `{"protocol": "quic", "action": "reject"}`。
   - TUN 默认仅配 IPv4（`172.19.0.1/30`）、MTU `9000`、`route_exclude_address` 排除局域网/组播段；`openTun()` 按 `TunOptions.getInet4RouteRange()` / `getDNSServerAddress()` 下发路由与 DNS。
4. **测速口径对齐**（`ProxyNodeTester.java`）
   - `TEST_URL` 切换为 `http://www.gstatic.com/generate_204`，批量并发单次采样，单节点详测保留双采样算抖动。

### P1：热切换、自动选优与轻量系统入口
1. **毫秒级热切换 & 原生 `urltest`「自动选优」**（`ProxyConfig.java`、`PocketVpnService.java`、`ProxyState.java`、`ProxyActivity.java`）
   - 新增 `buildUnifiedRuntimeConfig()`：`selector("proxy", interrupt_exist_connections=true)` + `urltest("auto", 5m, tolerance=50ms)` + `clash_mode` 分流。
   - 新增 `switchModeOrReload()` / `switchNodeOrReload()`，通过本机回环 HTTP/1.1 直发 `PATCH /configs` / `PUT /proxies/proxy` 实现 <10ms 热切。
   - 节点列表顶部在可用节点 ≥ 2 时展示「自动选优」卡片。
2. **后台内存限流 + 规则快启 + 协议细节**（`PocketVpnService.java`、`ProxyRulesStore.java`、`ProxyConfig.java`、`ProxyProfileManager.java`）
   - `SetupOptions` 启用 `setOomKillerEnabled(true)` + `setOomMemoryLimit(128 MiB)`。
   - `ProxyRulesStore` 增加进程内 `.srs` 验签指纹缓存，避免每次启停重解析 14 万条规则。
   - VLESS 默认补齐 `packet_encoding: "xudp"`，原生 JSON 导入对 `xtls-rprx-vision` 自动剥离冲突 `multiplex`；订阅拉取 UA 优先 `Clash.Meta/1.19.0`。
3. **系统下拉快捷磁贴**（`ProxyTileService.java`、`AndroidManifest.xml`）
   - 新增 `ProxyTileService`（`TileService`），支持状态栏下拉一键启停与副标题同步。

## 二、构建机验收命令

切回带 JDK 17 + Android SDK 36 + Gradle 8.14.3 的机器（先确认已同步 `keystore/debug.keystore` 至 `%USERPROFILE%\.android\debug.keystore`）：

```powershell
powershell -ExecutionPolicy Bypass -File tools\proxy-selftest\run.ps1
gradle --console=plain :app:assembleDebug
apksigner verify --print-certs app\build\outputs\apk\debug\app-debug.apk
adb install -r app\build\outputs\apk\debug\app-debug.apk
```
