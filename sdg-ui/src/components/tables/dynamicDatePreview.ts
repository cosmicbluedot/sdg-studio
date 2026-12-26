const IDENT_SEGMENT_RE = /^[A-Za-z_][A-Za-z0-9_]*$/;

function splitCoalesceArgs(expr: string): string[] | null {
  const inner = expr.slice('coalesce('.length, -1);
  if (!inner.trim()) return null;
  const args: string[] = [];
  let cur = '';
  let depth = 0;
  let inSingle = false;
  let inDouble = false;
  for (let i = 0; i < inner.length; i++) {
    const c = inner[i];
    if (c === "'" && !inDouble) {
      inSingle = !inSingle;
      cur += c;
    } else if (c === '"' && !inSingle) {
      inDouble = !inDouble;
      cur += c;
    } else if (!inSingle && !inDouble) {
      if (c === '(' || c === '[') {
        depth++;
        cur += c;
      } else if (c === ')' || c === ']') {
        depth--;
        if (depth < 0) return null;
        cur += c;
      } else if (c === ',' && depth === 0) {
        const arg = cur.trim();
        if (!arg) return null;
        args.push(arg);
        cur = '';
      } else {
        cur += c;
      }
    } else {
      cur += c;
    }
  }
  if (depth !== 0 || inSingle || inDouble) return null;
  const tail = cur.trim();
  if (!tail) return null;
  args.push(tail);
  return args;
}

function unquoteArg(raw: string): string {
  const s = raw.trim();
  if (s.length >= 2 && ((s.startsWith("'") && s.endsWith("'")) || (s.startsWith('"') && s.endsWith('"')))) {
    return s.slice(1, -1).trim();
  }
  return s;
}

function previewUnprefixedRef(s: string): { text: string; valid: boolean } | null {
  const lower = s.toLowerCase();
  if (lower.startsWith('parent.')) {
    const rest = s.slice('parent.'.length);
    const parts = rest.split('.');
    if (parts.length >= 1 && parts.every((p) => IDENT_SEGMENT_RE.test(p))) {
      return { text: `parent → ${rest} (per row)`, valid: true };
    }
    return { text: 'Invalid parent.<col> reference', valid: false };
  }
  if (lower.startsWith('fk.')) {
    const rest = s.slice('fk.'.length);
    const parts = rest.split('.');
    if (parts.length >= 2 && parts.every((p) => IDENT_SEGMENT_RE.test(p))) {
      return { text: `${parts[0]} → ${parts.slice(1).join('.')} (per row)`, valid: true };
    }
    return { text: 'Use fk.<fk_col>.<attr> reference', valid: false };
  }
  if (lower.startsWith('row.')) {
    const rest = s.slice('row.'.length);
    if (IDENT_SEGMENT_RE.test(rest)) {
      return { text: `row → ${rest} (per row)`, valid: true };
    }
    return { text: 'Invalid row.<col> reference', valid: false };
  }
  return null;
}

export function previewDynamicDate(raw?: string, allowSpel = true): { text: string; valid: boolean } | null {
  if (!raw || !raw.trim()) return null;
  const s = raw.trim();
  if (allowSpel && /^coalesce\(/i.test(s) && s.endsWith(')')) {
    const args = splitCoalesceArgs(s);
    if (!args) return { text: 'Invalid COALESCE(...) arguments', valid: false };
    const resolvedArgs: string[] = [];
    for (const arg of args) {
      const inner = previewDynamicDate(unquoteArg(arg), allowSpel);
      if (!inner || !inner.valid) {
        return { text: `Invalid COALESCE argument: ${arg}`, valid: false };
      }
      resolvedArgs.push(inner.text);
    }
    return { text: `COALESCE(${resolvedArgs.join(', ')})`, valid: true };
  }
  if (allowSpel && /#(?:fk|parent|row|step)\b/.test(s)) {
    const fkMatch = /^#fk\s*\[\s*['"]([^'"]+)['"]\s*\]\s*\[\s*['"]([^'"]+)['"]\s*\]$/.exec(s);
    if (fkMatch) return { text: `${fkMatch[1]} → ${fkMatch[2]} (per row)`, valid: true };
    const parentMatch = /^#parent\s*\[\s*['"]([^'"]+)['"]\s*\]$/.exec(s);
    if (parentMatch) return { text: `parent → ${parentMatch[1]} (per row)`, valid: true };
    const rowMatch = /^#row\s*\[\s*['"]([^'"]+)['"]\s*\]$/.exec(s);
    if (rowMatch) return { text: `row → ${rowMatch[1]} (per row)`, valid: true };
    return { text: 'dynamic expression (per row)', valid: true };
  }
  if (allowSpel) {
    const refPreview = previewUnprefixedRef(s);
    if (refPreview) return refPreview;
  }
  const isoMatch = /^(\d{4})-(\d{2})-(\d{2})(?:[T ](\d{2}:\d{2}:\d{2}))?$/.exec(s);
  if (isoMatch) {
    const dt = new Date(Number(isoMatch[1]), Number(isoMatch[2]) - 1, Number(isoMatch[3]));
    if (
      dt.getFullYear() === Number(isoMatch[1]) &&
      dt.getMonth() === Number(isoMatch[2]) - 1 &&
      dt.getDate() === Number(isoMatch[3])
    ) {
      return { text: s, valid: true };
    }
    return { text: 'Invalid calendar date', valid: false };
  }

  const anchorMatch =
    /^(TODAY|CURRENT_DATE|NOW|CURRENT_TIMESTAMP|START_OF_MONTH|END_OF_MONTH|START_OF_YEAR|END_OF_YEAR)(.*)$/i.exec(s);
  if (!anchorMatch) {
    return { text: 'Use YYYY-MM-DD or TODAY-1d / TODAY-5m', valid: false };
  }
  const anchor = anchorMatch[1].toUpperCase();
  const rem = anchorMatch[2].trim();
  const now = new Date();
  let cur = new Date(
    now.getFullYear(),
    now.getMonth(),
    now.getDate(),
    now.getHours(),
    now.getMinutes(),
    now.getSeconds()
  );
  if (anchor === 'START_OF_MONTH') cur.setDate(1);
  else if (anchor === 'END_OF_MONTH') cur = new Date(now.getFullYear(), now.getMonth() + 1, 0);
  else if (anchor === 'START_OF_YEAR') cur = new Date(now.getFullYear(), 0, 1);
  else if (anchor === 'END_OF_YEAR') cur = new Date(now.getFullYear(), 11, 31);

  if (rem) {
    const termRe =
      /\s*([+-])\s*(\d+)\s*(years?|yrs?|y|months?|mons?|mo|minutes?|mins?|min|m|weeks?|wks?|w|days?|d|hours?|hrs?|h)?\s*/gi;
    let pos = 0;
    let m = termRe.exec(rem);
    while (m !== null) {
      if (m.index !== pos) return { text: 'Invalid offset syntax', valid: false };
      const sign = m[1] === '-' ? -1 : 1;
      const amt = Number(m[2]) * sign;
      const unit = (m[3] || 'd').toLowerCase();
      if (unit.startsWith('y')) cur.setFullYear(cur.getFullYear() + amt);
      else if (unit === 'm' || unit.startsWith('mo')) cur.setMonth(cur.getMonth() + amt);
      else if (unit.startsWith('w')) cur.setDate(cur.getDate() + amt * 7);
      else if (unit.startsWith('d')) cur.setDate(cur.getDate() + amt);
      else if (unit.startsWith('h')) cur.setHours(cur.getHours() + amt);
      else if (unit.startsWith('min')) cur.setMinutes(cur.getMinutes() + amt);
      else return { text: `Unknown unit '${unit}'`, valid: false };
      pos = termRe.lastIndex;
      m = termRe.exec(rem);
    }
    if (pos !== rem.length) return { text: 'Invalid offset syntax', valid: false };
  }

  const pad = (n: number) => String(n).padStart(2, '0');
  const datePart = `${cur.getFullYear()}-${pad(cur.getMonth() + 1)}-${pad(cur.getDate())}`;
  const showTime =
    anchor === 'NOW' ||
    anchor === 'CURRENT_TIMESTAMP' ||
    /\d+\s*(h|hr|hrs|hour|hours|min|mins|minute|minutes)\b/i.test(rem);
  return {
    text: showTime ? `${datePart} ${pad(cur.getHours())}:${pad(cur.getMinutes())}:${pad(cur.getSeconds())}` : datePart,
    valid: true,
  };
}
