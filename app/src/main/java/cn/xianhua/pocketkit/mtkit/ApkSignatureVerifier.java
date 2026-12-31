package cn.xianhua.pocketkit.mtkit;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.RSAPublicKey;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 纯 Java APK 签名方案（V1 JAR 签名 + V2 / V3 / V3.1 APK Signing Block）解析与 X.509 证书指纹提取器。
 * 直接从 ZIP 文件尾部定位 EOCD 与 "APK Sig Block 42"，无需隐藏 API 即可在 minSdk 26 上精准识别签名版本与证书指纹。
 */
public final class ApkSignatureVerifier {
    private static final int ZIP_EOCD_MAGIC = 0x06054b50;
    private static final String APK_SIG_BLOCK_MAGIC = "APK Sig Block 42";
    private static final int APK_SIG_SCHEME_V2_ID = 0x7109871a;
    private static final int APK_SIG_SCHEME_V3_ID = 0xf05368c0;
    private static final int APK_SIG_SCHEME_V31_ID = 0x1b93ad61;
    private static final long MAX_SIG_BLOCK_BYTES = 32L * 1024 * 1024;

    private ApkSignatureVerifier() {}

    /** 单张签名证书的结构化信息 */
    public static final class CertInfo {
        public final String subject;
        public final String issuer;
        public final String serialHex;
        public final String sigAlgorithm;
        public final String keyAlgorithm;
        public final String validFrom;
        public final String validUntil;
        public final String md5Colon;
        public final String sha1Colon;
        public final String sha256Colon;
        public final String sha256Plain;

        CertInfo(String subject, String issuer, String serialHex, String sigAlgorithm,
                 String keyAlgorithm, String validFrom, String validUntil,
                 String md5Colon, String sha1Colon, String sha256Colon, String sha256Plain) {
            this.subject = subject;
            this.issuer = issuer;
            this.serialHex = serialHex;
            this.sigAlgorithm = sigAlgorithm;
            this.keyAlgorithm = keyAlgorithm;
            this.validFrom = validFrom;
            this.validUntil = validUntil;
            this.md5Colon = md5Colon;
            this.sha1Colon = sha1Colon;
            this.sha256Colon = sha256Colon;
            this.sha256Plain = sha256Plain;
        }
    }

    /** APK 整体签名报告 */
    public static final class SignatureReport {
        public final boolean hasV1;
        public final boolean hasV2;
        public final boolean hasV3;
        public final boolean hasV31;
        public final List<CertInfo> certificates;
        public final String note;

        SignatureReport(boolean hasV1, boolean hasV2, boolean hasV3, boolean hasV31,
                        List<CertInfo> certificates, String note) {
            this.hasV1 = hasV1;
            this.hasV2 = hasV2;
            this.hasV3 = hasV3;
            this.hasV31 = hasV31;
            this.certificates = certificates;
            this.note = note;
        }

        /** 返回如 "V1 + V2 + V3" 或 "未检测到签名" 的简洁标签 */
        public String schemeSummary() {
            List<String> parts = new ArrayList<>(4);
            if (hasV1) parts.add("V1 (JAR)");
            if (hasV2) parts.add("V2");
            if (hasV3) parts.add("V3");
            if (hasV31) parts.add("V3.1");
            return parts.isEmpty() ? "未检测到标准签名" : String.join(" + ", parts);
        }
    }

    /**
     * 解析指定本地 APK 文件的签名方案与证书详情（仅用于展示与诊断）。
     *
     * <p>注意：此方法只解析签名块与证书元数据，不会对归档字节执行密码学签名验签。
     * 安全校验（如工具包安装）必须使用 {@link cn.xianhua.pocketkit.pack.PackSignatureVerifier#verify}。
     */
    public static SignatureReport inspect(File apkFile) {
        boolean v1 = false;
        boolean v2 = false;
        boolean v3 = false;
        boolean v31 = false;
        Map<String, CertInfo> uniqueCerts = new LinkedHashMap<>();
        StringBuilder notes = new StringBuilder();

        // 1. 解析 APK Signing Block (V2 / V3 / V3.1)
        try (RandomAccessFile raf = new RandomAccessFile(apkFile, "r")) {
            long centralDirOffset = findCentralDirectoryOffset(raf);
            if (centralDirOffset >= 32) {
                ByteBuffer footer = readBytes(raf, centralDirOffset - 24, 24);
                long sizeInFooter = footer.getLong(0);
                byte[] magicBytes = new byte[16];
                footer.position(8);
                footer.get(magicBytes);
                String magic = new String(magicBytes, StandardCharsets.US_ASCII);
                if (APK_SIG_BLOCK_MAGIC.equals(magic)
                        && sizeInFooter >= 24
                        && sizeInFooter <= MAX_SIG_BLOCK_BYTES
                        && centralDirOffset - 8 - sizeInFooter >= 0) {
                    long blockStart = centralDirOffset - 8 - sizeInFooter;
                    ByteBuffer block = readBytes(raf, blockStart, (int) (sizeInFooter + 8));
                    long sizeInHeader = block.getLong(0);
                    if (sizeInHeader == sizeInFooter) {
                        int pairsPos = 8;
                        int pairsEnd = (int) (sizeInFooter - 16); // 扣除末尾 8 字节 size2 + 16 字节 magic 后的末尾偏移
                        pairsEnd = Math.min(pairsEnd, block.capacity() - 24);
                        CertificateFactory cf = CertificateFactory.getInstance("X.509");
                        while (pairsPos + 12 <= pairsEnd) {
                            long pairLen = block.getLong(pairsPos);
                            pairsPos += 8;
                            if (pairLen < 4 || pairLen > pairsEnd - pairsPos) {
                                break;
                            }
                            int id = block.getInt(pairsPos);
                            int valStart = pairsPos + 4;
                            int valLen = (int) (pairLen - 4);
                            if (id == APK_SIG_SCHEME_V2_ID) {
                                v2 = true;
                                extractSchemeCerts(block, valStart, valLen, false, cf, uniqueCerts);
                            } else if (id == APK_SIG_SCHEME_V3_ID) {
                                v3 = true;
                                extractSchemeCerts(block, valStart, valLen, true, cf, uniqueCerts);
                            } else if (id == APK_SIG_SCHEME_V31_ID) {
                                v31 = true;
                                extractSchemeCerts(block, valStart, valLen, true, cf, uniqueCerts);
                            }
                            pairsPos += (int) pairLen;
                        }
                    }
                }
            }
        } catch (Exception ex) {
            notes.append("V2/V3 签名块扫描备注：").append(ex.getMessage()).append('\n');
        }

        // 2. 解析 META-INF V1 签名文件与 PKCS#7 证书块
        try (ZipFile zf = new ZipFile(apkFile)) {
            boolean hasSf = false;
            List<ZipEntry> certBlockEntries = new ArrayList<>();
            Enumeration<? extends ZipEntry> entries = zf.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory()) continue;
                String upper = entry.getName().toUpperCase(Locale.ROOT);
                if (!upper.startsWith("META-INF/") || upper.indexOf('/', 9) >= 0) continue;
                if (upper.endsWith(".SF")) {
                    hasSf = true;
                } else if (upper.endsWith(".RSA") || upper.endsWith(".DSA") || upper.endsWith(".EC")) {
                    certBlockEntries.add(entry);
                }
            }
            if (!certBlockEntries.isEmpty() && hasSf) {
                v1 = true;
            }
            if (!certBlockEntries.isEmpty()) {
                CertificateFactory cf = CertificateFactory.getInstance("X.509");
                for (ZipEntry entry : certBlockEntries) {
                    if (entry.getSize() > 4 * 1024 * 1024) continue;
                    try (InputStream in = zf.getInputStream(entry)) {
                        Collection<? extends Certificate> certs = cf.generateCertificates(in);
                        if (certs != null) {
                            for (Certificate c : certs) {
                                if (c instanceof X509Certificate) {
                                    CertInfo info = buildCertInfo((X509Certificate) c);
                                    uniqueCerts.putIfAbsent(info.sha256Plain, info);
                                }
                            }
                        }
                    } catch (Exception ignored) {
                    }
                }
            }
        } catch (Exception ex) {
            notes.append("V1 签名扫描备注：").append(ex.getMessage());
        }

        return new SignatureReport(v1, v2, v3, v31, new ArrayList<>(uniqueCerts.values()), notes.toString().trim());
    }

    /**
     * 解析 V2 或 V3 签名块内的 Signers 列表并提取叶子签名证书：
     * V2 Signer: signedData (digests, certificates, additionalAttributes), signatures, publicKey
     * V3 Signer: signedData (digests, certificates, minSdk, maxSdk, additionalAttributes), minSdk, maxSdk, signatures, publicKey
     */
    private static void extractSchemeCerts(ByteBuffer block, int start, int len, boolean ignoredV3Flag,
                                           CertificateFactory cf, Map<String, CertInfo> sink) {
        try {
            ByteBuffer slice = slice(block, start, len);
            ByteBuffer signers = getLengthPrefixedSlice(slice);
            while (signers.hasRemaining()) {
                ByteBuffer signer = getLengthPrefixedSlice(signers);
                ByteBuffer signedData = getLengthPrefixedSlice(signer);
                getLengthPrefixedSlice(signedData); // 跳过 digests 列表
                ByteBuffer certificates = getLengthPrefixedSlice(signedData);
                if (certificates.hasRemaining()) {
                    // 第一个证书即当前 Signer 的主签名者证书
                    ByteBuffer certBytesBuf = getLengthPrefixedSlice(certificates);
                    byte[] der = new byte[certBytesBuf.remaining()];
                    certBytesBuf.get(der);
                    Certificate c = cf.generateCertificate(new ByteArrayInputStream(der));
                    if (c instanceof X509Certificate) {
                        CertInfo info = buildCertInfo((X509Certificate) c, der);
                        sink.putIfAbsent(info.sha256Plain, info);
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }

    private static CertInfo buildCertInfo(X509Certificate cert) throws Exception {
        return buildCertInfo(cert, cert.getEncoded());
    }

    private static CertInfo buildCertInfo(X509Certificate cert, byte[] encodedBytes) throws Exception {
        byte[] md5 = MessageDigest.getInstance("MD5").digest(encodedBytes);
        byte[] sha1 = MessageDigest.getInstance("SHA-1").digest(encodedBytes);
        byte[] sha256 = MessageDigest.getInstance("SHA-256").digest(encodedBytes);

        PublicKey pub = cert.getPublicKey();
        String keyDesc = pub == null ? "未知" : pub.getAlgorithm();
        if (pub instanceof RSAPublicKey) {
            keyDesc = "RSA (" + ((RSAPublicKey) pub).getModulus().bitLength() + " 位)";
        } else if (pub instanceof ECPublicKey) {
            int bits = ((ECPublicKey) pub).getParams().getOrder().bitLength();
            keyDesc = "ECDSA (" + bits + " 位)";
        }

        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT);
        String from = cert.getNotBefore() == null ? "未知" : fmt.format(cert.getNotBefore());
        String until = cert.getNotAfter() == null ? "未知" : fmt.format(cert.getNotAfter());

        return new CertInfo(
                cert.getSubjectX500Principal() != null ? cert.getSubjectX500Principal().getName() : String.valueOf(cert.getSubjectDN()),
                cert.getIssuerX500Principal() != null ? cert.getIssuerX500Principal().getName() : String.valueOf(cert.getIssuerDN()),
                cert.getSerialNumber() == null ? "未知" : cert.getSerialNumber().toString(16).toUpperCase(Locale.ROOT),
                cert.getSigAlgName() == null ? "未知" : cert.getSigAlgName(),
                keyDesc,
                from,
                until,
                hexColon(md5),
                hexColon(sha1),
                hexColon(sha256),
                hexPlain(sha256)
        );
    }

    /** 从 ZIP 文件末尾逆向查找 End of Central Directory (EOCD) 并返回 Central Directory 起始偏移 */
    private static long findCentralDirectoryOffset(RandomAccessFile raf) throws IOException {
        long fileLen = raf.length();
        if (fileLen < 22) return -1L;
        int maxScan = (int) Math.min(fileLen, 22L + 65535L);
        long scanStart = fileLen - maxScan;
        ByteBuffer tail = readBytes(raf, scanStart, maxScan);
        for (int pos = maxScan - 22; pos >= 0; pos--) {
            if (tail.getInt(pos) == ZIP_EOCD_MAGIC) {
                int commentLen = tail.getShort(pos + 20) & 0xFFFF;
                if (pos + 22 + commentLen == maxScan) {
                    return tail.getInt(pos + 16) & 0xFFFFFFFFL;
                }
            }
        }
        return -1L;
    }

    private static ByteBuffer readBytes(RandomAccessFile raf, long offset, int length) throws IOException {
        byte[] buf = new byte[length];
        raf.seek(offset);
        raf.readFully(buf);
        return ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN);
    }

    private static ByteBuffer slice(ByteBuffer source, int offset, int length) throws IOException {
        if (offset < 0 || length < 0 || offset + length > source.capacity()) {
            throw new IOException("签名块切片越界");
        }
        ByteBuffer dup = source.duplicate();
        dup.position(offset);
        dup.limit(offset + length);
        return dup.slice().order(ByteOrder.LITTLE_ENDIAN);
    }

    private static ByteBuffer getLengthPrefixedSlice(ByteBuffer source) throws IOException {
        if (source.remaining() < 4) {
            throw new IOException("签名块长度前缀不足 4 字节");
        }
        int len = source.getInt();
        if (len < 0 || len > source.remaining()) {
            throw new IOException("签名块子段长度超出剩余边界：" + len);
        }
        int pos = source.position();
        ByteBuffer sub = source.duplicate();
        sub.position(pos);
        sub.limit(pos + len);
        source.position(pos + len);
        return sub.slice().order(ByteOrder.LITTLE_ENDIAN);
    }

    static String hexColon(byte[] data) {
        StringBuilder sb = new StringBuilder(data.length * 3);
        for (int i = 0; i < data.length; i++) {
            if (i > 0) sb.append(':');
            sb.append(String.format(Locale.ROOT, "%02X", data[i] & 0xFF));
        }
        return sb.toString();
    }

    static String hexPlain(byte[] data) {
        StringBuilder sb = new StringBuilder(data.length * 2);
        for (byte b : data) {
            sb.append(String.format(Locale.ROOT, "%02x", b & 0xFF));
        }
        return sb.toString();
    }
}
