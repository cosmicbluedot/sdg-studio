export type NavSection =
  | 'sources'
  | 'diagram'
  | 'business-rules'
  | 'rules'
  | 'templates'
  | 'yaml'
  | 'runs'
  | 'copy-mask'
  | 'vending'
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
  'vending',
  'settings',
  'admin',
]);

export const SECTION_LABELS: Record<NavSection, string> = {
  sources: 'Schema',
  diagram: 'Graph',
  'business-rules': 'Rules & Gates',
  rules: 'Table Rules',
  templates: 'Templates & Quality Gates',
  yaml: 'Integrate',
  runs: 'Generate',
  'copy-mask': 'Copy & Mask',
  vending: 'Vending',
  settings: 'Settings',
  admin: 'Admin Portal',
};

export interface ParsedRoute {
  ws?: string;
  section?: NavSection;
  table?: string;
  tab?: string;
  fromLegacyHash?: boolean;
  redirected?: boolean;
}

const VALID_YAML_TABS = new Set(['yaml', 'cicd', 'webhooks', 'history']);

function decodeSegment(seg: string): string {
  try {
    return decodeURIComponent(seg);
  } catch {
    return seg;
  }
}

function parseTabParam(search: string): string | undefined {
  if (!search) return undefined;
  const raw = new URLSearchParams(search.startsWith('?') ? search.slice(1) : search).get('tab')?.trim().toLowerCase();
  return raw || undefined;
}

function parseSegments(parts: string[], projectPrefix: string, fromLegacyHash: boolean, search: string): ParsedRoute {
  if (parts.length === 0 || !parts[0]) return {};
  if (parts[0] === 'admin') return { section: 'admin', fromLegacyHash };
  if (parts[0] !== projectPrefix || !parts[1]) return {};
  const ws = parts[1];
  if (parts[2] === 'tables' && parts[3]) {
    return { ws, section: 'rules', table: parts[3], fromLegacyHash };
  }
  const sec = parts[2] as NavSection | undefined;
  const tabParam = parseTabParam(search);

  // Backward-compatible redirect aliases
  if (sec === 'templates') {
    return { ws, section: 'business-rules', tab: 'templates', fromLegacyHash, redirected: true };
  }
  if (sec === 'yaml' && tabParam === 'vending') {
    return { ws, section: 'vending', fromLegacyHash, redirected: true };
  }

  if (sec && VALID_NAV_SECTIONS.has(sec)) {
    if (sec === 'business-rules' && (tabParam === 'templates' || tabParam === 'gates')) {
      return { ws, section: 'business-rules', tab: tabParam, fromLegacyHash };
    }
    if (sec === 'yaml' && tabParam && VALID_YAML_TABS.has(tabParam)) {
      return { ws, section: 'yaml', tab: tabParam, fromLegacyHash };
    }
    return { ws, section: sec, fromLegacyHash };
  }
  return { ws, fromLegacyHash };
}

/**
 * Parses clean History API URLs (`/projects/:name/:section`, `/projects/:name/tables/:table`, `/admin`),
 * honors redirect aliases (`/projects/:name/templates` -> `/projects/:name/business-rules?tab=templates`,
 * `/projects/:name/yaml?tab=vending` -> `/projects/:name/vending`), and continues to honor legacy hash
 * bookmarks (`/#/p/:name/...`, `/#/admin`).
 */
export function parseRoute(pathname?: string, hash?: string, search?: string): ParsedRoute {
  const effectiveHash = hash !== undefined ? hash : typeof window !== 'undefined' ? window.location.hash : '';
  const rawHash = effectiveHash.replace(/^#\/?/, '').trim();
  if (rawHash) {
    const [hashPath, hashSearch = ''] = rawHash.split('?');
    const hashParts = hashPath.split('/').filter(Boolean).map(decodeSegment);
    const parsed = parseSegments(hashParts, 'p', true, hashSearch);
    if (parsed.ws || parsed.section) return parsed;
  }
  const effectivePath =
    pathname !== undefined ? pathname : typeof window !== 'undefined' ? window.location.pathname : '/';
  const effectiveSearch = search !== undefined ? search : typeof window !== 'undefined' ? window.location.search : '';
  const rawPath = effectivePath.replace(/^\/+|\/+$/g, '');
  if (!rawPath) return {};
  const pathParts = rawPath.split('/').filter(Boolean).map(decodeSegment);
  return parseSegments(pathParts, 'projects', false, effectiveSearch);
}

export function buildRoutePath(
  ws: string | null,
  section: NavSection,
  table: string | null,
  tab?: string | null
): string {
  if (section === 'admin') return '/admin';
  if (!ws) return '/';
  const encodedWs = encodeURIComponent(ws);
  if (section === 'templates') {
    return `/projects/${encodedWs}/business-rules?tab=templates`;
  }
  if (section === 'rules' && table) {
    return `/projects/${encodedWs}/tables/${encodeURIComponent(table)}`;
  }
  if (section === 'business-rules' && (tab === 'templates' || tab === 'gates')) {
    return `/projects/${encodedWs}/business-rules?tab=${tab}`;
  }
  return `/projects/${encodedWs}/${section}`;
}
