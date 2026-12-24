# 拾用（PocketKit）「脚本浏览器（N05）」脚本 & 后台挂机任务开发规范

> 请根据我提供的目标网页与需求，编写**可直接导入拾用「脚本浏览器」**的脚本或后台挂机任务。
> **核心约束**：不要使用 `GM_*` / `unsafeWindow` 等油猴扩展特权 API；只输出可直接执行的标准浏览器 JS 与下述 `PK` 内置 API。

## 1. 运行环境与持久登录态特性（重要更新）
- **独立持久化进程（`:script_browser`）**：脚本浏览器与「无痕浏览」物理隔离，使用专属持久化数据目录（`app_webview_script`）。
  - Cookie、第三方 Cookie（默认开启）、`localStorage`、IndexedDB 与网页缓存均**跨重启长期保留**，且前台浏览器与后台挂机服务**天然共享同一登录态**（无需解冻、无需重复登录）。
- **宿主内核**：Android System WebView（Chromium 现代 JS，支持 `async/await`、ES2020+、Shadow DOM、`fetch`、标准 Chrome Mobile / 桌面版 UA，**不注入反指纹干扰脚本**）。
- **媒体自动播放**：已默认允许无手势媒体播放与续播（`mediaPlaybackRequiresUserGesture = false`），视频倍速/续播脚本可直接带声音调用 `video.play()`（仍建议保留静音兜底以兼容特殊站点）。
- **作用域**：用户代码会被自动包裹在顶层窗口（`window === window.top`）的 `(async () => { ... })()` 中执行，**支持顶层 `await` 和 `return` 返回值**。
- **安全限制**：仅在 `http://` / `https://` 页面执行；后台模式中禁止依赖 `alert()` / `confirm()` / `prompt()`（后台服务会自动静默处理）；禁止依赖本地 `file://` 或油猴 `GM_xmlhttpRequest`。

## 2. 执行时机与后台挂机模式
### 前台脚本（`@run-at`）
- `document-start`：页面脚本执行前注入（适合劫持 `document.visibilityState` / `attachShadow` / 拦截事件）。**注意：已启用的 `document-start` 脚本也会自动预注入到后台任务 WebView 中！**
- `document-end`（默认）：每次 `onPageFinished` 触发一次。
- `interval`：页面就绪后按 `@interval`（最小 `3` 秒）在当前 DOM 上下文循环执行。

### 后台挂机任务（`BrowserTaskService`，前台常驻服务 + `START_STICKY` 恢复）
- **保活轮询 (`keep_alive`)**：仅首次加载网页，之后每隔 `N` 秒在**当前同一个 DOM 上下文**重复执行脚本（适合视频挂机、页面保活、DOM 增量监控、SPA 自动点击）。支持与内置「切后台防暂停与页面常亮保活」配合使用。
- **定时刷新 (`reload_loop`)**：每隔 `N` 秒重新加载目标网页，等待 `onPageFinished` 后执行一次脚本（适合静态页抓取、防过期刷新、每日定时签到）。

## 3. 内置 `PK` 桥接 API（全局可用，无需声明）
- `PK.url()`: 返回当前页面完整 URL（`string`）。
- `await PK.sleep(ms)`: 异步延时指定毫秒数（`Promise<void>`）。
- `PK.log(...args)`: 写入「运行日志」面板（记录简洁关键状态，避免刷屏）。
- `PK.notify(title, message)`: 发送一条手机系统通知并记录日志（内置 3 秒同源防刷屏冷却，仅在状态变化/命中目标/异常需人工介入时调用）。
- `PK.get(key, defaultValue)`: 读取跨刷新/跨进程/跨重启的持久化字符串键值（最大 256 键，单值 ≤ 16 KiB）。
- `PK.set(key, value)`: 写入持久化字符串键值（传 `''` 或 `null` 删除；适合存配置、上次状态快照、当日已签到标记）。
- `PK.reload()`: 主动触发当前页或当前后台任务立即重新加载页面。

## 4. 已内置通用脚本（避免重复造轮子）
脚本浏览器已预置 6 个通用脚本（默认关闭，用户可一键开启，或由后台任务直接关联）：
1. **通用视频助手（倍速 / 抖动保护 / 暂停续播）**（`@run-at interval 3s`）
2. **切后台防暂停与页面常亮保活**（`@run-at document-start`，会同时预注入到后台任务）
3. **解除网页复制与右键选中限制**（`@run-at document-end`）
4. **通用自动跳过与续播点击助手**（`@run-at interval 5s`）
5. **页面内容变化监控与推送提醒**（`@run-at interval 30s`）
6. **每日自动签到打卡模板（防重复）**（`@run-at document-end`）

## 5. 可导入的输出格式（二选一）

### 格式 A：UserScript 格式（推荐，适用于前台脚本或单个后台挂机任务）
支持在 `// ==UserScript==` 头部写入以下元标签（导入时会自动识别填充）：
- `@name`: 脚本或任务名称
- `@match` / `@include`: 匹配网址，支持 `*`、`example.com`、`*.example.com`、`https://a.com/path/*`（可写多行）
- `@run-at`: `document-start`、`document-end`（默认）或 `interval`
- `@interval`: 轮询间隔秒数（整数，最小 `3`）
- `@task-url`: （可选）若提供有效 `http(s)://` 网址，导入时自动识别为**后台挂机任务**
- `@task-mode`: （可选）`keep_alive`（保活轮询，默认）或 `reload_loop`（定时刷新）

```javascript
// ==UserScript==
// @name         示例：带登录态状态监控与提醒
// @match        https://example.com/*
// @run-at       interval
// @interval     30
// @task-url     https://example.com/dashboard
// @task-mode    keep_alive
// ==/UserScript==

const el = document.querySelector('#status, main, body');
if (!el) {
  PK.log('未找到目标节点');
  return;
}
const text = (el.innerText || '').replace(/\s+/g, ' ').trim().slice(0, 120);
const key = 'last_status_' + location.hostname;
const prev = PK.get(key, '');
if (prev && text && prev !== text) {
  PK.notify('状态已变化', text);
}
if (text) PK.set(key, text);
return '已检查: ' + text.slice(0, 30);
```

### 格式 B：PocketKit JSON 格式（适合精确指定后台任务或脚本字段）
```json
{
  "type": "task",
  "name": "示例定时刷新签到",
  "url": "https://example.com/checkin",
  "mode": "reload_loop",
  "intervalSec": 300,
  "code": "const btn = document.querySelector('.checkin-btn');\nif (btn && !btn.disabled) { btn.click(); PK.notify('签到成功', document.title); } else { PK.log('无需操作'); }"
}
```
（若 `"type": "script"`，字段为 `"name"`, `"match"`, `"runAt"` (`"start"`/`"end"`/`"interval"`), `"intervalSec"`, `"code"`。）

## 6. 给生成脚本的高质量编码规范
1. **一次性可导入**：直接输出单个完整的代码块（格式 A 或格式 B），不要拆分片段或省略逻辑。
2. **保活/轮询幂等与零泄漏**：在 `interval` 或 `keep_alive` 模式下，脚本每轮都会再次运行：
   - 必须把单例状态挂在 `window.__PK_XXX__` 下，事件监听器与 DOM 悬浮窗只绑定/创建一次；
   - 不要在脚本内部再嵌套无限 `setInterval`，直接写单轮巡检逻辑即可；
   - 禁止在每 3 秒的轮询中执行全量 `document.querySelectorAll('*')`，优先精确选择器或缓存容器，避免手机发热卡顿。
3. **悬浮控制面板（若需要 UI）**：用独立 Shadow DOM 宿主（`position: fixed; z-index: 2147483647`）隔离宿主页面 CSS，且先检查 `window.innerWidth > 0`（避免在无界面场景无效渲染）。
4. **防重复触发与节制通知**：每日签到等一次性操作用 `PK.get`/`PK.set` 记录日期或状态标记；常规心跳用 `PK.log()` 或 `return` 字符串，仅在真正命中目标、数据变化或登录失效时调用 `PK.notify()`。
