import * as duckdb from '@duckdb/duckdb-wasm';
import duckdbEhWorkerUrl from '@duckdb/duckdb-wasm/dist/duckdb-browser-eh.worker.js?url';
import duckdbEhWasmUrl from '@duckdb/duckdb-wasm/dist/duckdb-eh.wasm?url';
import { MAX_RANGE_CACHE_BYTES, RangeBlockCache, validateArtifactRangeUrl } from './rangeBlockCache';

export const DUCKDB_QUERY_TIMEOUT_MS = 15_000;
export const DUCKDB_IDLE_TIMEOUT_MS = 120_000;
export const DUCKDB_PAGE_SIZE = 200;

const SANDBOX_BOOT_SQL = [
  'SET autoinstall_known_extensions=false;',
  'SET autoload_known_extensions=false;',
  'SET allow_unsigned_extensions=false;',
  "SET memory_limit='512MB';",
  'SET lock_configuration=true;',
].join('\n');

export interface PagedQueryResult {
  columns: string[];
  rows: Record<string, unknown>[];
  hasMore: boolean;
  totalFetched: number;
  nextPage: () => Promise<{ rows: Record<string, unknown>[]; hasMore: boolean; totalFetched: number }>;
  close: () => Promise<void>;
}

export interface RegisteredRemoteArtifact {
  virtualName: string;
  sizeBytes: number;
  mode: 'RANGE_CACHE_BUFFER' | 'HTTP_RANGE';
}

export interface DuckDbQueryRunner {
  registerLocalFile(virtualName: string, file: File): Promise<void>;
  registerRemoteArtifact(virtualName: string, rawUrl: string): Promise<RegisteredRemoteArtifact>;
  dropFile(virtualName: string): Promise<void>;
  queryRows(sql: string, maxRows?: number): Promise<{ columns: string[]; rows: Record<string, unknown>[] }>;
  queryPaged(sql: string, pageSize?: number): Promise<PagedQueryResult>;
  exec(sql: string): Promise<void>;
  terminate(): Promise<void>;
  getEpoch?(): number;
}

function normalizeArrowValue(val: unknown): unknown {
  if (val === null || val === undefined) return null;
  if (typeof val === 'bigint') {
    return val >= BigInt(Number.MIN_SAFE_INTEGER) && val <= BigInt(Number.MAX_SAFE_INTEGER)
      ? Number(val)
      : val.toString();
  }
  if (val instanceof Date) return val.toISOString();
  if (ArrayBuffer.isView(val)) {
    return Array.from(val as Uint8Array).join(',');
  }
  if (typeof val === 'object' && typeof (val as { toJSON?: () => unknown }).toJSON === 'function') {
    return (val as { toJSON: () => unknown }).toJSON();
  }
  return val;
}

class AirGappedDuckDbWorkerClient implements DuckDbQueryRunner {
  private worker: Worker | null = null;
  private db: duckdb.AsyncDuckDB | null = null;
  private conn: duckdb.AsyncDuckDBConnection | null = null;
  private initPromise: Promise<duckdb.AsyncDuckDBConnection> | null = null;
  private idleTimer: ReturnType<typeof setTimeout> | null = null;
  private readonly rangeCache = new RangeBlockCache();
  private readonly registeredLocal = new Map<string, File>();
  private readonly registeredRemote = new Map<string, string>();
  private epoch = 0;

  getEpoch(): number {
    return this.epoch;
  }

  private touchIdleTimer(): void {
    if (this.idleTimer !== null) {
      clearTimeout(this.idleTimer);
    }
    this.idleTimer = setTimeout(() => {
      void this.terminate();
    }, DUCKDB_IDLE_TIMEOUT_MS);
  }

  private async ensureReady(): Promise<{ db: duckdb.AsyncDuckDB; conn: duckdb.AsyncDuckDBConnection }> {
    this.touchIdleTimer();
    if (this.db && this.conn) {
      return { db: this.db, conn: this.conn };
    }
    if (this.initPromise) {
      const conn = await this.initPromise;
      if (!this.db) throw new Error('DuckDB worker terminated during initialization.');
      return { db: this.db, conn };
    }

    this.initPromise = this.bootWorker();
    try {
      const conn = await this.initPromise;
      if (!this.db) throw new Error('DuckDB worker failed to initialize.');
      return { db: this.db, conn };
    } finally {
      this.initPromise = null;
    }
  }

  private async bootWorker(): Promise<duckdb.AsyncDuckDBConnection> {
    if (typeof Worker === 'undefined') {
      throw new Error('Web Workers are unavailable in this browser environment.');
    }
    // Instantiate classic Emscripten worker directly from Vite ?url asset (never blob: or createWorker)
    const worker = new Worker(duckdbEhWorkerUrl);
    const db = new duckdb.AsyncDuckDB(new duckdb.VoidLogger(), worker);
    this.worker = worker;
    this.db = db;

    await db.instantiate(duckdbEhWasmUrl);
    await db.open({
      query: {
        castBigIntToDouble: true,
        castDecimalToDouble: true,
        castTimestampToDate: true,
      },
    });
    const conn = await db.connect();
    await conn.query(SANDBOX_BOOT_SQL);
    this.conn = conn;
    this.epoch += 1;

    // Re-register active files if worker respawned after timeout or idle kill
    for (const [vName, file] of this.registeredLocal.entries()) {
      await db.registerFileHandle(vName, file, duckdb.DuckDBDataProtocol.BROWSER_FILEREADER, true);
    }
    for (const [vName, rawUrl] of this.registeredRemote.entries()) {
      await this.bindRemoteArtifact(db, vName, rawUrl);
    }
    return conn;
  }

  private async bindRemoteArtifact(
    db: duckdb.AsyncDuckDB,
    virtualName: string,
    rawUrl: string
  ): Promise<RegisteredRemoteArtifact> {
    const validatedUrl = validateArtifactRangeUrl(rawUrl);
    const info = await this.rangeCache.stat(validatedUrl);
    if (info.totalLength >= 0 && info.totalLength <= MAX_RANGE_CACHE_BYTES) {
      const bytes = await this.rangeCache.readAll(validatedUrl, MAX_RANGE_CACHE_BYTES);
      await db.registerFileBuffer(virtualName, bytes);
      return { virtualName, sizeBytes: info.totalLength, mode: 'RANGE_CACHE_BUFFER' };
    }
    await db.registerFileURL(virtualName, validatedUrl, duckdb.DuckDBDataProtocol.HTTP, false);
    return { virtualName, sizeBytes: info.totalLength, mode: 'HTTP_RANGE' };
  }

  private async withWatchdog<T>(operation: () => Promise<T>): Promise<T> {
    this.touchIdleTimer();
    let timerId: ReturnType<typeof setTimeout> | null = null;
    try {
      return await Promise.race([
        operation(),
        new Promise<never>((_, reject) => {
          timerId = setTimeout(() => {
            void this.hardKillWorker();
            reject(
              new Error('DuckDB query timed out after 15 seconds. Worker was terminated and will respawn on next run.')
            );
          }, DUCKDB_QUERY_TIMEOUT_MS);
        }),
      ]);
    } finally {
      if (timerId !== null) clearTimeout(timerId);
      this.touchIdleTimer();
    }
  }

  private async hardKillWorker(): Promise<void> {
    if (this.idleTimer !== null) {
      clearTimeout(this.idleTimer);
      this.idleTimer = null;
    }
    this.epoch += 1;
    const w = this.worker;
    this.worker = null;
    this.db = null;
    this.conn = null;
    this.initPromise = null;
    if (w) {
      try {
        w.terminate();
      } catch {
        // Ignore termination errors
      }
    }
  }

  async registerLocalFile(virtualName: string, file: File): Promise<void> {
    this.registeredLocal.set(virtualName, file);
    const { db } = await this.ensureReady();
    await db.registerFileHandle(virtualName, file, duckdb.DuckDBDataProtocol.BROWSER_FILEREADER, true);
  }

  async registerRemoteArtifact(virtualName: string, rawUrl: string): Promise<RegisteredRemoteArtifact> {
    const validated = validateArtifactRangeUrl(rawUrl);
    this.registeredRemote.set(virtualName, validated);
    const { db } = await this.ensureReady();
    return this.bindRemoteArtifact(db, virtualName, validated);
  }

  async dropFile(virtualName: string): Promise<void> {
    this.registeredLocal.delete(virtualName);
    this.registeredRemote.delete(virtualName);
    if (this.db) {
      try {
        await this.db.dropFile(virtualName);
      } catch {
        // Ignore missing file errors
      }
    }
  }

  async exec(sql: string): Promise<void> {
    const { conn } = await this.ensureReady();
    await this.withWatchdog(async () => {
      await conn.query(sql);
    });
  }

  async queryRows(
    sql: string,
    maxRows = DUCKDB_PAGE_SIZE
  ): Promise<{ columns: string[]; rows: Record<string, unknown>[] }> {
    const page = await this.queryPaged(sql, maxRows);
    try {
      return { columns: page.columns, rows: page.rows };
    } finally {
      await page.close();
    }
  }

  async queryPaged(sql: string, pageSize = DUCKDB_PAGE_SIZE): Promise<PagedQueryResult> {
    const { conn } = await this.ensureReady();
    const limit = Math.max(1, pageSize);

    const reader = await this.withWatchdog(() => conn.send(sql));
    const columns: string[] = [];
    const bufferedRows: Record<string, unknown>[] = [];
    let exhausted = false;
    let totalFetched = 0;

    const pullNextBatch = async (): Promise<boolean> => {
      const next = (await this.withWatchdog(() => reader.next())) as IteratorResult<{
        schema: { fields: ReadonlyArray<{ name: string }> };
        numRows: number;
        getChildAt(index: number): { get(row: number): unknown } | null | undefined;
      }>;
      if (next.done || !next.value) {
        exhausted = true;
        return false;
      }
      const batch = next.value;
      if (columns.length === 0) {
        for (const field of batch.schema.fields) {
          columns.push(field.name);
        }
      }
      const colVectors = columns.map((_, cIdx) => batch.getChildAt(cIdx));
      for (let r = 0; r < batch.numRows; r++) {
        const row: Record<string, unknown> = {};
        for (let c = 0; c < columns.length; c++) {
          row[columns[c]] = normalizeArrowValue(colVectors[c]?.get(r));
        }
        bufferedRows.push(row);
      }
      return true;
    };

    const readPage = async (): Promise<{ rows: Record<string, unknown>[]; hasMore: boolean; totalFetched: number }> => {
      while (bufferedRows.length < limit + 1 && !exhausted) {
        const got = await pullNextBatch();
        if (!got) break;
      }
      const sliceCount = Math.min(limit, bufferedRows.length);
      const rows = bufferedRows.splice(0, sliceCount);
      totalFetched += rows.length;
      const hasMore = bufferedRows.length > 0 || !exhausted;
      return { rows, hasMore, totalFetched };
    };

    const first = await readPage();
    return {
      columns,
      rows: first.rows,
      hasMore: first.hasMore,
      totalFetched: first.totalFetched,
      nextPage: readPage,
      close: async () => {
        exhausted = true;
        bufferedRows.length = 0;
        try {
          if (typeof reader.cancel === 'function') {
            await reader.cancel();
          }
        } catch {
          // Ignore cancel errors
        }
      },
    };
  }

  async terminate(): Promise<void> {
    this.registeredLocal.clear();
    this.registeredRemote.clear();
    this.rangeCache.clear();
    await this.hardKillWorker();
  }
}

let sharedClient: AirGappedDuckDbWorkerClient | null = null;

export function getDuckDbWorkerClient(): DuckDbQueryRunner {
  if (!sharedClient) {
    sharedClient = new AirGappedDuckDbWorkerClient();
  }
  return sharedClient;
}

export async function terminateDuckDbWorker(): Promise<void> {
  if (sharedClient) {
    await sharedClient.terminate();
  }
}
