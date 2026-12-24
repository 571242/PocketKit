# 拾用 0.14.6：代理规则断网修复与「分享秒回」

这一版重点修复规则模式下偶发微信及其他软件断网的问题，并新增零新权限、零新前台服务的「分享秒回（防跳出）」能力（复用现有单实例无障碍服务 `TicketTapService`）：

- 版本：0.14.6 / versionCode 46，`minSdk 26`（Android 8 及以上）、`targetSdk 36`
- 安装包：`PocketKit-0.14.6.apk`，282,312,801 字节
- SHA-256：`1333ac2c9e45869c07e3459db84c70fc225e63c3a3e6b64521d272a79f724943`
- 签名与 0.14.5 及此前版本一致（同一 debug keystore，证书 SHA-256 `016b9bee48e3a935c672f352d3a8fc72c8509424ccf065121f303bb0910d8561`），**直接覆盖安装即可**；原有订阅、节点与本地数据全部保留。

## 核心变更

1. **修复代理规则模式下偶发断网**
   - **`direct-dns` 改用稳定 `udp` `223.5.5.5`**（`ProxyConfig.java`、`ProxyRules.java`）：`direct-dns`（同时充当 `default_domain_resolver`）不再走单点 DoH HTTPS，规避弱网/NAT 超时时 HTTP/2 TLS 半死拖垮国内域名与节点域名解析；`proxy-dns` 仍保持经 `proxy` 的 `https://1.1.1.1` 不变。
   - **下移 `protocol: quic -> reject` 到直连规则之后**（`ProxyConfig.java`）：避免误杀国内与微信 QUIC（UDP 443）；在统一热切换配置下于 `clash_mode: Global -> proxy` 之前显式保留 `Global` 模式拦 QUIC，`Direct` 模式不拦 QUIC，同时覆盖 `binaryRules`、`legacyRules` 及仅 `.cn` 兜底分支。
   - **微信/腾讯核心域加入 `FAKEIP_BYPASS_SUFFIXES`**（`ProxyConfig.java`）：补充 `weixin.qq.com`、`wechat.com`、`qpic.cn`、`servicewechat.com`，减少弱网切换备用子域漏出 `geosite-cn` 时误拿 Fake-IP 经私有协议落入代理的风险。（已知权衡：全局模式下这 4 个后缀也会先走直连 DNS 解析真实国内 IP 再经节点连接。）
   - **同步规则模拟文案与单测**（`ProxyRules.java`、`ProxyConfigSelfTest.java`、`ProxyRulesSelfTest.java`）。

2. **新增「分享秒回（防跳出）」**
   - **`JumpReturnController.java`**：复用 `TicketTapService`，未武装时仅在 `TYPE_WINDOW_STATE_CHANGED` 更新最近真实包名，零节点遍历、零新线程；支持单次（60 秒，回弹一次即复位）/ 限时连发（3 分钟）、两种回弹策略（返回键优先并 800ms 后确认为外部包时兜底拉回 / 压桌面再拉回）、三档延迟（`0.3s` / `1.0s` / `2.5s`）、最近 5 条记录与震动 + Toast 反馈。
   - **区分触发入口与弹窗检测**：下拉磁贴武装直接锚定当前源 App，App 内按钮武装会等待切到目标 App 后再锚定（避免误弹回旧 App）；`autoCancelRomDialog`（默认关）独立扫描系统确认弹窗候选包，不被常规忽略清单拦截。
   - **`JumpReturnTileService.java`**：系统控制中心「分享秒回」快捷磁贴，一键武装/取消并同步倒计时副标题。
   - **`ShareBounceActivity.java`**：默认禁用的极简透明分享替身入口「拾用·分享秒回」（`android:exported="true"`、`android:enabled="false"`、`noHistory`、`excludeFromRecents`），按需在设置卡片开启，不读取不保存任何分享内容。
   - **设置卡片与无障碍说明**（`AdSkipToolsActivity.java`、`ticket_strings.xml`、`AndroidManifest.xml`）。

3. **构建与校验脚本维护**
   - 将 `POCKETKIT_UPDATE_ARCHIVE.md` 旧机路径更新为 `D:\Dev\SDKs\...`。
   - `tools/startup-selftest/run.py`、`tools/startup-selftest/insets_order.py`、`tools/release-coverage.py` 改为优先读取 `JAVA_HOME` / `ANDROID_HOME` 环境变量，并修复 `insets_order.py` 读取 Windows `javap` 输出时的 UTF-8 解码容错。

## 校验结果

- `aapt2 dump badging`：`versionCode='46' versionName='0.14.6'`，`minSdkVersion='26'`，`targetSdkVersion='36'`
- `apksigner verify --print-certs`：SHA-256 `016b9bee48e3a935c672f352d3a8fc72c8509424ccf065121f303bb0910d8561`
- `tools/release-coverage.py`：118/118 工具入口编译反射通过
- `tools/release-verify.py --version-name 0.14.6 --version-code 46`：目录一致性、DEX、ABI、16 KiB 对齐、归档成员检查全部通过
- `tools/verify-proxy-apk.py` & `tools/verify-manager-release.py`：全部通过
- `tools/proxy-selftest/run.ps1`：`ProxyConfig`（195 checks）、`NodePersistence`（43 checks）、`SubscriptionCompatibility`（38 checks）、`ProxyRules`（241 checks）、`CloudTransport`（40 checks）、导出 12 份运行时配置全部通过（本机未放置 `schema.json` / `sing-box.exe`，按脚本逻辑跳过 schema 与原生内核校验）
- `tools/proxy-bypass-selftest/run.ps1`（10 checks）、`tools/startup-selftest/run.py`（12 assertions）、`tools/startup-selftest/insets_order.py`：全部通过

## 已知边界与待真机验收

- 这是 **debug 构建**（沿用历次发布的固定签名），非 release 签名。
- 本机无在线 `adb` 设备与 `sing-box.exe`：规则模式微信弱网切换、`Global`/`Direct` QUIC 行为、以及国产 ROM 下无障碍服务后台拉回（BAL）与「允许打开」弹窗包名尚未上机验收。
