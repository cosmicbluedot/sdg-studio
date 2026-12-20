export interface DiffLine {
  type: 'same' | 'add' | 'remove';
  text: string;
  oldLine?: number;
  newLine?: number;
}

export interface DiffResult {
  lines: DiffLine[];
  added: number;
  removed: number;
}

/**
 * Computes a compact line-by-line LCS diff for pre-save review of project configuration drafts.
 * Falls back cleanly to a full replace diff for extremely large configs (> 2,500 lines) to stay instant.
 */
export function computeLineDiff(before: string, after: string): DiffResult {
  if (before === after) {
    const same = before
      ? before.split('\n').map((text, i) => ({ type: 'same' as const, text, oldLine: i + 1, newLine: i + 1 }))
      : [];
    return { lines: same, added: 0, removed: 0 };
  }
  const a = before ? before.split('\n') : [];
  const b = after ? after.split('\n') : [];

  if (a.length * b.length > 2_000_000) {
    const lines: DiffLine[] = [
      ...a.map((text, i) => ({ type: 'remove' as const, text, oldLine: i + 1 })),
      ...b.map((text, i) => ({ type: 'add' as const, text, newLine: i + 1 })),
    ];
    return { lines, added: b.length, removed: a.length };
  }

  const m = a.length;
  const n = b.length;
  const dp = new Int32Array((m + 1) * (n + 1));
  const stride = n + 1;
  for (let i = m - 1; i >= 0; i--) {
    for (let j = n - 1; j >= 0; j--) {
      if (a[i] === b[j]) {
        dp[i * stride + j] = dp[(i + 1) * stride + (j + 1)] + 1;
      } else {
        const down = dp[(i + 1) * stride + j];
        const right = dp[i * stride + (j + 1)];
        dp[i * stride + j] = down >= right ? down : right;
      }
    }
  }

  const lines: DiffLine[] = [];
  let i = 0;
  let j = 0;
  let added = 0;
  let removed = 0;
  while (i < m && j < n) {
    if (a[i] === b[j]) {
      lines.push({ type: 'same', text: a[i], oldLine: i + 1, newLine: j + 1 });
      i++;
      j++;
    } else if (dp[(i + 1) * stride + j] >= dp[i * stride + (j + 1)]) {
      lines.push({ type: 'remove', text: a[i], oldLine: i + 1 });
      removed++;
      i++;
    } else {
      lines.push({ type: 'add', text: b[j], newLine: j + 1 });
      added++;
      j++;
    }
  }
  while (i < m) {
    lines.push({ type: 'remove', text: a[i], oldLine: i + 1 });
    removed++;
    i++;
  }
  while (j < n) {
    lines.push({ type: 'add', text: b[j], newLine: j + 1 });
    added++;
    j++;
  }
  return { lines, added, removed };
}

export function collapseDiffContext(
  lines: DiffLine[],
  context = 3
): Array<DiffLine | { type: 'hunk'; skipped: number }> {
  const keep = new Uint8Array(lines.length);
  for (let i = 0; i < lines.length; i++) {
    if (lines[i].type !== 'same') {
      const start = Math.max(0, i - context);
      const end = Math.min(lines.length - 1, i + context);
      for (let k = start; k <= end; k++) keep[k] = 1;
    }
  }
  const out: Array<DiffLine | { type: 'hunk'; skipped: number }> = [];
  let skipped = 0;
  for (let i = 0; i < lines.length; i++) {
    if (keep[i]) {
      if (skipped > 0) {
        out.push({ type: 'hunk', skipped });
        skipped = 0;
      }
      out.push(lines[i]);
    } else {
      skipped++;
    }
  }
  if (skipped > 0) {
    out.push({ type: 'hunk', skipped });
  }
  return out;
}
