import { notifications } from '@mantine/notifications';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import { act, renderHook, waitFor } from '@testing-library/react';
import type React from 'react';
import type { ReactNode } from 'react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { ApiConflictError, api } from '../api';
import { useLiveDbModal } from '../hooks/useLiveDbModal';
import { useProjectDraft } from '../hooks/useProjectDraft';
import { useSecretProvidersQuery } from '../hooks/useProjectQueries';
import { useRunStream } from '../hooks/useRunStream';
import { useSidebarResize } from '../hooks/useSidebarResize';
import { useWorkspaceModals } from '../hooks/useWorkspaceModals';
import { useWorkspaceNavigation } from '../hooks/useWorkspaceNavigation';
import { useWorkspaceSession } from '../hooks/useWorkspaceSession';
import type {
  AuthMeResponse,
  ProjectConfig,
  RunStatusResponse,
  SchemaDiff,
  SchemaResponse,
  WorkspaceSummary,
} from '../types';
import { useStableRowIds } from '../utils/listKeys';

function createQueryWrapper() {
  const queryClient = new QueryClient({
    defaultOptions: {
      queries: { retry: false, gcTime: 0 },
    },
  });
  const wrapper = ({ children }: { children: ReactNode }) => (
    <QueryClientProvider client={queryClient}>{children}</QueryClientProvider>
  );
  return { queryClient, wrapper };
}

const BASE_CONFIG: ProjectConfig = {
  name: 'alpha',
  dialect: 'POSTGRESQL',
  seed: 42,
  defaultRows: 100,
  edgeCaseRate: 0.05,
  chunkCommitSize: 1000,
  ddlFiles: ['schema.sql'],
  tables: {},
};

const BASE_SCHEMA: SchemaResponse = {
  workspace: 'alpha',
  dialect: 'POSTGRESQL',
  dataSources: [
    {
      id: 'ds-demo',
      name: 'Demo PG',
      dialect: 'POSTGRESQL',
      ddlFiles: ['schema.sql'],
      jdbcUrl: 'jdbc:postgresql://sdg-postgres:5432/demo',
      schemas: ['public', 'shop'],
      includeTables: ['CUSTOMERS'],
    },
    {
      id: 'ds-ext',
      name: 'External DB',
      dialect: 'ORACLE',
      ddlFiles: [],
      jdbcUrl: 'jdbc:oracle:thin:@//prod-ro:1521/ORCL',
      schemas: ['CORE'],
    },
  ],
  tables: [
    {
      id: { dataSource: null, schema: 'public', name: 'CUSTOMERS' },
      columns: [],
      primaryKeyColumns: ['ID'],
      foreignKeys: [],
      checkConstraints: [],
    },
    {
      id: { dataSource: null, schema: 'public', name: 'ORDERS' },
      columns: [],
      primaryKeyColumns: ['ID'],
      foreignKeys: [],
      checkConstraints: [],
    },
  ],
  plan: { insertOrder: [], deleteOrder: [], deferredCycleUpdates: [] },
  validationIssues: [],
  detailedValidationIssues: [
    {
      severity: 'WARNING',
      code: 'FALLBACK_WARN',
      table: 'ORDERS',
      column: null,
      ruleType: 'TABLE',
      message: 'Fallback schema issue',
      precedenceNote: null,
      quickFix: null,
    },
  ],
  diff: null,
};

const SAMPLE_DIFF: SchemaDiff = {
  addedTables: [{ dataSource: null, schema: 'public', name: 'INVOICES' }],
  removedTables: [],
  columnChanges: [],
  warnings: [],
  hasChanges: true,
  hasBreakingChanges: false,
};

const WORKSPACE_ALPHA: WorkspaceSummary = {
  name: 'alpha',
  dialect: 'POSTGRESQL',
  seed: 42,
  ddlFileCount: 1,
  tableCount: 2,
  dataSourceCount: 1,
  ddlFiles: ['schema.sql'],
  dataSources: [],
  sample: false,
  myRole: 'EDITOR',
  myPermissions: ['PROJECT_READ', 'PROJECT_EDIT', 'RUN_EXECUTE'],
};

const WORKSPACE_SAMPLE: WorkspaceSummary = {
  name: 'retail-sample',
  dialect: 'MYSQL',
  seed: 7,
  ddlFileCount: 1,
  tableCount: 3,
  dataSourceCount: 1,
  ddlFiles: ['retail.sql'],
  dataSources: [],
  sample: true,
  myRole: 'VIEWER',
  myPermissions: ['PROJECT_READ'],
};

const BASE_RUN: RunStatusResponse = {
  runId: 'run-1',
  workspace: 'alpha',
  status: 'RUNNING',
  startedAt: '2026-01-01T00:00:00Z',
  finishedAt: null,
  formats: ['SQL'],
  currentTable: 'CUSTOMERS',
  rowsEmitted: 10,
  hasManifest: false,
  exportedFiles: [],
  qualityReport: null,
  error: null,
};

describe('useSecretProvidersQuery & useStableRowIds edge cases', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('fetches secret providers when enabled and shrinks stable row IDs when count decreases', async () => {
    vi.spyOn(api, 'getSecretProviders').mockResolvedValue({
      envEnabled: true,
      allowedEnvPrefixes: ['SDG_'],
      fileEnabled: false,
      filesBaseDir: '/secrets',
      vaultEnabled: false,
      awsSecretsEnabled: false,
      examples: ['env:SDG_PASS'],
    });
    const { wrapper } = createQueryWrapper();
    const { result } = renderHook(() => useSecretProvidersQuery(true), { wrapper });
    await waitFor(() => expect(result.current.isSuccess).toBe(true));
    expect(result.current.data?.envEnabled).toBe(true);

    const rows = renderHook(({ count }) => useStableRowIds(count, 'item'), {
      initialProps: { count: 3 },
    });
    expect(rows.result.current.ids).toEqual(['item-1', 'item-2', 'item-3']);
    rows.rerender({ count: 1 });
    expect(rows.result.current.ids).toEqual(['item-1']);
  });
});

describe('useSidebarResize', () => {
  const originalLocalStorageDesc = Object.getOwnPropertyDescriptor(window, 'localStorage');
  let store: Map<string, string>;

  beforeEach(() => {
    store = new Map<string, string>();
    const mockStorage: Storage = {
      get length() {
        return store.size;
      },
      clear: () => store.clear(),
      getItem: (key: string) => store.get(key) ?? null,
      key: (index: number) => Array.from(store.keys())[index] ?? null,
      removeItem: (key: string) => {
        store.delete(key);
      },
      setItem: (key: string, value: string) => {
        store.set(key, String(value));
      },
    };
    Object.defineProperty(window, 'localStorage', {
      configurable: true,
      writable: true,
      value: mockStorage,
    });
  });

  afterEach(() => {
    vi.restoreAllMocks();
    if (originalLocalStorageDesc) {
      Object.defineProperty(window, 'localStorage', originalLocalStorageDesc);
    }
    document.body.style.cursor = '';
    document.body.style.userSelect = '';
  });

  it('loads stored width, clamps mouse drag bounds, and persists on mouseup', () => {
    window.localStorage.setItem('sdg.sidebarWidth', '280');
    const { result } = renderHook(() => useSidebarResize(240, 200, 380));
    expect(result.current.sidebarWidth).toBe(280);

    const preventDefault = vi.fn();
    act(() => {
      result.current.handleStartSidebarResize({
        clientX: 280,
        preventDefault,
      } as unknown as React.MouseEvent);
    });
    expect(preventDefault).toHaveBeenCalledTimes(1);
    expect(result.current.resizingSidebar).toBe(true);
    expect(document.body.style.cursor).toBe('col-resize');

    act(() => {
      window.dispatchEvent(new MouseEvent('mousemove', { clientX: 500 }));
    });
    expect(result.current.sidebarWidth).toBe(380);

    act(() => {
      window.dispatchEvent(new MouseEvent('mousemove', { clientX: 10 }));
    });
    expect(result.current.sidebarWidth).toBe(200);

    act(() => {
      window.dispatchEvent(new MouseEvent('mouseup'));
    });
    expect(result.current.resizingSidebar).toBe(false);
    expect(document.body.style.cursor).toBe('');
    expect(window.localStorage.getItem('sdg.sidebarWidth')).toBe('200');
  });

  it('falls back to default width when localStorage throws or holds out-of-range values', () => {
    window.localStorage.setItem('sdg.sidebarWidth', '999');
    const outOfRange = renderHook(() => useSidebarResize(240, 200, 380));
    expect(outOfRange.result.current.sidebarWidth).toBe(240);

    Object.defineProperty(window, 'localStorage', {
      configurable: true,
      writable: true,
      value: {
        getItem: () => {
          throw new Error('storage disabled');
        },
        setItem: () => {
          throw new Error('quota exceeded');
        },
      },
    });
    const { result } = renderHook(() => useSidebarResize(250, 200, 380));
    expect(result.current.sidebarWidth).toBe(250);

    act(() => {
      result.current.handleStartSidebarResize({
        clientX: 250,
        preventDefault: vi.fn(),
      } as unknown as React.MouseEvent);
      window.dispatchEvent(new MouseEvent('mouseup'));
    });
    expect(result.current.resizingSidebar).toBe(false);
  });
});

describe('useRunStream', () => {
  class FakeEventSource {
    static instances: FakeEventSource[] = [];
    readonly url: string;
    closed = false;
    onerror: (() => void) | null = null;
    private listeners = new Map<string, Array<(ev: MessageEvent) => void>>();

    constructor(url: string) {
      this.url = url;
      FakeEventSource.instances.push(this);
    }

    addEventListener(type: string, cb: (ev: MessageEvent) => void) {
      const list = this.listeners.get(type) ?? [];
      list.push(cb);
      this.listeners.set(type, list);
    }

    emit(type: string, data: string) {
      for (const cb of this.listeners.get(type) ?? []) {
        cb({ data } as MessageEvent);
      }
    }

    close() {
      this.closed = true;
    }
  }

  beforeEach(() => {
    FakeEventSource.instances = [];
    vi.stubGlobal('EventSource', FakeEventSource);
  });

  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it('streams status events, ignores malformed JSON, closes on terminal states, error, resetKey, and unmount', () => {
    const onUpdate = vi.fn();
    const onTerminal = vi.fn();

    const { result, rerender, unmount } = renderHook(({ key }) => useRunStream(key), {
      initialProps: { key: 'ws-a' },
    });

    act(() => {
      result.current.subscribe('run/1', { onUpdate, onTerminal });
    });
    const es1 = FakeEventSource.instances[0];
    expect(es1.url).toBe('/api/v1/runs/run%2F1/events');

    act(() => {
      es1.emit('status', '{malformed');
      es1.emit('status', JSON.stringify(BASE_RUN));
    });
    expect(onUpdate).toHaveBeenCalledTimes(1);
    expect(onTerminal).not.toHaveBeenCalled();
    expect(es1.closed).toBe(false);

    act(() => {
      es1.emit('status', JSON.stringify({ ...BASE_RUN, status: 'FAILED', error: 'boom' }));
    });
    expect(es1.closed).toBe(true);
    expect(onTerminal).toHaveBeenCalledTimes(1);

    act(() => {
      result.current.subscribe('run-2', { onUpdate, onTerminal });
    });
    const es2 = FakeEventSource.instances[1];
    act(() => {
      es2.onerror?.();
    });
    expect(es2.closed).toBe(true);

    act(() => {
      result.current.subscribe('run-3', { onUpdate, onTerminal });
    });
    const es3 = FakeEventSource.instances[2];
    rerender({ key: 'ws-b' });
    expect(es3.closed).toBe(true);

    act(() => {
      result.current.subscribe('run-4', { onUpdate, onTerminal });
    });
    const es4 = FakeEventSource.instances[3];
    unmount();
    expect(es4.closed).toBe(true);
  });

  it('coalesces SSE bursts at <= 4 Hz (leading + trailing >= 250 ms), records 120-tick Float64Array ring buffer, and closes on CANCELLED/INTERRUPTED/COMPLETED', () => {
    vi.useFakeTimers();
    try {
      vi.setSystemTime(new Date('2026-01-01T00:00:00.000Z'));
      const onUpdate = vi.fn();
      const onTerminal = vi.fn();
      const onThroughputSample = vi.fn();

      const { result } = renderHook(() => useRunStream('ws-burst'));
      expect(result.current.throughputHistoryRef.current).toBeInstanceOf(Float64Array);
      expect(result.current.throughputHistoryRef.current.length).toBe(120);

      act(() => {
        result.current.subscribe('run-burst', { onUpdate, onTerminal, onThroughputSample });
      });
      const es = FakeEventSource.instances[0];

      // Leading edge fires immediately
      act(() => {
        es.emit('status', JSON.stringify({ ...BASE_RUN, rowsEmitted: 100 }));
      });
      expect(onUpdate).toHaveBeenCalledTimes(1);
      expect(onUpdate).toHaveBeenLastCalledWith(expect.objectContaining({ rowsEmitted: 100 }));

      // Burst of 3 updates within 100 ms should buffer and flush trailing at 250 ms
      act(() => {
        vi.advanceTimersByTime(50);
        es.emit('status', JSON.stringify({ ...BASE_RUN, rowsEmitted: 250 }));
        vi.advanceTimersByTime(50);
        es.emit('status', JSON.stringify({ ...BASE_RUN, rowsEmitted: 500 }));
        vi.advanceTimersByTime(50);
        es.emit('status', JSON.stringify({ ...BASE_RUN, rowsEmitted: 900 }));
      });
      expect(onUpdate).toHaveBeenCalledTimes(1);
      expect(onThroughputSample).toHaveBeenCalledTimes(3);

      act(() => {
        vi.advanceTimersByTime(100);
      });
      expect(onUpdate).toHaveBeenCalledTimes(2);
      expect(onUpdate).toHaveBeenLastCalledWith(expect.objectContaining({ rowsEmitted: 900 }));

      // Fill ring buffer beyond 120 samples to verify wraparound
      act(() => {
        for (let i = 1; i <= 125; i++) {
          vi.advanceTimersByTime(300);
          es.emit('status', JSON.stringify({ ...BASE_RUN, rowsEmitted: 900 + i * 300 }));
        }
      });
      expect(result.current.throughputLengthRef.current).toBe(120);
      const samples = result.current.getThroughputSamples();
      expect(samples).toHaveLength(120);
      expect(samples[samples.length - 1]).toBeCloseTo(1000, 1);

      // CANCELLED flushes immediately and closes EventSource
      act(() => {
        vi.advanceTimersByTime(10);
        es.emit('status', JSON.stringify({ ...BASE_RUN, status: 'CANCELLED', rowsEmitted: 99999 }));
      });
      expect(es.closed).toBe(true);
      expect(onTerminal).toHaveBeenCalledWith(expect.objectContaining({ status: 'CANCELLED' }));

      // INTERRUPTED & COMPLETED also close immediately
      for (const termStatus of ['INTERRUPTED', 'COMPLETED'] as const) {
        act(() => {
          result.current.subscribe(`run-${termStatus}`, { onUpdate, onTerminal });
        });
        const nextEs = FakeEventSource.instances[FakeEventSource.instances.length - 1];
        act(() => {
          nextEs.emit('status', JSON.stringify({ ...BASE_RUN, status: termStatus }));
        });
        expect(nextEs.closed).toBe(true);
      }
    } finally {
      vi.useRealTimers();
    }
  });
});

describe('useLiveDbModal', () => {
  beforeEach(() => {
    vi.spyOn(notifications, 'show').mockImplementation(() => '');
  });

  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('pre-populates JDBC defaults for existing data sources and all supported dialects', () => {
    const { result } = renderHook(() =>
      useLiveDbModal({
        activeWs: 'alpha',
        schema: BASE_SCHEMA,
        config: BASE_CONFIG,
        onDriftDetected: vi.fn(),
        onRefreshProject: vi.fn().mockResolvedValue(undefined),
      })
    );

    act(() => result.current.open('ds-demo'));
    expect(result.current.opened).toBe(true);
    expect(result.current.user).toBe('sdg');
    expect(result.current.schemas).toBe('public, shop');
    expect(result.current.selectedTables).toEqual(['CUSTOMERS']);

    act(() => result.current.open('ds-ext'));
    expect(result.current.url).toContain('prod-ro');
    expect(result.current.user).toBe('');

    act(() => result.current.open(undefined, 'POSTGRESQL'));
    expect(result.current.url).toContain('postgresql');

    act(() => result.current.open(undefined, 'MYSQL'));
    expect(result.current.url).toContain('mysql');

    act(() => result.current.open(undefined, 'SQL_SERVER'));
    expect(result.current.url).toContain('sqlserver');

    act(() => result.current.open(undefined, 'DB2_ZOS'));
    expect(result.current.url).toContain('db2');

    act(() => result.current.open(undefined, 'ORACLE'));
    expect(result.current.url).toBe('');
  });

  it('handles schema/table discovery and test/introspect/profile actions including errors and drift', async () => {
    const onDriftDetected = vi.fn();
    const onRefreshProject = vi.fn().mockResolvedValue(undefined);
    const discoverSchemasSpy = vi.spyOn(api, 'discoverSchemas');
    const discoverTablesSpy = vi.spyOn(api, 'discoverTables');
    const testDbSpy = vi.spyOn(api, 'testDb');
    const introspectSpy = vi.spyOn(api, 'introspectLiveDb');
    const profileSpy = vi.spyOn(api, 'profileLiveDb');

    const { result, rerender } = renderHook(
      ({ activeWs }: { activeWs: string | null }) =>
        useLiveDbModal({
          activeWs,
          schema: BASE_SCHEMA,
          config: BASE_CONFIG,
          onDriftDetected,
          onRefreshProject,
        }),
      { initialProps: { activeWs: 'alpha' as string | null } }
    );

    // Blank URL short-circuits discovery
    await act(async () => {
      await result.current.discoverSchemasAction();
      await result.current.discoverTablesAction();
    });
    expect(discoverSchemasSpy).not.toHaveBeenCalled();
    expect(discoverTablesSpy).not.toHaveBeenCalled();

    act(() => result.current.open('ds-demo'));

    discoverSchemasSpy
      .mockResolvedValueOnce({ items: ['public', 'shop'] })
      .mockResolvedValueOnce({ items: [], error: 'access denied' })
      .mockRejectedValueOnce(new Error('network down'));

    await act(async () => result.current.discoverSchemasAction());
    expect(result.current.discoveredSchemas).toEqual(['public', 'shop']);
    await act(async () => result.current.discoverSchemasAction());
    await act(async () => result.current.discoverSchemasAction());

    discoverTablesSpy
      .mockResolvedValueOnce({ items: ['CUSTOMERS', 'ORDERS'] })
      .mockResolvedValueOnce({ items: [], error: 'bad schema' })
      .mockRejectedValueOnce(new Error('timeout'));

    await act(async () => result.current.discoverTablesAction());
    expect(result.current.discoveredTables).toEqual(['CUSTOMERS', 'ORDERS']);
    await act(async () => result.current.discoverTablesAction());
    await act(async () => result.current.discoverTablesAction());

    testDbSpy
      .mockResolvedValueOnce({ connected: true, productName: 'PostgreSQL', productVersion: '16.2' })
      .mockResolvedValueOnce({ connected: false, error: 'bad creds' });
    await act(async () => result.current.runAction('test'));
    await act(async () => result.current.runAction('test'));

    introspectSpy.mockResolvedValueOnce({ ...BASE_SCHEMA, diff: SAMPLE_DIFF });
    await act(async () => result.current.runAction('introspect'));
    expect(onDriftDetected).toHaveBeenCalledWith(SAMPLE_DIFF);
    expect(onRefreshProject).toHaveBeenCalledTimes(1);
    expect(result.current.opened).toBe(false);

    profileSpy.mockResolvedValueOnce(BASE_CONFIG).mockRejectedValueOnce(new Error('profile failed'));
    await act(async () => result.current.runAction('profile'));
    expect(onRefreshProject).toHaveBeenCalledTimes(2);
    await act(async () => result.current.runAction('profile'));

    rerender({ activeWs: null });
    await act(async () => result.current.runAction('test'));
    expect(testDbSpy).toHaveBeenCalledTimes(2);
  });
});

describe('useWorkspaceModals', () => {
  beforeEach(() => {
    vi.spyOn(notifications, 'show').mockImplementation(() => '');
  });

  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('handles project scope, create/delete workspace, DDL upload/paste, smart rules, and zip import', async () => {
    const onDriftDetected = vi.fn();
    const onRefreshProject = vi.fn().mockResolvedValue(undefined);
    const onLoadWorkspaces = vi.fn().mockResolvedValue(undefined);
    const onSwitchProject = vi.fn().mockResolvedValue(undefined);
    const onClearActiveProject = vi.fn();
    const onSaveConfig = vi.fn().mockResolvedValue(undefined);
    const onSetSection = vi.fn();
    const { wrapper } = createQueryWrapper();

    const { result } = renderHook(
      () =>
        useWorkspaceModals({
          activeWs: 'alpha',
          config: BASE_CONFIG,
          onDriftDetected,
          onRefreshProject,
          onLoadWorkspaces,
          onSwitchProject,
          onClearActiveProject,
          onSaveConfig,
          onSetSection,
        }),
      { wrapper }
    );

    // Scope modal (scoped + cleared)
    act(() => {
      result.current.openProjectScopeModal();
      result.current.setScopeDraft(['CUSTOMERS']);
    });
    await act(async () => result.current.handleSaveProjectScope());
    expect(onSaveConfig).toHaveBeenCalledWith({ ...BASE_CONFIG, projectTables: ['CUSTOMERS'] });
    act(() => result.current.setScopeDraft([]));
    await act(async () => result.current.handleSaveProjectScope());

    // Create workspace success + error
    vi.spyOn(api, 'createWorkspace')
      .mockResolvedValueOnce(WORKSPACE_ALPHA)
      .mockRejectedValueOnce(new Error('duplicate'));
    act(() => result.current.setNewWsName('gamma'));
    await act(async () => result.current.handleCreateWorkspace());
    expect(onLoadWorkspaces).toHaveBeenCalledWith('alpha');
    expect(onSetSection).toHaveBeenCalledWith('sources');
    await act(async () => result.current.handleCreateWorkspace());

    // Delete workspace: remaining non-empty, remaining empty, error
    vi.spyOn(api, 'deleteWorkspace')
      .mockResolvedValueOnce(undefined)
      .mockResolvedValueOnce(undefined)
      .mockRejectedValueOnce(new Error('forbidden'));
    vi.spyOn(api, 'listWorkspaces').mockResolvedValueOnce([WORKSPACE_SAMPLE]).mockResolvedValueOnce([]);
    await act(async () => result.current.handleDeleteWorkspace());
    expect(onSwitchProject).toHaveBeenCalledWith('retail-sample');
    await act(async () => result.current.handleDeleteWorkspace());
    expect(onClearActiveProject).toHaveBeenCalledTimes(1);
    await act(async () => result.current.handleDeleteWorkspace());

    // DDL file upload & paste
    act(() => result.current.openUploadDdl('ds-demo'));
    expect(result.current.ddlPasteName).toBe('ds-demo.sql');
    vi.spyOn(api, 'uploadDdlFile')
      .mockResolvedValueOnce({ ...BASE_SCHEMA, diff: SAMPLE_DIFF })
      .mockRejectedValueOnce(new Error('bad sql'));
    await act(async () => result.current.handleUploadDdlFiles([]));
    await act(async () => result.current.handleUploadDdlFiles([new File(['CREATE TABLE t (id INT);'], 't.sql')]));
    expect(onDriftDetected).toHaveBeenCalledWith(SAMPLE_DIFF);
    await act(async () => result.current.handleUploadDdlFiles([new File(['bad'], 'bad.sql')]));

    vi.spyOn(api, 'uploadDdlText')
      .mockResolvedValueOnce({ ...BASE_SCHEMA, diff: SAMPLE_DIFF })
      .mockRejectedValueOnce(new Error('parse fail'));
    act(() => result.current.setDdlPasteSql('CREATE TABLE x (id INT);'));
    await act(async () => result.current.handlePasteDdl());
    expect(result.current.ddlPasteSql).toBe('');
    act(() => result.current.setDdlPasteSql('INVALID'));
    await act(async () => result.current.handlePasteDdl());

    // Smart rules preview & apply
    vi.spyOn(api, 'suggestSmartRules')
      .mockResolvedValueOnce({
        suggestedConfig: BASE_CONFIG,
        suggestions: [{ table: 'ORDERS', target: 'STATUS', category: 'ENUM', summary: 'Weighted code set' }],
      })
      .mockRejectedValueOnce(new Error('preview failed'))
      .mockResolvedValueOnce({
        suggestedConfig: BASE_CONFIG,
        suggestions: [{ table: 'ORDERS', target: 'STATUS', category: 'ENUM', summary: 'Weighted code set' }],
      })
      .mockRejectedValueOnce(new Error('apply failed'));
    await act(async () => result.current.handleOpenSmartRules());
    expect(result.current.smartSuggestions).toHaveLength(1);
    await act(async () => result.current.handleOpenSmartRules());
    expect(result.current.smartModalOpen).toBe(false);
    await act(async () => result.current.handleApplySmartRules());
    await act(async () => result.current.handleApplySmartRules());

    // Import zip
    vi.spyOn(api, 'importWorkspaceZip')
      .mockResolvedValueOnce(WORKSPACE_ALPHA)
      .mockRejectedValueOnce(new Error('corrupt zip'));
    await act(async () => result.current.handleImportZip(null));
    await act(async () => result.current.handleImportZip(new File(['PK'], 'alpha.zip')));
    await act(async () => result.current.handleImportZip(new File(['bad'], 'bad.zip')));
  });
});

describe('useProjectDraft', () => {
  beforeEach(() => {
    vi.spyOn(notifications, 'show').mockImplementation(() => '');
  });

  afterEach(() => {
    vi.useRealTimers();
    vi.restoreAllMocks();
  });

  it('hydrates drafts, tracks dirty/undo, runs debounced validation, applies fixes, saves/conflicts, and reloads', async () => {
    const onRefreshActiveProject = vi.fn().mockResolvedValue(undefined);
    const { wrapper } = createQueryWrapper();

    vi.spyOn(api, 'validateDraft')
      .mockResolvedValueOnce([
        {
          severity: 'ERROR',
          code: 'LIVE_ERR',
          table: 'ORDERS',
          column: 'AMOUNT',
          ruleType: 'COLUMN',
          message: 'Bad range',
          precedenceNote: null,
          quickFix: null,
        },
      ])
      .mockRejectedValueOnce(new Error('validator offline'));

    const { result, rerender } = renderHook(
      (props: {
        activeWs: string | null;
        serverConfig: ProjectConfig | null;
        serverYaml: string | null;
        serverVersion: number | null;
        serverSyncNonce: number;
        canEditActive: boolean;
      }) =>
        useProjectDraft({
          ...props,
          schema: BASE_SCHEMA,
          onRefreshActiveProject,
        }),
      {
        wrapper,
        initialProps: {
          activeWs: 'alpha' as string | null,
          serverConfig: BASE_CONFIG as ProjectConfig | null,
          serverYaml: 'name: alpha\nseed: 42\n' as string | null,
          serverVersion: 3 as number | null,
          serverSyncNonce: 0,
          canEditActive: true,
        },
      }
    );

    expect(result.current.config?.seed).toBe(42);
    expect(result.current.projectVersion).toBe(3);

    // Wait for initial debounced validation
    await waitFor(() => expect(result.current.liveValidationIssues[0]?.code).toBe('LIVE_ERR'));

    // Edit config -> dirty + undo stack + fallback validation on error
    act(() => result.current.handleConfigDraftChange({ ...BASE_CONFIG, seed: 99 }));
    expect(result.current.isConfigDirty).toBe(true);
    expect(result.current.hasUnsaved).toBe(true);
    expect(result.current.undoStack).toHaveLength(1);
    await waitFor(() => expect(result.current.liveValidationIssues[0]?.code).toBe('FALLBACK_WARN'));

    // Undo restores previous config; second undo is a no-op
    act(() => result.current.handleUndoDraft());
    expect(result.current.config?.seed).toBe(42);
    act(() => result.current.handleUndoDraft());
    expect(result.current.undoStack).toHaveLength(0);

    // Quick fix success & failure
    vi.spyOn(api, 'applyValidationFix')
      .mockResolvedValueOnce({ config: { ...BASE_CONFIG, seed: 77 }, issues: [] })
      .mockRejectedValueOnce(new Error('fix failed'));
    await act(async () =>
      result.current.handleApplyValidationFix({ action: 'FIX', label: 'Apply', description: 'd', params: {} })
    );
    expect(result.current.config?.seed).toBe(77);
    await act(async () =>
      result.current.handleApplyValidationFix({ action: 'FIX', label: 'Apply', description: 'd', params: {} })
    );

    // Revert config
    act(() => result.current.handleRevertConfig());
    expect(result.current.config?.seed).toBe(42);

    // Save config -> conflict -> force save -> global save error
    const updatedCfg = { ...BASE_CONFIG, seed: 123 };
    act(() => result.current.handleConfigDraftChange(updatedCfg));
    vi.spyOn(api, 'saveConfig')
      .mockRejectedValueOnce(new ApiConflictError('Stale version', 5, 3))
      .mockResolvedValueOnce({ data: updatedCfg, version: 6 })
      .mockRejectedValueOnce(new Error('disk full'));
    vi.spyOn(api, 'getConfigYaml').mockResolvedValue('name: alpha\nseed: 123\n');

    await act(async () => result.current.handleSaveConfig(updatedCfg));
    expect(result.current.conflictState?.pendingKind).toBe('config');

    await act(async () => {
      if (result.current.conflictState) {
        await result.current.handleForceSaveConflict(result.current.conflictState);
      }
    });
    expect(result.current.projectVersion).toBe(6);

    act(() => result.current.handleConfigDraftChange({ ...updatedCfg, seed: 555 }));
    await act(async () => result.current.handleGlobalSave('rules'));

    // YAML edits, revert, conflict, force save, invalid error
    act(() => result.current.setYamlText('name: alpha\nseed: 999\n'));
    expect(result.current.isYamlDirty).toBe(true);
    act(() => result.current.handleRevertYaml());
    expect(result.current.isYamlDirty).toBe(false);

    act(() => result.current.setYamlText('name: alpha\nseed: 888\n'));
    vi.spyOn(api, 'saveConfigYaml')
      .mockRejectedValueOnce(new ApiConflictError('YAML stale', 7, 6))
      .mockResolvedValueOnce({ data: { ...BASE_CONFIG, seed: 888 }, version: 8 })
      .mockRejectedValueOnce(new Error('bad yaml syntax'));
    await act(async () => result.current.handleGlobalSave('yaml'));
    expect(result.current.conflictState?.pendingKind).toBe('yaml');

    await act(async () => {
      if (result.current.conflictState) {
        await result.current.handleForceSaveConflict(result.current.conflictState);
      }
    });
    expect(result.current.projectVersion).toBe(8);
    await act(async () => result.current.handleSaveYaml());

    // Reload from DDLs
    vi.spyOn(api, 'reloadFromDdls').mockResolvedValue(BASE_SCHEMA);
    await act(async () => result.current.handleReloadFromDdls());
    expect(onRefreshActiveProject).toHaveBeenCalledTimes(1);

    // Switching workspace resets buffers
    rerender({
      activeWs: 'beta',
      serverConfig: null,
      serverYaml: null,
      serverVersion: null,
      serverSyncNonce: 1,
      canEditActive: false,
    });
    expect(result.current.config).toBeNull();
    expect(result.current.yamlText).toBe('');
  });
});

describe('useWorkspaceNavigation', () => {
  beforeEach(() => {
    window.history.replaceState(null, '', '/');
  });

  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('manages navigation history, keyboard shortcuts, History API routes, popstate, and document title', async () => {
    const onSwitchProject = vi.fn().mockResolvedValue(undefined);
    const onGlobalSave = vi.fn().mockResolvedValue(undefined);
    const onUndoDraft = vi.fn();
    const onToggleCommandPalette = vi.fn();
    const preferredTableRef: { current: string | undefined } = { current: 'public.ORDERS' };

    const { result, rerender } = renderHook(
      (props: {
        activeWs: string | null;
        schema: SchemaResponse | null;
        hasUnsaved: boolean;
        undoCount: number;
        authMe: AuthMeResponse | null;
      }) =>
        useWorkspaceNavigation({
          ...props,
          workspaces: [WORKSPACE_ALPHA, WORKSPACE_SAMPLE],
          preferredTableRef,
          authLoaded: true,
          appBrandName: 'SDG Studio',
          onSwitchProject,
          onGlobalSave,
          onUndoDraft,
          onToggleCommandPalette,
        }),
      {
        initialProps: {
          activeWs: 'alpha' as string | null,
          schema: BASE_SCHEMA as SchemaResponse | null,
          hasUnsaved: true,
          undoCount: 2,
          authMe: null as AuthMeResponse | null,
        },
      }
    );

    expect(result.current.selectedTable).toBe('public.ORDERS');
    expect(result.current.describeView('rules', 'public.ORDERS')).toBe('public.ORDERS');
    expect(result.current.describeView('rules', 'MISSING')).toBe('MISSING');
    expect(result.current.describeView('runs', null)).toBe('Generate');

    // Push history navigation + goBack
    act(() => {
      result.current.navigateTo('rules', { table: 'public.CUSTOMERS', pushHistory: true });
    });
    expect(result.current.navHistory).toHaveLength(1);
    expect(window.location.pathname).toBe('/projects/alpha/tables/public.CUSTOMERS');
    expect(document.title).toBe('Table Rules · alpha · SDG Studio');

    act(() => result.current.handleGoBack());
    expect(result.current.section).toBe('sources');
    act(() => result.current.handleGoBack());
    expect(result.current.section).toBe('business-rules');

    // Keyboard shortcuts: Cmd+K, Cmd+Shift+Enter (non-editable vs input), Cmd+S, Cmd+Z, beforeunload
    act(() => {
      window.dispatchEvent(new KeyboardEvent('keydown', { key: 'k', metaKey: true, cancelable: true }));
    });
    expect(onToggleCommandPalette).toHaveBeenCalledTimes(1);

    const input = document.createElement('input');
    document.body.appendChild(input);
    act(() => {
      input.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', metaKey: true, shiftKey: true, bubbles: true }));
      input.dispatchEvent(new KeyboardEvent('keydown', { key: 'z', metaKey: true, bubbles: true }));
    });
    expect(result.current.section).toBe('business-rules');
    expect(onUndoDraft).not.toHaveBeenCalled();
    input.remove();

    act(() => {
      document.body.dispatchEvent(
        new KeyboardEvent('keydown', { key: 's', ctrlKey: true, bubbles: true, cancelable: true })
      );
      document.body.dispatchEvent(
        new KeyboardEvent('keydown', { key: 'z', ctrlKey: true, bubbles: true, cancelable: true })
      );
      document.body.dispatchEvent(
        new KeyboardEvent('keydown', { key: 'Enter', ctrlKey: true, shiftKey: true, bubbles: true, cancelable: true })
      );
    });
    expect(onGlobalSave).toHaveBeenCalledTimes(1);
    expect(onUndoDraft).toHaveBeenCalledTimes(1);
    expect(result.current.section).toBe('runs');

    const beforeUnload = new Event('beforeunload', { cancelable: true });
    window.dispatchEvent(beforeUnload);
    expect(beforeUnload.defaultPrevented).toBe(true);

    // Popstate for same workspace and different workspace
    act(() => {
      window.history.pushState(null, '', '/projects/alpha/tables/public.ORDERS');
      window.dispatchEvent(new PopStateEvent('popstate'));
    });
    expect(result.current.section).toBe('rules');
    expect(result.current.selectedTable).toBe('public.ORDERS');

    act(() => {
      window.history.pushState(null, '', '/projects/retail-sample/yaml');
      window.dispatchEvent(new PopStateEvent('popstate'));
    });
    await waitFor(() => expect(onSwitchProject).toHaveBeenCalledWith('retail-sample', undefined));

    // OIDC sign-in title and empty schema tables
    rerender({
      activeWs: 'alpha',
      schema: { ...BASE_SCHEMA, tables: [] },
      hasUnsaved: false,
      undoCount: 0,
      authMe: {
        authenticated: false,
        authMode: 'oidc',
        providerName: 'Okta',
        loginUrl: '/login',
        logoutUrl: null,
        user: null,
        devPersonas: [],
      },
    });
    expect(result.current.selectedTable).toBeNull();
    expect(document.title).toBe('Sign in · SDG Studio');
  });

  it('redirects /templates and /yaml?tab=vending aliases via replaceState', () => {
    const replaceSpy = vi.spyOn(window.history, 'replaceState');
    window.history.replaceState(null, '', '/projects/alpha/templates');
    replaceSpy.mockClear();

    const { result, unmount } = renderHook(() =>
      useWorkspaceNavigation({
        activeWs: 'alpha',
        workspaces: [WORKSPACE_ALPHA],
        schema: BASE_SCHEMA,
        preferredTableRef: { current: undefined },
        authLoaded: true,
        authMe: null,
        appBrandName: 'SDG Studio',
        hasUnsaved: false,
        undoCount: 0,
        onSwitchProject: vi.fn().mockResolvedValue(undefined),
        onGlobalSave: vi.fn().mockResolvedValue(undefined),
        onUndoDraft: vi.fn(),
        onToggleCommandPalette: vi.fn(),
      })
    );

    expect(result.current.section).toBe('business-rules');
    expect(result.current.rulesTab).toBe('templates');
    expect(`${window.location.pathname}${window.location.search}`).toBe('/projects/alpha/business-rules?tab=templates');
    expect(replaceSpy).toHaveBeenCalledWith(null, '', '/projects/alpha/business-rules?tab=templates');
    unmount();

    // /yaml?tab=vending redirects cleanly to /vending
    window.history.replaceState(null, '', '/projects/alpha/yaml?tab=vending');
    replaceSpy.mockClear();
    const vendingHook = renderHook(() =>
      useWorkspaceNavigation({
        activeWs: 'alpha',
        workspaces: [WORKSPACE_ALPHA],
        schema: BASE_SCHEMA,
        preferredTableRef: { current: undefined },
        authLoaded: true,
        authMe: null,
        appBrandName: 'SDG Studio',
        hasUnsaved: false,
        undoCount: 0,
        onSwitchProject: vi.fn().mockResolvedValue(undefined),
        onGlobalSave: vi.fn().mockResolvedValue(undefined),
        onUndoDraft: vi.fn(),
        onToggleCommandPalette: vi.fn(),
      })
    );
    expect(vendingHook.result.current.section).toBe('vending');
    expect(`${window.location.pathname}${window.location.search}`).toBe('/projects/alpha/vending');
    expect(replaceSpy).toHaveBeenCalledWith(null, '', '/projects/alpha/vending');
  });
});

describe('useWorkspaceSession', () => {
  beforeEach(() => {
    window.history.replaceState(null, '', '/projects/retail-sample/runs');
    vi.spyOn(notifications, 'show').mockImplementation(() => '');
  });

  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('loads session data, selects route workspace, manages persona switch, logout, permissions, and refresh', async () => {
    const devAuth: AuthMeResponse = {
      authenticated: true,
      authMode: 'dev',
      appName: 'Custom SDG',
      providerName: 'Dev Mode',
      loginUrl: null,
      logoutUrl: null,
      user: {
        userId: 'u-1',
        email: 'editor@sdg.local',
        displayName: 'Editor User',
        appAdmin: false,
        groups: ['engineering'],
        authMethod: 'dev',
        canCreateProject: true,
        canAccessAdminPortal: false,
        canManageApiTokens: true,
        globalPermissions: ['PROJECT_CREATE'],
      },
      devPersonas: [],
    };

    vi.spyOn(api, 'getAuthMe').mockResolvedValue(devAuth);
    vi.spyOn(api, 'getMetadata').mockResolvedValue({
      allowProjectDelete: true,
      storageMode: 'database',
      storageEngine: 'PostgreSQL',
    });
    const listWsSpy = vi.spyOn(api, 'listWorkspaces').mockResolvedValue([WORKSPACE_ALPHA, WORKSPACE_SAMPLE]);
    vi.spyOn(api, 'getSchema').mockResolvedValue(BASE_SCHEMA);
    vi.spyOn(api, 'getConfigWithVersion').mockResolvedValue({ data: BASE_CONFIG, version: 2 });
    vi.spyOn(api, 'getConfigYaml').mockResolvedValue('name: alpha\n');
    vi.spyOn(api, 'listWorkspaceRuns').mockResolvedValue([BASE_RUN]);

    const onBeforeProjectSwitch = vi.fn();
    const { wrapper } = createQueryWrapper();
    const { result } = renderHook(() => useWorkspaceSession({ onBeforeProjectSwitch }), { wrapper });

    await waitFor(() => expect(result.current.activeWs).toBe('retail-sample'));
    expect(result.current.appBrandName).toBe('Custom SDG');
    expect(result.current.activeUserRole).toBe('VIEWER');
    expect(result.current.canEditActive).toBe(false);
    expect(result.current.canCreateProjects).toBe(true);
    expect(result.current.projectSelectData).toHaveLength(2);

    // Session expired listener
    act(() => {
      window.dispatchEvent(new CustomEvent('sdg:unauthorized'));
    });
    expect(notifications.show).toHaveBeenCalledWith(expect.objectContaining({ id: 'sdg-session-expired' }));

    // Switch project & refresh active project & invalidate runs
    await act(async () => result.current.switchProject('alpha', 'public.ORDERS'));
    expect(onBeforeProjectSwitch).toHaveBeenCalledTimes(1);
    expect(result.current.activeWs).toBe('alpha');
    expect(result.current.canEditActive).toBe(true);

    await act(async () => result.current.refreshActiveProject());
    expect(result.current.serverSyncNonce).toBe(1);
    act(() => result.current.invalidateProjectRuns());

    // loadWorkspaces paths: same activeWs, fallback to list[0], and empty list
    await act(async () => result.current.loadWorkspaces('alpha'));
    listWsSpy.mockResolvedValueOnce([WORKSPACE_SAMPLE]);
    await act(async () => result.current.loadWorkspaces('nonexistent'));
    expect(result.current.activeWs).toBe('retail-sample');

    listWsSpy.mockResolvedValueOnce([]);
    await act(async () => result.current.loadWorkspaces());
    expect(result.current.activeWs).toBeNull();

    // Persona switch (success & failure)
    const onResetAdmin = vi.fn();
    listWsSpy.mockResolvedValue([WORKSPACE_ALPHA]);
    vi.spyOn(api, 'switchDevPersona')
      .mockResolvedValueOnce({ ...devAuth, user: { ...devAuth.user!, canAccessAdminPortal: false } })
      .mockRejectedValueOnce(new Error('unknown persona'));
    await act(async () => result.current.handleSwitchDevPersona('viewer@sdg.local', onResetAdmin));
    expect(onResetAdmin).toHaveBeenCalledTimes(1);
    await act(async () => result.current.handleSwitchDevPersona('bad@sdg.local', onResetAdmin));

    // Logout (local clear & error) — server reports unauthenticated after logout
    vi.spyOn(api, 'getAuthMe').mockResolvedValue({ ...devAuth, authenticated: false, user: null });
    listWsSpy.mockResolvedValue([]);
    vi.spyOn(api, 'logout')
      .mockResolvedValueOnce({ loggedOut: true })
      .mockRejectedValueOnce(new Error('logout failed'));
    await act(async () => result.current.handleLogout());
    expect(result.current.activeWs).toBeNull();
    await act(async () => result.current.handleLogout());
  });

  it('surfaces projects load errors via notification', async () => {
    vi.spyOn(api, 'getAuthMe').mockResolvedValue({
      authenticated: true,
      authMode: 'none',
      providerName: 'Open',
      loginUrl: null,
      logoutUrl: null,
      user: null,
      devPersonas: [],
    });
    vi.spyOn(api, 'getMetadata').mockResolvedValue({ allowProjectDelete: false });
    vi.spyOn(api, 'listWorkspaces').mockRejectedValue(new Error('backend offline'));

    const { wrapper } = createQueryWrapper();
    renderHook(() => useWorkspaceSession(), { wrapper });

    await waitFor(() =>
      expect(notifications.show).toHaveBeenCalledWith(expect.objectContaining({ id: 'sdg-workspaces-load-error' }))
    );
  });
});
