package cn.xianhua.pocketkit;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Frame-based reusable pool for home grid views and holders to avoid per-render view allocations. */
final class ReusablePool<T> {
    private final Supplier<T> factory;
    private final List<T> items = new ArrayList<>();
    private int cursor;
    private int createdCount;
    private int reusedCount;

    ReusablePool(Supplier<T> factory) {
        this.factory = factory;
    }

    void beginFrame() {
        cursor = 0;
    }

    T acquire() {
        if (cursor < items.size()) {
            reusedCount++;
            return items.get(cursor++);
        }
        T item = factory.get();
        items.add(item);
        createdCount++;
        cursor++;
        return item;
    }

    void forEachUnused(Consumer<T> action) {
        for (int i = cursor; i < items.size(); i++) {
            action.accept(items.get(i));
        }
    }

    int activeCount() {
        return cursor;
    }

    int size() {
        return items.size();
    }

    int createdCount() {
        return createdCount;
    }

    int reusedCount() {
        return reusedCount;
    }
}
