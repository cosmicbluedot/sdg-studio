package dev.sdg.core.generator;

import java.util.*;

/**
 * Lightweight, O(1) case-insensitive read-only {@link Map} view over a row map,
 * eliminating repeated {@code O(K)} linear scans and per-evaluation {@link TreeMap} allocations
 * on hot generation and SpEL evaluation paths.
 */
public final class CaseInsensitiveRowView extends AbstractMap<String, Object> {

    public static final CaseInsensitiveRowView EMPTY = new CaseInsensitiveRowView(Map.of(), Map.of(), false);

    private final Map<String, Object> backing;
    private final Map<String, Object> lowerIndex;
    private final boolean nativeCi;

    private CaseInsensitiveRowView(Map<String, Object> backing, Map<String, Object> lowerIndex, boolean nativeCi) {
        this.backing = backing;
        this.lowerIndex = lowerIndex;
        this.nativeCi = nativeCi;
    }

    public static CaseInsensitiveRowView of(Map<String, Object> source) {
        if (source == null || source.isEmpty()) return EMPTY;
        if (source instanceof CaseInsensitiveRowView existing) return existing;
        if (source instanceof CaseInsensitiveLookup) {
            return new CaseInsensitiveRowView(source, Map.of(), true);
        }
        Map<String, Object> idx = HashMap.newHashMap(source.size());
        for (Map.Entry<String, Object> e : source.entrySet()) {
            if (e.getKey() != null) {
                idx.put(e.getKey().toLowerCase(Locale.ROOT), e.getValue());
            }
        }
        return new CaseInsensitiveRowView(source, idx, false);
    }

    /**
     * Static O(1)-fast-path case-insensitive lookup helper for arbitrary maps.
     */
    public static Object getCI(Map<String, Object> map, String key) {
        if (map == null || key == null) return null;
        if (map instanceof CaseInsensitiveLookup ci) {
            return ci.getIgnoreCase(key);
        }
        if (map instanceof CaseInsensitiveRowView ci) {
            return ci.get(key);
        }
        Object direct = map.get(key);
        if (direct != null || map.containsKey(key)) return direct;
        for (Map.Entry<String, Object> e : map.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(key)) {
                return e.getValue();
            }
        }
        return null;
    }

    @Override
    public Object get(Object key) {
        if (key == null) return null;
        if (nativeCi) {
            return ((CaseInsensitiveLookup) backing).getIgnoreCase(key.toString());
        }
        Object direct = backing.get(key);
        if (direct != null || backing.containsKey(key)) return direct;
        return lowerIndex.get(key.toString().toLowerCase(Locale.ROOT));
    }

    @Override
    public boolean containsKey(Object key) {
        if (key == null) return false;
        if (nativeCi) {
            return ((CaseInsensitiveLookup) backing).containsKeyIgnoreCase(key.toString());
        }
        return backing.containsKey(key) || lowerIndex.containsKey(key.toString().toLowerCase(Locale.ROOT));
    }

    @Override
    public int size() {
        return backing.size();
    }

    @Override
    public boolean isEmpty() {
        return backing.isEmpty();
    }

    @Override
    public Set<Entry<String, Object>> entrySet() {
        return Collections.unmodifiableSet(backing.entrySet());
    }
}
