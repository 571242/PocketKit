# PocketKit 0.14.6 更新执行计划

> 供新对话直接读取并按顺序执行。所有路径、行号与环境状态均已在 2026-12-24 本机实核并完成审校修正。
> **严禁**将 `D:\AI\Tools\VPS-Ops\VPS-基础档案.md` 或任何订阅 URL / 节点密码 / Token / `.keystore` / `.apk` / `libbox-1.14.3.aar` 提交进 Git 仓库。

## 0. 当前环境与仓库基线

- **工程路径**：`D:\Dev\Projects\PocketKit`（`origin`: `https://github.com/571242/PocketKit.git`，默认推送分支 `master`；远端另存在 `main` 分支）
- **Git 状态**：
  - HEAD 停在 `f4f684b`（`v0.14.1`）；远端最新 Release 与 tag 均为 `v0.14.1`（`0.14.2 ~ 0.14.5` 未推送 tag/Release）。
  - 因全局 `core.autocrlf=true`，`git status` 显示 464 条（其中 439 条为纯 CRLF/LF 行尾噪声）。**实际内容改动为 25 个修改文件 + 21 个未跟踪文件（含本计划文件 `docs/plan-0.14.6.md`）**。
  - `app/libs/libbox-1.14.3.aar`（112.7 MB）、`dist/*.apk`、`local.properties`、`.scratch/` 均已被 `.gitignore` 忽略；`.scratch/` 当前为空。
- **本机工具链（已核实存在）**：
  - `JAVA_HOME`: `D:\Dev\SDKs\jdk-17`
  - `ANDROID_HOME` / `ANDROID_SDK_ROOT`: `D:\Dev\SDKs\android-sdk`（含 `platforms/android-36`、`build-tools/36.0.0`（含 `aapt2.exe` / `apksigner.bat`）、`build-tools/35.0.0`、`platform-tools`）
  - `GRADLE_USER_HOME`: `D:\Dev\SDKs\gradle-cache`（已配置 `gradle.properties` 走本机代理 `127.0.0.1:7897`）
  - Gradle CLI: `D:\Dev\SDKs\gradle-8.14.3\bin\gradle.bat`
  - `local.properties`: 已写入 `sdk.dir=D\:\\Dev\\SDKs\\android-sdk`（gitignored）
  - 本机无 `sing-box.exe` / `schema.json`（离线校验会自动跳过原生 check），也无 `android` CLI / 模拟器 / 在线 adb 设备。
- **固定签名证书**：`%USERPROFILE%\.android\debug.keystore`（证书 SHA-256 实核一致：`016b9bee48e3a935c672f352d3a8fc72c8509424ccf065121f303bb0910d8561`），每次出包必须校验一致。
- **统一环境变量与编译命令（PowerShell，跑自测和编译前必须在同一会话注入）**：
  ```powershell
  $env:JAVA_HOME = 'D:\Dev\SDKs\jdk-17'
  $env:ANDROID_HOME = 'D:\Dev\SDKs\android-sdk'
  $env:ANDROID_SDK_ROOT = 'D:\Dev\SDKs\android-sdk'
  $env:GRADLE_USER_HOME = 'D:\Dev\SDKs\gradle-cache'
  & 'D:\Dev\SDKs\gradle-8.14.3\bin\gradle.bat' --console=plain :app:assembleDebug
  ```
- **GitHub CLI 与代理**：
  - `gh` 已登录账号 `571242`（scopes 含 `gist`、`read:org`、`repo`、`workflow`）。
  - 本机 `127.0.0.1:7897` 代理已通，但 `git` 未配置代理；执行 `git ls-remote` / `git fetch` / `git push` 时**必须**先设置：
    ```powershell
    $env:HTTP_PROXY = 'http://127.0.0.1:7897'
    $env:HTTPS_PROXY = 'http://127.0.0.1:7897'
    ```

---

## 阶段 1：整理基线提交、文档路径与硬编码脚本

1. **精准暂存并提交基线 commit（严禁 `git add -A`）**：
   - 先用 `git -c core.safecrlf=false diff --ignore-cr-at-eol --name-only` 确认 25 个真实修改文件，再核对 21 个未跟踪文件清单（不含 `.apk` / `.keystore` / `libbox` / 敏感文件；注：`POCKETKIT_UPDATE_ARCHIVE.md` 和 `docs/release-0.14.2.md` 仅含已废弃的 `instabox` 旧更新域名，无凭据/Token）。
   - 可选顺手移除 `dist/SHA256SUMS.txt` diff 中多余的空行。
   - 确认仓库 `git config user.name` / `user.email`（本机全局为 `357124` / `3571242@gmail.com`；按用户确认保留或仅在当前仓库单独覆盖）。
   - 将当前 `0.14.2 ~ 0.14.5 + 2026-12-19` 改动单独提交为基线 commit（如 `PocketKit 0.14.5 baseline (incl. 2026-12-19 DNS filter & traffic alert)`），避免卷入 439 个纯 CRLF 行尾噪声。
2. **更新文档旧机路径**：
   - 更新 `POCKETKIT_UPDATE_ARCHIVE.md` §3 和 §4.2 中的旧机路径（`F:\mlbuild\...`、`F:\.caches\gradle`）为本机路径（`D:\Dev\SDKs\...`）。
3. **修复 3 个硬编码 `F:/mlbuild` 的校验脚本（否则阶段 4 必崩）**：
   - `tools/startup-selftest/run.py`（L3）
   - `tools/startup-selftest/insets_order.py`（L5）
   - `tools/release-coverage.py`（L34–35）
   - 改动：改为优先读取 `os.environ.get('JAVA_HOME')` / `os.environ.get('ANDROID_HOME')`，未设置时再回退本机默认值 `D:\Dev\SDKs\jdk-17` / `D:\Dev\SDKs\android-sdk`（`release-coverage.py` 同步保留 `android-36/android.jar` 路径拼接）。

---

## 阶段 2：修复代理规则偶发断网（最小精准改动）

背景：用户在规则模式下偶发微信（及其他软件）连不上网，关闭 VPN 立刻恢复。

1. **`direct-dns` 单点 DoH 改为稳定 `udp` `223.5.5.5`（保留 `proxy-dns` 为 DoH）**
   - 文件：`app/src/main/java/cn/xianhua/pocketkit/proxy/ProxyConfig.java`（L438–440、L741–748）
   - 改动：拆分或给 `dnsServer()` 增加 `type` 参数（同步修正方法注释），仅将 `direct-dns`（L440，同时作为 `default_domain_resolver`）改为 `type: "udp"`, `server: "223.5.5.5"`（与 `buildUrlTestConfig` L649 一致）；`proxy-dns`（L438）继续保持经 `proxy` 的 `type: "https"`, `server: "1.1.1.1"` 不变。
   - 同步更新 `app/src/main/java/cn/xianhua/pocketkit/proxy/ProxyRules.java` 文案：
     - L612：`direct-dns · 223.5.5.5（UDP，直连）`（不再写 `DoH HTTPS`）。
     - L709：核对 legacy 分支描述文案（原句已无 `resolve` 字样，仅确认准确即可）。
     - L748（`simulateBinary`）：`本地拦截 QUIC` 改为 `直连规则后拦截剩余 QUIC`（与实际规则顺序一致）。
2. **下移 `protocol: quic -> reject` 到直连规则之后（且保留 `Global` 模式拦 QUIC）**
   - 文件：`app/src/main/java/cn/xianhua/pocketkit/proxy/ProxyConfig.java`（L472–518）
   - **关键修正**：实际运行走 `unifiedSelector`，`clash_mode: Global -> route proxy`（L479）排在 `binaryRules` 之前；若只把 `quic -> reject` 挪到 `geosite-cn` 后面，`Global` 流量会被提前截胡，导致「Global 模式下保留拦 QUIC」静默失效。
   - 改动：
     - 移除 L472 顶部的无条件 `protocol: quic -> reject`。
     - 保留 `clash_mode: Direct -> direct`（L474）和 `ip_is_private -> direct`（L476）在前。
     - 若 `unifiedSelector`：在 `clash_mode: Global -> route proxy`（L479）**之前**增加一条逻辑 AND 规则：`type: "logical"`, `mode: "and"`, `rules: [{clash_mode: "Global"}, {protocol: "quic"}]`, `action: "reject"`；随后保留 `clash_mode: Global -> route proxy`。
     - 非 `unifiedSelector` 的 `globalOnly` 分支：直接在 `ip_is_private` 之后放 `protocol: quic -> reject`。
     - `binaryRules` 分支：在 `geosite-private`/`geoip-private`、`geosite-cn` 直连规则**之后**（`geosite-geolocation-!cn` / `geoip-cn` / `final: proxy` 之前）插入 `protocol: quic -> reject`。
     - `legacyRules` 分支：在 `directDomain` + `routeSuffixRules`（域名直连/代理规则）之后插入 `protocol: quic -> reject`。
     - 仅 `.cn` 兜底分支（非 `globalOnly`）：在 `domain_suffix: [".cn"] -> direct` 之后插入 `protocol: quic -> reject`。
     - `Direct` 模式下不拦 QUIC。
3. **补微信/腾讯核心域到 `FAKEIP_BYPASS_SUFFIXES`**
   - 文件：`app/src/main/java/cn/xianhua/pocketkit/proxy/ProxyConfig.java`（L37–40）
   - 改动：补充 `"weixin.qq.com"`, `"wechat.com"`, `"qpic.cn"`, `"servicewechat.com"`，避免弱网备用子域漏出 `geosite-cn` 时误拿 Fake-IP 并经私有 MMTLS 掉入 `final: proxy`。
   - 已知权衡：`dnsRules` L555 排在 `filterEnabled` 与 `clash_mode: Global` 之前，因此 `Global` 模式下这 4 个后缀也会先直连解析真实国内 IP 再经海外节点连回国内，属可接受的小幅延迟代价。
4. **同步断言与自测**：
   - `tools/proxy-selftest/src/cn/xianhua/pocketkit/proxy/ProxyConfigSelfTest.java`：
     - `runtimeConfigModes`（L326）：`direct-dns` 类型断言改为 `"udp"`。
     - `runtimeConfigBinarySrs`（L378–394）：按新顺序更新 `srs route[2..7]` 断言。
     - `runtimeConfigUnifiedHotSwitch`（L417）：补充验证 `unified` 下 `Direct` 不拦 QUIC、`Rule` 在 `geosite-cn` 后拦 QUIC、`Global` 规则保留拦 QUIC。
   - `tools/proxy-selftest/src/cn/xianhua/pocketkit/proxy/ProxyRulesSelfTest.java`：
     - `parsesBundledSrsAssetsAndSimulates`（L100）：DNS 标签断言改为 `UDP，直连`。
     - `ruleModeOrderingLegacy`（L418、L427 及相邻下标）：更新 `quicReject` / `privateIp` / `proxyDomains` 顺序断言。
     - `globalAndDirectIgnoreRules`（L473）：按新规则顺序更新 `minimalRules` 索引断言。
   - 注入 §0 环境变量后跑通 `tools\proxy-selftest\run.ps1`（`schema-check.py` / `sing-box.exe` 缺失时自动跳过）。

---

## 阶段 3：新增「分享秒回」（零新权限、零新前台服务、待机几乎零占用）

目标：针对「必须点分享跳转 QQ/微博再返回才算分享成功」的弱校验 App，复用现有单实例无障碍服务 `TicketTapService` 实现低摩擦自动秒回，不做 15 秒广告计时功能。

### 新增/修改清单
1. **`app/src/main/java/cn/xianhua/pocketkit/automation/JumpReturnController.java`（新建）**
   - 挂载在 `TicketTapService` 内（与 `AdSkipController` 并列）。**未武装时仅在 `TYPE_WINDOW_STATE_CHANGED` 更新 `volatile String lastRealPkg`（其他事件直接 return），零节点遍历、零新线程、零内存分配**。可复用 `AdSkipRules.isTransientPackage` / `AdSkipRules.isLauncherPackage`。
   - **武装模式**：
     - `single`（默认）：点一次磁贴生效 60 秒，成功回弹一次后自动熄灭复位。
     - `burst`（限时连发）：3 分钟内每次外部跳出均自动秒回，到期自动关闭。
   - **源 App 锚定（区分触发入口）**：
     - 从下拉磁贴武装：直接取当前 `lastRealPkg`（排除拾用自身与忽略包）作为 `sourcePkg`；若为空则等武装后首个非忽略包名再锚定。
     - 从 App 内按钮武装：置空 `sourcePkg` 并进入 `awaitingSource = true`，等用户切到目标 App 遇到首个非忽略包名再锚定，避免把人误拽回上一款无关 App。
   - **拆分「常规忽略清单」与「ROM 确认弹窗包」（避免冲突）**：
     - 常规跳出判定忽略：动态查 `CATEGORY_HOME` 默认桌面包、输入法、`com.android.systemui`、`android`、`*intentresolver*` / `*resolver*`、权限控制器、电话/通话、设置、拾用自身包名。用户主动切回桌面时取消本次等待，不硬拽回原 App。
     - **可选 `autoCancelRomDialog`（默认关闭）**：仅在武装状态且窗口属于系统确认弹窗候选包（如 `android`、`com.android.systemui`、`*intentresolver*`、`com.miui.securitycenter` 等）时**独立走弹窗检测（不被常规忽略清单提前 return）**，仅当节点文本同时包含「打开/跳转」提示与「取消/拒绝」按钮时点击取消并按策略复位。
   - **回弹策略**（用户可选）：
     - `back_then_launch`（默认，保原页面）：离场延迟后先发 `GLOBAL_ACTION_BACK`，再等 `800ms`（避免动画未完误补拉回），仅当明确观测到前台包仍为外部目标包（非 `sourcePkg`、非桌面、非过渡窗口）且 `getLaunchIntentForPackage(sourcePkg) != null` 时才补 `startActivity`（`FLAG_ACTIVITY_NEW_TASK`）兜底。
     - `home_then_launch`（防闪屏/凑离场时长）：检测到跳出立刻 `GLOBAL_ACTION_HOME` 压桌面，等离场延迟后若 `launchIntent != null` 则拉回 `sourcePkg`（为空则放弃并记录日志）。
     - 注：部分国产 ROM 对无障碍服务后台启动 Activity（BAL）仍有限制，需真机实测验收。
   - **离场延迟预设**：`极速 300ms` / `稳妥 1000ms`（默认） / `保守 2500ms`。
   - **反馈与日志**：回弹完成轻震约 25ms（兼容 API 26 `Vibrator` 与 API 31+ `VibratorManager`）+ 简短 Toast（「已秒回」）；保存最近 5 条记录（时间、源包 → 目标包、动作、耗时）。
   - **状态刷新**：武装/复位时调用 `JumpReturnTileService.requestRefresh(context)`。
2. **`app/src/main/java/cn/xianhua/pocketkit/automation/JumpReturnTileService.java`（新建）**
   - 仿照 `proxy/ProxyTileService.java` 实现系统下拉快捷磁贴「分享秒回」，复用 `@drawable/ic_stat_pocketkit`。
   - 点击逻辑：无障碍服务未开启时 Toast 提示并跳转开启页面；已开启则切换武装/取消武装（磁贴入口传递 `fromTile=true` 以锚定 `lastRealPkg`）。
3. **`app/src/main/java/cn/xianhua/pocketkit/ShareBounceActivity.java`（新建，默认 disabled）**
   - 极简透明无标题 Activity，按所选延迟（默认 500–800ms）`finish()` 返回源 App 并轻震提示，不读取、不保存任何分享内容。
   - 仅当用户在设置卡片打开「系统分享替身入口」时，通过 `PackageManager.setComponentEnabledSetting` 动态启用。
4. **`app/src/main/java/cn/xianhua/pocketkit/device/TicketTapService.java`（最小改动）**
   - `onServiceConnected()` 初始化 `jumpReturn = new JumpReturnController(this)`。
   - `onAccessibilityEvent()` 转发给 `jumpReturn`（当 `AutomationRuntime.isActive()` 时跳过/暂停）。
   - `onDestroy()` / `onInterrupt()` 清理回调与状态。
5. **`app/src/main/java/cn/xianhua/pocketkit/AdSkipToolsActivity.java`（最小改动）**
   - 增加紧凑卡片「分享秒回（防跳出）」，复用现有 750ms `refresh()` 轮询刷新：显示无障碍状态、立即武装/取消按钮（`fromTile=false`）、模式（单次 / 限时连发 3 分钟）、回弹策略（返回键优先 / 压桌面拉回）、延迟预设（`0.3s` / `1.0s` / `2.5s`）、ROM「允许打开」弹窗自动点取消开关、系统分享替身入口开关、最近 5 条记录。
6. **`app/src/main/res/values/ticket_strings.xml`（最小改动）**
   - 更新 `ticket_accessibility_label` 与 `ticket_accessibility_description`，如实说明新增「分享秒回」能力（默认未武装、仅按需回弹、不采集不上传内容）。
7. **`app/src/main/AndroidManifest.xml`（最小改动）**
   - 注册 `JumpReturnTileService`（`android:icon="@drawable/ic_stat_pocketkit"`、`android:label="分享秒回"`、`BIND_QUICK_SETTINGS_TILE`、`android:exported="true"`）。
   - 注册 `ShareBounceActivity`：声明 `ACTION_SEND` (`*/*`)、`android:label="拾用·分享秒回"`、**`android:exported="true"`**（`targetSdk 36` 强制要求）、`android:enabled="false"`、`android:theme="@android:style/Theme.Translucent.NoTitleBar"`、`android:excludeFromRecents="true"`、`android:noHistory="true"`、`android:taskAffinity=""`。

---

## 阶段 4：升版 `0.14.6`、校验、归档与发版

1. 修改 `app/build.gradle`：`versionCode 46`、`versionName '0.14.6'`。
2. 在同一 PowerShell 会话注入 §0 环境变量（确保 `.scratch/` 为空时 `proxy-selftest` 能定位 `org.json.jar`），跑通对应自测与回归：
   - `powershell -ExecutionPolicy Bypass -File tools\proxy-selftest\run.ps1`
   - `powershell -ExecutionPolicy Bypass -File tools\proxy-bypass-selftest\run.ps1`
   - `python tools\startup-selftest\run.py`
3. 编译 APK 并校验：
   - `& 'D:\Dev\SDKs\gradle-8.14.3\bin\gradle.bat' --console=plain :app:assembleDebug`（依赖已全缓存且无网需求时可加 `--offline`）
   - 确认 `D:\Dev\SDKs\android-sdk\build-tools\36.0.0\apksigner.bat verify --print-certs` SHA-256 为 `016b9bee48e3a935c672f352d3a8fc72c8509424ccf065121f303bb0910d8561`。
   - 跑 `tools\verify-proxy-apk.py`、`tools\verify-manager-release.py`、`tools\release-coverage.py` + `tools\release-verify.py`（以及可选 `tools\startup-selftest\insets_order.py`）。
4. 归档产物：
   - 拷贝至 `dist\PocketKit-0.14.6.apk`（gitignored），生成 `dist\PocketKit-0.14.6.apk.sha256` 并追加 `dist\SHA256SUMS.txt`。
   - 新建 `docs/release-0.14.6.md`，更新 `README.md` 顶部最新版本条目及 `POCKETKIT_UPDATE_ARCHIVE.md` §1 / §6。
5. 提交并按用户确认推送 GitHub（推送前设置 `HTTP_PROXY` / `HTTPS_PROXY=http://127.0.0.1:7897`；确认跳过 `v0.14.2 ~ v0.14.5` 单独 tag/Release）：
   - 精准暂存本轮变更文件后 `git commit` + `git push origin master`
   - `git tag v0.14.6` + `git push origin v0.14.6`
   - `gh release create v0.14.6 dist\PocketKit-0.14.6.apk dist\PocketKit-0.14.6.apk.sha256 --title "PocketKit 0.14.6" --notes-file docs/release-0.14.6.md`

### 真机验收清单（出包后手动或连接 adb 复核）
- 规则模式微信弱网切换不掉线；`Global` 模式仍拦 QUIC、`Direct` 模式放行 QUIC。
- 「分享秒回」下拉磁贴开关同步、从 App 内武装不误弹旧 App、单次/连发自动复位。
- 目标机型 ROM 下无障碍后台拉回（BAL）与「允许打开」弹窗包名是否命中 `autoCancelRomDialog`。
- 如需 AI 协助实机 UI 操作/截图验收，连接真机 adb（并安装 `android` CLI）后可配合 `android-cli-plugin` 完成。
