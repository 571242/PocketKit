package cn.xianhua.pocketkit;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 按用途组织的导航分组、显示名与搜索同义词词典（独立于具体实现 Activity）。 */
public final class ToolCatalog {
    public static final List<String> CATEGORIES = Collections.unmodifiableList(Arrays.asList(
            "图片编辑", "文档扫描", "影音变声", "文字处理", "计算换算", "时间效率",
            "生活查询", "文件管理", "网络工具", "设备测量", "自动化"));
    private static final Map<String, String> GROUPS = new LinkedHashMap<>();
    static {
        group("图片编辑", "002 003 004 005 007 008 010 011 012 013 014 015 018 019 022 023 024 025 026 027 029 030 032 033 I01 I02 I03 I04");
        group("文档扫描", "020 031 034 A01 A02 A03 A04 R01");
        group("影音变声", "048 080 A08 V01 V02 V03");
        group("文字处理", "035 036 038 039 040 042 043 044 046 094 096 104 D02 D03 S01 S02");
        group("计算换算", "037 050 051 052 053 059 060 063 066 B02");
        group("时间效率", "057 062 064 065 087");
        group("生活查询", "054 056 061 095 097 105 106 111 113 B05");
        group("文件管理", "074 075 076 078 079 M01 M02 M03 M04 M05 M06 F01 F02 F03");
        group("网络工具", "081 083 084 086 088 089 N01 N02 N03 N04 N05 N06 P01");
        group("设备测量", "067 068 069 070 072 073 077 L01 L02 D01 D04 U01");
        group("自动化", "071 C01 C02");
    }
    private ToolCatalog() { }
    private static void group(String category, String ids) {
        for (String id : ids.split(" ")) {
            if (GROUPS.put(id, category) != null) throw new IllegalStateException("Repeated tool " + id);
        }
    }
    public static String category(String id, String fallback) { return GROUPS.getOrDefault(id, fallback); }
    public static String canonicalId(String id) {
        if ("048".equals(id) || "V02".equals(id)) return "V01";
        if ("015".equals(id)) return "I03";
        return id;
    }
    public static boolean visible(String id) { return canonicalId(id).equals(id); }
    public static int order(String category) {
        int position = CATEGORIES.indexOf(category);
        return position < 0 ? CATEGORIES.size() : position;
    }
    public static String name(String id, String fallback) {
        switch (id) {
            case "V01": return "声音工作台";
            case "A01": return "PDF 页面编辑";
            case "A02": return "图片与 PDF 互转";
            case "A03": return "文档扫描";
            case "A04": return "隐私打码";
            case "B05": return "记账与报销";
            case "M01": return "双窗口管理器";
            case "M02": return "压缩包浏览";
            case "077": return "设备信息";
            case "081": return "局域网文件共享";
            case "111": return "QQ 会话跳转";
            case "P01": return "网络代理与测速";
            case "N04": return "局域网与端口诊断仪";
            case "N05": return "脚本浏览器";
            case "N06": return "局域网唤醒与子网计算";
            case "D02": return "开发者编码工作台";
            case "D03": return "密钥生成与链接净化";
            case "D04": return "屏幕与输入测试";
            case "S01": return "加密密码库";
            case "S02": return "TOTP 验证器";
            default: return fallback;
        }
    }
    public static String keywords(String id) {
        switch (id) {
            // 新接入与核心旗舰套件
            case "P01": return "代理 VPN 节点 订阅 测速 测速台 带宽 延迟 抖动 分流 规则 sing-box clash vless vmess trojan ss hysteria2 hy2 speedtest ping";
            case "N04": return "局域网 LAN 端口扫描 port scan TCP ping DNS 对比 TLS SSL 证书 HTTPS 网卡 网关 路由 设备雷达 诊断";
            case "N06": return "wol wake wake-on-lan magic packet 魔术包 唤醒 局域网唤醒 远程开机 mac cidr subnet 子网 子网掩码 网段 广播地址 子网拆分 ipv4 ipv6";
            case "D02": return "开发者 编码 时间戳 timestamp unix 时区 JWT 验签 JSON 格式化 美化 压缩 URL 解码 正则 regex 哈希 hash md5 sha256 sha512 crc32 hmac";
            case "D03": return "密码 密钥 生成器 password SecureRandom 熵 UUID v4 v7 hex token 链接净化 去追踪 utm spm vd_source 分享链接 隐私";
            case "S01": return "密码库 加密 保险箱 账号 密码 本 安全笔记 vault password manager pkv1 argon2 aes gcm totp 2fa 备份";
            case "S02": return "totp otp 2fa mfa 验证器 验证码 动态口令 两步验证 二次验证 身份验证器 authenticator otpauth 扫码 二维码 倒计时 密码库";
            case "M01": return "MT 管理器 双窗 双窗口 文件管理 压缩包 免解压 APK AXML 代码编辑 语法高亮 Hex 十六进制 Diff 对比 权限 chmod SFTP SMB WebDAV Termux";
            case "M02": return "MT 压缩包 ZIP 7z RAR TAR APK 虚拟浏览 免解压 提取 增删改 加密密码";
            case "M03": return "APK 提取 导出 签名 证书 V1 V2 V3 AXML AndroidManifest 应用备份";
            case "M04": return "Diff 文本对比 差异对比 Myers 双窗 补丁 patch 代码对比";
            case "M05": return "Hex 十六进制 字节编辑 二进制 偏移 搜索 多进制检查器";
            case "M06": return "哈希 校验 hash MD5 SHA1 SHA256 SHA512 CRC32 校验和 一致性";
            // 原有专项工具
            case "V01": return "文字转语音 朗读 TTS 录音变声 音频变声转换 048 V02";
            case "V03": return "悬浮球 录音 变声 语音 悬浮窗 后台录音 overlay voice changer";
            case "R01": return "阅读 Markdown MD TXT HTML EPUB PDF DOCX XLSX PPTX 文档 电子书 代码 预览";
            case "I01": return "截图 贴屏 悬浮图 参考图 钉图 对照";
            case "I02": return "图片修字 修图 去字 消字 补字 复制 取样 修补";
            case "I03": return "透明抠章 抠图 抠章 盖章 印章 公章 签名 电子签名 手写签名 去背景 去白底 透明底 水印 版权 防盗图 PDF 加密 解密 密码 权限 AES 提取 移除 验真 合同 015 seal stamp sign cutout watermark pdf encrypt unlock";
            case "I04": return "证件照 一寸 二寸 小一寸 大一寸 小二寸 护照 签证 身份证 换底色 白底 蓝底 红底 排版 6寸 4R 300dpi id photo passport visa print sheet";
            case "N01": return "局域网 WiFi 热点 浏览器 电脑 文件 文字 无线 互传 LAN share";
            case "N02": return "浏览器 无痕 隐私 网页 网址 搜索 收藏 书签 保存窗口 阅读位置 browser";
            case "N05": return "脚本 浏览器 油猴 UserScript 挂机 后台 自动启动 登录态 视频倍速 续播 保活 签到 via script browser";
            case "N03": return "抖音 分享 链接 短链 视频下载 音频 音轨 文案 正文 网页解析";
            case "F01": return "重复文件 查重 去重 清理 SHA256";
            case "F02": return "批量改名 重命名 文件名 序号 替换 前后缀 rename";
            case "F03": return "ZIP 7z RAR 压缩 解压 打包 密码 AES archive";
            case "D01": return "测距 测高 距离 高度 相机 三角测量 倾角 校准";
            case "D04": return "屏幕 坏点 烧屏 灰阶 色带 触控 多点触控 轨迹 压感 断触 网格 输入 外设 鼠标 滚轮 手柄 摇杆 扳机 键盘 实体按键 screen display dead pixel burn-in grayscale multitouch touch grid input mouse wheel gamepad controller joystick keyboard keycode";
            case "U01": return "UVC UAC USB HDMI 采集卡 便携显示屏 外接显示器 监视器 监控 投屏 OTG MS2109 MS2130 声音透传 音频透传 capture card portable display monitor external screen";
            case "L01": return "模拟定位 修改位置 虚拟位置 定位 打卡 GPS mock 位置伪装";
            case "L02": return "模拟足迹 轨迹 路线 移动 散步 跑步 路线模拟 位置";
            case "C01": return "连点器 自动点击 录制 回放 脚本 无障碍 macro";
            case "C02": return "开屏 广告 跳过 无障碍 adskip 排除应用";
            // 补全 80+ 既有工具中英文缩写检索词
            case "002": return "RGB HEX HSL HSV CMYK 颜色 色彩 转换 color";
            case "003": return "配色 调色板 palette 色卡";
            case "004": return "吸管 取色 RGB HEX color picker";
            case "005": return "涂鸦 手绘 签名 画布 canvas draw";
            case "007": return "动图 GIF 拆帧 合成";
            case "008": return "渐变 背景壁纸 gradient";
            case "010": return "图床 图片外链 upload";
            case "011": return "图片缩放 压缩 体积 kb mb compress resize";
            case "012": return "EXIF 照片元数据 GPS 隐私清除 拍摄参数";
            case "013": return "长截图 拼图 横拼 竖拼 stitch";
            case "014": return "Base64 DataURI 图片编码";
            case "015": return "水印 版权 防盗图 watermark";
            case "018": return "朋友圈 九宫格 切图 grid";
            case "019": return "ASCII 字符画 像素画";
            case "020": return "二维码 条形码 QR barcode WiFi 扫码 生成";
            case "022": return "识图 搜图 找原图 相似图片 图搜 reverse image search soutu";
            case "023": return "裁剪 旋转 翻转 JPEG PNG WebP 格式转换";
            case "024": return "表情包 斗图 贴纸 梗图 meme emoji sticker biaoqing";
            case "025": return "文字卡片 长文配图 文案配图 排版生成图片 text to image card";
            case "026": return "图像识别 识物 物体识别 场景识别 标签 ai image recognition shibie";
            case "027": return "换脸 人脸合成 融脸 face swap merge blend renlian";
            case "029": return "高清 修复 锐化 去模糊 画质增强 sharpen enhance clarity qingxi";
            case "030": return "畸变 比例修复 变形还原 矫正 stretch fix aspect ratio lashen";
            case "031": return "表格 识别 转表格 CSV Excel table ocr biaoge";
            case "032": return "超分 放大 无损放大 高清放大 upscale super resolution fenbianlv";
            case "033": return "数数 物体计数 数量统计 点数 count counter objects jishu";
            case "034": return "OCR 识字 离线文字识别 扫描提取";
            case "035": return "摘要 提炼 summary";
            case "036": return "二进制 八进制 十进制 十六进制 hex bin oct dec radix";
            case "037": return "大写金额 发票 中文数字";
            case "038": return "拼音 声调 pinyin";
            case "039": return "Base64 编码 解码 decode encode";
            case "040": return "记事本 纯文本 编辑 notepad txt";
            case "042": return "花体 小字 上标英文 特殊字体 昵称 mini tiny text font yingwen";
            case "043": return "摩斯 电码 morse";
            case "044": return "上标 下标 指数 化学式 superscript subscript shangxiabiao";
            case "046": return "分词 大爆炸 炸词 选词 复制 split words tokenize fenci";
            case "050": return "BMI 体重指数 健康";
            case "051": return "科学计算 表达式 calc";
            case "052": return "汇率 美元 欧元 日元 人民币 currency";
            case "053": return "天数差 日期推算 date";
            case "054": return "LED 弹幕 滚动字幕 接机";
            case "056": return "转盘 抽签 抛硬币 随机决定";
            case "057": return "倒数日 纪念日 生日";
            case "059": return "随机数 抽号 random";
            case "060": return "亲属 关系 称谓 过年 拜年 辈分 relative kinship qinqi";
            case "061": return "计分 得分 比赛 比分 计分板 scoreboard score jifen";
            case "062": return "翻页时钟 桌面时钟 全屏时间 clock";
            case "063": return "时分秒 工时 时长 时间差 换算 duration time calc shijian";
            case "064": return "倒计时 定时 timer";
            case "065": return "番茄钟 专注 计时 pomodoro";
            case "066": return "长度 面积 体积 重量 温度 速度 存储 单位换算 unit";
            case "067": return "指南针 方位角 compass";
            case "068": return "水平仪 倾角 气泡 level";
            case "069": return "磁场 特斯拉 金属探测 magnet";
            case "070": return "分贝 dB 噪音 音量检测";
            case "071": return "抢票 定时连点 脚本";
            case "072": return "直尺 游标卡尺 厘米 毫米 屏幕尺子 ruler";
            case "073": return "马达 震动 频率 测试 vibrate";
            case "074": return "安装包 清理 APK 残留";
            case "075": return "应用管理 APK 导出 签名 透视 包名 卸载 app manager";
            case "076": return "大文件 扫描 清理 空间";
            case "077": return "硬件 CPU 内存 电池 屏幕 架构 ABI 系统信息 device info";
            case "078": return "空目录 空文件夹 清理";
            case "079": return "零字节 空文件 清理";
            case "080": return "音轨 提取 MP3 AAC M4A 视频转音频";
            case "081": return "FTP 局域网 无线传输 文件共享";
            case "083": return "WHOIS RDAP 域名 注册商 DNS 到期时间";
            case "084": return "IP IPv4 IPv6 归属地 ASN 运营商 公网IP";
            case "086": return "测速 网速 下载速度 speedtest Mbps";
            case "087": return "备忘 通知栏 提醒 notification";
            case "088": return "短链 短网址 还原 重定向 追踪 redirect tinyurl";
            case "089": return "HTML 源码 抓包 查看网页 source curl";
            case "094": return "字典 汉字 拼音 释义";
            case "095": return "新闻 RSS 60秒 资讯";
            case "096": return "春联 横批 对子 诗词 过年 couplet duilian";
            case "097": return "快递 物流 运单 查询";
            case "104": return "近义词 反义词 同义词 词语 词典 synonym antonym jinyici";
            case "105": return "邮编 邮政编码 区号";
            case "106": return "历史 事件 百科 往年今日 history today lishi";
            case "111": return "QQ 临时会话 聊天 跳转 好友 qq chat session huihua";
            case "113": return "搜番 二次元 识图 anime";
            case "A01": return "PDF 合并 拆分 旋转 删页";
            case "A02": return "图片转PDF PDF转图片";
            case "A03": return "扫描 切边 透视 畸变 去阴影";
            case "A04": return "打码 马赛克 脱敏 人脸 手机号 隐私";
            case "A08": return "视频 压缩 裁剪 剪辑 mp4";
            case "B02": return "比价 单价 性价比 购物";
            case "B05": return "记账 账本 报销 收据 周期账单";
            default: return "";
        }
    }
}
