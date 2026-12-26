package dev.sdg.core.generator;

import java.util.*;

/**
 * Strictly immutable, compact flat-array row snapshot created via {@link IndexedRow#freeze()}.
 * Passed zero-copy into {@link GeneratedRow} so downstream sinks ({@code RowSink.InMemory},
 * {@code CompositeRowSink}, exporters) hold independent immutable snapshots without per-row
 * {@link LinkedHashMap} node allocations.
 */
final class FrozenIndexedRow extends AbstractMap<String, Object> implements CaseInsensitiveLookup {

    private final TableColumnLayout layout;
    private final Object[] slots;
    private final int setCount;
    private final Map<String, Object> overflow;

    FrozenIndexedRow(
            TableColumnLayout layout,
            Object[] slots,
            int setCount,
            Map<String, Object> overflow
    ) {
        this.layout = layout;
        this.slots = slots;
        this.setCount = setCount;
        this.overflow = overflow;
    }

    TableColumnLayout layout() {
        return layout;
    }

    int slotCount() {
        return slots.length;
    }

    Object[] rawSlots() {
        return slots;
    }

    boolean isSet(int index) {
        return slots[index] != IndexedRow.UNSET;
    }

    Object getByIndex(int index) {
        Object v = slots[index];
        return v == IndexedRow.UNSET ? null : v;
    }

    Map<String, Object> overflow() {
        return overflow;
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
        if (idx >= 0) return slots[idx] != IndexedRow.UNSET;
        return overflow != null && overflow.containsKey(s);
    }

    @Override
    public Object get(Object key) {
        if (!(key instanceof String s)) return null;
        int idx = layout.exactIndexOf(s);
        if (idx >= 0) {
            Object v = slots[idx];
            return v == IndexedRow.UNSET ? null : v;
        }
        return overflow != null ? overflow.get(s) : null;
    }

    @Override
    public Object getIgnoreCase(String key) {
        if (key == null) return null;
        int idx = layout.indexOf(key);
        if (idx >= 0) {
            Object v = slots[idx];
            return v == IndexedRow.UNSET ? null : v;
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
        if (idx >= 0) return slots[idx] != IndexedRow.UNSET;
        if (overflow != null && !overflow.isEmpty()) {
            if (overflow.containsKey(key)) return true;
            for (String k : overflow.keySet()) {
                if (k != null && k.equalsIgnoreCase(key)) return true;
            }
        }
        return false;
    }

    @Override
    public Set<Entry<String, Object>> entrySet() {
        return new AbstractSet<>() {
            @Override
            public int size() {
                return FrozenIndexedRow.this.size();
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
                overflow == null ? null : overflow.entrySet().iterator();

        EntryIter() {
            advance();
        }

        private void advance() {
            while (cursor < slots.length && slots[cursor] == IndexedRow.UNSET) {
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
