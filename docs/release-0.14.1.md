# 拾用 0.14.1：Mihomo 二进制分流规则集、代理引擎优化与本地导入

这一版聚焦网络代理模块的稳定性、分流规则重构与交互体验升级：将原先的大体积 JSON 文本分流规则替换为与 Mihomo 同源（`MetaCubeX/meta-rules-dat` `sing` 分支）的 sing-box `.srs` 二进制规则集（随包仅内置 `private`、`cn`、`geolocation-!cn` 三个核心主题，5 个 `.srs` 合计 627,956 字节、141,422 条规则），并集中修整 DNS 防泄漏、并发测速中断、节点订阅兼容与界面交互。

- 版本：0.14.1 / versionCode 41，`minSdk 26`（Android 8 及以上）、`targetSdk 36`
- 安装包：`PocketKit-0.14.1.apk`，282,176,465 字节（对比 0.14.0 减少 94,157 字节）
- SHA-256：`6750145d3c73555f9a0e882c86ad9dd1c24ee35f548dd4ceb6916283bfab86e7`
- 签名与 0.14.0 相同（同一 debug keystore，证书 SHA-256 `016b9bee…8561`），**直接覆盖安装即可**，已装数据保留

## 核心升级：Mihomo 同源 `.srs` 二进制规则集

- **随包轻量内置兜底**：在 APK `assets/rules/` 仅内置 `private`、`cn`、`geolocation-!cn` 三个核心主题的 5 个 `.srs` 文件（`geosite-private.srs`、`geosite-cn.srs`、`geosite-geolocation-!cn.srs`、`geoip-private.srs`、`geoip-cn.srs`）与 `manifest.json`，移除旧版 `proxy-rules-default.json`，显著缩减规则内置体积并加快启动初始化。
- **三层兜底策略**：优先加载已验签激活的云端 V2 `.srs` 规则集；若缺失或校验不通过则自动释放/回退至随包内置 `.srs` 核心包；极端读写异常下保留纯内存安全兜底（私网 CIDR + `.cn` 直连）。
- **纯 Java `.srs` 离线解析与分流模拟**：新增纯 JDK 实现的 `SrsRuleSet` 解析器（支持 `succinctSet` 域名树、正则/关键字、有序 IP 区间二分查找与取反），供「分流与诊断」离线模拟分流命中与规则状态统计。
- **双轨云端规则同步**：服务端保留 V1 兼容字段供旧版（≤ 0.14.0）使用，新增 V2 `.srs` 分发清单与内容寻址端点，确保新旧版本平滑共存。

## 代理防泄漏、稳定运行与节点体验优化

- **DNS 与防污染提升**：`Rule` 模式下 `proxy-dns` 升级为 IP 直连 DoH（`https://1.1.1.1/dns-query`），按 `geosite-private -> geosite-cn -> geosite-geolocation-!cn -> resolve -> geoip-cn -> final: proxy` 顺序精确选路。
- **内核服务稳态与并发测速**：
  - 主内核测速池校验失败时支持逐条剔除坏候选节点，不再因单节点异常拖垮全池；
  - Clash API 改用动态空闲回环端口分配，避免 9090 端口冲突；
  - 修复 VPN `stopping` 过程中重启/重载请求的竞态丢失，优化前台通知刷新节流；
  - `ProxyNodeTester` 支持毫秒级取消中断连接，规则静默更新自动避让测速时段。
- **网络感知与诊断纠偏**：`NetworkCallback` 增加防抖与去重，优先选用 `NET_CAPABILITY_VALIDATED` 物理网络；诊断页直连 DNS 实测在 VPN 运行期绑定物理网卡绕过 TUN 隧道。
- **订阅兼容与本地文件导入**：
  - 兼容 VMess `allowInsecure`/`insecure` 与 `sni` 回退、`ws`/`http` 小写 `host`、未知 uTLS 指纹回退与高 YAML 别名订阅；
  - 修复多订阅同名节点测速覆盖与误删问题；多订阅刷新改为并发拉取；
  - 订阅管理「+ 添加」新增「导入本地节点文件」（支持系统文件选择器导入 `.txt`/`.yaml`/`.yml`/`.json`/`.conf` 等）；
  - 分应用绕过列表默认隐藏无启动器的纯系统组件并置顶已选应用；快捷面板无节点时弹窗引导配置。
- **界面交互整理**：移除「节点与订阅」页分流模式下方冗余状态行；将规则核心包状态、手动「更新规则」与「恢复内置兜底」收口至「分流与诊断」页；优化节点列表增量刷新与综合优选策略。

## 校验

- `aapt2 dump badging`：`versionCode='41' versionName='0.14.1'`，包名 `cn.xianhua.pocketkit`
- `apksigner verify`：签名证书 SHA-256 `016b9bee48e3a935c672f352d3a8fc72c8509424ccf065121f303bb0910d8561`，与 0.14.0 一致
- `tools/release-coverage.py`：117/117 工具入口编译反射通过
- `tools/release-verify.py --version-name 0.14.1 --version-code 41`：目录一致性、DEX、ABI、16KiB 对齐、归档成员检查全部通过
- `tools/verify-proxy-apk.py`：ARM 双架构 ABI、`libbox.so` 核心、6 个 ARM64 ELF 16KiB 对齐与开源许可检查通过
- `tools/verify-manager-release.py`：文件管理器 DEX、路由别名与共享 Provider 契约通过
- `tools/proxy-selftest/`（PowerShell `run.ps1` 与 Git Bash `run.sh`）：`ProxyConfigSelfTest`（171 checks）、`NodePersistenceSelfTest`（43 checks）、`SubscriptionCompatibilitySelfTest`（38 checks）、`ProxyRulesSelfTest`（246 checks）、`CloudTransportSelfTest`（33 checks）、`schema-check.py`（6 configs）及原生 `sing-box.exe 1.14.3 check`（6 configs）全部通过
- 其他无设备回归：`tools/update-server/rules-selftest.py`（11 tests）、`tools/update-server/selftest.py`（12 tests）、`tools/proxy-bypass-selftest/run.ps1`（10 checks）、`tools/startup-selftest/run.py`（12 项）、`tools/release-verify-selftest.py`、`tools/browser-selftest/run.py`、`tools/mock-location-ui-selftest.js`、`tools/browser-selftest/privacy.test.cjs`（17 项）全部通过

## 已知边界

这是 **debug 构建**（沿用历次发布的签名），不是 release 签名；未做真机安装验收。测速与网络诊断动作只在主动触发时发起；当前随包仅内置 `private`、`cn`、`geolocation-!cn` 三个核心 `.srs` 规则主题。
