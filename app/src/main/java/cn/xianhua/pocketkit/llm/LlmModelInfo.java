package cn.xianhua.pocketkit.llm;

import java.util.Objects;

/** Immutable model metadata entry returned by {@code GET /v1/models}. */
public final class LlmModelInfo {

    private final String id;
    private final String ownedBy;
    private final long created;

    public LlmModelInfo(String id, String ownedBy, long created) {
        if (id == null || id.trim().isEmpty()) {
            throw new IllegalArgumentException("Model ID must not be blank");
        }
        this.id = id.trim();
        this.ownedBy = ownedBy == null ? "" : ownedBy;
        this.created = created;
    }

    public String getId() {
        return id;
    }

    public String getOwnedBy() {
        return ownedBy;
    }

    public long getCreated() {
        return created;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof LlmModelInfo)) {
            return false;
        }
        LlmModelInfo that = (LlmModelInfo) other;
        return created == that.created
                && id.equals(that.id)
                && ownedBy.equals(that.ownedBy);
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, ownedBy, created);
    }

    @Override
    public String toString() {
        return "LlmModelInfo{id='" + id + "', ownedBy='" + ownedBy + "', created=" + created + '}';
    }
}
