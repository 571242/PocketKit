# 拾用 0.14.4：独立「脚本浏览器（N05）」、内置 6 款通用脚本与无痕浏览纯净化

这一版将浏览器脚本与后台持续挂机从「无痕浏览」中彻底解耦，拆出独立持久化进程的类 Via 极简**脚本浏览器（`N05`）**，内置 6 款通用脚本并同步升级面向 AI 的脚本开发规范：

- 版本：0.14.4 / versionCode 44，`minSdk 26`（Android 8 及以上）、`targetSdk 36`
- 安装包：`PocketKit-0.14.4.apk`，282,874,972 字节（较 0.14.3 仅增加约 56 KB，零额外内核依赖）
- SHA-256：`9efef7f9d91e10087c83bca8ca5c0657bd523e42729376fa035eb3ca41c3173f`
- 签名与 0.14.3 / 0.14.2 一致（同一 debug keystore，证书 SHA-256 `016b9bee…8561`），**直接覆盖安装即可**；0.14.3 已保存的脚本、后台任务与 KV 数据会自动迁移至独立目录。

## 核心变更

1. **新增独立工具 `N05 脚本浏览器`（`ScriptBrowserActivity`，`:script_browser` 独立进程）**：
   - 使用专属持久化 WebView 数据目录（`app_webview_script`），彻底脱离 `BrowserVault` 无痕清除与冻结锁，Cookie、第三方 Cookie（可开关）、`localStorage`、缓存与已开标签页跨重启自动保留，与后台任务天然共享登录态。
   - 类 Via 极简顶栏（前进/后退、智能地址栏、`⚡` 脚本快捷面板、标签计数、菜单），默认放开无手势媒体播放（`mediaPlaybackRequiresUserGesture = false`），不强加防截屏标志，支持手动一键清除登录态与缓存。
   - 支持**持久化登录与自动启动**：
     - 打开脚本浏览器时可自动带登录态恢复已启用的后台挂机任务；
     - `BrowserTaskService` 迁入 `:script_browser` 并启用 `START_STICKY` 恢复，自动预注入已启用的 `document-start` 脚本；
     - 新增 `ScriptBootReceiver`（可选开关，开机/升级后尝试自动拉起已启用任务），并在管理页内置一键跳转「电池优化白名单」与实时状态检测。
2. **预置 6 款通用脚本（默认关闭，支持一键启停与同步恢复）**：
   - **通用视频助手（倍速 / 抖动保护 / 暂停续播）**（深度优化：移除每 3 秒全 DOM `*` 扫描改为定向 `video/iframe` + `attachShadow` O(1) 捕获，修复倍速抖动与 `ratechange` 互相打架问题，补齐停滞检测、切后台防暂停拦截与可拖拽 Shadow DOM 悬浮控制球）；
   - **切后台防暂停与页面常亮保活**（`document-start`，自动同步注入后台挂机任务）；
   - **解除网页复制与右键选中限制**；
   - **通用自动跳过与续播点击助手**（带元素冷却防连点）；
   - **页面内容变化监控与推送提醒**；
   - **每日自动签到打卡模板（防重复）**。
3. **更新 AI 脚本开发规范（`assets/browser/script-guide.md`）**：
   - 全面同步 `N05 脚本浏览器` 的持久化登录态、无手势媒体播放、`document-start` 后台预注入、6 款内置脚本清单及低开销 DOM 轮询规范。
4. **`N02 无痕浏览`纯净化（`BrowserHomeActivity` / `PrivateBrowserActivity`）**：
   - 彻底剥离脚本与后台挂机耦合，恢复纯粹的“退出即清除 / 加密冻结”单职模型，保留全部浏览交互优化。

## 校验

- `aapt2 dump badging`：`versionCode='44' versionName='0.14.4'`，包名 `cn.xianhua.pocketkit`
- `apksigner verify`：签名证书 SHA-256 `016b9bee48e3a935c672f352d3a8fc72c8509424ccf065121f303bb0910d8561`，与 0.14.3 一致
- `tools/release-coverage.py`：118/118 工具入口编译反射通过
- `tools/release-verify.py --version-name 0.14.4 --version-code 44`：目录一致性、DEX、ABI、16KiB 对齐、归档成员检查全部通过
- `tools/verify-proxy-apk.py` & `tools/verify-manager-release.py`：全部通过
- `tools/startup-selftest/run.py`：12 assertions 通过
- `tools/browser-selftest/run.py`：41 URL + 9 tracking + 36 script/task/preset + 135 session archive + 9 boundary 全部通过
- Node.js `node --check`：全部 6 个内置脚本包裹后的最终可执行 JS 语法检查通过
