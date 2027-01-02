package cn.xianhua.pocketkit;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.view.View;

/** Small bundled line icons: stable across Android fonts and emoji versions. */
public final class ToolIconView extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private String kind;
    private int color;
    public ToolIconView(Context context, String kind, int color) {
        super(context); this.kind = kind == null ? "" : kind; this.color = color;
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }
    public void setIcon(String kind, int color) {
        String nextKind = kind == null ? "" : kind;
        if (nextKind.equals(this.kind) && this.color == color) return;
        this.kind = nextKind;
        this.color = color;
        invalidate();
    }

    /** Maps a tool or workbench ID to a distinct programmatic line-icon key, falling back to category. */
    public static String iconKeyFor(String toolId, String category) {
        if (toolId != null) {
            switch (toolId) {
                // 图片处理 (17 distinct visible tools + sub-tools)
                case "002": case "003": case "004": case "008": return "palette";
                case "005": return "brush";
                case "007": return "gif";
                case "010": return "link";
                case "011": case "023": case "029": case "030": case "032": return "crop";
                case "012": return "exif";
                case "013": case "018": case "019": case "025": return "collage";
                case "014": return "code";
                case "022": return "image_search";
                case "024": return "emoji";
                case "026": return "ai_vision";
                case "027": return "face";
                case "033": return "counter";
                case "I01": return "pin";
                case "I02": return "patch";
                case "I03": case "015": return "stamp";
                case "I04": return "id_photo";

                // 日常效率 (16 distinct visible tools + sub-tools)
                case "051": case "037": case "050": case "052": case "053": case "063": case "066": return "计算换算";
                case "054": return "marquee";
                case "056": return "dice";
                case "059": return "random";
                case "060": return "family";
                case "061": return "scoreboard";
                case "064": case "057": case "062": case "065": return "日常效率";
                case "087": return "bell";
                case "095": return "news";
                case "097": return "parcel";
                case "105": return "mail";
                case "106": return "calendar";
                case "111": return "chat";
                case "113": return "anime";
                case "B02": return "price_tag";
                case "B05": return "wallet";

                // 文档与 PDF
                case "020": return "qrcode";
                case "A01": case "A02": return "文档与 PDF";
                case "A03": case "031": case "034": return "scan";
                case "A06": return "id_photo";
                case "R01": return "book";

                // 网络与代理
                case "P01": return "proxy";
                case "N01": case "081": return "transfer";
                case "N03": return "download";
                case "N04": case "083": case "084": case "086": case "088": case "089": return "radar";
                case "N05": return "browser";
                case "N06": return "power";

                // 文件与存储
                case "M01": case "M04": case "M05": case "M06": return "文件与存储";
                case "F02": return "rename";
                case "F03": case "M02": return "archive";
                case "075": case "M03": return "apps";
                case "076": case "074": case "078": case "079": case "F01": return "clean";

                // 安全与隐私
                case "A04": return "mosaic";
                case "D03": return "key";
                case "D06": return "vault";
                case "D07": return "totp";
                case "N02": return "incognito";

                // 开发与文本
                case "D02": case "036": case "039": case "043": return "code";
                case "D05": return "chat";
                case "094": case "104": return "book";
                case "096": return "scroll";
                case "035": return "news";
                case "038": return "开发与文本";
                case "040": return "rename";
                case "042": return "marquee";
                case "044": return "计算换算";
                case "046": return "collage";

                // 设备与系统
                case "067": case "068": case "069": case "070": return "compass";
                case "072": case "D01": return "ruler";
                case "C01": case "071": return "自动化";
                case "C02": return "skip";
                case "D04": case "073": case "077": return "设备与系统";
                case "L01": case "L02": return "location";
                case "U01": return "monitor";

                // 影音工作台
                case "V01": case "048": case "V02": case "080": return "影音工作台";
                case "V03": return "mic";
                case "V04": return "timeline";
                case "A08": return "anime";
                default: break;
            }
        }
        return category == null ? "" : category;
    }

    @Override protected void onDraw(Canvas c) {
        super.onDraw(c);
        c.save(); float size = Math.min(getWidth()-getPaddingLeft()-getPaddingRight(), getHeight()-getPaddingTop()-getPaddingBottom());
        c.translate((getWidth()-size)/2f,(getHeight()-size)/2f); c.scale(size/32f,size/32f);
        paint.setColor(color); paint.setStyle(Paint.Style.STROKE); paint.setStrokeWidth(1.8f);
        paint.setStrokeCap(Paint.Cap.ROUND); paint.setStrokeJoin(Paint.Join.ROUND);
        switch (kind) {
            case "影音工作台": case "影音变声": case "wave":
                line(c,5,13,5,19); line(c,10,8,10,24); line(c,16,4,16,28); line(c,22,10,22,22); line(c,27,13,27,19); break;
            case "mic":
                c.drawRoundRect(11,4,21,18,5,5,paint); c.drawArc(7,10,25,24,0,180,false,paint); line(c,16,24,16,28); line(c,11,28,21,28); break;
            case "timeline":
                c.drawRoundRect(4,10,15,16,2,2,paint); c.drawRoundRect(18,10,28,16,2,2,paint);
                c.drawRoundRect(8,20,24,26,2,2,paint); line(c,16,4,16,28);
                path(c,13,4,19,4,16,8,13,4); break;
            case "图片处理": case "图片编辑":
                c.drawRoundRect(4,5,28,27,4,4,paint); c.drawCircle(21,12,2,paint);
                path(c,5,23,12,15,18,21,22,17,28,23); break;
            case "palette":
                c.drawCircle(16,16,11.5f,paint); c.drawCircle(12,11,1.6f,paint); c.drawCircle(18,10,1.6f,paint);
                c.drawCircle(22,15,1.6f,paint); c.drawCircle(12,19,2.2f,paint); break;
            case "brush":
                path(c,24,5,27,8,13,22,8,24,10,19,24,5); line(c,19,10,22,13); line(c,6,27,14,27); break;
            case "gif":
                c.drawRoundRect(4,6,28,26,3,3,paint); line(c,10,6,10,26); line(c,22,6,22,26);
                line(c,4,12,10,12); line(c,4,20,10,20); line(c,22,12,28,12); line(c,22,20,28,20);
                path(c,14,13,19,16,14,19,14,13); break;
            case "link":
                c.drawRoundRect(4,12,17,20,4,4,paint); c.drawRoundRect(15,12,28,20,4,4,paint); break;
            case "crop":
                path(c,10,4,10,22,28,22); path(c,4,10,22,10,22,28); break;
            case "exif":
                c.drawCircle(16,16,11,paint); line(c,16,14,16,22); c.drawCircle(16,10,0.8f,paint); break;
            case "collage":
                c.drawRoundRect(4,4,28,28,3,3,paint); line(c,16,4,16,28); line(c,16,16,28,16); break;
            case "code":
                path(c,11,10,5,16,11,22); path(c,21,10,27,16,21,22); line(c,18,7,14,25); break;
            case "image_search":
                c.drawRoundRect(4,5,21,21,3,3,paint); c.drawCircle(21,21,5.5f,paint); line(c,25,25,29,29); break;
            case "emoji":
                c.drawCircle(16,16,11.5f,paint); c.drawCircle(12,13,1.2f,paint); c.drawCircle(20,13,1.2f,paint);
                c.drawArc(10,14,22,23,20,140,false,paint); break;
            case "ai_vision":
                path(c,16,4,18.5f,13.5f,28,16,18.5f,18.5f,16,28,13.5f,18.5f,4,16,13.5f,13.5f,16,4); break;
            case "face":
                c.drawCircle(12,13,6,paint); c.drawCircle(20,13,6,paint); path(c,6,26,11,22,21,22,26,26); break;
            case "counter":
                c.drawCircle(16,16,10,paint); line(c,16,3,16,8); line(c,16,24,16,29); line(c,3,16,8,16); line(c,24,16,29,16);
                c.drawCircle(16,16,2,paint); break;
            case "pin":
                path(c,10,6,22,6,20,14,23,18,9,18,12,14,10,6); line(c,16,18,16,28); break;
            case "patch":
                path(c,6,20,18,8,26,16,14,28,6,20); line(c,14,12,22,20); line(c,6,28,26,28); break;
            case "stamp":
                c.drawCircle(16,10,4.5f,paint); path(c,13,14,11,20,21,20,19,14); c.drawRoundRect(6,20,26,26,2,2,paint); line(c,5,28,27,28); break;
            case "id_photo":
                c.drawRoundRect(6,4,26,28,3,3,paint); c.drawCircle(16,13,3.8f,paint); path(c,10,24,13,20,19,20,22,24); break;
            case "marquee":
                c.drawRoundRect(3,9,29,23,4,4,paint); line(c,8,16,20,16); path(c,17,13,21,16,17,19); line(c,24,13,24,19); break;
            case "dice":
                c.drawRoundRect(5,5,27,27,4,4,paint); c.drawCircle(11,11,1.3f,paint); c.drawCircle(21,11,1.3f,paint);
                c.drawCircle(16,16,1.3f,paint); c.drawCircle(11,21,1.3f,paint); c.drawCircle(21,21,1.3f,paint); break;
            case "random":
                path(c,5,10,12,10,20,22,27,22); path(c,5,22,12,22,20,10,27,10);
                path(c,24,7,27,10,24,13); path(c,24,19,27,22,24,25); break;
            case "family":
                c.drawCircle(16,7,3,paint); c.drawCircle(8,24,3,paint); c.drawCircle(24,24,3,paint);
                line(c,16,10,16,16); line(c,8,16,24,16); line(c,8,16,8,21); line(c,24,16,24,21); break;
            case "scoreboard":
                c.drawRoundRect(4,6,28,26,3,3,paint); line(c,16,6,16,26); line(c,9,13,12,13); line(c,10.5f,13,10.5f,19);
                c.drawCircle(22,16,3,paint); break;
            case "bell":
                path(c,8,21,10,12,12,8,16,7,20,8,22,12,24,21); line(c,6,21,26,21);
                c.drawArc(13,22,19,27,0,180,false,paint); line(c,16,4,16,7); break;
            case "news":
                c.drawRoundRect(4,5,28,27,3,3,paint); c.drawRoundRect(8,9,15,15,1,1,paint);
                line(c,18,10,24,10); line(c,18,14,24,14); line(c,8,19,24,19); line(c,8,23,20,23); break;
            case "parcel":
                path(c,16,4,27,10,27,22,16,28,5,22,5,10,16,4); path(c,5,10,16,16,27,10); line(c,16,16,16,28); break;
            case "mail":
                c.drawRoundRect(4,7,28,25,3,3,paint); path(c,5,9,16,18,27,9); break;
            case "calendar":
                c.drawRoundRect(4,6,28,27,3,3,paint); line(c,4,13,28,13); line(c,10,4,10,9); line(c,22,4,22,9);
                line(c,10,18,14,18); line(c,18,18,22,18); line(c,10,22,14,22); break;
            case "chat":
                c.drawRoundRect(4,5,28,22,5,5,paint); path(c,10,22,8,27,15,22);
                line(c,10,12,22,12); line(c,10,16,18,16); break;
            case "anime":
                c.drawRoundRect(4,7,28,25,3,3,paint); line(c,4,13,28,13); line(c,10,7,13,13); line(c,18,7,21,13);
                path(c,14,16,20,19,14,22,14,16); break;
            case "price_tag":
                path(c,5,5,15,5,27,17,17,27,5,15,5,5); c.drawCircle(10.5f,10.5f,1.8f,paint); break;
            case "wallet":
                c.drawRoundRect(4,7,28,25,4,4,paint); c.drawRoundRect(19,13,28,19,2,2,paint); c.drawCircle(22.5f,16,1,paint); break;
            case "qrcode":
                c.drawRoundRect(5,5,13,13,1.5f,1.5f,paint); c.drawRoundRect(19,5,27,13,1.5f,1.5f,paint);
                c.drawRoundRect(5,19,13,27,1.5f,1.5f,paint); line(c,19,19,23,19); line(c,23,19,23,23); line(c,19,26,27,26); line(c,27,19,27,23); break;
            case "scan":
                path(c,5,10,5,5,10,5); path(c,22,5,27,5,27,10); path(c,5,22,5,27,10,27); path(c,22,27,27,27,27,22);
                line(c,7,16,25,16); break;
            case "book":
                path(c,5,6,14,6,16,9,18,6,27,6,27,25,18,25,16,27,14,25,5,25,5,6); line(c,16,9,16,27); break;
            case "proxy":
                c.drawCircle(16,16,11.5f,paint); path(c,10,13,16,7,22,13); line(c,16,7,16,25); path(c,11,20,16,25,21,20); break;
            case "transfer":
                line(c,6,12,24,12); path(c,20,8,24,12,20,16); line(c,26,20,8,20); path(c,12,16,8,20,12,24); break;
            case "download":
                line(c,16,5,16,21); path(c,10,15,16,21,22,15); path(c,6,22,6,26,26,26,26,22); break;
            case "radar":
                c.drawCircle(16,16,11.5f,paint); c.drawCircle(16,16,6.5f,paint); line(c,16,16,24,9); c.drawCircle(16,16,1.5f,paint); break;
            case "browser":
                c.drawRoundRect(4,5,28,27,3,3,paint); line(c,4,11,28,11); c.drawCircle(8,8,0.8f,paint); c.drawCircle(12,8,0.8f,paint);
                path(c,13,16,10,19,13,22); path(c,19,16,22,19,19,22); break;
            case "power":
                line(c,16,5,16,15); c.drawArc(6,7,26,27,-50,280,false,paint); break;
            case "rename":
                path(c,6,25,11,24,25,10,21,6,7,20,6,25); line(c,18,9,22,13); break;
            case "archive":
                c.drawRoundRect(5,5,27,27,3,3,paint); line(c,5,12,27,12); line(c,16,12,16,27); line(c,13,16,19,16); line(c,13,20,19,20); break;
            case "apps":
                c.drawRoundRect(5,5,14,14,3,3,paint); c.drawRoundRect(18,5,27,14,3,3,paint);
                c.drawRoundRect(5,18,14,27,3,3,paint); c.drawCircle(22.5f,22.5f,4.5f,paint); break;
            case "clean":
                path(c,7,9,25,9); path(c,12,9,13,6,19,6,20,9); path(c,9,9,10,26,22,26,23,9); line(c,14,14,14,22); line(c,18,14,18,22); break;
            case "mosaic":
                c.drawRoundRect(5,5,27,27,3,3,paint); line(c,12,5,12,27); line(c,20,5,20,27); line(c,5,12,27,12); line(c,5,20,27,20); break;
            case "key":
                c.drawCircle(11,16,5.5f,paint); line(c,16.5f,16,27,16); line(c,23,16,23,20); line(c,27,16,27,20); break;
            case "vault":
                c.drawRoundRect(6,13,26,27,3,3,paint); c.drawArc(10,5,22,19,180,180,false,paint); c.drawCircle(16,20,2,paint); break;
            case "totp":
                c.drawArc(5,5,27,27,-90,270,false,paint); path(c,16,2,19,5,16,8);
                c.drawRoundRect(11,13,21,22,2,2,paint); c.drawArc(13,9,19,15,180,180,false,paint);
                c.drawCircle(16,17.5f,1.2f,paint); break;
            case "incognito":
                line(c,4,15,28,15); path(c,8,15,11,7,21,7,24,15); c.drawCircle(11,21,3,paint); c.drawCircle(21,21,3,paint); line(c,14,21,18,21); break;
            case "scroll":
                c.drawRoundRect(8,5,24,27,2,2,paint); line(c,6,7,26,7); line(c,6,25,26,25); line(c,16,11,16,21); line(c,12,15,20,15); break;
            case "compass":
                c.drawCircle(16,16,11.5f,paint); path(c,12,20,14,14,20,12,18,18,12,20); break;
            case "skip":
                path(c,6,9,16,16,6,23,6,9); path(c,16,9,25,16,16,23,16,9); line(c,26,9,26,23); break;
            case "ruler":
                path(c,5,22,22,5,27,10,10,27,5,22); line(c,12,15,14.5f,17.5f); line(c,16,11,18.5f,13.5f); line(c,8,19,10.5f,21.5f); break;
            case "location":
                c.drawArc(8,4,24,20,180,180,false,paint); path(c,8,12,16,28,24,12); c.drawCircle(16,12,3,paint); break;
            case "monitor":
                c.drawRoundRect(4,6,28,21,3,3,paint); line(c,16,21,16,26); line(c,10,26,22,26); break;
            case "文档与 PDF": case "文档扫描":
                c.drawRoundRect(7,3,25,29,3,3,paint); line(c,11,11,21,11); line(c,11,16,21,16); line(c,11,21,18,21); break;
            case "开发与文本": case "文字处理":
                line(c,6,7,26,7); line(c,16,7,16,26); line(c,11,26,21,26); line(c,6,7,6,11); line(c,26,7,26,11); break;
            case "计算换算":
                c.drawRoundRect(5,3,27,29,4,4,paint); line(c,10,10,22,10); line(c,10,17,13,17); line(c,11.5f,15.5f,11.5f,18.5f); line(c,20,17,23,17); line(c,10,24,13,24); line(c,20,24,23,24); break;
            case "日常效率": case "时间效率":
                c.drawCircle(16,17,11,paint); line(c,16,10,16,17); line(c,16,17,21,20); line(c,12,2,20,2); break;
            case "home": case "生活查询":
                path(c,5,14,16,4,27,14); path(c,8,12,8,28,24,28,24,12); path(c,13,28,13,20,19,20,19,28); break;
            case "文件与存储": case "文件管理":
                path(c,4,11,4,7,13,7,16,11,28,11,28,27,4,27,4,11); line(c,4,15,28,15); break;
            case "网络与代理": case "网络工具":
                c.drawCircle(16,16,12,paint); c.drawOval(10,4,22,28,paint); line(c,4,16,28,16); break;
            case "安全与隐私": case "shield":
                path(c,16,3,27,7,27,15,24,23,16,29,8,23,5,15,5,7,16,3);
                path(c,12,16,15,19,21,13); break;
            case "设备与系统": case "设备测量":
                c.drawRoundRect(8,3,24,29,3,3,paint); line(c,13,7,19,7); line(c,14,25,18,25); path(c,11,17,14,13,17,19,21,14); break;
            case "自动化":
                path(c,18,3,7,18,15,18,13,29,26,13,18,13,18,3); break;
            case "search":
                c.drawCircle(13,13,8,paint); line(c,19,19,27,27); break;
            case "star":
                path(c,16,3,20,11,29,12,22,19,24,28,16,24,8,28,10,19,3,12,12,11,16,3); break;
            default:
                c.drawRoundRect(4,4,13,13,2,2,paint); c.drawRoundRect(19,4,28,13,2,2,paint);
                c.drawRoundRect(4,19,13,28,2,2,paint); c.drawRoundRect(19,19,28,28,2,2,paint);
        }
        c.restore();
    }
    private void line(Canvas c,float a,float b,float d,float e) { c.drawLine(a,b,d,e,paint); }
    private void path(Canvas c,float... points) {
        Path p=new Path(); p.moveTo(points[0],points[1]);
        for(int i=2;i<points.length;i+=2)p.lineTo(points[i],points[i+1]); c.drawPath(p,paint);
    }
}
