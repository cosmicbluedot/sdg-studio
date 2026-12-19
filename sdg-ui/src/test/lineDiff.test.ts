import { describe, expect, it } from 'vitest';
import { collapseDiffContext, computeLineDiff } from '../utils/lineDiff';

describe('lineDiff utility', () => {
  it('handles empty and identical inputs with zero additions or removals', () => {
    expect(computeLineDiff('', '')).toEqual({ lines: [], added: 0, removed: 0 });
    const same = computeLineDiff('a\nb', 'a\nb');
    expect(same.added).toBe(0);
    expect(same.removed).toBe(0);
    expect(same.lines.every((l) => l.type === 'same')).toBe(true);
  });

  it('computes accurate additions, removals, and line numbers', () => {
    const diff = computeLineDiff('seed: 1\nrows: 10\nmode: AUTO', 'seed: 1\nrows: 50\nmode: AUTO\nstrict: true');
    expect(diff.removed).toBe(1);
    expect(diff.added).toBe(2);
    expect(diff.lines.find((l) => l.type === 'remove')).toMatchObject({ text: 'rows: 10', oldLine: 2 });
    expect(diff.lines.find((l) => l.type === 'add' && l.text === 'rows: 50')).toMatchObject({ newLine: 2 });
    expect(diff.lines.find((l) => l.type === 'add' && l.text === 'strict: true')).toMatchObject({ newLine: 4 });
  });

  it('collapses long unchanged spans into hunk summaries', () => {
    const before = Array.from({ length: 20 }, (_, i) => `line-${i + 1}`).join('\n');
    const after = before.replace('line-10', 'line-10-edited');
    const diff = computeLineDiff(before, after);
    const collapsed = collapseDiffContext(diff.lines, 2);
    const hunks = collapsed.filter((item) => item.type === 'hunk');
    expect(hunks).toHaveLength(2);
    expect(collapsed.some((item) => item.type === 'same' && item.text === 'line-8')).toBe(true);
    expect(collapsed.some((item) => item.type === 'same' && item.text === 'line-1')).toBe(false);
  });
});
