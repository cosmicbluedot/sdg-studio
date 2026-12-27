import { vendLocalSlice, type ExecCommandFn } from './local.js';
import type { SdgClientLike, SdgSliceData, SdgSliceOptions, SliceFormat } from './types.js';

interface SdkModule {
  SdgClient: new (opts: {
    baseUrl: string;
    apiKey?: string;
    fetchImpl?: typeof fetch;
  }) => SdgClientLike;
}

async function loadSdkModule(): Promise<SdkModule> {
  const pkgName = '@sdg-studio/sdk';
  try {
    return (await import(pkgName)) as SdkModule;
  } catch {
    const monorepoPath = '../../sdg-sdk-ts/dist/index.js';
    return (await import(monorepoPath)) as SdkModule;
  }
}

function resolveServerUrl(options: SdgSliceOptions): string | undefined {
  if (options.forceLocal) return undefined;
  const raw = options.serverUrl?.trim() || process.env.SDG_URL?.trim();
  return raw ? raw : undefined;
}

function resolveApiKey(options: SdgSliceOptions): string | undefined {
  const raw = options.apiKey?.trim() || process.env.SDG_API_KEY?.trim();
  return raw ? raw : undefined;
}

/**
 * Dual-mode dataset vending helper:
 * - Uses `@sdg-studio/sdk` `SdgClient` when `serverUrl` or `SDG_URL` is configured.
 * - Defaults to offline `sdg vend` CLI execution (`LocalSliceVendor`).
 */
export async function vendSlice(
  options: SdgSliceOptions = {},
  execFn?: ExecCommandFn
): Promise<SdgSliceData> {
  const baseUrl = resolveServerUrl(options);
  if (!baseUrl && !options.client) {
    return vendLocalSlice(options, execFn);
  }

  const project = options.project?.trim();
  if (!project) {
    throw new Error('vendSlice requires options.project when SDG_URL or serverUrl is configured.');
  }

  const client =
    options.client ??
    new (await loadSdkModule()).SdgClient({
      baseUrl: baseUrl!,
      apiKey: resolveApiKey(options),
      fetchImpl: options.fetchImpl,
    });

  const format: SliceFormat = options.format ?? 'JSON';
  const scenario = options.scenario?.trim();

  if (scenario) {
    const payload: Record<string, unknown> = {
      holder: `ts-test:${Date.now()}`,
      format,
    };
    if (options.ttlSeconds !== undefined && options.ttlSeconds > 0) {
      payload.ttlSeconds = options.ttlSeconds;
    }
    const resp = await client.vending.checkout(project, scenario, payload, {
      idempotencyKey: options.idempotencyKey,
    });
    const lease = (resp.lease as Record<string, unknown> | undefined) ?? {};
    const leaseId = String(lease.leaseId ?? '');
    let released = false;
    const release = async (): Promise<void> => {
      if (released || !leaseId) return;
      released = true;
      await client.vending.release(project, leaseId, {
        burn: Boolean(options.burnAfterUse),
        skipRollback: Boolean(options.skipRollback),
      });
    };
    const tables = (resp.tables as Record<string, Record<string, unknown>[]> | undefined) ?? {};
    const rowCounts =
      (lease.rowCounts as Record<string, number> | undefined) ??
      Object.fromEntries(Object.entries(tables).map(([k, v]) => [k, v.length]));
    return {
      mode: 'http',
      vendId: leaseId,
      leaseId,
      project,
      scenario,
      seed: Number(lease.seed ?? 0),
      durationMs: 0,
      format: ((resp.format as SliceFormat | undefined) ?? format) as SliceFormat,
      qualityPassed: resp.qualityPassed !== false,
      truncated: Boolean(resp.truncated),
      servedFromPool: Boolean(resp.servedFromPool),
      rowCounts,
      columns: (resp.columns as Record<string, string[]> | undefined) ?? {},
      tables,
      formattedText: (resp.formattedText as string | null | undefined) ?? null,
      formattedFiles: (resp.formattedFiles as Record<string, string> | null | undefined) ?? null,
      release,
    };
  }

  const vendPayload: Record<string, unknown> = {
    rowsPerTable: Math.max(1, options.rows ?? 1),
    format,
  };
  if (options.seed !== undefined) vendPayload.seed = options.seed;
  if (options.tables && options.tables.length > 0) {
    vendPayload.subsetTables = options.tables;
    vendPayload.includeChildTables = options.includeChildren !== false;
  }
  const resp = await client.vending.vend(project, vendPayload, {
    idempotencyKey: options.idempotencyKey,
  });
  return {
    mode: 'http',
    vendId: String(resp.vendId ?? ''),
    project,
    seed: Number(resp.seed ?? 0),
    durationMs: Number(resp.durationMs ?? 0),
    format: ((resp.format as SliceFormat | undefined) ?? format) as SliceFormat,
    qualityPassed: resp.qualityPassed !== false,
    truncated: Boolean(resp.truncated),
    servedFromPool: false,
    rowCounts: (resp.rowCounts as Record<string, number> | undefined) ?? {},
    columns: (resp.columns as Record<string, string[]> | undefined) ?? {},
    tables: (resp.tables as Record<string, Record<string, unknown>[]> | undefined) ?? {},
    formattedText: (resp.formattedText as string | null | undefined) ?? null,
    formattedFiles: (resp.formattedFiles as Record<string, string> | null | undefined) ?? null,
  };
}
