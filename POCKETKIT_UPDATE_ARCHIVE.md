# PocketKit（拾用）长期维护与更新档案（AI 读取基准）

> 本文档面向后续接手 **PocketKit（拾用）** 长期迭代与发版的 AI 开发者，集中记录架构边界、构建环境、分发链路、关键约束与标准化更新流水线。
> 文档内所有路径、符号名、工具版本与命令均基于仓库现状核实。

---

## 1. 软件基线与身份档案

| 项目 | 当前值 / 说明 |
| --- | --- |
| 应用名称 / 包名 | **拾用** / `cn.xianhua.pocketkit` |
| 代码仓库 | `https://github.com/571242/PocketKit` |
| 当前基线版本 | **0.14.6**（`versionCode = 46`） |
| SDK 规格 | `minSdk 26`（Android 8.0+）、`targetSdk 36`、`compileSdk 36`、Java 17 |
| 构建技术栈 | 原生 Java（无 Kotlin、无 Compose），Android Framework View 手写响应式布局 |
| 发布签名 | 固定 debug keystore（证书 SHA-256：`016b9bee48e3a935c672f352d3a8fc72c8509424ccf065121f303bb0910d8561`），**所有迭代必须沿用同一签名以保证用户直接覆盖安装并保留订阅/节点/本地数据** |
| 支持 ABI | `arm64-v8a`、`armeabi-v7a`（测试可选 `-PtestX86` 编出 `x86_64`） |
| 工具清单规模 | 118 项已选工具（定义于 `app/src/main/assets/selected-tools.json`） |

---

## 2. 目录结构与核心模块地图

### 2.1 根目录关键文件

- `app/build.gradle`：版本号（`versionCode` / `versionName`）、ABI 过滤、本地 `libs/` 与 Maven 依赖。
- `app/src/main/AndroidManifest.xml`：四大组件、权限声明、各工具独立入口（如 `:private_browser` 独立进程、FileProvider、VPN 服务）。
- `dist/`：发布安装包与校验和归档（`PocketKit-<ver>.apk`、`PocketKit-<ver>.apk.sha256`、`SHA256SUMS.txt`；注意 `.gitignore` 忽略 `.apk` 大文件，GitHub Release 托管二进制包）。
- `docs/`：各版本发布说明（`release-*.md`）、构建环境记录（`build-environment.md`）与专项修复报告。
- `tools/`：脱离真机的 JVM 离线回归测试、服务端脚本与发布门禁脚本。

### 2.2 应用源码包结构（`app/src/main/java/cn/xianhua/pocketkit/`）

#### （1）壳层与工具注册中心
- `MainActivity.java`：底部三栏（「常用 / 全部 / 管理器」+ 连点器入口），启动时静默调用 `UpdateManager.get().check(this, false, null)`。
- `ToolCatalog.java` & `ToolRegistry.java`：解析 `assets/selected-tools.json`，通过反射调用各模块 `supports(String id)` 与 `limitation(String id)` 并进程内缓存。
- `BaseToolActivity.java` & `ToolUi.java`：统一深浅色主题、边缘距（insets）与卡片组件封装。

#### （2）网络代理与分流引擎（`proxy/`）
- **实际原生内核**：`sing-box / libbox 1.14.3`（`app/libs/libbox-1.14.3.aar`，内含 `libbox.so`），**不是** Mihomo 内核也不是 FlClash 内核。
- **分流规则数据源**：与 Mihomo 同源的 `MetaCubeX/meta-rules-dat`（`sing` 分支）提供的 **5 个核心 `.srs` 二进制规则集**：
  1. `geosite-private`（`geo/geosite/private.srs`）
  2. `geosite-cn`（`geo/geosite/cn.srs`）
  3. `geosite-geolocation-!cn`（`geo/geosite/geolocation-!cn.srs`）
  4. `geoip-private`（`geo/geoip/private.srs`）
  5. `geoip-cn`（`geo/geoip/cn.srs`）
- **核心类清单**：
  - `PocketVpnService.java`：管理 `libbox` VPN/TUN 生命周期、动态空闲回环 Clash API 端口、每 15 分钟 `checkRules` 静默检查、规则候选配置原生预检 `candidateAccepted()`。
  - `ProxyConfig.java`：订阅格式解析（Clash YAML / sing-box JSON / URI 列表，支持 Base64、uTLS 指纹回退、YAML 高别名上限 `512`）与 sing-box 1.14 运行时配置组装（`Rule` 模式 DNS 为直连 `223.5.5.5` + 代理 `https://1.1.1.1/dns-query`，规则顺序 `private -> cn -> geolocation-!cn -> resolve -> geoip-cn -> final`）。**保持纯 Java，零 Android 依赖。**
  - `SrsRuleSet.java` & `ProxyRules.java`：纯 Java 实现的 sing-box `.srs`（v1~v5、`succinctSet`、IP 区间二分、正则/关键字、逻辑/取反）解析器与离线命中模拟器。**保持纯 Java，零 Android 依赖。**
  - `ProxyRulesStore.java`：三层规则兜底与安全下载落盘：
    - 第一层：已验签激活的云端 V2 `.srs` 包组（内容寻址存放于 `files/rules/srs/<sha256>.srs`）；
    - 第二层：APK `assets/rules/` 随包内置 5 个 `.srs` 释放至 `files/rules/builtin/`；
    - 第三层：极端 I/O 异常时的纯内存 `ProxyRules.fallback()`（私网 CIDR + `.cn` 直连）。
  - `ProxyProfileManager.java`：多订阅并发刷新、本地 `.txt/.yaml/.yml/.json/.conf` 节点导入、节点持久化。
  - `ProxyNodeTester.java` & `SpeedTestEngine.java`：全协议 HTTP 204 / 物理握手并发测速与流量测速，支持快速取消中断。
  - `ProxyBypass.java` & `ProxyBypassDialog.java`：分应用绕过列表与持久化。
  - `ProxyDiagnostics.java` & `OutboundIpDetector.java`：双路出口 IP 对比、6 站点连通矩阵与物理网卡绑定 DNS 实测。
  - `ProxyActivity.java` & `ProxyQuickPanel.java`：代理主界面（节点与订阅 / 测速与仪表 / 分流与诊断）及首页快捷开关卡片。

#### （3）应用与规则更新通道（`update/`）
- **APK 更新**：`RepositoryUpdater.java` + `UpdateSheet.java`（入口在「全部 → 右上角 ⋯」），直接请求 GitHub Releases API（默认仓库 `571242/PocketKit`，用户可改），跳转发布页或直链下载 APK。
- **分流规则热更新**：`UpdateManager.java` + `ProxyRulesStore.java`：
  - **0.14.2 起已脱离旧免费 VPS**（原 `DEFAULT_HUB_URL = https://9876-agqvov42zisdyuvnzmi23lrrw4.instabox.tech/api/check-update` 未部署 V2 且在移动端常不可达），改为直连官方 `MetaCubeX/meta-rules-dat`（`sing` 分支）：
    1. 通过 `github.com/MetaCubeX/meta-rules-dat.git/info/refs?service=git-upload-pack`（备用 `api.github.com/repos/MetaCubeX/meta-rules-dat/git/ref/heads/sing`）探测最新 commit；若 commit 与当前激活规则一致则零下载短路。
    2. 依次经 `cdn.jsdelivr.net` → `fastly.jsdelivr.net` → `raw.githubusercontent.com` 拉取 5 个 `.srs`（GitHub 探测不可达时自动回退 `@sing` 分支镜像）。
    3. 每次网络请求均采用「物理网卡优先 + 一次当前/VPN 通道回退」，绕开 DNS 污染或异常 TUN。
    4. 校验 `SrsRuleSet.parse`、最小条目下限、`MAX_BYTES (12 MiB)` / `MAX_ENTRIES (300,000)` 上限以及 `PocketVpnService.candidateAccepted`，全部通过后原子提交。
  - 旧 Hub `syncNodesFromHubBestEffort` 仅在启动时静默尝试，失败绝不阻断或污染分流规则状态。

#### （4）其余业务模块速查
| 模块 / Activity | 职责 |
| --- | --- |
| `ManagerActivity` / `ManagerStore` / `ManagerAlgorithms` / `mtkit/` / `archive/` / `filetools/` / `remote/` | MT 风格双窗文件管理器、免解压浏览/写回（ZIP/7z/RAR/APK/TAR）、APK 透视、Myers 差异对比、Hex/代码编辑、SFTP/SMB2-3/FTP/WebDAV 远程连接 |
| `BrowserHomeActivity` / `PrivateBrowserActivity` / `browser/BrowserVault` | 多标签无痕浏览与加密冻结会话（独立 `:private_browser` 进程，纯粹退出清除/冻结） |
| `ScriptBrowserActivity` / `BrowserScriptsActivity` / `browser/BrowserScript*` / `BrowserTaskService` / `ScriptBootReceiver` | 类 Via 极简持久登录态「脚本浏览器（`N05`）」，独立 `:script_browser` 进程与 `app_webview_script` 目录，预置 6 款通用脚本，支持后台持续挂机与可选开机自启 |
| `LinkExtractActivity` / `LinkPage` / `LinkTransfer` | 全能提取（网页正文/公开音视频提取、分离音轨） |
| `MediaToolsActivity` / `media/` / `PatchEditorActivity` / `PinImageActivity` / `pinoverlay/` | 图片编辑、修字、贴屏参考图悬浮窗、GIF/拼接/水印等 |
| `ReaderActivity` / `reader/` | 本地轻量文档阅读器（Markdown / TXT / 代码 / EPUB / PDF / Office） |
| `MockLocationActivity` / `mocklocation/` / `RangefinderActivity` / `DeviceToolsActivity` / `device/` | 模拟定位与足迹、相机测距、局域网/端口网络诊断仪、传感器与设备测量 |
| `LocalToolsActivity` / `local/` / `timer/` | 文本/编码工作台、密钥与链接净化、单位换算、系统级闹钟计时器 |
| `LanShareActivity` / `lanshare/` | 局域网互传 HTTP 服务 |
| `AutomationToolsActivity` / `automation/` / `AdSkipToolsActivity` / `AiVoiceToolsActivity` / `voice/` / `voiceoverlay/` | 自动化连点器、声音录制/DSP 变声与系统 TTS |

---

## 3. 本机构建环境与关键禁忌

> 详细历史实测见 [build-environment.md](docs/build-environment.md)。

1. **固定工具链路径（不在系统 PATH 中）**：
   - `JAVA_HOME`: `D:\Dev\SDKs\jdk-17`
   - `ANDROID_HOME` / `ANDROID_SDK_ROOT`: `D:\Dev\SDKs\android-sdk`（含 `platforms/android-36`、`build-tools/36.0.0`、`build-tools/35.0.0`、`platform-tools`）
   - `GRADLE_USER_HOME`: `D:\Dev\SDKs\gradle-cache`（**注意：缓存位于 `D:\Dev\SDKs\gradle-cache`，不在 `%USERPROFILE%\.gradle`**）
   - Gradle CLI：`D:\Dev\SDKs\gradle-8.14.3\bin\gradle.bat`
2. **标准构建命令（PowerShell）**：
   ```powershell
   $env:JAVA_HOME = 'D:\Dev\SDKs\jdk-17'
   $env:ANDROID_HOME = 'D:\Dev\SDKs\android-sdk'
   $env:ANDROID_SDK_ROOT = 'D:\Dev\SDKs\android-sdk'
   $env:GRADLE_USER_HOME = 'D:\Dev\SDKs\gradle-cache'
   & 'D:\Dev\SDKs\gradle-8.14.3\bin\gradle.bat' --offline resolveToolDependencies assembleDebug
   ```
3. **已知依赖与构建禁忌**：
   - **禁止单独引入 `bcprov` JAR**：`com.tom-roush:pdfbox-android:2.0.27.0` 已传递带来 `bcprov-jdk15to18`，再加 `bcprov-jdk18on` 会直接触发 `checkDebugDuplicateClasses` 失败。
   - **禁止用回退默认 `HttpURLConnection` 替代 OkHttp 处理 WebDAV**：Android 原生 `HttpURLConnection` 拒绝 `PROPFIND`/`MKCOL`/`MOVE`。
   - **禁止破坏纯 Java 边界**：`ProxyConfig`、`ProxyRules`、`SrsRuleSet`、`ProxyProfileManager`、`ProxyRulesStore` 等若引入非必须的 Android UI/libbox 强耦合，会导致 `tools/proxy-selftest` 无法脱离设备运行。
   - **禁止将 `.scratch/`、`.keystore`、`.jks` 打进 APK 或提交仓库**。

---

## 4. 回归测试与发版门禁流水线

每次修改代码并重新打包后，按以下顺序执行校验（全部无真机依赖）：

### 4.1 专项功能回归
1. **代理引擎与规则全套自测**（每次改动 `proxy/` 或 `update/` 必跑）：
   ```powershell
   powershell -ExecutionPolicy Bypass -File tools\proxy-selftest\run.ps1
   ```
   覆盖：`ProxyConfigSelfTest`、`NodePersistenceSelfTest`、`subscription-selftest.py`、`ProxyRulesSelfTest`、`transport-selftest.py`、`RuntimeConfigExport` + `schema-check.py` + `sing-box.exe check`。
2. **应用绕过自测**：
   ```powershell
   powershell -ExecutionPolicy Bypass -File tools\proxy-bypass-selftest\run.ps1
   ```
3. **启动注册表自测**：
   ```powershell
   python tools\startup-selftest\run.py
   ```
4. **服务端规则同步自测**（若维护 `tools/update-server/`）：
   ```powershell
   python -m unittest tools\update-server\rules-selftest.py tools\update-server\selftest.py
   ```

### 4.2 APK 发布门禁（每次出包必跑）
```powershell
$apk = "dist\PocketKit-<ver>.apk"
$manifest = "app\build\intermediates\merged_manifest\debug\processDebugMainManifest\AndroidManifest.xml"
$classes = "app\build\intermediates\javac\debug\compileDebugJavaWithJavac\classes"
$cov = ".scratch\release-<ver>-coverage.json"

D:\Dev\SDKs\android-sdk\build-tools\36.0.0\aapt2.exe dump badging $apk | Select-Object -First 3
D:\Dev\SDKs\android-sdk\build-tools\36.0.0\apksigner.bat verify --print-certs $apk
python tools\release-coverage.py --classes $classes --catalog app\src\main\assets\selected-tools.json --out $cov
python tools\release-verify.py --apk $apk --manifest $manifest --catalog app\src\main\assets\selected-tools.json --coverage $cov --version-name <ver> --version-code <code>
python tools\verify-proxy-apk.py $apk
python tools\verify-manager-release.py --apk $apk --manifest $manifest --root .
```

---

## 5. 后续长期更新标准作业流程（AI SOP）

当用户要求更新功能、修 Bug 或升级内核/规则时，按此 SOP 执行：

1. **前置核查**：
   - 先读本档案与最近一次 `docs/release-*.md`，确认当前 `versionName` / `versionCode` 与受影响模块。
   - 若涉及工具增删，先检查 `app/src/main/assets/selected-tools.json` 与 `ToolCatalog.java` / `ToolRegistry.java`。
2. **实施修改**：
   - 严守最小干净改动；修改 `proxy/` 或 `update/` 时注意保持 `tools/proxy-selftest/` 的纯 Java 兼容与安全校验契约。
   - 若升级随包内置规则（`app/src/main/assets/rules/`），同步更新 `manifest.json` 与 `app/src/main/assets/additional-notices.txt` 中的 commit、字节数、条目数与 SHA-256。
   - 若升级 `libbox` AAR，同步更新 `app/libs/`、`app/build.gradle`、`additional-notices.txt`、检查 16 KiB ELF 对齐，并用 `tools/verify-proxy-apk.py` 验通。
3. **递增版本号与构建**：
   - 递增 `app/build.gradle` 中的 `versionCode`（+1）与 `versionName`。
   - 跑 `--offline resolveToolDependencies assembleDebug`。
4. **验证与归档**：
   - 拷贝 `app\build\outputs\apk\debug\app-debug.apk` 到 `dist\PocketKit-<ver>.apk`，生成 `dist\PocketKit-<ver>.apk.sha256` 并追加 `dist\SHA256SUMS.txt`。
   - 跑通 §4 全部对应回归与发布门禁。
   - 新建 `docs/release-<ver>.md`，更新 `README.md` 顶部最新版本条目，并刷新本档案 §1「当前基线版本」与 §6「版本演进记录」。

---

## 6. 近期版本演进记录摘要

| 版本 | versionCode | 核心变更摘要 |
| --- | --- | --- |
| **0.14.6** | 46 | 代理规则断网修复（`direct-dns` 改为 UDP `223.5.5.5`、`protocol: quic -> reject` 下移至直连规则后并在 `unifiedSelector` 下显式保留 `Global` 拦 QUIC、补微信/腾讯核心后缀到 `FAKEIP_BYPASS_SUFFIXES`）；新增复用 `TicketTapService` 的「分享秒回（防跳出）」（`JumpReturnController`、`JumpReturnTileService`、默认禁用的 `ShareBounceActivity`、`AdSkipToolsActivity` 设置卡片与 `ticket_strings.xml` 说明更新）；修正 `tools/startup-selftest/` 及 `tools/release-coverage.py` 旧机硬编码路径与编码问题。 |
| **0.14.5 本机增量（2026-12-19，未单独发版）** | 45 | 代理「分流与诊断」页新增两张卡片：①「本地 DNS 过滤与防追踪」（`ProxyRules.DnsFilterOptions`、`ProxyRulesStore`、`ProxyConfig`、`ProxyActivity`）：可选开启，默认关闭；仅在 VPN 开启时由内核 0ms 拒绝广告/追踪域，支持内置基线域名列表 + 按需拉取的可选增强包 `geosite-category-ads-all.srs`、自定义放行白名单与增强包清除，代理关闭时零后台占用，不后台静默更新。②「流量异常告警」（`TrafficAlertMonitor`、`PocketVpnService`、`ProxyActivity`）：零新增线程/订阅，复用既有每秒 1 次状态回调，支持持续上下行速率阈值（MB/s）、单次连接累计流量阈值（MB）、持续秒数与 15 分钟冷却，告警通知 + 最近 10 条记录。配套调整 `PocketVpnService`、`ProxyConfig`、`ProxyRules`、`ProxyRulesStore` 及 `tools/proxy-selftest` 导出/schema 校验脚本。版本号保持 0.14.5 / 45 未递增，未生成 `dist/` 发布归档。 |
| **0.14.5** | 45 | 代理模块 P0 + P1 性能优化：修复信号波动 `resetNetwork()` 断流循环，启用 `fakeip` + `cache.db` + `223.5.5.5` 直连 DoH + 0ms QUIC 拦截与精简 TUN 路由；新增 `selector("proxy")` + `urltest("auto")` 统一配置与本机 Clash API 毫秒级热切换、128 MiB OOM 软限流、`.srs` 进程内指纹缓存及系统下拉 `ProxyTileService` 快捷磁贴。 |
| **0.14.4** | 44 | 新增独立持久化「脚本浏览器（`N05`，`:script_browser` 进程）」，与「无痕浏览（`N02`）」彻底解耦；内置 6 款通用脚本（含深度优化版通用视频助手、防切后台暂停保活、解除复制限制、自动跳过/续播点击、页面监控、每日签到），支持共享持久登录态后台挂机、打开自动恢复与可选开机自启，并更新 AI 脚本规范文档。 |
| **0.14.3** | 43 | 内置浏览器新增用户脚本引擎（支持 `==UserScript==` 头解析、`PK.*` 桥接与日志）、后台网页任务前台服务（`BrowserTaskService`，保活轮询/定时刷新模式，共享 `:private_browser` 会话 Cookie），并优化地址栏快捷操作、页内查找、长按链接菜单、桌面版切换与起始页收藏。 |
| **0.14.2** | 42 | 修复分流规则库无法更新问题（脱离未部署 V2 的旧 VPS，改直连 `MetaCubeX/meta-rules-dat@sing` 与 jsDelivr/GitHub 多镜像+双网络通道回退）；彻底移除 `上游观察`（FlClash/Mihomo/sing-box）展示行；建立本长期更新档案。 |
| **0.14.1** | 41 | 将分流规则从大 JSON 替换为 Mihomo 同源 sing-box `.srs` 二进制规则集（随包核心 5 包 / 141,422 条）；修复 DNS 防泄漏、并发测速中断、订阅兼容并新增本地节点文件导入。 |
| **0.14.0** | 40 | 文件管理器重做为 MT 风格双窗（免解压/APK 透视/Myers 对比/Hex 与代码编辑）；新增全协议 HTTP 204 并发测速、实时仪表盘、双路出口诊断、网络诊断仪及两组开发者工具。 |
| **0.13.7** | 37 | 新增「全能提取」（网页正文与公开影音解析）；代理绕过与订阅兼容性修复；APK 正式改由 GitHub Releases 分发。 |
| **0.13.0~0.13.3** | 30~33 | 新增修改定位/模拟足迹、相机测距、图片修字（局部采样盖印）。 |
| **0.12.0~0.12.1** | 28~29 | 新增多标签无痕浏览与加密冻结会话。 |
| **0.11.0** | 27 | 新增轻量文档阅读器、贴屏参考图、局域网互传、去重/批量改名、压缩解压及 SFTP 主机指纹校验。 |
| **0.9.4~0.10.1** | 22~25 | 引入分流规则云端同步架构、远程文件连接（SFTP/SMB/FTP/WebDAV）、应用更新入口迁移至 GitHub Releases。 |
