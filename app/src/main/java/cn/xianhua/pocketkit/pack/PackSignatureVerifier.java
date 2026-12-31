package cn.xianhua.pocketkit.pack;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.AlgorithmParameters;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.MGF1ParameterSpec;
import java.security.spec.PSSParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Cryptographic APK Signature Scheme v2/v3 and V1 JAR verifier with certificate pinning.
 *
 * <p>Unlike {@code ApkSignatureVerifier.inspect(File)} (which only parses metadata for display),
 * this verifier cryptographically validates digital signatures and whole-file/entry digests
 * before trusting any signing certificate.
 */
public final class PackSignatureVerifier {
    private static final int ZIP_EOCD_MAGIC = 0x06054b50;
    private static final int ZIP64_EOCD_LOCATOR_MAGIC = 0x07064b50;
    private static final String APK_SIG_BLOCK_MAGIC = "APK Sig Block 42";
    private static final int APK_SIG_SCHEME_V2_ID = 0x7109871a;
    private static final int APK_SIG_SCHEME_V3_ID = 0xf05368c0;
    private static final long MAX_SIG_BLOCK_BYTES = 32L * 1024 * 1024;
    private static final int CHUNK_SIZE_BYTES = 1024 * 1024;

    // Standard APK Signature Scheme v2/v3 signature algorithm IDs
    private static final int SIG_RSA_PSS_WITH_SHA256 = 0x0101;
    private static final int SIG_RSA_PSS_WITH_SHA512 = 0x0102;
    private static final int SIG_RSA_PKCS1_V1_5_WITH_SHA256 = 0x0103;
    private static final int SIG_RSA_PKCS1_V1_5_WITH_SHA512 = 0x0104;
    private static final int SIG_ECDSA_WITH_SHA256 = 0x0201;
    private static final int SIG_ECDSA_WITH_SHA512 = 0x0202;
    private static final int SIG_DSA_WITH_SHA256 = 0x0301;

    private static final int CONTENT_DIGEST_CHUNKED_SHA256 = 1;
    private static final int CONTENT_DIGEST_CHUNKED_SHA512 = 2;

    private PackSignatureVerifier() { }

    public enum Scheme {
        V3,
        V2,
        V1_JAR
    }

    public static final class VerificationResult {
        public final Scheme scheme;
        public final List<String> verifiedCertSha256Hex;

        VerificationResult(Scheme scheme, List<String> verifiedCertSha256Hex) {
            this.scheme = scheme;
            this.verifiedCertSha256Hex = Collections.unmodifiableList(verifiedCertSha256Hex);
        }
    }

    /**
     * Cryptographically verifies {@code archiveFile} and asserts that all verified leaf signer
     * certificates match {@code pinnedCertSha256HexSet}.
     */
    public static VerificationResult verify(File archiveFile, Set<String> pinnedCertSha256HexSet)
            throws PackSecurityException {
        if (archiveFile == null || !archiveFile.isFile()) {
            throw new PackSecurityException(
                    PackSecurityException.Reason.SIGNATURE_INVALID,
                    "Pack archive does not exist");
        }
        Set<String> normalizedPins = normalizePins(pinnedCertSha256HexSet);

        // Always reject duplicate ZIP entry names to prevent ZIP parser confusion.
        checkNoDuplicateZipEntries(archiveFile);

        // 1. Try APK Signature Scheme v3, then v2 if an APK Signing Block is present.
        ApkSigBlockResult sigBlock = locateApkSigningBlock(archiveFile);
        if (sigBlock != null) {
            if (sigBlock.v3Block != null) {
                List<String> certs = verifyApkSchemeBlock(archiveFile, sigBlock, sigBlock.v3Block, true);
                assertPinned(certs, normalizedPins);
                return new VerificationResult(Scheme.V3, certs);
            }
            if (sigBlock.v2Block != null) {
                List<String> certs = verifyApkSchemeBlock(archiveFile, sigBlock, sigBlock.v2Block, false);
                assertPinned(certs, normalizedPins);
                return new VerificationResult(Scheme.V2, certs);
            }
        }

        // 2. Fallback to full V1 JAR cryptographic verification (for .jar packs or V1-only APKs),
        //    strictly blocking V2/V3 stripping rollback via X-Android-APK-Signed.
        List<String> v1Certs = verifyJarV1(archiveFile);
        assertPinned(v1Certs, normalizedPins);
        return new VerificationResult(Scheme.V1_JAR, v1Certs);
    }

    private static Set<String> normalizePins(Set<String> pins) throws PackSecurityException {
        if (pins == null || pins.isEmpty()) {
            throw new PackSecurityException(
                    PackSecurityException.Reason.CERTIFICATE_MISMATCH,
                    "No pinned base app signing certificates provided");
        }
        Set<String> normalized = new LinkedHashSet<>();
        for (String pin : pins) {
            if (pin == null || !pin.trim().matches("[0-9a-fA-F]{64}")) {
                throw new PackSecurityException(
                        PackSecurityException.Reason.CERTIFICATE_MISMATCH,
                        "Invalid pinned certificate SHA-256 digest");
            }
            normalized.add(pin.trim().toLowerCase(Locale.ROOT));
        }
        return normalized;
    }

    private static void assertPinned(List<String> verifiedCerts, Set<String> pinnedCerts)
            throws PackSecurityException {
        if (verifiedCerts.isEmpty()) {
            throw new PackSecurityException(
                    PackSecurityException.Reason.SIGNATURE_INVALID,
                    "No verified signing certificates found");
        }
        for (String certHex : verifiedCerts) {
            byte[] actual = PackDownloader.fromHex(certHex);
            boolean matched = false;
            for (String pinHex : pinnedCerts) {
                if (MessageDigest.isEqual(actual, PackDownloader.fromHex(pinHex))) {
                    matched = true;
                    break;
                }
            }
            if (!matched) {
                throw new PackSecurityException(
                        PackSecurityException.Reason.CERTIFICATE_MISMATCH,
                        "Pack signing certificate SHA-256 does not match base app pin: " + certHex);
            }
        }
    }

    private static void checkNoDuplicateZipEntries(File archiveFile) throws PackSecurityException {
        try (ZipFile zip = new ZipFile(archiveFile)) {
            Set<String> seen = new HashSet<>();
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (!seen.add(entry.getName())) {
                    throw new PackSecurityException(
                            PackSecurityException.Reason.SIGNATURE_INVALID,
                            "Archive contains duplicate ZIP entry: " + entry.getName());
                }
            }
        } catch (PackSecurityException ex) {
            throw ex;
        } catch (IOException ex) {
            throw new PackSecurityException(
                    PackSecurityException.Reason.SIGNATURE_INVALID,
                    "Archive is not a valid ZIP file: " + ex.getMessage(), ex);
        }
    }

    private static final class ApkSigBlockResult {
        final long sigBlockOffset;
        final long centralDirOffset;
        final long eocdOffset;
        final byte[] v2Block;
        final byte[] v3Block;

        ApkSigBlockResult(long sigBlockOffset, long centralDirOffset, long eocdOffset,
                          byte[] v2Block, byte[] v3Block) {
            this.sigBlockOffset = sigBlockOffset;
            this.centralDirOffset = centralDirOffset;
            this.eocdOffset = eocdOffset;
            this.v2Block = v2Block;
            this.v3Block = v3Block;
        }
    }

    private static ApkSigBlockResult locateApkSigningBlock(File apkFile) throws PackSecurityException {
        try (RandomAccessFile raf = new RandomAccessFile(apkFile, "r")) {
            long fileLen = raf.length();
            if (fileLen < 22) {
                throw new PackSecurityException(
                        PackSecurityException.Reason.SIGNATURE_INVALID,
                        "Archive too small to be a valid ZIP");
            }
            long eocdOffset = findEocdOffset(raf, fileLen);
            if (eocdOffset < 0) {
                throw new PackSecurityException(
                        PackSecurityException.Reason.SIGNATURE_INVALID,
                        "ZIP EOCD not found");
            }
            // Reject ZIP64 locator immediately before EOCD
            if (eocdOffset >= 20) {
                ByteBuffer loc = readBytes(raf, eocdOffset - 20, 4);
                if (loc.getInt(0) == ZIP64_EOCD_LOCATOR_MAGIC) {
                    throw new PackSecurityException(
                            PackSecurityException.Reason.SIGNATURE_INVALID,
                            "ZIP64 archives are not supported for signed packs");
                }
            }

            ByteBuffer eocd = readBytes(raf, eocdOffset, (int) (fileLen - eocdOffset));
            long centralDirSize = eocd.getInt(12) & 0xFFFFFFFFL;
            long centralDirOffset = eocd.getInt(16) & 0xFFFFFFFFL;
            if (centralDirOffset > eocdOffset || centralDirOffset + centralDirSize != eocdOffset) {
                throw new PackSecurityException(
                        PackSecurityException.Reason.SIGNATURE_INVALID,
                        "ZIP Central Directory bounds mismatch");
            }
            if (centralDirOffset < 32) {
                return null;
            }

            ByteBuffer footer = readBytes(raf, centralDirOffset - 24, 24);
            long sizeInFooter = footer.getLong(0);
            byte[] magicBytes = new byte[16];
            footer.position(8);
            footer.get(magicBytes);
            String magic = new String(magicBytes, StandardCharsets.US_ASCII);
            if (!APK_SIG_BLOCK_MAGIC.equals(magic)) {
                return null;
            }
            if (sizeInFooter < 24 || sizeInFooter > MAX_SIG_BLOCK_BYTES
                    || centralDirOffset - 8 - sizeInFooter < 0) {
                throw new PackSecurityException(
                        PackSecurityException.Reason.SIGNATURE_INVALID,
                        "APK Signing Block size out of bounds");
            }
            long blockStart = centralDirOffset - 8 - sizeInFooter;
            ByteBuffer block = readBytes(raf, blockStart, (int) (sizeInFooter + 8));
            long sizeInHeader = block.getLong(0);
            if (sizeInHeader != sizeInFooter) {
                throw new PackSecurityException(
                        PackSecurityException.Reason.SIGNATURE_INVALID,
                        "APK Signing Block header/footer size mismatch");
            }

            int pairsPos = 8;
            int pairsEnd = (int) (sizeInFooter - 16);
            byte[] v2Block = null;
            byte[] v3Block = null;
            while (pairsPos < pairsEnd) {
                if (pairsPos + 12 > pairsEnd) {
                    throw new PackSecurityException(
                            PackSecurityException.Reason.SIGNATURE_INVALID,
                            "Truncated APK Signing Block ID-value pair");
                }
                long pairLen = block.getLong(pairsPos);
                pairsPos += 8;
                if (pairLen < 4 || pairLen > pairsEnd - pairsPos) {
                    throw new PackSecurityException(
                            PackSecurityException.Reason.SIGNATURE_INVALID,
                            "Invalid APK Signing Block pair length");
                }
                int id = block.getInt(pairsPos);
                int valStart = pairsPos + 4;
                int valLen = (int) (pairLen - 4);
                if (id == APK_SIG_SCHEME_V2_ID) {
                    v2Block = copyRange(block, valStart, valLen);
                } else if (id == APK_SIG_SCHEME_V3_ID) {
                    v3Block = copyRange(block, valStart, valLen);
                }
                pairsPos += (int) pairLen;
            }
            return new ApkSigBlockResult(blockStart, centralDirOffset, eocdOffset, v2Block, v3Block);
        } catch (PackSecurityException ex) {
            throw ex;
        } catch (IOException ex) {
            throw new PackSecurityException(
                    PackSecurityException.Reason.SIGNATURE_INVALID,
                    "Failed to inspect APK Signing Block: " + ex.getMessage(), ex);
        }
    }

    private static List<String> verifyApkSchemeBlock(File apkFile,
                                                     ApkSigBlockResult loc,
                                                     byte[] schemeBytes,
                                                     boolean isV3) throws PackSecurityException {
        try {
            ByteBuffer schemeBuf = ByteBuffer.wrap(schemeBytes).order(ByteOrder.LITTLE_ENDIAN);
            ByteBuffer signers = getLengthPrefixedSlice(schemeBuf);
            if (!signers.hasRemaining()) {
                throw new PackSecurityException(
                        PackSecurityException.Reason.SIGNATURE_INVALID,
                        "APK Signature Scheme block contains no signers");
            }

            Map<Integer, byte[]> computedContentDigests = new HashMap<>();
            CertificateFactory cf = CertificateFactory.getInstance("X.509");
            List<String> verifiedCerts = new ArrayList<>();

            while (signers.hasRemaining()) {
                ByteBuffer signer = getLengthPrefixedSlice(signers);
                byte[] signedDataBytes = readLengthPrefixedByteArray(signer);

                int signerMinSdk = 0;
                int signerMaxSdk = 0;
                if (isV3) {
                    if (signer.remaining() < 8) {
                        throw new PackSecurityException(
                                PackSecurityException.Reason.SIGNATURE_INVALID,
                                "Truncated V3 signer SDK range");
                    }
                    signerMinSdk = signer.getInt();
                    signerMaxSdk = signer.getInt();
                }

                ByteBuffer signatures = getLengthPrefixedSlice(signer);
                byte[] publicKeyBytes = readLengthPrefixedByteArray(signer);

                // Select strongest supported signature algorithm and verify signature over signedDataBytes
                int bestSigAlg = -1;
                byte[] bestSigBytes = null;
                List<Integer> seenSigAlgs = new ArrayList<>();
                while (signatures.hasRemaining()) {
                    ByteBuffer sigEntry = getLengthPrefixedSlice(signatures);
                    if (sigEntry.remaining() < 8) {
                        throw new PackSecurityException(
                                PackSecurityException.Reason.SIGNATURE_INVALID,
                                "Truncated signature record");
                    }
                    int sigAlg = sigEntry.getInt();
                    byte[] sigBytes = readLengthPrefixedByteArray(sigEntry);
                    if (isSupportedSignatureAlgorithm(sigAlg)) {
                        seenSigAlgs.add(sigAlg);
                        if (bestSigAlg == -1 || compareAlgorithmStrength(sigAlg, bestSigAlg) > 0) {
                            bestSigAlg = sigAlg;
                            bestSigBytes = sigBytes;
                        }
                    }
                }
                if (bestSigAlg == -1 || bestSigBytes == null) {
                    throw new PackSecurityException(
                            PackSecurityException.Reason.SIGNATURE_INVALID,
                            "No supported signature algorithm found in APK Signing Block");
                }

                verifyDigitalSignature(bestSigAlg, publicKeyBytes, signedDataBytes, bestSigBytes);

                // Parse signedData: digests, certificates, (minSdk, maxSdk for V3), additionalAttributes
                ByteBuffer signedData = ByteBuffer.wrap(signedDataBytes).order(ByteOrder.LITTLE_ENDIAN);
                ByteBuffer digestsBuf = getLengthPrefixedSlice(signedData);
                ByteBuffer certsBuf = getLengthPrefixedSlice(signedData);
                if (isV3) {
                    if (signedData.remaining() < 8) {
                        throw new PackSecurityException(
                                PackSecurityException.Reason.SIGNATURE_INVALID,
                                "Truncated V3 signedData SDK range");
                    }
                    int signedMinSdk = signedData.getInt();
                    int signedMaxSdk = signedData.getInt();
                    if (signedMinSdk != signerMinSdk || signedMaxSdk != signerMaxSdk) {
                        throw new PackSecurityException(
                                PackSecurityException.Reason.SIGNATURE_INVALID,
                                "V3 signer SDK range does not match signedData");
                    }
                }

                // Extract digests map and verify content digest matches bestSigAlg
                Map<Integer, byte[]> signedDigestsBySigAlg = new HashMap<>();
                while (digestsBuf.hasRemaining()) {
                    ByteBuffer digestEntry = getLengthPrefixedSlice(digestsBuf);
                    if (digestEntry.remaining() < 8) {
                        throw new PackSecurityException(
                                PackSecurityException.Reason.SIGNATURE_INVALID,
                                "Truncated digest record");
                    }
                    int sigAlg = digestEntry.getInt();
                    byte[] digestBytes = readLengthPrefixedByteArray(digestEntry);
                    signedDigestsBySigAlg.put(sigAlg, digestBytes);
                }

                byte[] expectedContentDigest = signedDigestsBySigAlg.get(bestSigAlg);
                if (expectedContentDigest == null) {
                    throw new PackSecurityException(
                            PackSecurityException.Reason.SIGNATURE_INVALID,
                            "Signed data missing content digest for verified signature algorithm");
                }
                int contentDigestAlg = contentDigestAlgorithmFor(bestSigAlg);
                byte[] actualContentDigest = computedContentDigests.get(contentDigestAlg);
                if (actualContentDigest == null) {
                    actualContentDigest = computeApkV2ChunkedDigest(
                            apkFile, loc.sigBlockOffset, loc.centralDirOffset, loc.eocdOffset, contentDigestAlg);
                    computedContentDigests.put(contentDigestAlg, actualContentDigest);
                }
                if (!MessageDigest.isEqual(expectedContentDigest, actualContentDigest)) {
                    throw new PackSecurityException(
                            PackSecurityException.Reason.SIGNATURE_INVALID,
                            "APK Signing Block content digest mismatch (archive modified)");
                }

                // Extract leaf certificate and verify its public key matches signer's publicKeyBytes
                if (!certsBuf.hasRemaining()) {
                    throw new PackSecurityException(
                            PackSecurityException.Reason.SIGNATURE_INVALID,
                            "Signer contains no certificates");
                }
                byte[] leafCertDer = readLengthPrefixedByteArray(certsBuf);
                Certificate parsed = cf.generateCertificate(new ByteArrayInputStream(leafCertDer));
                if (!(parsed instanceof X509Certificate)) {
                    throw new PackSecurityException(
                            PackSecurityException.Reason.SIGNATURE_INVALID,
                            "Signer certificate is not X.509");
                }
                X509Certificate leafCert = (X509Certificate) parsed;
                byte[] certPubKeyEncoded = leafCert.getPublicKey().getEncoded();
                if (!Arrays.equals(publicKeyBytes, certPubKeyEncoded)) {
                    throw new PackSecurityException(
                            PackSecurityException.Reason.SIGNATURE_INVALID,
                            "Signer public key does not match leaf certificate public key");
                }

                byte[] certSha256 = MessageDigest.getInstance("SHA-256").digest(leafCertDer);
                verifiedCerts.add(PackDownloader.toHex(certSha256));
            }
            return verifiedCerts;
        } catch (PackSecurityException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new PackSecurityException(
                    PackSecurityException.Reason.SIGNATURE_INVALID,
                    "APK Signature Scheme verification failed: " + ex.getMessage(), ex);
        }
    }

    private static List<String> verifyJarV1(File archiveFile) throws PackSecurityException {
        try (JarFile jarFile = new JarFile(archiveFile, true)) {
            Manifest manifest = jarFile.getManifest();
            if (manifest == null) {
                throw new PackSecurityException(
                        PackSecurityException.Reason.SIGNATURE_INVALID,
                        "Archive is unsigned (no APK Signing Block and no JAR Manifest)");
            }

            // Anti-stripping check: inspect .SF files for X-Android-APK-Signed header
            checkNoStrippedApkV2V3Signature(jarFile);

            Set<String> verifiedLeafCerts = new LinkedHashSet<>();
            int verifiedEntries = 0;
            boolean sawMetadataEntry = false;
            byte[] drainBuf = new byte[16384];

            Enumeration<JarEntry> entries = jarFile.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                if (entry.isDirectory()) {
                    continue;
                }
                String name = entry.getName();
                if (isJarSignatureMetadata(name)) {
                    continue;
                }
                // Fully drain entry so JarFile verifies digest + PKCS#7 signature
                try (InputStream in = jarFile.getInputStream(entry)) {
                    while (in.read(drainBuf) != -1) {
                        // JarFile verifies bytes as they are read
                    }
                }
                Certificate[] certs = entry.getCertificates();
                if (certs == null || certs.length == 0 || !(certs[0] instanceof X509Certificate)) {
                    throw new PackSecurityException(
                            PackSecurityException.Reason.SIGNATURE_INVALID,
                            "Unsigned entry in archive: " + name);
                }
                X509Certificate leaf = (X509Certificate) certs[0];
                String certHex = PackDownloader.toHex(
                        MessageDigest.getInstance("SHA-256").digest(leaf.getEncoded()));
                verifiedLeafCerts.add(certHex);
                verifiedEntries++;
                if (PackMetadata.ARCHIVE_ENTRY_PATH.equals(name)) {
                    sawMetadataEntry = true;
                }
            }

            if (verifiedEntries == 0) {
                throw new PackSecurityException(
                        PackSecurityException.Reason.SIGNATURE_INVALID,
                        "Archive contains no signed payload entries");
            }
            if (!sawMetadataEntry) {
                throw new PackSecurityException(
                        PackSecurityException.Reason.METADATA_INVALID,
                        "Signed pack metadata missing from archive: " + PackMetadata.ARCHIVE_ENTRY_PATH);
            }
            return new ArrayList<>(verifiedLeafCerts);
        } catch (PackSecurityException ex) {
            throw ex;
        } catch (SecurityException ex) {
            throw new PackSecurityException(
                    PackSecurityException.Reason.SIGNATURE_INVALID,
                    "JAR signature verification failed (tampered archive): " + ex.getMessage(), ex);
        } catch (Exception ex) {
            throw new PackSecurityException(
                    PackSecurityException.Reason.SIGNATURE_INVALID,
                    "V1 JAR verification failed: " + ex.getMessage(), ex);
        }
    }

    private static void checkNoStrippedApkV2V3Signature(JarFile jarFile)
            throws IOException, PackSecurityException {
        Enumeration<JarEntry> entries = jarFile.entries();
        while (entries.hasMoreElements()) {
            JarEntry entry = entries.nextElement();
            if (entry.isDirectory()) continue;
            String upper = entry.getName().toUpperCase(Locale.ROOT);
            if (upper.startsWith("META-INF/") && upper.indexOf('/', 9) < 0 && upper.endsWith(".SF")) {
                try (InputStream in = jarFile.getInputStream(entry)) {
                    Manifest sf = new Manifest(in);
                    Attributes attrs = sf.getMainAttributes();
                    String apkSigned = attrs.getValue("X-Android-APK-Signed");
                    if (apkSigned != null && !apkSigned.trim().isEmpty()) {
                        for (String token : apkSigned.split(",")) {
                            String trimmed = token.trim();
                            if ("2".equals(trimmed) || "3".equals(trimmed)) {
                                throw new PackSecurityException(
                                        PackSecurityException.Reason.SIGNATURE_INVALID,
                                        "APK Signature Scheme v" + trimmed + " was stripped (X-Android-APK-Signed=" + apkSigned + ")");
                            }
                        }
                    }
                }
            }
        }
    }

    private static boolean isJarSignatureMetadata(String name) {
        String upper = name.toUpperCase(Locale.ROOT);
        if (!upper.startsWith("META-INF/") || upper.indexOf('/', 9) >= 0) {
            return false;
        }
        return upper.equals("META-INF/MANIFEST.MF")
                || upper.endsWith(".SF")
                || upper.endsWith(".RSA")
                || upper.endsWith(".DSA")
                || upper.endsWith(".EC");
    }

    private static void verifyDigitalSignature(int sigAlg,
                                               byte[] publicKeyBytes,
                                               byte[] signedDataBytes,
                                               byte[] signatureBytes) throws Exception {
        String keyAlg;
        String jcaSigAlg;
        PSSParameterSpec pssSpec = null;

        switch (sigAlg) {
            case SIG_RSA_PSS_WITH_SHA256:
                keyAlg = "RSA";
                jcaSigAlg = "SHA256withRSA/PSS";
                pssSpec = new PSSParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, 32, 1);
                break;
            case SIG_RSA_PSS_WITH_SHA512:
                keyAlg = "RSA";
                jcaSigAlg = "SHA512withRSA/PSS";
                pssSpec = new PSSParameterSpec("SHA-512", "MGF1", MGF1ParameterSpec.SHA512, 64, 1);
                break;
            case SIG_RSA_PKCS1_V1_5_WITH_SHA256:
                keyAlg = "RSA";
                jcaSigAlg = "SHA256withRSA";
                break;
            case SIG_RSA_PKCS1_V1_5_WITH_SHA512:
                keyAlg = "RSA";
                jcaSigAlg = "SHA512withRSA";
                break;
            case SIG_ECDSA_WITH_SHA256:
                keyAlg = "EC";
                jcaSigAlg = "SHA256withECDSA";
                break;
            case SIG_ECDSA_WITH_SHA512:
                keyAlg = "EC";
                jcaSigAlg = "SHA512withECDSA";
                break;
            case SIG_DSA_WITH_SHA256:
                keyAlg = "DSA";
                jcaSigAlg = "SHA256withDSA";
                break;
            default:
                throw new PackSecurityException(
                        PackSecurityException.Reason.SIGNATURE_INVALID,
                        "Unsupported signature algorithm ID: 0x" + Integer.toHexString(sigAlg));
        }

        PublicKey pubKey = KeyFactory.getInstance(keyAlg)
                .generatePublic(new X509EncodedKeySpec(publicKeyBytes));
        Signature sig = Signature.getInstance(jcaSigAlg);
        if (pssSpec != null) {
            sig.setParameter(pssSpec);
        }
        sig.initVerify(pubKey);
        sig.update(signedDataBytes);
        if (!sig.verify(signatureBytes)) {
            throw new PackSecurityException(
                    PackSecurityException.Reason.SIGNATURE_INVALID,
                    "APK Signing Block cryptographic signature verification failed");
        }
    }

    private static byte[] computeApkV2ChunkedDigest(File apkFile,
                                                    long sigBlockOffset,
                                                    long centralDirOffset,
                                                    long eocdOffset,
                                                    int contentDigestAlg) throws Exception {
        String jcaDigest = contentDigestAlg == CONTENT_DIGEST_CHUNKED_SHA512 ? "SHA-512" : "SHA-256";
        MessageDigest chunkMd = MessageDigest.getInstance(jcaDigest);
        int digestSize = chunkMd.getDigestLength();

        try (RandomAccessFile raf = new RandomAccessFile(apkFile, "r")) {
            long fileLen = raf.length();
            long sec1Len = sigBlockOffset;
            long sec3Len = eocdOffset - centralDirOffset;
            long sec4Len = fileLen - eocdOffset;

            int sec1Chunks = chunkCount(sec1Len);
            int sec3Chunks = chunkCount(sec3Len);
            int sec4Chunks = chunkCount(sec4Len);
            int totalChunks = sec1Chunks + sec3Chunks + sec4Chunks;

            byte[] topInput = new byte[5 + totalChunks * digestSize];
            topInput[0] = 0x5a;
            putLe32(topInput, 1, totalChunks);

            int outPos = 5;
            byte[] buf = new byte[65536];
            byte[] chunkHeader = new byte[5];
            chunkHeader[0] = (byte) 0xa5;

            // Section 1: [0, sigBlockOffset)
            outPos = digestFileRange(raf, 0L, sec1Len, chunkMd, chunkHeader, buf, topInput, outPos);

            // Section 3: [centralDirOffset, eocdOffset)
            outPos = digestFileRange(raf, centralDirOffset, sec3Len, chunkMd, chunkHeader, buf, topInput, outPos);

            // Section 4: [eocdOffset, fileLen) with EOCD centralDirOffset patched to sigBlockOffset
            byte[] eocdBytes = new byte[(int) sec4Len];
            raf.seek(eocdOffset);
            raf.readFully(eocdBytes);
            putLe32(eocdBytes, 16, (int) sigBlockOffset);

            int eocdPos = 0;
            while (eocdPos < eocdBytes.length) {
                int len = Math.min(CHUNK_SIZE_BYTES, eocdBytes.length - eocdPos);
                putLe32(chunkHeader, 1, len);
                chunkMd.reset();
                chunkMd.update(chunkHeader);
                chunkMd.update(eocdBytes, eocdPos, len);
                byte[] d = chunkMd.digest();
                System.arraycopy(d, 0, topInput, outPos, digestSize);
                outPos += digestSize;
                eocdPos += len;
            }

            MessageDigest topMd = MessageDigest.getInstance(jcaDigest);
            return topMd.digest(topInput);
        }
    }

    private static int digestFileRange(RandomAccessFile raf,
                                       long startOffset,
                                       long totalLength,
                                       MessageDigest chunkMd,
                                       byte[] chunkHeader,
                                       byte[] ioBuf,
                                       byte[] topInput,
                                       int outPos) throws Exception {
        long remaining = totalLength;
        long pos = startOffset;
        while (remaining > 0) {
            int chunkLen = (int) Math.min(CHUNK_SIZE_BYTES, remaining);
            putLe32(chunkHeader, 1, chunkLen);
            chunkMd.reset();
            chunkMd.update(chunkHeader);

            raf.seek(pos);
            int left = chunkLen;
            while (left > 0) {
                int n = raf.read(ioBuf, 0, Math.min(ioBuf.length, left));
                if (n < 0) {
                    throw new IOException("Unexpected EOF while computing APK v2 digest");
                }
                chunkMd.update(ioBuf, 0, n);
                left -= n;
            }
            byte[] d = chunkMd.digest();
            System.arraycopy(d, 0, topInput, outPos, d.length);
            outPos += d.length;
            pos += chunkLen;
            remaining -= chunkLen;
        }
        return outPos;
    }

    private static int chunkCount(long size) {
        return (int) ((size + CHUNK_SIZE_BYTES - 1) / CHUNK_SIZE_BYTES);
    }

    private static boolean isSupportedSignatureAlgorithm(int sigAlg) {
        switch (sigAlg) {
            case SIG_RSA_PSS_WITH_SHA256:
            case SIG_RSA_PSS_WITH_SHA512:
            case SIG_RSA_PKCS1_V1_5_WITH_SHA256:
            case SIG_RSA_PKCS1_V1_5_WITH_SHA512:
            case SIG_ECDSA_WITH_SHA256:
            case SIG_ECDSA_WITH_SHA512:
            case SIG_DSA_WITH_SHA256:
                return true;
            default:
                return false;
        }
    }

    private static int contentDigestAlgorithmFor(int sigAlg) {
        switch (sigAlg) {
            case SIG_RSA_PSS_WITH_SHA512:
            case SIG_RSA_PKCS1_V1_5_WITH_SHA512:
            case SIG_ECDSA_WITH_SHA512:
                return CONTENT_DIGEST_CHUNKED_SHA512;
            default:
                return CONTENT_DIGEST_CHUNKED_SHA256;
        }
    }

    private static int compareAlgorithmStrength(int a, int b) {
        return Integer.compare(contentDigestAlgorithmFor(a), contentDigestAlgorithmFor(b));
    }

    private static long findEocdOffset(RandomAccessFile raf, long fileLen) throws IOException {
        int maxScan = (int) Math.min(fileLen, 22L + 65535L);
        long scanStart = fileLen - maxScan;
        ByteBuffer tail = readBytes(raf, scanStart, maxScan);
        for (int pos = maxScan - 22; pos >= 0; pos--) {
            if (tail.getInt(pos) == ZIP_EOCD_MAGIC) {
                int commentLen = tail.getShort(pos + 20) & 0xFFFF;
                if (pos + 22 + commentLen == maxScan) {
                    return scanStart + pos;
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

    private static byte[] copyRange(ByteBuffer source, int offset, int length) {
        byte[] out = new byte[length];
        ByteBuffer dup = source.duplicate();
        dup.position(offset);
        dup.get(out);
        return out;
    }

    private static ByteBuffer getLengthPrefixedSlice(ByteBuffer source) throws PackSecurityException {
        if (source.remaining() < 4) {
            throw new PackSecurityException(
                    PackSecurityException.Reason.SIGNATURE_INVALID,
                    "Length-prefixed field truncated (< 4 bytes)");
        }
        int len = source.getInt();
        if (len < 0 || len > source.remaining()) {
            throw new PackSecurityException(
                    PackSecurityException.Reason.SIGNATURE_INVALID,
                    "Length-prefixed field out of bounds: " + len);
        }
        int pos = source.position();
        ByteBuffer sub = source.duplicate();
        sub.position(pos);
        sub.limit(pos + len);
        source.position(pos + len);
        return sub.slice().order(ByteOrder.LITTLE_ENDIAN);
    }

    private static byte[] readLengthPrefixedByteArray(ByteBuffer source) throws PackSecurityException {
        ByteBuffer slice = getLengthPrefixedSlice(source);
        byte[] out = new byte[slice.remaining()];
        slice.get(out);
        return out;
    }

    private static void putLe32(byte[] dst, int offset, int value) {
        dst[offset] = (byte) (value & 0xFF);
        dst[offset + 1] = (byte) ((value >>> 8) & 0xFF);
        dst[offset + 2] = (byte) ((value >>> 16) & 0xFF);
        dst[offset + 3] = (byte) ((value >>> 24) & 0xFF);
    }
}
