/**
 * Raw-JSON canonicalizer preserving exact numeric/string/boolean/null token representations
 * (e.g. {@code 1000.0} vs {@code 1000}) while sorting object keys lexicographically by UTF-16
 * code unit order to match Java Jackson {@code ORDER_MAP_ENTRIES_BY_KEYS} byte-for-byte.
 */

interface Cursor {
  src: string;
  pos: number;
}

function skipWs(c: Cursor): void {
  while (c.pos < c.src.length) {
    const ch = c.src.charCodeAt(c.pos);
    if (ch === 0x20 || ch === 0x0a || ch === 0x0d || ch === 0x09) {
      c.pos += 1;
    } else {
      break;
    }
  }
}

function readRawString(c: Cursor): { raw: string; decoded: string } {
  const start = c.pos;
  if (c.src.charCodeAt(c.pos) !== 0x22) {
    throw new Error(`Expected string at position ${c.pos}`);
  }
  c.pos += 1;
  while (c.pos < c.src.length) {
    const ch = c.src.charCodeAt(c.pos);
    if (ch === 0x5c) {
      c.pos += 2;
      continue;
    }
    if (ch === 0x22) {
      c.pos += 1;
      const raw = c.src.slice(start, c.pos);
      return { raw, decoded: JSON.parse(raw) as string };
    }
    c.pos += 1;
  }
  throw new Error(`Unterminated string starting at position ${start}`);
}

function readRawNumber(c: Cursor): string {
  const start = c.pos;
  if (c.src.charCodeAt(c.pos) === 0x2d) c.pos += 1;
  while (c.pos < c.src.length) {
    const ch = c.src.charCodeAt(c.pos);
    if ((ch >= 0x30 && ch <= 0x39) || ch === 0x2e || ch === 0x65 || ch === 0x45 || ch === 0x2b || ch === 0x2d) {
      c.pos += 1;
    } else {
      break;
    }
  }
  const raw = c.src.slice(start, c.pos);
  if (!/^-?(?:0|[1-9]\d*)(?:\.\d+)?(?:[eE][+-]?\d+)?$/.test(raw)) {
    throw new Error(`Invalid JSON number "${raw}" at position ${start}`);
  }
  return raw;
}

function readLiteral(c: Cursor, expected: string): string {
  if (!c.src.startsWith(expected, c.pos)) {
    throw new Error(`Expected "${expected}" at position ${c.pos}`);
  }
  c.pos += expected.length;
  return expected;
}

function canonicalizeValue(c: Cursor, omitTopKey?: string): string {
  skipWs(c);
  if (c.pos >= c.src.length) {
    throw new Error('Unexpected end of JSON input');
  }
  const ch = c.src.charCodeAt(c.pos);
  if (ch === 0x22) return readRawString(c).raw;
  if (ch === 0x74) return readLiteral(c, 'true');
  if (ch === 0x66) return readLiteral(c, 'false');
  if (ch === 0x6e) return readLiteral(c, 'null');
  if (ch === 0x2d || (ch >= 0x30 && ch <= 0x39)) return readRawNumber(c);
  if (ch === 0x5b) {
    c.pos += 1;
    skipWs(c);
    const items: string[] = [];
    if (c.src.charCodeAt(c.pos) === 0x5d) {
      c.pos += 1;
      return '[]';
    }
    while (true) {
      items.push(canonicalizeValue(c));
      skipWs(c);
      const sep = c.src.charCodeAt(c.pos);
      if (sep === 0x5d) {
        c.pos += 1;
        return `[${items.join(',')}]`;
      }
      if (sep !== 0x2c) {
        throw new Error(`Expected ',' or ']' in array at position ${c.pos}`);
      }
      c.pos += 1;
    }
  }
  if (ch === 0x7b) {
    c.pos += 1;
    skipWs(c);
    if (c.src.charCodeAt(c.pos) === 0x7d) {
      c.pos += 1;
      return '{}';
    }
    const entries: { key: string; rawKey: string; value: string }[] = [];
    while (true) {
      skipWs(c);
      const { raw: rawKey, decoded: key } = readRawString(c);
      skipWs(c);
      if (c.src.charCodeAt(c.pos) !== 0x3a) {
        throw new Error(`Expected ':' after key at position ${c.pos}`);
      }
      c.pos += 1;
      const value = canonicalizeValue(c);
      if (omitTopKey === undefined || key !== omitTopKey) {
        entries.push({ key, rawKey, value });
      }
      skipWs(c);
      const sep = c.src.charCodeAt(c.pos);
      if (sep === 0x7d) {
        c.pos += 1;
        entries.sort((a, b) => (a.key < b.key ? -1 : a.key > b.key ? 1 : 0));
        return `{${entries.map((e) => `${e.rawKey}:${e.value}`).join(',')}}`;
      }
      if (sep !== 0x2c) {
        throw new Error(`Expected ',' or '}' in object at position ${c.pos}`);
      }
      c.pos += 1;
    }
  }
  throw new Error(`Unexpected character '${c.src[c.pos]}' at position ${c.pos}`);
}

export function canonicalizeJson(rawJsonText: string): string {
  const cursor: Cursor = { src: rawJsonText, pos: 0 };
  const out = canonicalizeValue(cursor);
  skipWs(cursor);
  if (cursor.pos !== rawJsonText.length) {
    throw new Error(`Trailing JSON content at position ${cursor.pos}`);
  }
  return out;
}

/**
 * Extracts and canonicalizes the attestation body from raw server JSON text by omitting the
 * top-level {@code "integrity"} block and sorting all object keys lexicographically without
 * parsing/coercing numeric tokens.
 */
export function canonicalizeAttestationBody(rawAttestationText: string): string {
  const cursor: Cursor = { src: rawAttestationText, pos: 0 };
  skipWs(cursor);
  if (cursor.src.charCodeAt(cursor.pos) !== 0x7b) {
    throw new Error('Attestation payload must be a JSON object');
  }
  const out = canonicalizeValue(cursor, 'integrity');
  skipWs(cursor);
  if (cursor.pos !== rawAttestationText.length) {
    throw new Error(`Trailing JSON content at position ${cursor.pos}`);
  }
  return out;
}
