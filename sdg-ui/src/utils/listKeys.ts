import { useRef } from 'react';

export interface KeyedItem<T> {
  item: T;
  key: string;
  index: number;
}

/**
 * Attaches deterministic, deduplicated content-based React keys to display lists
 * (e.g., preview rows, diagnostics, diff lines, chart series, saved rule rows).
 */
export function withStableKeys<T>(items: readonly T[], baseKey: (item: T) => string): KeyedItem<T>[] {
  const seen = new Map<string, number>();
  return items.map((item, index) => {
    const base = baseKey(item);
    const count = seen.get(base) ?? 0;
    seen.set(base, count + 1);
    return {
      item,
      key: count === 0 ? base : `${base}#${count}`,
      index,
    };
  });
}

/**
 * Maintains stable client-side React keys for controlled editable arrays whose
 * items lack server IDs, preventing focus loss on keystroke while preserving
 * row identity across deletions via {@code removeAt(index)}.
 */
export function useStableRowIds(
  count: number,
  prefix = 'row'
): { ids: readonly string[]; removeAt: (index: number) => void } {
  const nextIdRef = useRef(0);
  const idsRef = useRef<string[]>([]);

  while (idsRef.current.length < count) {
    nextIdRef.current += 1;
    idsRef.current.push(`${prefix}-${nextIdRef.current}`);
  }
  if (idsRef.current.length > count) {
    idsRef.current.length = count;
  }

  return {
    ids: idsRef.current,
    removeAt: (index: number) => {
      idsRef.current.splice(index, 1);
    },
  };
}
