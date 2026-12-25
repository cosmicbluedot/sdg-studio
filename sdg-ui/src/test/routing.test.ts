import { describe, expect, it } from 'vitest';
import { buildRoutePath, parseRoute, SECTION_LABELS } from '../utils/routing';

describe('History API routing with legacy hash fallback & redirect aliases', () => {
  it('parses canonical project section routes including vending', () => {
    expect(parseRoute('/projects/banking-db2/runs', '', '')).toEqual({
      ws: 'banking-db2',
      section: 'runs',
      fromLegacyHash: false,
    });
    expect(parseRoute('/projects/banking-db2/vending', '', '')).toEqual({
      ws: 'banking-db2',
      section: 'vending',
      fromLegacyHash: false,
    });
    expect(parseRoute('/projects/banking-db2/business-rules', '', '?tab=templates')).toEqual({
      ws: 'banking-db2',
      section: 'business-rules',
      tab: 'templates',
      fromLegacyHash: false,
    });
    expect(parseRoute('/projects/banking-db2/business-rules', '', '?tab=gates')).toEqual({
      ws: 'banking-db2',
      section: 'business-rules',
      tab: 'gates',
      fromLegacyHash: false,
    });
  });

  it('redirects legacy /templates and /yaml?tab=vending aliases cleanly', () => {
    expect(parseRoute('/projects/banking-db2/templates', '', '')).toEqual({
      ws: 'banking-db2',
      section: 'business-rules',
      tab: 'templates',
      fromLegacyHash: false,
      redirected: true,
    });
    expect(parseRoute('/projects/banking-db2/yaml', '', '?tab=vending')).toEqual({
      ws: 'banking-db2',
      section: 'vending',
      fromLegacyHash: false,
      redirected: true,
    });
    expect(parseRoute('/', '#/p/banking-db2/templates', '')).toEqual({
      ws: 'banking-db2',
      section: 'business-rules',
      tab: 'templates',
      fromLegacyHash: true,
      redirected: true,
    });
    expect(parseRoute('/', '#/p/banking-db2/yaml?tab=vending', '')).toEqual({
      ws: 'banking-db2',
      section: 'vending',
      fromLegacyHash: true,
      redirected: true,
    });
  });

  it('parses table routes containing dots and encoded characters', () => {
    expect(parseRoute('/projects/banking-db2/tables/CORE.MEMBER', '', '')).toEqual({
      ws: 'banking-db2',
      section: 'rules',
      table: 'CORE.MEMBER',
      fromLegacyHash: false,
    });
    expect(parseRoute('/projects/my%20proj/tables/core%2Fds%3A%3ACORE.MEMBER', '', '')).toEqual({
      ws: 'my proj',
      section: 'rules',
      table: 'core/ds::CORE.MEMBER',
      fromLegacyHash: false,
    });
  });

  it('parses admin routes and root path', () => {
    expect(parseRoute('/admin', '', '')).toEqual({ section: 'admin', fromLegacyHash: false });
    expect(parseRoute('/', '', '')).toEqual({});
  });

  it('honors legacy #/p/... and #/admin bookmarks and marks them fromLegacyHash', () => {
    expect(parseRoute('/', '#/p/banking-db2/tables/CORE.MEMBER', '')).toEqual({
      ws: 'banking-db2',
      section: 'rules',
      table: 'CORE.MEMBER',
      fromLegacyHash: true,
    });
    expect(parseRoute('/', '#/admin', '')).toEqual({
      section: 'admin',
      fromLegacyHash: true,
    });
  });

  it('builds encoded canonical paths including vending and templates tab', () => {
    expect(buildRoutePath('my proj', 'rules', 'CORE.MEMBER')).toBe('/projects/my%20proj/tables/CORE.MEMBER');
    expect(buildRoutePath('demo', 'diagram', null)).toBe('/projects/demo/diagram');
    expect(buildRoutePath('demo', 'vending', null)).toBe('/projects/demo/vending');
    expect(buildRoutePath('demo', 'business-rules', null, 'templates')).toBe(
      '/projects/demo/business-rules?tab=templates'
    );
    expect(buildRoutePath('demo', 'business-rules', null, 'gates')).toBe('/projects/demo/business-rules?tab=gates');
    expect(buildRoutePath('demo', 'templates', null)).toBe('/projects/demo/business-rules?tab=templates');
    expect(buildRoutePath(null, 'admin', null)).toBe('/admin');
    expect(buildRoutePath(null, 'sources', null)).toBe('/');
    expect(SECTION_LABELS.runs).toBe('Generate');
    expect(SECTION_LABELS['copy-mask']).toBe('Copy & Mask');
    expect(SECTION_LABELS['business-rules']).toBe('Rules & Gates');
    expect(SECTION_LABELS.vending).toBe('Vending');
    expect(SECTION_LABELS.admin).toBe('Admin Portal');
  });
});
