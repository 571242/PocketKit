package cn.xianhua.pocketkit.stamp;

import android.graphics.Bitmap;

import com.tom_roush.pdfbox.contentstream.operator.Operator;
import com.tom_roush.pdfbox.cos.COSName;
import com.tom_roush.pdfbox.pdfparser.PDFStreamParser;
import com.tom_roush.pdfbox.pdfwriter.ContentStreamWriter;
import com.tom_roush.pdfbox.pdmodel.PDDocument;
import com.tom_roush.pdfbox.pdmodel.PDDocumentInformation;
import com.tom_roush.pdfbox.pdmodel.PDPage;
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream;
import com.tom_roush.pdfbox.pdmodel.PDResources;
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle;
import com.tom_roush.pdfbox.pdmodel.common.PDStream;
import com.tom_roush.pdfbox.pdmodel.encryption.AccessPermission;
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException;
import com.tom_roush.pdfbox.pdmodel.encryption.StandardProtectionPolicy;
import com.tom_roush.pdfbox.pdmodel.graphics.PDXObject;
import com.tom_roush.pdfbox.pdmodel.graphics.blend.BlendMode;
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory;
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject;
import com.tom_roush.pdfbox.pdmodel.graphics.state.PDExtendedGraphicsState;
import com.tom_roush.pdfbox.pdmodel.interactive.digitalsignature.PDSignature;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Offline PDFBox-Android operations for StampStudio:
 * - AES-128 / AES-256 password encryption with granular permissions
 * - Password-authenticated PDF unlocking (non-destructive copy)
 * - Tagged stamp, signature, and text watermark embedding (Chinese/English via Canvas Bitmap)
 * - PDF inspection, digital signature & PocketKit metadata verification
 * - Embedded stamp/signature/image XObject extraction
 * - Clean removal of PocketKit marked-content stamp & watermark layers
 */
public final class PdfStampOps {

    private static final int WATERMARK_MAX_DIM = 1200;

    public static final class ExtractedImageRef {
        public final int pageIndex;
        public final String resourceName;
        public final int width;
        public final int height;
        public final boolean hasAlpha;

        public ExtractedImageRef(int pageIndex, String resourceName, int width, int height, boolean hasAlpha) {
            this.pageIndex = pageIndex;
            this.resourceName = resourceName;
            this.width = width;
            this.height = height;
            this.hasAlpha = hasAlpha;
        }
    }

    public static final class SignatureSummary {
        public final String name;
        public final String filter;
        public final String subFilter;
        public final String reason;
        public final String signTime;

        public SignatureSummary(String name, String filter, String subFilter, String reason, String signTime) {
            this.name = name;
            this.filter = filter;
            this.subFilter = subFilter;
            this.reason = reason;
            this.signTime = signTime;
        }
    }

    public static final class InspectionReport {
        public final boolean encrypted;
        public final int pageCount;
        public final String fileSha256;
        public final String title;
        public final String author;
        public final String producer;
        public final int pocketKitStampLayers;
        public final int pocketKitWatermarkLayers;
        public final PdfSecurityCore.StampMeta pocketKitMeta;
        public final boolean pocketKitLayersMatchMeta;
        public final List<SignatureSummary> signatures;
        public final List<ExtractedImageRef> embeddedImages;

        public InspectionReport(boolean encrypted, int pageCount, String fileSha256,
                                String title, String author, String producer,
                                int pocketKitStampLayers, int pocketKitWatermarkLayers,
                                PdfSecurityCore.StampMeta pocketKitMeta, boolean pocketKitLayersMatchMeta,
                                List<SignatureSummary> signatures, List<ExtractedImageRef> embeddedImages) {
            this.encrypted = encrypted;
            this.pageCount = pageCount;
            this.fileSha256 = fileSha256;
            this.title = title;
            this.author = author;
            this.producer = producer;
            this.pocketKitStampLayers = pocketKitStampLayers;
            this.pocketKitWatermarkLayers = pocketKitWatermarkLayers;
            this.pocketKitMeta = pocketKitMeta;
            this.pocketKitLayersMatchMeta = pocketKitLayersMatchMeta;
            this.signatures = signatures;
            this.embeddedImages = embeddedImages;
        }
    }

    public static final class RemoveResult {
        public final int removedBlocks;
        public final int modifiedPages;

        public RemoveResult(int removedBlocks, int modifiedPages) {
            this.removedBlocks = removedBlocks;
            this.modifiedPages = modifiedPages;
        }
    }

    private PdfStampOps() { }

    /** Encrypts {@code input} using AES-128 or AES-256 and saves to {@code output}. */
    public static void encryptPdf(File input, File output, String openPassword,
                                  PdfSecurityCore.EncryptOptions opts) throws IOException {
        try (PDDocument doc = loadDocument(input, openPassword)) {
            applyProtection(doc, opts);
            doc.save(output);
        }
    }

    /** Unlocks an encrypted PDF with {@code password} and writes an unprotected copy to {@code output}. */
    public static int unlockPdf(File input, File output, String password) throws IOException {
        try (PDDocument doc = loadDocument(input, password)) {
            int pages = doc.getNumberOfPages();
            doc.setAllSecurityToBeRemoved(true);
            doc.save(output);
            return pages;
        }
    }

    /**
     * Applies placed stamps/signatures and optional text watermark onto {@code input}, writing to
     * {@code output}. Each added overlay is wrapped in a PDF Marked Content block
     * ({@code /PocketKitStamp} or {@code /PocketKitWatermark}) so it can later be verified or removed.
     * Optionally encrypts the output if {@code encryptOpts != null}.
     */
    public static void applyStampsAndWatermarkToPdf(
            File input,
            File output,
            String openPassword,
            List<StampComposeView.PlacedStamp> stamps,
            PdfSecurityCore.WatermarkSpec watermark,
            PdfSecurityCore.EncryptOptions encryptOpts) throws IOException {
        try (PDDocument doc = loadDocument(input, openPassword)) {
            int total = doc.getNumberOfPages();
            if (total <= 0) throw new IOException("这份 PDF 没有页面");

            List<String> stampLabels = new ArrayList<>();
            int appliedStamps = 0;

            if (stamps != null) {
                for (StampComposeView.PlacedStamp s : stamps) {
                    if (s.pageIndex < 0 || s.pageIndex >= total || s.bitmap == null || s.bitmap.isRecycled()) continue;
                    PDPage page = doc.getPage(s.pageIndex);
                    PDRectangle box = page.getCropBox() != null ? page.getCropBox() : page.getMediaBox();
                    int rot = page.getRotation();
                    boolean swapped = rot == 90 || rot == 270;
                    float displayW = swapped ? box.getHeight() : box.getWidth();
                    float displayH = swapped ? box.getWidth() : box.getHeight();
                    float hNorm = s.heightNorm(displayW / Math.max(1f, displayH));
                    StampPdfMath.PdfPlacement placement = StampPdfMath.toPdfUserSpace(
                            box.getLowerLeftX(), box.getLowerLeftY(), box.getWidth(), box.getHeight(),
                            rot, s.cxNorm, s.cyNorm, s.wNorm, hNorm, s.rotationDeg);
                    float[] m = StampPdfMath.unitImageMatrix(placement);

                    PDImageXObject pdImage = LosslessFactory.createFromImage(doc, s.bitmap);
                    PDExtendedGraphicsState gs = new PDExtendedGraphicsState();
                    gs.setNonStrokingAlphaConstant(Math.max(0.05f, Math.min(1f, s.alpha)));
                    if (s.multiply) gs.setBlendMode(BlendMode.MULTIPLY);

                    try (PDPageContentStream cs = new PDPageContentStream(
                            doc, page, PDPageContentStream.AppendMode.APPEND, true, true)) {
                        cs.beginMarkedContent(COSName.getPDFName(PdfSecurityCore.TAG_STAMP));
                        cs.saveGraphicsState();
                        cs.setGraphicsStateParameters(gs);
                        cs.transform(new com.tom_roush.pdfbox.util.Matrix(m[0], m[1], m[2], m[3], m[4], m[5]));
                        cs.drawImage(pdImage, 0f, 0f, 1f, 1f);
                        cs.restoreGraphicsState();
                        cs.endMarkedContent();
                    }
                    appliedStamps++;
                    if (s.label != null && !s.label.trim().isEmpty()) {
                        stampLabels.add(s.label.trim());
                    }
                }
            }

            int watermarkPages = 0;
            if (watermark != null && watermark.isActive()) {
                List<Integer> targetPages = PdfSecurityCore.parsePageRanges(watermark.pageRangeSpec, total);
                for (int pageIndex : targetPages) {
                    PDPage page = doc.getPage(pageIndex);
                    PDRectangle box = page.getCropBox() != null ? page.getCropBox() : page.getMediaBox();
                    int rot = page.getRotation();
                    boolean swapped = rot == 90 || rot == 270;
                    float displayW = swapped ? box.getHeight() : box.getWidth();
                    float displayH = swapped ? box.getWidth() : box.getHeight();
                    Bitmap wmBmp = WatermarkRenderer.renderToTransparentBitmap(
                            displayW, displayH, WATERMARK_MAX_DIM, watermark);
                    try {
                        PDImageXObject pdWm = LosslessFactory.createFromImage(doc, wmBmp);
                        StampPdfMath.PdfPlacement placement = StampPdfMath.toPdfUserSpace(
                                box.getLowerLeftX(), box.getLowerLeftY(), box.getWidth(), box.getHeight(),
                                rot, 0.5f, 0.5f, 1f, 1f, 0f);
                        float[] m = StampPdfMath.unitImageMatrix(placement);

                        try (PDPageContentStream cs = new PDPageContentStream(
                                doc, page, PDPageContentStream.AppendMode.APPEND, true, true)) {
                            cs.beginMarkedContent(COSName.getPDFName(PdfSecurityCore.TAG_WATERMARK));
                            cs.saveGraphicsState();
                            cs.transform(new com.tom_roush.pdfbox.util.Matrix(m[0], m[1], m[2], m[3], m[4], m[5]));
                            cs.drawImage(pdWm, 0f, 0f, 1f, 1f);
                            cs.restoreGraphicsState();
                            cs.endMarkedContent();
                        }
                        watermarkPages++;
                    } finally {
                        if (!wmBmp.isRecycled()) wmBmp.recycle();
                    }
                }
            }

            if (appliedStamps > 0 || watermarkPages > 0) {
                String srcSha = PdfSecurityCore.sha256Hex(input);
                PdfSecurityCore.StampMeta meta = new PdfSecurityCore.StampMeta(
                        1,
                        System.currentTimeMillis(),
                        stampLabels,
                        watermark != null && watermark.isActive() ? watermark.text : "",
                        appliedStamps,
                        watermarkPages,
                        srcSha);
                PDDocumentInformation info = doc.getDocumentInformation();
                if (info == null) info = new PDDocumentInformation();
                info.setCustomMetadataValue(PdfSecurityCore.PDF_META_KEY, meta.toAsciiJson());
                doc.setDocumentInformation(info);
            }

            if (encryptOpts != null) {
                applyProtection(doc, encryptOpts);
            }
            doc.save(output);
        }
    }

    /** Inspects PDF security, digital signatures, PocketKit layers/metadata, and embedded images. */
    public static InspectionReport inspectPdf(File input, String password) throws IOException {
        String sha = PdfSecurityCore.sha256Hex(input);
        try (PDDocument doc = loadDocument(input, password)) {
            boolean encrypted = doc.isEncrypted();
            int pageCount = doc.getNumberOfPages();
            PDDocumentInformation info = doc.getDocumentInformation();
            String title = info != null && info.getTitle() != null ? info.getTitle() : "";
            String author = info != null && info.getAuthor() != null ? info.getAuthor() : "";
            String producer = info != null && info.getProducer() != null ? info.getProducer() : "";
            String rawMeta = info != null ? info.getCustomMetadataValue(PdfSecurityCore.PDF_META_KEY) : null;
            PdfSecurityCore.StampMeta meta = PdfSecurityCore.StampMeta.fromAsciiJson(rawMeta);

            List<SignatureSummary> sigs = new ArrayList<>();
            SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA);
            for (PDSignature sig : doc.getSignatureDictionaries()) {
                Calendar cal = sig.getSignDate();
                String dateStr = cal != null ? fmt.format(cal.getTime()) : "";
                sigs.add(new SignatureSummary(
                        nonNull(sig.getName()),
                        nonNull(sig.getFilter()),
                        nonNull(sig.getSubFilter()),
                        nonNull(sig.getReason()),
                        dateStr));
            }

            int stampLayers = 0;
            int wmLayers = 0;
            List<ExtractedImageRef> images = new ArrayList<>();
            for (int p = 0; p < pageCount; p++) {
                PDPage page = doc.getPage(p);
                List<PdfSecurityCore.StreamToken> tokens = parsePageTokens(page);
                Map<String, Integer> counts = PdfSecurityCore.countMarkedContentTags(tokens);
                stampLayers += counts.getOrDefault(PdfSecurityCore.TAG_STAMP, 0);
                wmLayers += counts.getOrDefault(PdfSecurityCore.TAG_WATERMARK, 0);

                PDResources resources = page.getResources();
                if (resources != null) {
                    for (COSName name : resources.getXObjectNames()) {
                        try {
                            PDXObject xo = resources.getXObject(name);
                            if (xo instanceof PDImageXObject) {
                                PDImageXObject img = (PDImageXObject) xo;
                                boolean hasAlpha = img.getSoftMask() != null || img.isStencil();
                                images.add(new ExtractedImageRef(
                                        p, name.getName(), img.getWidth(), img.getHeight(), hasAlpha));
                            }
                        } catch (Exception ignored) { }
                    }
                }
            }

            boolean matchesMeta = meta != null
                    && stampLayers >= meta.stampCount
                    && wmLayers >= meta.watermarkPageCount;

            return new InspectionReport(
                    encrypted, pageCount, sha, title, author, producer,
                    stampLayers, wmLayers, meta, matchesMeta,
                    Collections.unmodifiableList(sigs),
                    Collections.unmodifiableList(images));
        }
    }

    /** Extracts a single embedded image XObject from {@code pageIndex} as an ARGB Bitmap. */
    public static Bitmap extractPdfImage(File input, String password, int pageIndex, String resourceName) throws IOException {
        try (PDDocument doc = loadDocument(input, password)) {
            if (pageIndex < 0 || pageIndex >= doc.getNumberOfPages()) {
                throw new IOException("页码超出范围");
            }
            PDPage page = doc.getPage(pageIndex);
            PDResources res = page.getResources();
            if (res == null) throw new IOException("该页不包含图片资源");
            PDXObject xo = res.getXObject(COSName.getPDFName(resourceName));
            if (!(xo instanceof PDImageXObject)) {
                throw new IOException("指定资源不是图片：" + resourceName);
            }
            Bitmap bmp = ((PDImageXObject) xo).getImage();
            if (bmp == null) throw new IOException("无法解码该图片对象");
            return bmp.getConfig() == Bitmap.Config.ARGB_8888 ? bmp : bmp.copy(Bitmap.Config.ARGB_8888, false);
        }
    }

    /**
     * Removes PocketKit marked-content stamp and/or watermark layers from every page of {@code input}
     * and writes the cleaned PDF to {@code output}. Preserves all non-PocketKit content streams.
     */
    public static RemoveResult removeMarkedLayersFromPdf(
            File input, File output, String password,
            boolean removeStamps, boolean removeWatermarks) throws IOException {
        Set<String> tags = new HashSet<>();
        if (removeStamps) tags.add(PdfSecurityCore.TAG_STAMP);
        if (removeWatermarks) tags.add(PdfSecurityCore.TAG_WATERMARK);
        if (tags.isEmpty()) return new RemoveResult(0, 0);

        try (PDDocument doc = loadDocument(input, password)) {
            int totalRemoved = 0;
            int modifiedPages = 0;
            for (int p = 0; p < doc.getNumberOfPages(); p++) {
                PDPage page = doc.getPage(p);
                List<PdfSecurityCore.StreamToken> tokens = parsePageTokens(page);
                PdfSecurityCore.FilterResult filtered = PdfSecurityCore.stripMarkedContent(tokens, tags);
                if (filtered.removedBlocks > 0) {
                    PDStream newStream = new PDStream(doc);
                    try (OutputStream out = newStream.createOutputStream(COSName.FLATE_DECODE)) {
                        ContentStreamWriter writer = new ContentStreamWriter(out);
                        writer.writeTokens(filtered.keptRawTokens);
                    }
                    page.setContents(newStream);
                    totalRemoved += filtered.removedBlocks;
                    modifiedPages++;
                }
            }
            if (totalRemoved > 0) {
                PDDocumentInformation info = doc.getDocumentInformation();
                if (info != null) {
                    info.setCustomMetadataValue(PdfSecurityCore.PDF_META_KEY, null);
                }
            }
            if (doc.isEncrypted()) {
                doc.setAllSecurityToBeRemoved(true);
            }
            doc.save(output);
            return new RemoveResult(totalRemoved, modifiedPages);
        }
    }

    private static PDDocument loadDocument(File file, String password) throws IOException {
        try {
            if (password != null && !password.isEmpty()) {
                return PDDocument.load(file, password);
            }
            return PDDocument.load(file);
        } catch (InvalidPasswordException ex) {
            if (password == null || password.isEmpty()) {
                throw new IOException("该 PDF 已加密，请先输入打开密码", ex);
            }
            throw new IOException("密码错误，无法解密该 PDF", ex);
        }
    }

    private static void applyProtection(PDDocument doc, PdfSecurityCore.EncryptOptions opts) throws IOException {
        AccessPermission ap = new AccessPermission();
        ap.setCanPrint(opts.allowPrint);
        ap.setCanPrintDegraded(opts.allowPrint);
        ap.setCanExtractContent(opts.allowCopy);
        ap.setCanExtractForAccessibility(opts.allowCopy);
        ap.setCanModify(opts.allowModify);
        ap.setCanModifyAnnotations(opts.allowModify);
        ap.setCanFillInForm(opts.allowModify);
        ap.setCanAssembleDocument(opts.allowModify);

        StandardProtectionPolicy spp = new StandardProtectionPolicy(
                opts.ownerPassword, opts.userPassword, ap);
        spp.setEncryptionKeyLength(opts.keyLengthBits);
        spp.setPreferAES(true);
        doc.protect(spp);
    }

    private static List<PdfSecurityCore.StreamToken> parsePageTokens(PDPage page) throws IOException {
        PDFStreamParser parser = new PDFStreamParser(page);
        parser.parse();
        List<Object> raw = parser.getTokens();
        List<PdfSecurityCore.StreamToken> out = new ArrayList<>(raw.size());
        for (Object obj : raw) {
            if (obj instanceof Operator) {
                out.add(new PdfSecurityCore.StreamToken(true, ((Operator) obj).getName(), null, obj));
            } else if (obj instanceof COSName) {
                out.add(new PdfSecurityCore.StreamToken(false, null, ((COSName) obj).getName(), obj));
            } else {
                out.add(new PdfSecurityCore.StreamToken(false, null, null, obj));
            }
        }
        return out;
    }

    private static String nonNull(String s) {
        return s == null ? "" : s;
    }
}
