# 拾用 0.14.3：内置浏览器脚本引擎、后台网页任务与浏览体验优化

这一版围绕内置「无痕浏览」新增浏览器脚本与后台挂机网页任务能力，并补齐多项轻量浏览器高频交互体验：

- 版本：0.14.3 / versionCode 43，`minSdk 26`（Android 8 及以上）、`targetSdk 36`
- 安装包：`PocketKit-0.14.3.apk`，282,817,640 字节
- SHA-256：`daeea85ff3409c7d63f49975a18b966e2bfba4ee11dcd76fd915a577a2b20f29`
- 签名与 0.14.2 / 0.14.1 / 0.14.0 相同（同一 debug keystore，证书 SHA-256 `016b9bee…8561`），**直接覆盖安装即可**，已装订阅、节点与本地数据保留

## 核心新增与优化

1. **内置浏览器脚本引擎（`BrowserScript` / `BrowserScriptStore` / `BrowserScriptBridge` / `BrowserScriptsActivity`）**：
   - 支持在浏览器内直接新建、编辑、启停、模板生成和一键在当前标签页运行 JS 脚本；支持识别标准 `// ==UserScript==` 头部（`@name`、`@match`、`@include`、`@run-at`）。
   - 支持三种触发时机：`页面开始时`（`document-start`）、`页面加载完成`（`onPageFinished`）与`定时轮询`（间隔 ≥ 3 秒）。
   - 为脚本注入轻量 `PK` 桥接对象（支持 `async/await`）：`PK.log(...)`、`PK.notify(title, msg)`、`PK.get(key, def)` / `PK.set(key, val)` 跨刷新持久键值、`PK.sleep(ms)`、`PK.reload()`、`PK.url()`，并配套「运行日志」查看。
   - 内置 AI 脚本规范文档（`assets/browser/script-guide.md`）与「一键导入脚本 / 任务」：支持一键复制「规范 + 当前网页标题/URL」发给其他 Agent，并直接粘贴其返回的 `// ==UserScript==`（支持 `@interval` / `@task-url` / `@task-mode`）或 PocketKit JSON（自动剥离 Markdown 代码围栏）导入使用。
2. **后台网页自动任务服务（`BrowserTask` / `BrowserTaskService` / `BrowserProcessLock`）**：
   - 运行在独立 `:private_browser` 进程的前台服务（`specialUse` + 常驻控制通知 + 可选部分唤醒锁），与内置浏览器共享同一 Cookie / 登录会话目录；可从当前网页 1 键「挂入后台任务」，也支持从「无痕浏览」主页直接管理与启停。
   - 支持**保活轮询**（打开网页常驻，按间隔在当前 DOM 周期执行脚本）与**定时刷新**（按间隔重载网页并在加载完成后执行脚本）两种模式，最多支持 4 个并发后台任务。
   - 浏览器存在运行中的后台任务时，退出浏览窗口支持选择「后台继续运行（关闭窗口）」，只销毁前台界面而不中断后台挂机；停止全部后台任务后自动安全收口并释放进程锁。
3. **内置浏览器交互体验优化（`PrivateBrowserActivity` / `BrowserPrivacy`）**：
   - 地址栏获焦全选，右侧新增智能「清空 / 停止 / 刷新」快捷按钮。
   - 菜单新增「网页查找」（页内高亮与上下条计数）、「桌面版网页」切换与「复制网址」。
   - 支持网页长按链接弹窗（新标签页打开 / 后台标签页打开 / 复制链接）。
   - 空白起始页直接展示快捷收藏入口与脚本/后台任务状态入口；子标签页无历史返回时自动回到来源标签页，避免误触退出。

## 校验

- `aapt2 dump badging`：`versionCode='43' versionName='0.14.3'`，包名 `cn.xianhua.pocketkit`
- `apksigner verify`：签名证书 SHA-256 `016b9bee48e3a935c672f352d3a8fc72c8509424ccf065121f303bb0910d8561`，与 0.14.2 一致
- `tools/release-coverage.py`：117/117 工具入口编译反射通过
- `tools/release-verify.py --version-name 0.14.3 --version-code 43`：目录一致性、DEX、ABI、16KiB 对齐、归档成员检查全部通过
- `tools/verify-proxy-apk.py`：ARM 双架构 ABI、`libbox.so` 核心、6 个 ARM64 ELF 16KiB 对齐与开源许可检查通过
- `tools/verify-manager-release.py`：文件管理器 DEX、路由别名与共享 Provider 契约通过
- `tools/startup-selftest/run.py`：12 assertions 通过
- `tools/browser-selftest/run.py` + `privacy.test.cjs`：41 URL checks + 9 tracking domain checks + 33 browser script/task checks + 135 session archive checks + 9 boundary checks + 17 JS privacy assertions 全部通过

## 已知边界

这是 **debug 构建**（沿用历次发布的签名），不是 release 签名；后台脚本与浏览器真机交互体验仍建议在目标设备与目标站点上按实际页面结构微调测试。
