package cn.xianhua.pocketkit.vault;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Pure-Java filtering, categorization, and instant local search for {@link VaultEntry} items.
 */
public final class VaultFilter {

    public enum Scope {
        ALL,
        TOTP,
        CREDENTIALS,
        SECURE_NOTES,
        CATEGORY
    }

    public static final String UNCATEGORIZED_LABEL = "未分类";

    private VaultFilter() {
    }

    public static List<String> extractCategories(List<VaultEntry> entries) {
        if (entries == null || entries.isEmpty()) {
            return Collections.emptyList();
        }
        Set<String> set = new LinkedHashSet<>();
        boolean hasUncategorized = false;
        for (VaultEntry entry : entries) {
            if (entry == null) continue;
            String cat = normalizeCategory(entry.getCategory());
            if (cat.isEmpty()) {
                hasUncategorized = true;
            } else {
                set.add(cat);
            }
        }
        List<String> sorted = new ArrayList<>(set);
        sorted.sort(String::compareToIgnoreCase);
        if (hasUncategorized) {
            sorted.add(UNCATEGORIZED_LABEL);
        }
        return Collections.unmodifiableList(sorted);
    }

    public static List<VaultEntry> filter(
            List<VaultEntry> entries,
            Scope scope,
            String selectedCategory,
            String query) {
        if (entries == null || entries.isEmpty()) {
            return Collections.emptyList();
        }
        Scope effectiveScope = scope == null ? Scope.ALL : scope;
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        String catTarget = selectedCategory == null ? "" : selectedCategory.trim();

        List<VaultEntry> result = new ArrayList<>();
        for (VaultEntry entry : entries) {
            if (entry == null) continue;
            if (!matchesScope(entry, effectiveScope, catTarget)) continue;
            if (!q.isEmpty() && !matchesQuery(entry, q)) continue;
            result.add(entry);
        }
        result.sort(Comparator
                .comparingLong(VaultEntry::getUpdatedAtEpochMs).reversed()
                .thenComparing(e -> e.getTitle().toLowerCase(Locale.ROOT)));
        return result;
    }

    private static boolean matchesScope(VaultEntry entry, Scope scope, String catTarget) {
        switch (scope) {
            case TOTP:
                return entry.getType() == VaultEntry.Type.TOTP;
            case CREDENTIALS:
                return entry.getType() == VaultEntry.Type.CREDENTIAL;
            case SECURE_NOTES:
                return entry.getType() == VaultEntry.Type.SECURE_NOTE;
            case CATEGORY:
                if (catTarget.isEmpty()) return true;
                String cat = normalizeCategory(entry.getCategory());
                if (UNCATEGORIZED_LABEL.equals(catTarget)) {
                    return cat.isEmpty();
                }
                return catTarget.equalsIgnoreCase(cat);
            case ALL:
            default:
                return true;
        }
    }

    private static boolean matchesQuery(VaultEntry entry, String lowerQuery) {
        if (containsIgnoreCase(entry.getTitle(), lowerQuery)) return true;
        if (containsIgnoreCase(entry.getIssuer(), lowerQuery)) return true;
        if (containsIgnoreCase(entry.getAccountName(), lowerQuery)) return true;
        if (containsIgnoreCase(entry.getUsername(), lowerQuery)) return true;
        if (containsIgnoreCase(entry.getUrl(), lowerQuery)) return true;
        if (containsIgnoreCase(entry.getCategory(), lowerQuery)) return true;
        if (containsIgnoreCase(entry.getTags(), lowerQuery)) return true;
        if (containsIgnoreCase(entry.getNotes(), lowerQuery)) return true;
        for (Map.Entry<String, String> field : entry.getCustomFields().entrySet()) {
            if (containsIgnoreCase(field.getKey(), lowerQuery)
                    || containsIgnoreCase(field.getValue(), lowerQuery)) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsIgnoreCase(String value, String lowerQuery) {
        return value != null && !value.isEmpty() && value.toLowerCase(Locale.ROOT).contains(lowerQuery);
    }

    public static String normalizeCategory(String category) {
        return category == null ? "" : category.trim();
    }
}
