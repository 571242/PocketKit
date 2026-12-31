package cn.xianhua.pocketkit.vault;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * In-memory unlocked vault session shared across {@code VaultActivity} tabs and catalog shortcuts,
 * plus pure-Java filtering and category/tag indexing helpers.
 *
 * <p>Calling {@link #lock()} wipes the held master password {@code char[]} and clears the
 * decrypted {@link VaultDocument} reference immediately.
 */
public final class VaultSession {

    public enum TabMode {
        ALL,
        CREDENTIALS,
        TOTP
    }

    private static final VaultSession SHARED = new VaultSession();

    private VaultDocument document;
    private char[] masterPassword;
    private long unlockedAtEpochMs;

    public VaultSession() {
    }

    public static VaultSession shared() {
        return SHARED;
    }

    public synchronized boolean isUnlocked() {
        return document != null && masterPassword != null && masterPassword.length > 0;
    }

    public synchronized void open(VaultDocument doc, char[] password) {
        lock();
        if (doc == null || password == null || password.length == 0) {
            throw new IllegalArgumentException("Vault document and master password are required");
        }
        this.document = doc;
        this.masterPassword = Arrays.copyOf(password, password.length);
        this.unlockedAtEpochMs = System.currentTimeMillis();
    }

    public synchronized void updateDocument(VaultDocument doc) {
        if (isUnlocked() && doc != null) {
            this.document = doc;
        }
    }

    public synchronized VaultDocument getDocument() {
        return document;
    }

    public synchronized long getUnlockedAtEpochMs() {
        return unlockedAtEpochMs;
    }

    /**
     * Returns a defensive copy of the active master password; caller must wipe it after use.
     */
    public synchronized char[] copyMasterPassword() {
        if (masterPassword == null) {
            return null;
        }
        return Arrays.copyOf(masterPassword, masterPassword.length);
    }

    public synchronized void lock() {
        VaultKeyDerivation.wipe(masterPassword);
        masterPassword = null;
        document = null;
        unlockedAtEpochMs = 0L;
    }

    /**
     * Collects all distinct non-empty categories present in the vault entries in stable order.
     */
    public static List<String> collectCategories(List<VaultEntry> entries) {
        Set<String> categories = new LinkedHashSet<>();
        if (entries != null) {
            for (VaultEntry entry : entries) {
                String cat = entry.getCategory();
                if (cat != null && !cat.trim().isEmpty()) {
                    categories.add(cat.trim());
                }
            }
        }
        return new ArrayList<>(categories);
    }

    /**
     * Filters vault entries by tab mode, optional category chip, and instant search query
     * across issuer/title, account/username, URL, category, tags, and notes.
     */
    public static List<VaultEntry> filterEntries(
            List<VaultEntry> entries,
            TabMode tabMode,
            String selectedCategory,
            String rawQuery) {
        List<VaultEntry> result = new ArrayList<>();
        if (entries == null || entries.isEmpty()) {
            return result;
        }
        TabMode mode = tabMode == null ? TabMode.ALL : tabMode;
        String categoryFilter = selectedCategory == null ? "" : selectedCategory.trim();
        String query = rawQuery == null ? "" : rawQuery.trim().toLowerCase(Locale.ROOT);

        for (VaultEntry entry : entries) {
            if (mode == TabMode.TOTP && entry.getType() != VaultEntry.Type.TOTP) {
                continue;
            }
            if (mode == TabMode.CREDENTIALS && entry.getType() == VaultEntry.Type.TOTP) {
                continue;
            }
            if (!categoryFilter.isEmpty() && !categoryFilter.equals(entry.getCategory().trim())) {
                continue;
            }
            if (!query.isEmpty() && !matchesQuery(entry, query)) {
                continue;
            }
            result.add(entry);
        }
        return result;
    }

    private static boolean matchesQuery(VaultEntry entry, String query) {
        return contains(entry.getTitle(), query)
                || contains(entry.getUsername(), query)
                || contains(entry.getUrl(), query)
                || contains(entry.getCategory(), query)
                || contains(entry.getTags(), query)
                || contains(entry.getNotes(), query);
    }

    private static boolean contains(String haystack, String needleLower) {
        return haystack != null && haystack.toLowerCase(Locale.ROOT).contains(needleLower);
    }
}
