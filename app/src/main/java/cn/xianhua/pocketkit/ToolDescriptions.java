package cn.xianhua.pocketkit;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/** Verified one-line user descriptions; limitations stay inside tools. */
public final class ToolDescriptions {
    private static final Map<String, String> COPY = new HashMap<>();
    static {
        COPY.put("R01", "打开 Markdown、电子书与常见文档");
        COPY.put("I01", "把截图贴在屏幕上，对照查看和填写");
        COPY.put("I02", "取样背景或文字，贴到图片里修字");
        COPY.put("I03", "抠章签名、图片与 PDF 盖章加水印、PDF 加密解密与图层提取验真");
        COPY.put("I04", "一寸/二寸/护照签证 300 DPI 头肩引导裁剪、纯色换底与 6 寸 4R 排版导出");
        COPY.put("N01", "局域网浏览器互传文件与文字，支持切换 FTP 共享");
        COPY.put("N02", "无痕浏览，退出即清除，可冻结会话下次接着看");
        COPY.put("N03", "从分享链接提取视频、音频和网页文字");
        COPY.put("F01", "按文件内容查重，确认后再清理");
        COPY.put("F02", "预览批量改名，替换、加前后缀与序号");
        COPY.put("F03", "创建与解压 ZIP/7z/RAR，支持压缩包免解压直览提取");
        COPY.put("V03", "悬浮录音与变声，拖到侧边收起，点击小球展开");
        COPY.put("C02", "本机识别开屏跳过按钮，支持排除应用");
        COPY.put("V01", "文字配音、录音变声、悬浮录音、视频压缩裁剪与音轨提取");
        COPY.put("V02", "导入音频，在本机转换音效并导出新文件");
        COPY.put("M01", "双窗口管理本地/远程目录，内置文本对比、十六进制与哈希校验");
        COPY.put("M02", "免解压直览 ZIP/7z/RAR/APK，支持增删改提取与加密解密");
        COPY.put("M03", "深度透视应用签名、反编译 AXML 并导出安装包与图标");
        COPY.put("M04", "Myers 算法双窗差异对比，字符级高亮并支持导出补丁");
        COPY.put("M05", "增强十六进制编辑器，支持分页修改、搜索与多进制检查");
        COPY.put("M06", "计算与核对文件 MD5、SHA-1、SHA-256、SHA-512 与 CRC32");
        COPY.put("P01", "多订阅代理、HTTP 204 并发测速、实时带宽仪表盘与分流诊断");
        COPY.put("N04", "端口扫描、局域网雷达、域名、IP、测速、短链与网页源码");
        COPY.put("N05", "持久登录态极简浏览器，内置脚本支持后台挂机与视频助手");
        COPY.put("N06", "Wake-on-LAN 局域网唤醒、设备档案与 IPv4/IPv6 CIDR 子网计算拆分");
        COPY.put("D02", "编码转换、JWT/JSON/正则/哈希、进制/Base64/摩斯");
        COPY.put("D03", "加密随机口令与信息熵评估、UUID v7 生成、分享链接去追踪净化");
        COPY.put("D05", "OpenAI 兼容 API 连通性延迟测试、参数预设与多轮流式对话");
        COPY.put("D06", "Argon2id + AES-256-GCM 零知识离线密码与安全笔记保险库，支持生物识别解锁、文档暂存提取、加密备份与密文同步");
        COPY.put("D07", "离线 PKV1 加密存储的 2FA/TOTP 动态口令验证器，支持扫码导入与剪贴板自动清除");
        COPY.put("V04", "统一音视频时间轴工作台，支持波形预览、裁剪压缩、静音换音与批量导出");
        COPY.put("104", "查询词语的近义词和反义词");
        COPY.put("105", "查询地区邮政编码");
        COPY.put("106", "查询历史上的当天事件");
        COPY.put("111", "打开 QQ 指定会话");
        COPY.put("113", "使用图片搜索番剧信息");
        COPY.put("002", "颜色码转换、配色方案、图片取色器与渐变背景制作");
        COPY.put("003", "根据基础颜色生成配色方案");
        COPY.put("004", "从图片中选取颜色并查看色值");
        COPY.put("005", "在画布上自由绘图");
        COPY.put("007", "合成 GIF 或拆分动画帧");
        COPY.put("008", "生成渐变效果图片");
        COPY.put("010", "将图片上传并生成链接");
        COPY.put("011", "图片压缩、基础裁剪旋转、清晰度增强、拉伸修复与分辨率提升");
        COPY.put("012", "查看照片 EXIF 信息并清除隐私元数据");
        COPY.put("013", "多图拼接、九宫格切图、文字转图与像素文字化");
        COPY.put("014", "在图片和 Base64 文本间转换");
        COPY.put("015", "给图片添加文字水印");
        COPY.put("018", "将图片切分为九宫格");
        COPY.put("019", "把图片转换为像素化文字效果");
        COPY.put("020", "生成二维码或读取二维码内容");
        COPY.put("022", "使用图片搜索相似内容");
        COPY.put("023", "裁剪、旋转和调整图片");
        COPY.put("024", "制作简单的表情图片");
        COPY.put("025", "把文字排版生成图片");
        COPY.put("026", "识别图片中的内容");
        COPY.put("027", "将两张人脸图片融合");
        COPY.put("029", "增强图片细节和清晰度");
        COPY.put("030", "将拉伸变形的图片还原");
        COPY.put("031", "识别图片中的表格内容");
        COPY.put("032", "提升图片输出分辨率");
        COPY.put("033", "从照片中统计物体数量");
        COPY.put("034", "识别图片文字并导出结果");
        COPY.put("035", "提取文章的重点摘要");
        COPY.put("036", "在不同进制间转换数字");
        COPY.put("037", "将数字转换为中文读法");
        COPY.put("038", "将中文转换为拼音");
        COPY.put("039", "编码或解码 Base64 文本");
        COPY.put("040", "编辑纯文本内容");
        COPY.put("042", "将字符转换为迷你英文样式");
        COPY.put("043", "在文字与摩斯电码间转换");
        COPY.put("044", "将数字转换为上下标字符");
        COPY.put("046", "拆分文本并辅助选词");
        COPY.put("048", "使用系统语音朗读文字");
        COPY.put("050", "根据身高体重计算 BMI");
        COPY.put("051", "科学计算器、单位/汇率换算、日期时间计算、BMI 与大写金额");
        COPY.put("052", "换算不同货币汇率");
        COPY.put("053", "计算两个日期之间的时间");
        COPY.put("054", "制作横向滚动的手持弹幕");
        COPY.put("056", "用随机结果帮助做决定");
        COPY.put("057", "记录并查看纪念日");
        COPY.put("059", "生成指定范围内的随机数");
        COPY.put("060", "换算亲属关系称呼");
        COPY.put("061", "记录并计算比赛分数");
        COPY.put("062", "以全屏方式显示时间");
        COPY.put("063", "换算时分秒等时间长度");
        COPY.put("064", "倒计时、番茄时钟、全屏翻页时间屏幕与纪念日");
        COPY.put("065", "使用番茄工作法安排专注时间");
        COPY.put("066", "换算长度、面积等常用单位");
        COPY.put("067", "指南针、水平仪、金属探测、噪音分贝测量与屏幕直尺");
        COPY.put("068", "显示设备水平倾斜角度");
        COPY.put("069", "读取磁场强度变化");
        COPY.put("070", "读取环境声音分贝变化");
        COPY.put("071", "保留定时录制入口并生成通用自动化脚本");
        COPY.put("C01", "录制回放自动化连点脚本，内置定时抢票助手");
        COPY.put("072", "贴边立尺、游标卡尺测距与屏幕测量校准");
        COPY.put("073", "让设备按指定模式振动");
        COPY.put("074", "扫描并清理安装包文件");
        COPY.put("075", "查看管理已安装应用，支持 APK 提取导出与签名透视");
        COPY.put("076", "统一清理大文件、安装包、重复文件、空文件夹与空文件");
        COPY.put("077", "查看设备硬件和系统信息");
        COPY.put("078", "查找空文件夹并清理");
        COPY.put("079", "查找空文件并清理");
        COPY.put("080", "从视频文件中提取音频");
        COPY.put("081", "在局域网共享手机文件");
        COPY.put("083", "查询域名注册和解析信息");
        COPY.put("084", "查询当前公网 IP 信息");
        COPY.put("086", "测试当前网络连接速度");
        COPY.put("087", "在本机创建一条通知提醒");
        COPY.put("088", "生成短链接或还原短链接");
        COPY.put("089", "获取网页源代码文本");
        COPY.put("094", "查询汉字读音释义，支持词语近义词与反义词查询");
        COPY.put("095", "查看每日世界资讯摘要");
        COPY.put("096", "生成一副对联");
        COPY.put("097", "查询快递物流信息");
        COPY.put("A01", "PDF 合并拆分旋转删页、图片转 PDF 与 PDF 转图片");
        COPY.put("A02", "在图片与 PDF 页面之间转换");
        COPY.put("A03", "文档扫描切边去阴影、离线 OCR 识字与图片表格识别");
        COPY.put("A04", "识别人脸和敏感文本并自动打码");
        COPY.put("A08", "压缩视频并裁剪片段");
        COPY.put("B02", "按单位价格比较商品成本");
        COPY.put("B05", "离线记账、预算统计、周期付款与多人 AA 分账结算");
        COPY.put("D01", "通过相机和倾角估算距离与高度");
        COPY.put("D04", "屏幕坏点触控外设测试、设备硬件信息与马达震动测试");
        COPY.put("L01", "修改系统定位坐标或沿自定路线匀速移动模拟足迹");
        COPY.put("L02", "沿一条自定路线匀速移动，模拟走出的足迹");
        COPY.put("U01", "连接 USB HDMI 采集卡低延迟预览画面、音频透传与一键截屏");
    }
    private ToolDescriptions() {}
    public static String get(ToolRegistry.Entry entry) {
        if (entry == null) return "";
        if (entry.optionalPack && entry.packDescription != null && !entry.packDescription.isEmpty()) {
            return entry.packDescription;
        }
        String value = COPY.get(entry.id);
        return value == null ? entry.name : value;
    }
    static boolean has(String id) {
        return COPY.containsKey(id);
    }
    static Set<String> definedIds() {
        return Collections.unmodifiableSet(COPY.keySet());
    }
}

