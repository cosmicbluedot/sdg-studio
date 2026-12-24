package dev.sdg.core.generator;

import java.util.*;

/**
 * Mutable per-table scratch row reused across retry attempts for a single generated row, backed
 * by a flat {@code Object[]} with a private {@link #UNSET} sentinel so {@link #containsKey}
 * accurately distinguishes unpopulated columns from explicit {@code put(col, null)} (e.g. XOR
 * suppression or deferred FKs).
 *
 * <p>Never leaked directly to downstream sinks: call {@link #freeze()} once the row is committed
 * to obtain a strictly immutable {@link FrozenIndexedRow} snapshot.</p>
 */
final class IndexedRow extends AbstractMap<String, Object> implements CaseInsensitiveLookup {

    static final Object UNSET = new Object();

    private final TableColumnLayout layout;
    private final Object[] slots;
    private int setCount;
    private LinkedHashMap<String, Object> overflow;

    IndexedRow(TableColumnLayout layout) {
        this.layout = layout;
        this.slots = new Object[layout.size()];
        Arrays.fill(this.slots, UNSET);
    }

    TableColumnLayout layout() {
        return layout;
    }

    boolean isSet(int index) {
        return slots[index] != UNSET;
    }

    Object getByIndex(int index) {
        Object v = slots[index];
        return v == UNSET ? null : v;
    }

    void putByIndex(int index, Object value) {
        if (slots[index] == UNSET) {
            setCount++;
        }
        slots[index] = value;
    }

    FrozenIndexedRow freeze() {
        Map<String, Object> overflowCopy = (overflow == null || overflow.isEmpty())
                ? null
                : Map.copyOf(overflow);
        return new FrozenIndexedRow(layout, slots.clone(), setCount, overflowCopy);
    }

    @Override
    public void clear() {
        if (setCount > 0) {
            Arrays.fill(slots, UNSET);
            setCount = 0;
        }
        if (overflow != null && !overflow.isEmpty()) {
            overflow.clear();
        }
    }

    @Override
    public int size() {
        return setCount + (overflow == null ? 0 : overflow.size());
    }

    @Override
    public boolean isEmpty() {
        return size() == 0;
    }

    @Override
    public boolean containsKey(Object key) {
        if (!(key instanceof String s)) return false;
        int idx = layout.exactIndexOf(s);
        if (idx >= 0) return slots[idx] != UNSET;
        return overflow != null && overflow.containsKey(s);
    }

    @Override
    public Object get(Object key) {
        if (!(key instanceof String s)) return null;
        int idx = layout.exactIndexOf(s);
        if (idx >= 0) {
            Object v = slots[idx];
            return v == UNSET ? null : v;
        }
        return overflow != null ? overflow.get(s) : null;
    }

    @Override
    public Object getIgnoreCase(String key) {
        if (key == null) return null;
        int idx = layout.indexOf(key);
        if (idx >= 0) {
            Object v = slots[idx];
            return v == UNSET ? null : v;
        }
        if (overflow != null && !overflow.isEmpty()) {
            Object direct = overflow.get(key);
            if (direct != null || overflow.containsKey(key)) return direct;
            for (Entry<String, Object> e : overflow.entrySet()) {
                if (e.getKey() != null && e.getKey().equalsIgnoreCase(key)) return e.getValue();
            }
        }
        return null;
    }

    @Override
    public boolean containsKeyIgnoreCase(String key) {
        if (key == null) return false;
        int idx = layout.indexOf(key);
        if (idx >= 0) return slots[idx] != UNSET;
        if (overflow != null && !overflow.isEmpty()) {
            if (overflow.containsKey(key)) return true;
            for (String k : overflow.keySet()) {
                if (k != null && k.equalsIgnoreCase(key)) return true;
            }
        }
        return false;
    }

    @Override
    public Object put(String key, Object value) {
        int idx = layout.exactIndexOf(key);
        if (idx >= 0) {
            Object prev = slots[idx];
            if (prev == UNSET) {
                setCount++;
                slots[idx] = value;
                return null;
            }
            slots[idx] = value;
            return prev;
        }
        if (overflow == null) {
            overflow = new LinkedHashMap<>(4);
        }
        return overflow.put(key, value);
    }

    @Override
    public Object remove(Object key) {
        if (!(key instanceof String s)) return null;
        int idx = layout.exactIndexOf(s);
        if (idx >= 0) {
            Object prev = slots[idx];
            if (prev == UNSET) return null;
            slots[idx] = UNSET;
            setCount--;
            return prev;
        }
        return overflow != null ? overflow.remove(s) : null;
    }

    @Override
    public Set<Entry<String, Object>> entrySet() {
        return new AbstractSet<>() {
            @Override
            public int size() {
                return IndexedRow.this.size();
            }

            @Override
            public Iterator<Entry<String, Object>> iterator() {
                return new EntryIter();
            }
        };
    }

    private final class EntryIter implements Iterator<Entry<String, Object>> {
        private int cursor;
        private final Iterator<Entry<String, Object>> overflowIt =
                (overflow == null || overflow.isEmpty()) ? null : overflow.entrySet().iterator();

        EntryIter() {
            advance();
        }

        private void advance() {
            while (cursor < slots.length && slots[cursor] == UNSET) {
                cursor++;
            }
        }

        @Override
        public boolean hasNext() {
            return cursor < slots.length || (overflowIt != null && overflowIt.hasNext());
        }

        @Override
        public Entry<String, Object> next() {
            if (cursor < slots.length) {
                int idx = cursor++;
                advance();
                return new SimpleImmutableEntry<>(layout.nameAt(idx), slots[idx]);
            }
            if (overflowIt != null && overflowIt.hasNext()) {
                return overflowIt.next();
            }
            throw new NoSuchElementException();
        }
    }
}
