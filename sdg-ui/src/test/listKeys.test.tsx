import { act, renderHook } from '@testing-library/react';
import { describe, expect, it } from 'vitest';
import { useStableRowIds, withStableKeys } from '../utils/listKeys';

describe('listKeys utilities', () => {
  it('withStableKeys deduplicates identical content keys deterministically while preserving order', () => {
    const keyed = withStableKeys(['OPEN', 'CLOSED', 'OPEN', 'OPEN'], (s) => s);
    expect(keyed).toEqual([
      { item: 'OPEN', key: 'OPEN', index: 0 },
      { item: 'CLOSED', key: 'CLOSED', index: 1 },
      { item: 'OPEN', key: 'OPEN#1', index: 2 },
      { item: 'OPEN', key: 'OPEN#2', index: 3 },
    ]);
  });

  it('useStableRowIds preserves remaining item IDs across growth and removals', () => {
    const { result, rerender } = renderHook(({ count }) => useStableRowIds(count, 'branch'), {
      initialProps: { count: 2 },
    });

    const [firstId, secondId] = result.current.ids;
    expect(firstId).toBe('branch-1');
    expect(secondId).toBe('branch-2');

    // Grow list
    rerender({ count: 3 });
    expect(result.current.ids).toEqual(['branch-1', 'branch-2', 'branch-3']);

    // Remove first item, then shrink count -> second and third keep their original IDs
    act(() => {
      result.current.removeAt(0);
    });
    rerender({ count: 2 });
    expect(result.current.ids).toEqual(['branch-2', 'branch-3']);
  });
});
