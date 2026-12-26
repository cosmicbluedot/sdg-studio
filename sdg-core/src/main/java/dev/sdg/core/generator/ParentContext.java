package dev.sdg.core.generator;

import dev.sdg.core.schema.ForeignKeyDef;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Immutable cross-table parent context attached to a child row during generation.
 * <p>
 * Exposes three ergonomic, case-insensitive O(1) lookup bindings for expressions and rules:
 * <ul>
 *   <li>{@code #parent['col']}: columns of the driving parent row (for cardinality/lifecycle/default FK).</li>
 *   <li>{@code #fk['fk_col']['parent_col']} or {@code #fk['parent_table']['parent_col']}:
 *       columns of <em>any</em> parent row referenced by multi-parent ("diamond") foreign keys.</li>
 *   <li>{@code #step['name'|'sequence'|'stepIndex'|'anchorDate']}: optional lifecycle chain metadata.</li>
 * </ul>
 */
public final class ParentContext {

    public static final ParentContext EMPTY = new ParentContext(
            CaseInsensitiveRowView.EMPTY, Map.of(), CaseInsensitiveRowView.EMPTY, MultiHopPathResolver.EMPTY);

    private final CaseInsensitiveRowView drivingParent;
    private final Map<String, CaseInsensitiveRowView> fkParentsByKey;
    private final CaseInsensitiveRowView stepMetadata;
    private final MultiHopPathResolver multiHopResolver;

    private ParentContext(
            CaseInsensitiveRowView drivingParent,
            Map<String, CaseInsensitiveRowView> fkParentsByKey,
            CaseInsensitiveRowView stepMetadata,
            MultiHopPathResolver multiHopResolver
    ) {
        this.drivingParent = drivingParent;
        this.fkParentsByKey = fkParentsByKey;
        this.stepMetadata = stepMetadata;
        this.multiHopResolver = multiHopResolver != null ? multiHopResolver : MultiHopPathResolver.EMPTY;
    }

    public static ParentContext ofDrivingParent(Map<String, Object> parentRow) {
        if (parentRow == null || parentRow.isEmpty()) return EMPTY;
        return new ParentContext(CaseInsensitiveRowView.of(parentRow), Map.of(),
                CaseInsensitiveRowView.EMPTY, MultiHopPathResolver.EMPTY);
    }

    public static Builder builder() {
        return new Builder();
    }

    public CaseInsensitiveRowView drivingParent() { return drivingParent; }

    public Map<String, Object> fkParentsView() {
        if (fkParentsByKey.isEmpty()) return CaseInsensitiveRowView.EMPTY;
        @SuppressWarnings("unchecked")
        Map<String, Object> raw = (Map<String, Object>) (Map<?, ?>) fkParentsByKey;
        return CaseInsensitiveRowView.of(raw);
    }

    public CaseInsensitiveRowView stepMetadata() { return stepMetadata; }

    public Map<String, Object> fkParentRow(String fkColOrTable) {
        if (fkColOrTable == null || fkColOrTable.isBlank()) return null;
        return fkParentsByKey.get(fkColOrTable.toLowerCase(Locale.ROOT));
    }

    public boolean isEmpty() {
        return drivingParent.isEmpty() && fkParentsByKey.isEmpty() && stepMetadata.isEmpty();
    }

    /**
     * Resolves shorthand cross-table column paths used in {@code RELATIVE_DATE.afterColumn} and rules:
     * <ul>
     *   <li>{@code parent.<col>} &rarr; driving parent's column</li>
     *   <li>{@code fk.<fkColOrTable>.<col>} &rarr; specific FK parent's column</li>
     * </ul>
     */
    public Object resolvePath(String path) {
        if (path == null || path.isBlank()) return null;
        String trimmed = path.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.startsWith("parent.")) {
            String rest = trimmed.substring("parent.".length());
            if (rest.indexOf('.') >= 0 && !multiHopResolver.isEmpty()) {
                return multiHopResolver.resolve(trimmed, this);
            }
            return drivingParent.get(rest);
        }
        if (lower.startsWith("fk.")) {
            String rest = trimmed.substring("fk.".length());
            int dot = rest.indexOf('.');
            if (dot > 0 && dot < rest.length() - 1) {
                String col = rest.substring(dot + 1);
                if (col.indexOf('.') >= 0 && !multiHopResolver.isEmpty()) {
                    return multiHopResolver.resolve(trimmed, this);
                }
                String fkKey = rest.substring(0, dot).toLowerCase(Locale.ROOT);
                CaseInsensitiveRowView parentView = fkParentsByKey.get(fkKey);
                if (parentView != null) {
                    return parentView.get(col);
                }
            }
        }
        return null;
    }

    public static final class Builder {
        private CaseInsensitiveRowView drivingParent = CaseInsensitiveRowView.EMPTY;
        private final Map<String, CaseInsensitiveRowView> fkParents = new HashMap<>();
        private CaseInsensitiveRowView stepMetadata = CaseInsensitiveRowView.EMPTY;
        private MultiHopPathResolver multiHopResolver = MultiHopPathResolver.EMPTY;

        public Builder drivingParent(Map<String, Object> row) {
            if (row != null && !row.isEmpty()) {
                this.drivingParent = CaseInsensitiveRowView.of(row);
            }
            return this;
        }

        public Builder registerFkParent(ForeignKeyDef fk, Map<String, Object> parentRow) {
            if (fk == null || parentRow == null || parentRow.isEmpty()) return this;
            CaseInsensitiveRowView view = CaseInsensitiveRowView.of(parentRow);
            for (String srcCol : fk.sourceColumns()) {
                fkParents.put(srcCol.toLowerCase(Locale.ROOT), view);
            }
            fkParents.put(fk.targetTable().name().toLowerCase(Locale.ROOT), view);
            fkParents.put(fk.targetTable().sqlName().toLowerCase(Locale.ROOT), view);
            fkParents.put(fk.targetTable().qualifiedName().toLowerCase(Locale.ROOT), view);
            if (drivingParent.isEmpty()) {
                drivingParent = view;
            }
            return this;
        }

        public Builder stepMetadata(Map<String, Object> meta) {
            if (meta != null && !meta.isEmpty()) {
                this.stepMetadata = CaseInsensitiveRowView.of(meta);
            }
            return this;
        }

        Builder multiHopResolver(MultiHopPathResolver resolver) {
            this.multiHopResolver = resolver != null ? resolver : MultiHopPathResolver.EMPTY;
            return this;
        }

        public ParentContext build() {
            if (drivingParent.isEmpty() && fkParents.isEmpty() && stepMetadata.isEmpty()) {
                return EMPTY;
            }
            return new ParentContext(
                    drivingParent,
                    fkParents.isEmpty() ? Map.of() : Map.copyOf(fkParents),
                    stepMetadata,
                    multiHopResolver);
        }
    }
}
