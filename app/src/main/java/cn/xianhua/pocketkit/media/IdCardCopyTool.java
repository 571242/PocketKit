package cn.xianhua.pocketkit.media;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Rect;
import android.net.Uri;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.Spinner;
import android.widget.TextView;

import com.tom_roush.pdfbox.pdmodel.PDDocument;
import com.tom_roush.pdfbox.pdmodel.PDPage;
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream;
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle;
import com.tom_roush.pdfbox.pdmodel.graphics.image.JPEGFactory;
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory;
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

import cn.xianhua.pocketkit.core.SizeFmt;
import cn.xianhua.pocketkit.stamp.PdfSecurityCore;
import cn.xianhua.pocketkit.stamp.WatermarkRenderer;

/**
 * A06 证件 A4 复印件：离线身份证 / 驾驶证等正反面 A4 1:1 排版、可选找边拉正与黑白复印风格、
 * 防盗用斜向水印，以及单页 A4 PDF / JPEG / PNG 导出。
 *
 * <p>All geometry lives in pure-Java {@link IdCardA4LayoutCore}; edge detection and perspective
 * rectification reuse {@link ScanCore}; diagonal Chinese/English watermarks reuse
 * {@link PdfSecurityCore.WatermarkSpec} and {@link WatermarkRenderer}.
 */
public final class IdCardCopyTool implements Tool {

    private static final int DETECT_EDGE = 1000;
    private static final int PDF_WATERMARK_MAX_DIM = 1600;

    private static final float[] OPACITY_VALUES = {0.20f, 0.30f, 0.45f, 0.60f};
    private static final float[] ANGLE_VALUES = {-35f, -45f, -25f, 35f};
    private static final int[] COLOR_VALUES = {0xFF555555, 0xFFB71C1C, 0xFF1565C0, 0xFFFFFFFF};

    private final Host host;

    public IdCardCopyTool(Host host) {
        this.host = host;
    }

    private static final class ProcessedSide {
        Bitmap bitmap;
        final int sourceW;
        final int sourceH;
        final boolean rotatedToLandscape;
        final boolean edgeDetected;
        final String report;

        ProcessedSide(Bitmap bitmap, int sourceW, int sourceH,
                      boolean rotatedToLandscape, boolean edgeDetected, String report) {
            this.bitmap = bitmap;
            this.sourceW = sourceW;
            this.sourceH = sourceH;
            this.rotatedToLandscape = rotatedToLandscape;
            this.edgeDetected = edgeDetected;
            this.report = report;
        }

        void recycle() {
            if (bitmap != null && !bitmap.isRecycled()) {
                bitmap.recycle();
            }
            bitmap = null;
        }
    }

    @Override
    public void build() {
        host.note("把身份证、银行卡或驾驶证正反面按物理尺寸排在一张 A4 纸上，并叠加防盗用斜向水印。"
                + "全程本机离线处理，照片不上传、不申请额外权限。");

        final Uri[] frontUri = {null};
        final Uri[] backUri = {null};
        final File[] pendingUnsaved = {null};
        final AtomicBoolean running = new AtomicBoolean(false);

        final TextView frontStatus = host.note("正面（人像面）：未选择");
        host.button("选择正面照片", () -> host.pickDocument("image/*", uri -> {
            frontUri[0] = uri;
            frontStatus.setText("正面（人像面）：" + MediaIo.displayName(host.activity(), uri));
            host.show("已选择正面照片。请继续选择反面照片或直接点「生成 A4 复印件」。");
        }));

        final TextView backStatus = host.note("反面（国徽面）：未选择");
        host.button("选择反面照片", () -> host.pickDocument("image/*", uri -> {
            backUri[0] = uri;
            backStatus.setText("反面（国徽面）：" + MediaIo.displayName(host.activity(), uri));
            host.show("已选择反面照片。确认参数后点「生成 A4 复印件」。");
        }));

        final Spinner sizePreset = host.select("证件尺寸",
                IdCardA4LayoutCore.CardPreset.ID1.label,
                IdCardA4LayoutCore.CardPreset.DRIVER_LICENSE.label,
                IdCardA4LayoutCore.CardPreset.CUSTOM.label);
        final EditText customSizeField = host.field("自定义宽高（mm，选「自定义尺寸」时生效）",
                "例如 85.6x53.98");

        final Spinner edgeMode = host.select("边缘拉正",
                "自动找边 + 拉正",
                "自动找边 + 拉正 + 去阴影",
                "不找边，整幅自适应放入",
                "手动指定四角 + 拉正");

        host.note("若浅色桌面导致自动找边未检出，工具会如实提示并自动按整幅放入不裁切；"
                + "也可切换「手动指定四角」按「左上 右上 右下 左下」百分比填写，例如 10,8 90,12 88,92 12,90。");
        final EditText frontCornersField = host.field("正面手动四角（百分比，手动模式生效）",
                "例如 10,8 90,12 88,92 12,90");
        final EditText backCornersField = host.field("反面手动四角（百分比，手动模式生效）",
                "例如 10,8 90,12 88,92 12,90");

        final Spinner finishMode = host.select("复印风格",
                "保持彩色",
                "灰度复印（推荐黑白打印）",
                "高对比黑白复印",
                "增强对比（浅底深字）");

        final Spinner watermarkPreset = host.select("防盗用水印预设", IdCardA4LayoutCore.WATERMARK_PRESETS);
        final EditText customWatermarkField = host.field("自定义水印文字（留空则使用上方预设）",
                "例如：仅供 XX 银行办理开户使用，他用无效");
        final Spinner opacitySpinner = host.select("水印透明度", "20%（淡）", "30%（推荐）", "45%（清晰）", "60%（醒目）");
        opacitySpinner.setSelection(1);
        final Spinner angleSpinner = host.select("水印角度", "-35°（斜向）", "-45°", "-25°", "35°");
        final Spinner colorSpinner = host.select("水印颜色", "深灰（黑白打印清晰）", "深红", "深蓝", "白字黑边");
        final CheckBox tiledWatermark = host.checkbox("满页平铺斜向水印（防止裁切去水印）", true);

        final Spinner outputFormat = host.select("导出格式",
                "A4 PDF（1:1 物理尺寸，推荐打印）",
                "A4 JPEG 图片",
                "A4 PNG 图片");

        host.button("生成 A4 复印件", () -> {
            if (!running.compareAndSet(false, true)) {
                host.show("当前已有任务正在生成，请等待完成或先点「取消当前任务」。");
                return;
            }
            Uri front = frontUri[0];
            Uri back = backUri[0];
            if (front == null || back == null) {
                running.set(false);
                host.show("未完成：请先同时选择正面和反面两张照片。");
                return;
            }

            final int presetIdx = sizePreset.getSelectedItemPosition();
            final IdCardA4LayoutCore.PageLayout layout;
            if (presetIdx == 2) {
                double[] parsed = IdCardA4LayoutCore.parseCustomSizeMm(customSizeField.getText().toString());
                if (parsed == null) {
                    running.set(false);
                    host.show("未完成：自定义尺寸格式不对，请填写「宽x高」（单位 mm），例如 85.6x53.98。");
                    return;
                }
                layout = IdCardA4LayoutCore.computeLayout(parsed[0], parsed[1], IdCardA4LayoutCore.DEFAULT_GAP_MM);
            } else if (presetIdx == 1) {
                layout = IdCardA4LayoutCore.computeLayout(IdCardA4LayoutCore.CardPreset.DRIVER_LICENSE);
            } else {
                layout = IdCardA4LayoutCore.computeLayout(IdCardA4LayoutCore.CardPreset.ID1);
            }

            final int edgeIdx = edgeMode.getSelectedItemPosition();
            final double[][] frontManual;
            final double[][] backManual;
            if (edgeIdx == 3) {
                frontManual = ScanTool.parseManualCorners(frontCornersField.getText().toString());
                backManual = ScanTool.parseManualCorners(backCornersField.getText().toString());
                if (frontManual == null || backManual == null) {
                    running.set(false);
                    host.show("未完成：手动模式需要同时填写正面和反面的四角百分比（左上 右上 右下 左下），"
                            + "例如 10,8 90,12 88,92 12,90。");
                    return;
                }
            } else {
                frontManual = null;
                backManual = null;
            }

            final int finishIdx = finishMode.getSelectedItemPosition();
            final int formatIdx = outputFormat.getSelectedItemPosition();

            final String wmText = IdCardA4LayoutCore.resolveWatermarkText(
                    watermarkPreset.getSelectedItemPosition(),
                    customWatermarkField.getText().toString());
            final float wmOpacity = OPACITY_VALUES[Math.max(0, Math.min(OPACITY_VALUES.length - 1,
                    opacitySpinner.getSelectedItemPosition()))];
            final float wmAngle = ANGLE_VALUES[Math.max(0, Math.min(ANGLE_VALUES.length - 1,
                    angleSpinner.getSelectedItemPosition()))];
            final int colorIdx = Math.max(0, Math.min(COLOR_VALUES.length - 1,
                    colorSpinner.getSelectedItemPosition()));
            final int wmColor = COLOR_VALUES[colorIdx];
            final boolean whiteWithOutline = (colorIdx == 3);
            final boolean wmTiled = tiledWatermark.isChecked();
            final PdfSecurityCore.WatermarkSpec wmSpec = new PdfSecurityCore.WatermarkSpec(
                    wmText, wmTiled, PdfSecurityCore.POS_CENTER, wmOpacity,
                    wmColor, whiteWithOutline, 0.032f, wmAngle, "");

            // Delete any previously generated but unsaved scratch file before starting a new run.
            File stale = pendingUnsaved[0];
            pendingUnsaved[0] = null;
            if (stale != null && stale.exists()) {
                stale.delete();
            }

            final Cancel cancel = new Cancel();
            host.onCancel(cancel::cancel);
            host.setRunning(true);
            host.show("正在解码并排版正反面照片…");

            host.background(() -> {
                ProcessedSide frontSide = null;
                ProcessedSide backSide = null;
                File prepared = null;
                try {
                    frontSide = processSide("正面", front, edgeIdx, finishIdx, frontManual, layout, cancel);
                    cancel.check();
                    backSide = processSide("反面", back, edgeIdx, finishIdx, backManual, layout, cancel);
                    cancel.check();

                    final String suggestedName;
                    final String mimeType;
                    final String formatSummary;
                    if (formatIdx == 0) {
                        prepared = buildA4Pdf(frontSide, backSide, layout, wmSpec, cancel);
                        suggestedName = "id-card-a4-copy.pdf";
                        mimeType = "application/pdf";
                        formatSummary = String.format(Locale.ROOT,
                                "A4 PDF（%.1f×%.1f mm，单页 1:1 物理尺寸）",
                                layout.pageWidthMm, layout.pageHeightMm);
                    } else {
                        ImgSizing.Format imgFmt = (formatIdx == 2) ? ImgSizing.Format.PNG : ImgSizing.Format.JPEG;
                        int[] canvasSize = IdCardA4LayoutCore.computeCanvasSize(
                                IdCardA4LayoutCore.DEFAULT_EXPORT_DPI, ImageIo.DEFAULT_MAX_PIXELS);
                        prepared = buildA4Image(frontSide, backSide, layout, wmSpec, imgFmt,
                                canvasSize[0], canvasSize[1], cancel);
                        suggestedName = "id-card-a4-copy." + imgFmt.ext;
                        mimeType = ImageCompressTool.mimeOf(imgFmt);
                        formatSummary = String.format(Locale.ROOT,
                                "A4 %s（%d×%d px，约 %d DPI）",
                                ImageIo.formatName(imgFmt), canvasSize[0], canvasSize[1],
                                IdCardA4LayoutCore.effectiveDpi(canvasSize[0]));
                    }

                    long outBytes = prepared.length();
                    StringBuilder sb = new StringBuilder();
                    sb.append("已生成：").append(formatSummary)
                            .append("，").append(SizeFmt.bytes(outBytes)).append("\n");
                    sb.append(String.format(Locale.ROOT, "证件物理尺寸：%.2f×%.2f mm（正反面居中排布）\n",
                            layout.cardWidthMm, layout.cardHeightMm));
                    sb.append("正面：").append(frontSide.report);
                    if (frontSide.rotatedToLandscape) {
                        sb.append("（已自动横置对齐）");
                    }
                    sb.append("\n反面：").append(backSide.report);
                    if (backSide.rotatedToLandscape) {
                        sb.append("（已自动横置对齐）");
                    }
                    sb.append("\n水印：").append(wmSpec.isActive()
                            ? ("「" + wmSpec.text + "」" + (wmSpec.tiled ? "（满页斜向平铺）" : "（居中斜向）"))
                            : "无");

                    final File ready = prepared;
                    final String finalSummary = sb.toString();
                    prepared = null;
                    pendingUnsaved[0] = ready;

                    host.post(() -> {
                        running.set(false);
                        host.setRunning(false);
                        host.show(finalSummary + "\n\n请选择保存位置（原照片不会被修改）。");
                        host.createDocument(suggestedName, mimeType, target -> host.background(() -> {
                            try {
                                MediaIo.publish(host.activity(), target, ready);
                                host.post(() -> host.show(finalSummary + "\n\n已保存：" + suggestedName));
                            } catch (Exception ex) {
                                host.post(() -> host.fail(ex));
                            } finally {
                                if (pendingUnsaved[0] == ready) {
                                    pendingUnsaved[0] = null;
                                }
                                if (ready.exists()) {
                                    ready.delete();
                                }
                            }
                        }));
                    });
                } catch (Cancel.Stop stopped) {
                    host.post(() -> {
                        running.set(false);
                        host.setRunning(false);
                        host.show("已取消，未写出文件。");
                    });
                } catch (Exception ex) {
                    host.post(() -> {
                        running.set(false);
                        host.setRunning(false);
                        host.fail(ex);
                    });
                } finally {
                    if (frontSide != null) {
                        frontSide.recycle();
                    }
                    if (backSide != null) {
                        backSide.recycle();
                    }
                    if (prepared != null && prepared.exists()) {
                        prepared.delete();
                    }
                }
            });
        });

        host.note("提示：打印 PDF 时在打印设置中选择「实际大小 / 100% 缩放」，即可按身份证真实尺寸（85.6×53.98 mm）出纸。");
    }

    private ProcessedSide processSide(String label, Uri uri, int edgeMode, int finishMode,
                                      double[][] manualCorners, IdCardA4LayoutCore.PageLayout layout,
                                      Cancel cancel) throws IOException {
        cancel.check();
        Bitmap decoded = ImageIo.decode(host.activity(), uri, ImageIo.DEFAULT_MAX_PIXELS, true, false, cancel);
        int srcW = decoded.getWidth();
        int srcH = decoded.getHeight();
        int[] pixels = new int[srcW * srcH];
        decoded.getPixels(pixels, 0, srcW, 0, 0, srcW, srcH);
        decoded.recycle();
        cancel.check();

        ScanCore.Quad quad = ScanCore.Quad.whole(srcW, srcH);
        boolean detected = false;
        String edgeReport;
        if (edgeMode == 0 || edgeMode == 1) {
            int[] smallSize = ScanCore.downscaledSize(srcW, srcH, DETECT_EDGE);
            int[] small = ScanCore.downscale(pixels, srcW, srcH, DETECT_EDGE);
            cancel.check();
            ScanCore.Detected found = ScanCore.detectPage(small, smallSize[0], smallSize[1]);
            if (found.found) {
                double k = srcW / (double) smallSize[0];
                quad = found.quad.scaled(k).clampedTo(srcW, srcH);
                detected = true;
                edgeReport = "已识别证件边缘（置信度 " + Math.round(found.confidence * 100) + "%）并拉正";
            } else {
                edgeReport = "未检出清晰边框，已按整幅自适应放入（可改用「手动指定四角」精调）";
            }
            cancel.check();
        } else if (edgeMode == 3) {
            quad = ScanTool.quadFromPercent(manualCorners, srcW, srcH);
            detected = true;
            edgeReport = "已按手动指定四角拉正";
            cancel.check();
        } else {
            edgeReport = "已按整幅自适应放入";
        }

        int outW = srcW;
        int outH = srcH;
        int[] result;
        if (detected) {
            outW = Math.max(16, (int) Math.round(quad.width()));
            outH = Math.max(16, (int) Math.round(quad.height()));
            long outPixels = (long) outW * outH;
            if (outPixels > ImageIo.DEFAULT_MAX_PIXELS) {
                double k = Math.sqrt(ImageIo.DEFAULT_MAX_PIXELS / (double) outPixels);
                outW = Math.max(16, (int) Math.floor(outW * k));
                outH = Math.max(16, (int) Math.floor(outH * k));
            }
            result = ScanCore.warp(pixels, srcW, srcH, quad, outW, outH);
        } else {
            result = pixels;
        }
        pixels = null;
        cancel.check();

        if (edgeMode == 1) {
            result = ScanCore.removeShadow(result, outW, outH, 70);
            cancel.check();
        }

        if (finishMode == 1) {
            result = ScanCore.stretchContrast(result, outW, outH);
            cancel.check();
            result = ScanTool.toGrayOrBilevel(result, false);
        } else if (finishMode == 2) {
            result = ScanCore.stretchContrast(result, outW, outH);
            cancel.check();
            result = ScanTool.toGrayOrBilevel(result, true);
        } else if (finishMode == 3) {
            result = ScanCore.stretchContrast(result, outW, outH);
        }
        cancel.check();

        Bitmap out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888);
        out.setPixels(result, 0, outW, 0, 0, outW, outH);
        result = null;

        boolean rotated = false;
        if (IdCardA4LayoutCore.shouldRotateToLandscape(outW, outH, layout.cardWidthMm, layout.cardHeightMm)) {
            Matrix m = new Matrix();
            m.postRotate(90f);
            Bitmap rotatedBmp = Bitmap.createBitmap(out, 0, 0, out.getWidth(), out.getHeight(), m, true);
            if (rotatedBmp != out) {
                out.recycle();
                out = rotatedBmp;
            }
            rotated = true;
        }
        cancel.check();

        return new ProcessedSide(out, srcW, srcH, rotated, detected, edgeReport);
    }

    private File buildA4Pdf(ProcessedSide front, ProcessedSide back,
                            IdCardA4LayoutCore.PageLayout layout,
                            PdfSecurityCore.WatermarkSpec wmSpec,
                            Cancel cancel) throws IOException {
        File target = MediaIo.scratch(host.activity(), ".pdf");
        List<File> temps = new ArrayList<>();
        Bitmap wmBmp = null;
        PDDocument doc = new PDDocument();
        try {
            cancel.check();
            PDRectangle a4 = PDRectangle.A4;
            PDPage page = new PDPage(a4);
            doc.addPage(page);

            File frontJpg = writeTempJpeg(front.bitmap, 92);
            temps.add(frontJpg);
            cancel.check();

            File backJpg = writeTempJpeg(back.bitmap, 92);
            temps.add(backJpg);
            cancel.check();

            PDImageXObject frontImg;
            try (FileInputStream is = new FileInputStream(frontJpg)) {
                frontImg = JPEGFactory.createFromStream(doc, is);
            }
            PDImageXObject backImg;
            try (FileInputStream is = new FileInputStream(backJpg)) {
                backImg = JPEGFactory.createFromStream(doc, is);
            }
            cancel.check();

            IdCardA4LayoutCore.RectD frontDraw = IdCardA4LayoutCore.fitInside(
                    layout.frontPt, front.bitmap.getWidth(), front.bitmap.getHeight());
            IdCardA4LayoutCore.RectD backDraw = IdCardA4LayoutCore.fitInside(
                    layout.backPt, back.bitmap.getWidth(), back.bitmap.getHeight());

            // Free card bitmaps before optional watermark bitmap allocation to minimize peak RAM.
            front.recycle();
            back.recycle();

            PDImageXObject wmImg = null;
            if (wmSpec != null && wmSpec.isActive()) {
                cancel.check();
                wmBmp = WatermarkRenderer.renderToTransparentBitmap(
                        a4.getWidth(), a4.getHeight(), PDF_WATERMARK_MAX_DIM, wmSpec);
                cancel.check();
                wmImg = LosslessFactory.createFromImage(doc, wmBmp);
            }
            cancel.check();

            try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                cs.drawImage(frontImg,
                        (float) frontDraw.x, (float) frontDraw.y,
                        (float) frontDraw.width, (float) frontDraw.height);
                cs.drawImage(backImg,
                        (float) backDraw.x, (float) backDraw.y,
                        (float) backDraw.width, (float) backDraw.height);
                if (wmImg != null) {
                    cs.drawImage(wmImg, 0f, 0f, a4.getWidth(), a4.getHeight());
                }
            }
            cancel.check();
            doc.save(target);
            return target;
        } catch (IOException | RuntimeException ex) {
            if (target.exists()) {
                target.delete();
            }
            throw ex;
        } finally {
            if (wmBmp != null && !wmBmp.isRecycled()) {
                wmBmp.recycle();
            }
            try {
                doc.close();
            } catch (IOException ignored) {
                // Best-effort close.
            }
            for (File f : temps) {
                if (f != null && f.exists()) {
                    f.delete();
                }
            }
        }
    }

    private File buildA4Image(ProcessedSide front, ProcessedSide back,
                              IdCardA4LayoutCore.PageLayout layout,
                              PdfSecurityCore.WatermarkSpec wmSpec,
                              ImgSizing.Format format,
                              int canvasW, int canvasH,
                              Cancel cancel) throws IOException {
        Bitmap sheet = null;
        File target = MediaIo.scratch(host.activity(), "." + format.ext);
        try {
            cancel.check();
            sheet = Bitmap.createBitmap(canvasW, canvasH, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(sheet);
            canvas.drawColor(Color.WHITE);

            Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);

            IdCardA4LayoutCore.RectD frontFitMm = IdCardA4LayoutCore.fitInside(
                    layout.frontMm, front.bitmap.getWidth(), front.bitmap.getHeight());
            IdCardA4LayoutCore.RectI frontPx = IdCardA4LayoutCore.computePixelPlacement(frontFitMm, canvasW, canvasH);
            canvas.drawBitmap(front.bitmap, null,
                    new Rect(frontPx.left, frontPx.top, frontPx.right, frontPx.bottom), paint);
            front.recycle();
            cancel.check();

            IdCardA4LayoutCore.RectD backFitMm = IdCardA4LayoutCore.fitInside(
                    layout.backMm, back.bitmap.getWidth(), back.bitmap.getHeight());
            IdCardA4LayoutCore.RectI backPx = IdCardA4LayoutCore.computePixelPlacement(backFitMm, canvasW, canvasH);
            canvas.drawBitmap(back.bitmap, null,
                    new Rect(backPx.left, backPx.top, backPx.right, backPx.bottom), paint);
            back.recycle();
            cancel.check();

            if (wmSpec != null && wmSpec.isActive()) {
                WatermarkRenderer.drawWatermark(canvas, canvasW, canvasH, wmSpec);
            }
            cancel.check();

            byte[] encoded = ImageIo.encodeFlattened(sheet, format, 92);
            cancel.check();
            try (FileOutputStream os = new FileOutputStream(target)) {
                os.write(encoded);
            }
            return target;
        } catch (IOException | RuntimeException ex) {
            if (target.exists()) {
                target.delete();
            }
            throw ex;
        } finally {
            if (sheet != null && !sheet.isRecycled()) {
                sheet.recycle();
            }
        }
    }

    private File writeTempJpeg(Bitmap bitmap, int quality) throws IOException {
        File jpeg = MediaIo.scratch(host.activity(), ".jpg");
        try {
            byte[] bytes = ImageIo.encodeFlattened(bitmap, ImgSizing.Format.JPEG, quality);
            try (FileOutputStream os = new FileOutputStream(jpeg)) {
                os.write(bytes);
            }
            return jpeg;
        } catch (IOException | RuntimeException ex) {
            if (jpeg.exists()) {
                jpeg.delete();
            }
            throw ex;
        }
    }
}
