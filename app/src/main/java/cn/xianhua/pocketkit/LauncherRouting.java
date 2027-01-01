package cn.xianhua.pocketkit;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Pure-Java launcher tab deduplication and single-tool category routing logic.
 *
 * <p>Kept free of Android UI dependencies so host-JVM unit tests can verify tab card uniqueness
 * and category launch routing directly against {@code selected-tools.json}.
 */
public final class LauncherRouting {
    public static final String FILES_HERO_ID = "M01";
    public static final String SECURITY_HERO_ID = "D06";

    public static final class TabPlan {
        public final ToolRegistry.Entry hero;
        public final List<ToolRegistry.Entry> gridTools;

        TabPlan(ToolRegistry.Entry hero, List<ToolRegistry.Entry> gridTools) {
            this.hero = hero;
            this.gridTools = Collections.unmodifiableList(gridTools);
        }

        public List<String> renderedCanonicalIds() {
            List<String> ids = new ArrayList<>((hero != null ? 1 : 0) + gridTools.size());
            if (hero != null) ids.add(ToolCatalog.canonicalId(hero.id));
            for (ToolRegistry.Entry entry : gridTools) {
                ids.add(ToolCatalog.canonicalId(entry.id));
            }
            return Collections.unmodifiableList(ids);
        }
    }

    private LauncherRouting() { }

    /**
     * Splits a category's visible tools into an optional featured hero entry and the remaining
     * non-duplicate grid entries, guaranteeing each canonical tool ID appears at most once.
     */
    public static TabPlan tabPlan(List<ToolRegistry.Entry> categoryTools, String heroToolId) {
        if (categoryTools == null || categoryTools.isEmpty()) {
            return new TabPlan(null, Collections.emptyList());
        }
        String canonicalHero = heroToolId == null ? "" : ToolCatalog.canonicalId(heroToolId);
        ToolRegistry.Entry hero = null;
        List<ToolRegistry.Entry> remaining = new ArrayList<>(categoryTools.size());
        for (ToolRegistry.Entry entry : categoryTools) {
            if (entry == null) continue;
            String canonical = ToolCatalog.canonicalId(entry.id);
            if (hero == null && !canonicalHero.isEmpty() && canonicalHero.equals(canonical)) {
                hero = entry;
            } else {
                remaining.add(entry);
            }
        }
        return new TabPlan(hero, remaining);
    }

    /**
     * Returns the sole visible ready tool in {@code category} when the category has exactly 1
     * visible tool (so tapping the category launches it directly instead of a 1-card drill-down),
     * or {@code null} otherwise.
     */
    public static ToolRegistry.Entry singleToolForCategory(List<ToolRegistry.Entry> tools, String category) {
        if (tools == null || category == null || category.isEmpty()) return null;
        ToolRegistry.Entry match = null;
        for (ToolRegistry.Entry entry : tools) {
            if (entry == null || !entry.ready || !ToolCatalog.visible(entry.id)) continue;
            if (!category.equals(entry.category)) continue;
            if (match != null) return null;
            match = entry;
        }
        return match;
    }
}
