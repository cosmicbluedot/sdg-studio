export type NavSection =
  | 'sources'
  | 'diagram'
  | 'business-rules'
  | 'rules'
  | 'templates'
  | 'yaml'
  | 'runs'
  | 'copy-mask'
  | 'settings'
  | 'admin';

export const VALID_NAV_SECTIONS: Set<NavSection> = new Set([
  'sources',
  'diagram',
  'business-rules',
  'rules',
  'templates',
  'yaml',
  'runs',
  'copy-mask',
  'settings',
  'admin',
]);

export const SECTION_LABELS: Record<NavSection, string> = {
  sources: 'Schema',
  diagram: 'Graph',
  'business-rules': 'Rules',
  rules: 'Table Rules',
  templates: 'Templates',
  yaml: 'Integrate',
  runs: 'Runs',
  'copy-mask': 'Migrate',
  settings: 'Settings',
  admin: 'Admin',
};

export interface ParsedRoute {
  ws?: string;
  section?: NavSection;
  table?: string;
  fromLegacyHash?: boolean;
}

function decodeSegment(seg: string): string {
  try {
    return decodeURIComponent(seg);
  } catch {
    return seg;
  }
}

function parseSegments(parts: string[], projectPrefix: string, fromLegacyHash: boolean): ParsedRoute {
  if (parts.length === 0 || !parts[0]) return {};
  if (parts[0] === 'admin') return { section: 'admin', fromLegacyHash };
  if (parts[0] !== projectPrefix || !parts[1]) return {};
  const ws = parts[1];
  if (parts[2] === 'tables' && parts[3]) {
    return { ws, section: 'rules', table: parts[3], fromLegacyHash };
  }
  const sec = parts[2] as NavSection | undefined;
  if (sec && VALID_NAV_SECTIONS.has(sec)) {
    return { ws, section: sec, fromLegacyHash };
  }
  return { ws, fromLegacyHash };
}

/**
 * Parses clean History API URLs (`/projects/:name/:section`, `/projects/:name/tables/:table`, `/admin`)
 * while continuing to honor legacy hash bookmarks (`/#/p/:name/...`, `/#/admin`).
 */
export function parseRoute(pathname?: string, hash?: string): ParsedRoute {
  const effectiveHash = hash !== undefined ? hash : typeof window !== 'undefined' ? window.location.hash : '';
  const rawHash = effectiveHash.replace(/^#\/?/, '').trim();
  if (rawHash) {
    const hashParts = rawHash.split('/').filter(Boolean).map(decodeSegment);
    const parsed = parseSegments(hashParts, 'p', true);
    if (parsed.ws || parsed.section) return parsed;
  }
  const effectivePath =
    pathname !== undefined ? pathname : typeof window !== 'undefined' ? window.location.pathname : '/';
  const rawPath = effectivePath.replace(/^\/+|\/+$/g, '');
  if (!rawPath) return {};
  const pathParts = rawPath.split('/').filter(Boolean).map(decodeSegment);
  return parseSegments(pathParts, 'projects', false);
}

export function buildRoutePath(ws: string | null, section: NavSection, table: string | null): string {
  if (section === 'admin') return '/admin';
  if (!ws) return '/';
  const encodedWs = encodeURIComponent(ws);
  if (section === 'rules' && table) {
    return `/projects/${encodedWs}/tables/${encodeURIComponent(table)}`;
  }
  return `/projects/${encodedWs}/${section}`;
}
