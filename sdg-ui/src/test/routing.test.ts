import { describe, expect, it } from 'vitest';
import { buildRoutePath, parseRoute } from '../utils/routing';

describe('History API routing with legacy hash fallback', () => {
  it('parses canonical project section routes', () => {
    expect(parseRoute('/projects/banking-db2/runs', '')).toEqual({
      ws: 'banking-db2',
      section: 'runs',
      fromLegacyHash: false,
    });
  });

  it('parses table routes containing dots and encoded characters', () => {
    expect(parseRoute('/projects/banking-db2/tables/CORE.MEMBER', '')).toEqual({
      ws: 'banking-db2',
      section: 'rules',
      table: 'CORE.MEMBER',
      fromLegacyHash: false,
    });
    expect(parseRoute('/projects/my%20proj/tables/core%2Fds%3A%3ACORE.MEMBER', '')).toEqual({
      ws: 'my proj',
      section: 'rules',
      table: 'core/ds::CORE.MEMBER',
      fromLegacyHash: false,
    });
  });

  it('parses admin routes and root path', () => {
    expect(parseRoute('/admin', '')).toEqual({ section: 'admin', fromLegacyHash: false });
    expect(parseRoute('/', '')).toEqual({});
  });

  it('honors legacy #/p/... and #/admin bookmarks and marks them fromLegacyHash', () => {
    expect(parseRoute('/', '#/p/banking-db2/tables/CORE.MEMBER')).toEqual({
      ws: 'banking-db2',
      section: 'rules',
      table: 'CORE.MEMBER',
      fromLegacyHash: true,
    });
    expect(parseRoute('/', '#/admin')).toEqual({
      section: 'admin',
      fromLegacyHash: true,
    });
  });

  it('builds encoded canonical paths', () => {
    expect(buildRoutePath('my proj', 'rules', 'CORE.MEMBER')).toBe('/projects/my%20proj/tables/CORE.MEMBER');
    expect(buildRoutePath('demo', 'diagram', null)).toBe('/projects/demo/diagram');
    expect(buildRoutePath(null, 'admin', null)).toBe('/admin');
    expect(buildRoutePath(null, 'sources', null)).toBe('/');
  });
});
