# 拾用 0.14.6：代理规则断网修复与「透明抠章与盖章」

这一版修复规则模式下偶发微信及其他软件断网的问题，移除原「分享秒回」，并新增纯本机、零新依赖、零新权限的独立工具 **「透明抠章与盖章（`I03`）」**（入口：**图片编辑 → 透明抠章与盖章**）：

- 版本：0.14.6 / versionCode 46，`minSdk 26`（Android 8 及以上）、`targetSdk 36`
- 安装包：`PocketKit-0.14.6.apk`，282,345,521 字节
- SHA-256：`9fa5d5822ffa018561e3f575ade12aee5f6131c482f9666428da126bdfdb5d61`
- 签名与 0.14.5 及此前版本一致（同一 debug keystore，证书 SHA-256 `016b9bee48e3a935c672f352d3a8fc72c8509424ccf065121f303bb0910d8561`），**直接覆盖安装即可**；原有订阅、节点与本地数据全部保留。

## 核心变更

1. **修复代理规则模式下偶发断网**
   - **`direct-dns` 改用稳定 `udp` `223.5.5.5`**（`ProxyConfig.java`、`ProxyRules.java`）：`direct-dns`（同时充当 `default_domain_resolver`）不再走单点 DoH HTTPS，规避弱网/NAT 超时时 HTTP/2 TLS 半死拖垮国内域名与节点域名解析；`proxy-dns` 仍保持经 `proxy` 的 `https://1.1.1.1` 不变。
   - **下移 `protocol: quic -> reject` 到直连规则之后**（`ProxyConfig.java`）：避免误杀国内与微信 QUIC（UDP 443）；在统一热切换配置下于 `clash_mode: Global -> proxy` 之前显式保留 `Global` 模式拦 QUIC，`Direct` 模式不拦 QUIC，同时覆盖 `binaryRules`、`legacyRules` 及仅 `.cn` 兜底分支。
   - **微信/腾讯核心域加入 `FAKEIP_BYPASS_SUFFIXES`**（`ProxyConfig.java`）：补充 `weixin.qq.com`、`wechat.com`、`qpic.cn`、`servicewechat.com`，减少弱网切换备用子域漏出 `geosite-cn` 时误拿 Fake-IP 经私有协议落入代理的风险。（已知权衡：全局模式下这 4 个后缀也会先走直连 DNS 解析真实国内 IP 再经节点连接。）
   - **同步规则模拟文案与单测**（`ProxyRules.java`、`ProxyConfigSelfTest.java`、`ProxyRulesSelfTest.java`）。

2. **新增独立工具「透明抠章与盖章（`I03`）」**
   - **纯本机通用抠图核心 `StampCutout.java`**：支持 5 种模式——红章/朱红印章提取（`R - max(G,B)` 免疫阴影与黑字）、黑字/深色签名去阴影（积分图局部自适应背景估计）、指定色提取（蓝章/吸管色）、纯色背景去除（支持「仅去外圈连通背景」边缘泛洪，保护主体内部留白）、浅字反抠；附带去噪点、自动紧致裁边与着色（原色/纯黑/签字蓝/印泥红）。
   - **交互画布与图章库**：`StampCutoutView.java`（棋盘格透明底、双指缩放、对比原图、矩形裁剪、吸管取色、橡皮/恢复笔刷）；`SignaturePadView.java`（贝塞尔平滑手写板）；`StampLibrary.java`（`files/stamps/` 无损透明 PNG 持久化素材库与日期/文字印章渲染）。
   - **PDF 与图片多图章合成导出**：`StampComposeView.java`（单指拖动、右下角手柄或双指缩放旋转、透明度与正片叠底透线条预览）；`StampPdfMath.java`（精确处理 PDF `CropBox` 偏移与 0°/90°/180°/270° 页面旋转）；PDF 导出复用 `pdfbox-android`（保留原矢量文字清晰度），图片导出另存无损 PNG，均不覆盖原文件。
   - **入口与工作台**：`StampStudioActivity.java`（`抠图提章` / `手写签名` / `盖章导出` 三标签 + 右上角图章库），已注册至 `selected-tools.json`（工具总数 118 → 119）、`ToolCatalog.java`、`ToolDescriptions.java` 与 `AndroidManifest.xml`。

3. **构建与校验脚本维护**
   - 将 `POCKETKIT_UPDATE_ARCHIVE.md` 旧机路径更新为 `D:\Dev\SDKs\...`。
   - `tools/startup-selftest/run.py`、`tools/startup-selftest/insets_order.py`、`tools/release-coverage.py` 改为优先读取 `JAVA_HOME` / `ANDROID_HOME` 环境变量，并修复 `insets_order.py` 读取 Windows `javap` 输出时的 UTF-8 解码容错。

## 校验结果

- `aapt2 dump badging`：`versionCode='46' versionName='0.14.6'`，`minSdkVersion='26'`，`targetSdkVersion='36'`
- `apksigner verify --print-certs`：SHA-256 `016b9bee48e3a935c672f352d3a8fc72c8509424ccf065121f303bb0910d8561`
- `tools/release-coverage.py`：119/119 工具入口编译反射通过
- `tools/release-verify.py --version-name 0.14.6 --version-code 46`：目录一致性、DEX、ABI、16 KiB 对齐、归档成员检查全部通过
- `tools/verify-proxy-apk.py` & `tools/verify-manager-release.py`：全部通过
- `tools/stamp-selftest/StampSelfTest.java`：44 checks 全部通过（5 种抠图模式、阴影去背、边缘泛洪、橡皮覆写/着色/裁边、PDF 四角度旋转与 CropBox 映射）
- `tools/proxy-selftest/run.ps1`：`ProxyConfig`（195 checks）、`NodePersistence`（43 checks）、`SubscriptionCompatibility`（38 checks）、`ProxyRules`（241 checks）、`CloudTransport`（40 checks）、导出 12 份运行时配置全部通过（`SINGBOX_SCHEMA` 未设置，按脚本逻辑跳过 schema 校验）
- `tools/proxy-bypass-selftest/run.ps1`（10 checks）、`tools/startup-selftest/run.py`（12 assertions）、`tools/startup-selftest/insets_order.py`：全部通过

## 已知边界与待真机验收

- 这是 **debug 构建**（沿用历次发布的固定签名），非 release 签名。
- 本机无在线 `adb` 设备与 `sing-box.exe`：规则模式微信弱网切换、`Global`/`Direct` QUIC 行为，以及 `I03` 在真实拍照光照、触控手势与国产/加密 PDF 上的实机表现尚未上机验收。
