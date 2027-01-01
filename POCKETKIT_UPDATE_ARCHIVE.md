# PocketKit（拾用）维护基准档案

> 仅保留当前迭代与发版必需的事实、边界和命令。历史变更查 `docs/release-*.md` 或 `git log`。

## 1. 基线与身份

| 项目 | 当前值 |
| --- | --- |
| 应用 / 包名 | 拾用 / 正式版 `cn.xianhua.pocketkit`（Debug 构建隔离为 `cn.xianhua.pocketkit.debug`，可与正式版并存安装） |
| 仓库 / 推送分支 | `https://github.com/571242/PocketKit` / `master`（远端另存 `main`，勿混推） |
| 当前版本 | 见 `app/build.gradle`（当前 `0.32.1` / `versionCode = 68`，`minSdk 26`、`targetSdk 36`、`compileSdk 36`、Java 17；发版由 `.github/workflows/release.yml` 自动递增） |
| 技术栈 / 工具数 | 原生 Java View（无 Kotlin / Compose），119 项工具（`app/src/main/assets/selected-tools.json`） |
| ABI | `arm64-v8a`、`armeabi-v7a`（模拟器测试加 `-PtestX86`） |
| 固定发布签名 | CI 持久发布证书 `O=571242, CN=PocketKit`（`secrets.POCKETKIT_KEYSTORE_B64`，SHA-256：`36c01869c597c6a4a8db26612e75a2939d29ac2b2beca788b4c0f37fcb6347a4`，由 Gradle 原生 `signingConfigs.release` **同时启用 V1 + V2 + V3 签名**，非 debuggable）。自 `v0.15.0` 起沿用该证书以支持原地覆盖升级；`<= v0.14.6`（旧本机 `debug.keystore`，SHA-256 `016b9bee...`）或历史未隔离 Debug 包需先备份数据后卸载重装一次。 |

## 2. 本机构建、代理与 Git 注意

统一环境变量（跑自测、编译、门禁前在同一 PowerShell 会话注入）：

```powershell
$env:JAVA_HOME = 'D:\Dev\SDKs\jdk-17'
$env:ANDROID_HOME = 'D:\Dev\SDKs\android-sdk'
$env:ANDROID_SDK_ROOT = 'D:\Dev\SDKs\android-sdk'
$env:GRADLE_USER_HOME = 'D:\Dev\SDKs\gradle-cache'  # 内置 gradle.properties 已走 127.0.0.1:7897
```

- **构建命令**：`& 'D:\Dev\SDKs\gradle-8.14.3\bin\gradle.bat' --console=plain :app:resolveToolDependencies :app:assembleDebug`（依赖未变可加 `--offline`）
- **Git 行尾噪声**：全局 `core.autocrlf=true` 会把大量未改动文件显示为 `M`。**严禁 `git add -A`**，只按 `git -c core.safecrlf=false diff --ignore-cr-at-eol --name-only` 与显式新增文件列表暂存。
- **Git 推送与代理**：`git` 未配代理，拉/推前需设 `$env:HTTP_PROXY = $env:HTTPS_PROXY = 'http://127.0.0.1:7897'`。若默认 `helper-selector` 取消弹窗，改用当前 `gh` shim 绝对路径凭据推送：
  ```powershell
  $gh = (Get-Command gh).Source.Replace('\', '/')
  git -c credential.helper= -c "credential.helper=!`"$gh`" auth git-credential" push origin master
  ```
- **严禁提交**：`app/libs/libbox-1.14.3.aar`（112 MB）、`dist/*.apk`、`.keystore` / `.jks`、`.scratch/`、`local.properties`、订阅 URL / 节点密码 / Token、`D:\AI\Tools\VPS-Ops\VPS-基础档案.md`。
- **本机缺失项**：无 `sing-box.exe` / `schema.json`（自测自动跳过原生 check），无 `android` CLI / 模拟器 / 在线 `adb` 设备。

## 3. 核心架构与硬禁忌

- **代理与分流（`proxy/`）**：内核为 **`sing-box / libbox 1.14.3`**（非 Mihomo/FlClash），搭配 `MetaCubeX/meta-rules-dat@sing` 5 个核心 `.srs`（`assets/rules/`）。统一 `selector("proxy")` + `urltest("auto")` 经本机回环 Clash API 热切换。当前策略：`direct-dns` 为 `udp 223.5.5.5`、`proxy-dns` 为 `https://1.1.1.1`（经 `proxy`）、`fakeip` + `cache.db`；`protocol: quic -> reject` 排在直连规则之后（`unifiedSelector` 在 `clash_mode: Global -> proxy` 前显式保留拦 QUIC，`Direct` 放行）；微信 4 个核心后缀在 `FAKEIP_BYPASS_SUFFIXES`（已知权衡：`Global` 模式下也会先直连解析真实 IP）。支持可选 DNS 过滤与 `TrafficAlertMonitor`。
- **更新通道（`update/`）**：APK 更新走 GitHub Releases（`RepositoryUpdater`）；规则热更新直连 `MetaCubeX/meta-rules-dat@sing`（jsDelivr → Fastly → GitHub Raw，物理网卡优先 + VPN 回退，过 `SrsRuleSet.parse` + `PocketVpnService.candidateAccepted` 后原子提交）。
- **无障碍与自动化（`automation/`、`device/`）**：单实例 `TicketTapService` 同时挂载 `AdSkipController` 与 `AutomationRuntime`（运行时开屏跳过让路）。
- **透明抠章与盖章（`stamp/`、`StampStudioActivity`、`I03`）**：纯 Java `StampCutout`（红章分离/黑字自适应阴影去背/指定色/边缘泛洪去背/浅字反抠 + 去噪/自动裁边/着色）与 `StampPdfMath`（0°/90°/180°/270° 旋转页及 CropBox 偏移变换），配合 `SignaturePadView`、`StampLibrary`（`files/stamps/`）、`StampComposeView`（支持多图章、缩放旋转、正片叠底）导出无损透明 PNG 与矢量文字不糊的新 PDF。
- **其余关键入口**：`MainActivity` / `ToolCatalog` / `ToolRegistry` / `BaseToolActivity` / `ToolUi`（壳层）；`:private_browser`（无痕冻结）；`:script_browser`（持久化脚本浏览器 `N05`）；`ManagerActivity`（双窗文件与远程连接）。
- **硬禁忌**：
  1. **禁止单独引入 `bcprov` JAR**：`pdfbox-android` 已传递带入 `bcprov-jdk15to18`，再加 `bcprov-jdk18on` 会触发重复类失败。
  2. **禁止用 `HttpURLConnection` 替代 OkHttp 处理 WebDAV**（原生不支持 `PROPFIND`/`MKCOL`/`MOVE`）。
  3. **禁止破坏 `proxy/` 纯 Java 边界**：`ProxyConfig`、`ProxyRules`、`SrsRuleSet`、`ProxyProfileManager`、`ProxyRulesStore` 禁引 Android UI / `libbox`。
  4. **`targetSdk 36` 带 `<intent-filter>` 组件必须显式声明 `android:exported`**。

## 4. 自测与发布门禁

以下脚本均已支持读取 `JAVA_HOME` / `ANDROID_HOME`（注入 §2 环境变量后运行）：

```powershell
# 离线回归（proxy-selftest 依赖 .scratch\proxy-repair\org.json.jar，本机已校验 SHA-1 缓存）
powershell -ExecutionPolicy Bypass -File tools\proxy-selftest\run.ps1
powershell -ExecutionPolicy Bypass -File tools\proxy-bypass-selftest\run.ps1
python tools\startup-selftest\run.py
python tools\startup-selftest\insets_order.py

# APK 门禁（出包必跑）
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

## 5. 标准发版流程（`.github/workflows/release.yml`）

1. 查本档案与最新 `docs/release-*.md`；改工具清单需同步 `selected-tools.json`，改内置 `.srs` 需同步 `assets/rules/manifest.json` 与 `additional-notices.txt`，改 `libbox` 需校验 16 KiB ELF 对齐。
2. 变更经 PR 通过 `.github/workflows/ci.yml`（构建并验证 `cn.xianhua.pocketkit.debug` 与全部单测/自测/APK 门禁）后合入 `master`。
3. `.github/workflows/release.yml` 自动判定发版（`feat` PR、`release-now` 标签、满 5 次提交、周日定时或手动 `workflow_dispatch`），自动递增 `app/build.gradle` 的 `versionCode` 与 `versionName`。
4. 工作流将持久 CI 证书（`secrets.POCKETKIT_KEYSTORE_B64`）解码至临时目录并注入 `POCKETKIT_STORE_FILE` / `POCKETKIT_STORE_PASS` / `POCKETKIT_KEY_ALIAS` / `POCKETKIT_KEY_PASS`，直接执行 `:app:resolveToolDependencies :app:assembleRelease`，由 Gradle 原生 `signingConfigs.release` 一步产出非 debuggable 正式包（`applicationId = cn.xianhua.pocketkit`，`minifyEnabled = false`，同时启用 **V1 + V2 + V3** 签名，不再进行 `zip -d` 或手工重签）。
5. 工作流执行 fail-closed 门禁：`zipalign -c -P 16 4` 校验 16 KiB 对齐，`apksigner verify --verbose --print-certs`（含 `--min-sdk-version 23` 与 `--min-sdk-version 26`）强制校验 V1/V2/V3 全 `true` 且证书 SHA-256 精确匹配 `36c01869c597c6a4a8db26612e75a2939d29ac2b2beca788b4c0f37fcb6347a4`，`aapt2 dump badging` 与 `xmltree` 校验包名为 `cn.xianhua.pocketkit` 且非 `debuggable`，并跑通 `release-coverage.py`、`release-verify.py --require-non-debuggable --apksigner ... --expected-cert-sha256 ...`、`verify-proxy-apk.py`、`verify-manager-release.py`。
6. 全部门禁通过后，工作流自动提交版本号递增 commit（`[skip release]`）、打 `v<ver>` tag 并发布 GitHub Release（附 `dist/PocketKit-<ver>.apk`、`.sha256` 及含证书指纹、V1/V2/V3 验证结果与 `<= v0.14.6` 一次性重装迁移说明的 Release Notes）。**严禁轮换 CI 持久发布证书**，否则会破坏 `v0.15.0+` 设备的原地升级。

## 6. 当前待真机复核项（0.14.6）

- 规则模式微信弱网切换不掉线；`Global` 仍拦 QUIC、`Direct` 放行 QUIC。
- `I03`「透明抠章与盖章」：实拍红章/阴影白纸黑字签名/纯色去背抠图效果、橡皮与恢复笔刷手感、多页与旋转页 PDF 正片叠底导出效果。
