import { beforeEach, describe, expect, it } from 'vitest';
import { credStorageKey, loadSessionCreds, saveSessionCreds } from '../components/copyMask/copyMaskConstants';
import {
  loadInitialRunTargets,
  persistRunTargetsWithoutPasswords,
  runTargetSessionKey,
} from '../components/runs/runTargetStorage';

describe('sessionStorage credential hygiene', () => {
  beforeEach(() => {
    window.sessionStorage.clear();
  });

  it('never writes run target passwords to sessionStorage and scrubs legacy entries', () => {
    persistRunTargetsWithoutPasswords('demo', {
      primary: {
        jdbcUrl: 'jdbc:postgresql://db.local:5432/app',
        username: 'sdg',
        password: 'super-secret-password',
        loadMode: 'APPEND',
        allowProdOverride: false,
        bulkLoadMode: 'AUTO',
        allowLocalInfile: false,
      },
    });
    const raw = window.sessionStorage.getItem(runTargetSessionKey('demo')) ?? '';
    expect(raw).not.toContain('super-secret-password');
    expect(raw).not.toContain('"password"');

    // Simulate a legacy browser session that still held a password
    window.sessionStorage.setItem(
      runTargetSessionKey('demo'),
      JSON.stringify({
        primary: { jdbcUrl: 'jdbc:postgresql://sdg-postgres:5432/app', username: 'sdg', password: 'legacy-pw' },
      })
    );
    const loaded = loadInitialRunTargets('demo', [
      { id: 'primary', name: 'Primary', dialect: 'POSTGRESQL', ddlFiles: [] },
    ]);
    expect(loaded.primary.password).toBe('');
    expect(window.sessionStorage.getItem(runTargetSessionKey('demo'))).not.toContain('legacy-pw');
  });

  it('never writes copy-mask source/target passwords and scrubs legacy entries', () => {
    saveSessionCreds('demo', {
      sourceDsId: 'src',
      sourceUrl: 'jdbc:postgresql://src:5432/db',
      sourceUser: 'reader',
      sourcePass: 'src-secret',
      targetUrl: 'jdbc:postgresql://tgt:5432/db',
      targetUser: 'writer',
      targetPass: 'tgt-secret',
      targetLoadMode: 'APPEND',
    });
    const raw = window.sessionStorage.getItem(credStorageKey('demo')) ?? '';
    expect(raw).not.toContain('src-secret');
    expect(raw).not.toContain('tgt-secret');

    window.sessionStorage.setItem(
      credStorageKey('demo'),
      JSON.stringify({ sourcePass: 'old-src', targetPass: 'old-tgt', sourceUser: 'reader' })
    );
    const loaded = loadSessionCreds('demo', []);
    expect(loaded.sourcePass).toBe('');
    expect(loaded.targetPass).toBe('');
    expect(window.sessionStorage.getItem(credStorageKey('demo'))).not.toContain('old-src');
    expect(window.sessionStorage.getItem(credStorageKey('demo'))).not.toContain('old-tgt');
  });

  it('keeps run target passwords and secret references strictly in React memory while copy-mask preserves safe secret refs', () => {
    persistRunTargetsWithoutPasswords('demo', {
      primary: {
        jdbcUrl: 'jdbc:postgresql://qa.local:5432/app',
        username: 'sdg',
        password: 'vault:secret/sdg/qa#password',
        loadMode: 'APPEND',
        allowProdOverride: false,
        bulkLoadMode: 'AUTO',
        allowLocalInfile: false,
        provisionMissingTables: true,
      },
    });
    const raw = window.sessionStorage.getItem(runTargetSessionKey('demo')) ?? '';
    expect(raw).not.toContain('vault:secret/sdg/qa#password');
    expect(raw).not.toContain('"password"');
    expect(raw).not.toContain('"passwordRef"');
    expect(raw).toContain('jdbc:postgresql://qa.local:5432/app');
    expect(raw).toContain('"provisionMissingTables":true');

    const loaded = loadInitialRunTargets('demo', [
      { id: 'primary', name: 'Primary', dialect: 'POSTGRESQL', ddlFiles: [] },
    ]);
    expect(loaded.primary.password).toBe('');
    expect(loaded.primary.jdbcUrl).toBe('jdbc:postgresql://qa.local:5432/app');
    expect(loaded.primary.provisionMissingTables).toBe(true);

    saveSessionCreds('demo', {
      sourceDsId: 'src',
      sourceUrl: 'jdbc:postgresql://src:5432/db',
      sourceUser: 'reader',
      sourcePass: 'env:SDG_DB_SRC_PASS',
      targetUrl: 'jdbc:postgresql://tgt:5432/db',
      targetUser: 'writer',
      targetPass: 'raw-literal-secret',
      targetLoadMode: 'APPEND',
    });
    const credsLoaded = loadSessionCreds('demo', []);
    expect(credsLoaded.sourcePass).toBe('env:SDG_DB_SRC_PASS');
    expect(credsLoaded.targetPass).toBe('');
  });
});
