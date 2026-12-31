package cn.xianhua.pocketkit.pack;

import cn.xianhua.pocketkit.core.MiniJson;
import cn.xianhua.pocketkit.core.ToolException;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Enumeration;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Signed pack metadata embedded inside the archive at {@value #ARCHIVE_ENTRY_PATH}.
 *
 * <p>Placed under {@code assets/} rather than {@code META-INF/} so both V1 JAR signing
 * and V2/V3 APK Signature Scheme cover its bytes cryptographically.
 */
public final class PackMetadata {
    public static final String ARCHIVE_ENTRY_PATH = "assets/pocketkit-pack.json";
    public static final int SUPPORTED_PACK_API_VERSION = 1;
    public static final int MAX_METADATA_BYTES = 64 * 1024;

    private static final Pattern PACK_ID_PATTERN = Pattern.compile("[a-z0-9][a-z0-9._-]{0,63}");
    private static final Pattern ENTRY_CLASS_PATTERN = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)+");

    public final String packId;
    public final int packApiVersion;
    public final int minBaseVersionCode;
    public final int packVersionCode;
    public final String entryClass;

    public PackMetadata(String packId, int packApiVersion, int minBaseVersionCode,
                        int packVersionCode, String entryClass) {
        this.packId = packId;
        this.packApiVersion = packApiVersion;
        this.minBaseVersionCode = minBaseVersionCode;
        this.packVersionCode = packVersionCode;
        this.entryClass = entryClass;
    }

    /**
     * Reads and parses {@value #ARCHIVE_ENTRY_PATH} from a verified archive.
     * Rejects archives that contain duplicate entries with the metadata path.
     */
    public static PackMetadata readFromArchive(File archiveFile) throws PackSecurityException {
        try (ZipFile zip = new ZipFile(archiveFile)) {
            ZipEntry found = null;
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (ARCHIVE_ENTRY_PATH.equals(entry.getName())) {
                    if (found != null) {
                        throw new PackSecurityException(
                                PackSecurityException.Reason.METADATA_INVALID,
                                "Archive contains duplicate metadata entry: " + ARCHIVE_ENTRY_PATH);
                    }
                    found = entry;
                }
            }
            if (found == null || found.isDirectory()) {
                throw new PackSecurityException(
                        PackSecurityException.Reason.METADATA_INVALID,
                        "Signed pack metadata missing: " + ARCHIVE_ENTRY_PATH);
            }
            try (InputStream in = zip.getInputStream(found)) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) != -1) {
                    if (out.size() + n > MAX_METADATA_BYTES) {
                        throw new PackSecurityException(
                                PackSecurityException.Reason.METADATA_INVALID,
                                "Pack metadata exceeds max size (" + MAX_METADATA_BYTES + " bytes)");
                    }
                    out.write(buf, 0, n);
                }
                return parseJson(new String(out.toByteArray(), StandardCharsets.UTF_8));
            }
        } catch (PackSecurityException ex) {
            throw ex;
        } catch (IOException ex) {
            throw new PackSecurityException(
                    PackSecurityException.Reason.METADATA_INVALID,
                    "Failed to read pack metadata from archive: " + ex.getMessage(), ex);
        }
    }

    public static PackMetadata parseJson(String json) throws PackSecurityException {
        Map<String, Object> root;
        try {
            root = MiniJson.asObject(MiniJson.parse(json));
        } catch (ToolException ex) {
            throw new PackSecurityException(
                    PackSecurityException.Reason.METADATA_INVALID,
                    "Pack metadata is not valid JSON: " + ex.getMessage(), ex);
        }

        String packId = requireString(root, "packId");
        if (!PACK_ID_PATTERN.matcher(packId).matches()) {
            throw new PackSecurityException(
                    PackSecurityException.Reason.METADATA_INVALID,
                    "Invalid packId: " + packId);
        }
        int packApiVersion = requirePositiveInt(root, "packApiVersion");
        int minBaseVersionCode = requirePositiveInt(root, "minBaseVersionCode");
        int packVersionCode = requirePositiveInt(root, "packVersionCode");

        String entryClass = "";
        Object rawEntry = root.get("entryClass");
        if (rawEntry != null) {
            if (!(rawEntry instanceof String)) {
                throw new PackSecurityException(
                        PackSecurityException.Reason.METADATA_INVALID,
                        "entryClass must be a string");
            }
            entryClass = ((String) rawEntry).trim();
            if (!entryClass.isEmpty() && !ENTRY_CLASS_PATTERN.matcher(entryClass).matches()) {
                throw new PackSecurityException(
                        PackSecurityException.Reason.METADATA_INVALID,
                        "Invalid entryClass: " + entryClass);
            }
        }

        return new PackMetadata(packId, packApiVersion, minBaseVersionCode, packVersionCode, entryClass);
    }

    /**
     * Enforces packId match, API compatibility, minimum base app version, and anti-downgrade rules.
     *
     * @param expectedPackId optional expected packId (if non-null/non-empty, must match exactly)
     * @param currentBaseVersionCode running PocketKit base APK versionCode
     * @param supportedApiVersion host supported pack API version
     * @param installedPackVersionCode currently installed pack versionCode, or 0 if not installed
     * @param installedSha256 currently installed pack SHA-256 hex, or null/empty if not installed
     * @param candidateSha256 newly downloaded pack SHA-256 hex
     */
    public void validateCompatibility(String expectedPackId,
                                      long currentBaseVersionCode,
                                      int supportedApiVersion,
                                      int installedPackVersionCode,
                                      String installedSha256,
                                      String candidateSha256) throws PackSecurityException {
        if (expectedPackId != null && !expectedPackId.isEmpty() && !expectedPackId.equals(this.packId)) {
            throw new PackSecurityException(
                    PackSecurityException.Reason.METADATA_INVALID,
                    "Pack ID mismatch: expected " + expectedPackId + " but archive declares " + this.packId);
        }
        if (this.packApiVersion != supportedApiVersion) {
            throw new PackSecurityException(
                    PackSecurityException.Reason.API_VERSION_UNSUPPORTED,
                    "Unsupported packApiVersion " + this.packApiVersion + " (host supports " + supportedApiVersion + ")");
        }
        if (currentBaseVersionCode < this.minBaseVersionCode) {
            throw new PackSecurityException(
                    PackSecurityException.Reason.BASE_VERSION_TOO_OLD,
                    "Base app versionCode " + currentBaseVersionCode + " is below required minBaseVersionCode "
                            + this.minBaseVersionCode);
        }
        if (installedPackVersionCode > 0) {
            if (this.packVersionCode < installedPackVersionCode) {
                throw new PackSecurityException(
                        PackSecurityException.Reason.VERSION_DOWNGRADE,
                        "Downgrade rejected for pack " + this.packId + ": installed versionCode="
                                + installedPackVersionCode + ", candidate=" + this.packVersionCode);
            }
            if (this.packVersionCode == installedPackVersionCode
                    && installedSha256 != null && !installedSha256.isEmpty()
                    && candidateSha256 != null
                    && !installedSha256.toLowerCase(Locale.ROOT).equals(candidateSha256.toLowerCase(Locale.ROOT))) {
                throw new PackSecurityException(
                        PackSecurityException.Reason.VERSION_DOWNGRADE,
                        "Same packVersionCode (" + this.packVersionCode + ") with different SHA-256 rejected");
            }
        }
    }

    private static String requireString(Map<String, Object> root, String key) throws PackSecurityException {
        Object val = root.get(key);
        if (!(val instanceof String) || ((String) val).trim().isEmpty()) {
            throw new PackSecurityException(
                    PackSecurityException.Reason.METADATA_INVALID,
                    "Missing or invalid string field: " + key);
        }
        return ((String) val).trim();
    }

    private static int requirePositiveInt(Map<String, Object> root, String key) throws PackSecurityException {
        Object val = root.get(key);
        if (!(val instanceof BigDecimal)) {
            throw new PackSecurityException(
                    PackSecurityException.Reason.METADATA_INVALID,
                    "Missing or invalid integer field: " + key);
        }
        BigDecimal bd = (BigDecimal) val;
        if (bd.scale() != 0) {
            throw new PackSecurityException(
                    PackSecurityException.Reason.METADATA_INVALID,
                    "Field must be an exact integer: " + key);
        }
        int parsed;
        try {
            parsed = bd.intValueExact();
        } catch (ArithmeticException ex) {
            throw new PackSecurityException(
                    PackSecurityException.Reason.METADATA_INVALID,
                    "Integer overflow in field: " + key, ex);
        }
        if (parsed <= 0) {
            throw new PackSecurityException(
                    PackSecurityException.Reason.METADATA_INVALID,
                    "Field must be positive: " + key);
        }
        return parsed;
    }
}
