package cn.xianhua.pocketkit.vault;

import android.content.ContentResolver;
import android.content.Intent;
import android.net.Uri;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Locale;
import java.util.Objects;

/**
 * Encrypted-only Android Storage Access Framework (SAF) export/import coordinator for {@code PKV1} vaults.
 *
 * <p>Intentionally provides NO plaintext JSON or CSV export path: every exported file is a
 * re-keyed, authenticated {@code PKV1} encrypted container with a fresh random salt and nonce.
 */
public final class VaultSafTransfer {

    public static final String MIME_TYPE_PKV1 = "application/octet-stream";
    public static final String FILE_EXTENSION = ".pkv1";
    public static final String DEFAULT_EXPORT_FILE_NAME = "pocketkit-vault.pkv1";

    private VaultSafTransfer() {
    }

    /**
     * Builds an Android SAF {@link Intent#ACTION_CREATE_DOCUMENT} intent restricted to encrypted
     * {@code .pkv1} files.
     */
    public static Intent createExportIntent(String suggestedFileName) {
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType(MIME_TYPE_PKV1);
        intent.putExtra(Intent.EXTRA_TITLE, normalizeExportFileName(suggestedFileName));
        return intent;
    }

    /**
     * Builds an Android SAF {@link Intent#ACTION_OPEN_DOCUMENT} intent for selecting an encrypted
     * {@code PKV1} backup file.
     */
    public static Intent createImportIntent() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType(MIME_TYPE_PKV1);
        intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{MIME_TYPE_PKV1, "*/*"});
        return intent;
    }

    /**
     * Exports the encrypted {@code PKV1} vault to the SAF destination {@link Uri}.
     * Never writes plaintext to the output stream.
     */
    public static void exportToUri(
            ContentResolver resolver,
            Uri destinationUri,
            VaultStore store,
            char[] masterPassword) throws VaultException {
        Objects.requireNonNull(resolver, "resolver");
        Objects.requireNonNull(destinationUri, "destinationUri");
        Objects.requireNonNull(store, "store");
        try (OutputStream out = resolver.openOutputStream(destinationUri, "wt")) {
            if (out == null) {
                throw new VaultException(VaultException.ErrorCode.IO_ERROR, "Failed to open SAF export destination");
            }
            store.exportBackup(masterPassword, out);
        } catch (VaultException ex) {
            throw ex;
        } catch (IOException ex) {
            throw new VaultException(VaultException.ErrorCode.IO_ERROR, "Failed to write encrypted vault to SAF URI");
        }
    }

    /**
     * Validates, authenticates, and imports an encrypted {@code PKV1} vault from the SAF source {@link Uri},
     * replacing the local vault only after full AES-GCM verification succeeds.
     */
    public static VaultDocument importFromUri(
            ContentResolver resolver,
            Uri sourceUri,
            VaultStore store,
            char[] masterPassword) throws VaultException {
        Objects.requireNonNull(resolver, "resolver");
        Objects.requireNonNull(sourceUri, "sourceUri");
        Objects.requireNonNull(store, "store");
        try (InputStream in = resolver.openInputStream(sourceUri)) {
            if (in == null) {
                throw new VaultException(VaultException.ErrorCode.IO_ERROR, "Failed to open SAF import source");
            }
            return store.importBackup(in, masterPassword);
        } catch (VaultException ex) {
            throw ex;
        } catch (IOException ex) {
            throw new VaultException(VaultException.ErrorCode.IO_ERROR, "Failed to read encrypted vault from SAF URI");
        }
    }

    /**
     * Validates, authenticates, and deterministically merges an encrypted {@code PKV1} backup
     * from the SAF source {@link Uri} into the local vault.
     */
    public static VaultDocument importAndMergeFromUri(
            ContentResolver resolver,
            Uri sourceUri,
            VaultStore store,
            char[] masterPassword) throws VaultException {
        Objects.requireNonNull(resolver, "resolver");
        Objects.requireNonNull(sourceUri, "sourceUri");
        Objects.requireNonNull(store, "store");
        try (InputStream in = resolver.openInputStream(sourceUri)) {
            if (in == null) {
                throw new VaultException(VaultException.ErrorCode.IO_ERROR, "Failed to open SAF import source");
            }
            return store.importAndMergeBackup(in, masterPassword);
        } catch (VaultException ex) {
            throw ex;
        } catch (IOException ex) {
            throw new VaultException(VaultException.ErrorCode.IO_ERROR, "Failed to read encrypted vault from SAF URI");
        }
    }

    /**
     * Normalizes a suggested SAF export filename so it always carries the encrypted {@code .pkv1}
     * extension and contains no path traversal characters.
     */
    public static String normalizeExportFileName(String suggestedFileName) {
        if (suggestedFileName == null) {
            return DEFAULT_EXPORT_FILE_NAME;
        }
        String trimmed = suggestedFileName.trim()
                .replace('/', '_')
                .replace('\\', '_')
                .replace("..", "_");
        if (trimmed.isEmpty()) {
            return DEFAULT_EXPORT_FILE_NAME;
        }
        if (!trimmed.toLowerCase(Locale.US).endsWith(FILE_EXTENSION)) {
            return trimmed + FILE_EXTENSION;
        }
        return trimmed;
    }
}
