import type { AuditEvent } from '../../types';

function formatAuditValue(key: string, value: unknown): string {
  if (value === null || value === undefined) return '—';
  if (typeof value === 'boolean') return value ? 'yes' : 'no';
  if (typeof value === 'number') {
    if (key === 'version' || key === 'revNo' || key === 'revision') return `v${value}`;
    return String(value);
  }
  if (typeof value === 'string') {
    const trimmed = value.trim();
    if (!trimmed) return '—';
    return trimmed.length > 48 ? `${trimmed.slice(0, 45)}…` : trimmed;
  }
  if (Array.isArray(value)) {
    if (value.length === 0) return '0';
    if (value.length <= 3 && value.every((v) => typeof v === 'string' || typeof v === 'number')) {
      return value.join(', ');
    }
    return `${value.length} items`;
  }
  if (typeof value === 'object') {
    const nested = Object.entries(value as Record<string, unknown>);
    if (nested.length === 0) return '—';
    const preview = nested
      .slice(0, 2)
      .map(([k, v]) => `${k}=${typeof v === 'string' || typeof v === 'number' ? v : '…'}`)
      .join(', ');
    return nested.length > 2 ? `${preview} (+${nested.length - 2})` : preview;
  }
  return String(value);
}

/**
 * Formats audit event metadata into a concise, human-readable key-value summary
 * without leaking raw JSON braces into ledger rows.
 */
export function formatAuditDetailsSummary(ev: AuditEvent, maxEntries = 3): string {
  const m = ev.metadata ?? {};
  const entries = Object.entries(m).filter(([, v]) => v !== null && v !== undefined && v !== '');
  if (entries.length === 0) return '—';
  return entries
    .slice(0, maxEntries)
    .map(([k, v]) => `${k}: ${formatAuditValue(k, v)}`)
    .join(' · ');
}

export function auditEventBadgeColor(action: string, defaultColor: 'indigo' | 'teal' = 'indigo'): string {
  if (action.includes('DENIED') || action.includes('VIOLATION') || action.includes('DELETE')) return 'red';
  if (action.includes('MASK')) return 'teal';
  if (action.includes('TEAM') || action.includes('MEMBER') || action.includes('APP_ADMIN')) return 'gray';
  return defaultColor;
}

export function matchesAuditCategory(action: string, category: string): boolean {
  if (category === 'ALL') return true;
  const a = action.toUpperCase();
  if (category === 'SECURITY') {
    return a.includes('DENIED') || a.includes('VIOLATION') || a.includes('TOKEN') || a.includes('AUTH');
  }
  if (category === 'RBAC') {
    return a.includes('MEMBER') || a.includes('TEAM') || a.includes('ROLE') || a.includes('ADMIN');
  }
  if (category === 'PROJECT') {
    return (
      a.includes('PROJECT') ||
      a.includes('RUN') ||
      a.includes('MASK') ||
      a.includes('SCHEMA') ||
      a.includes('VEND') ||
      a.includes('WEBHOOK')
    );
  }
  return true;
}
