export const MAX_RANGE_CACHE_BYTES = 64 * 1024 * 1024;
export const RANGE_BLOCK_SIZE_BYTES = 1_048_576;

export interface ArtifactStat {
  url: string;
  totalLength: number;
  etag: string | null;
  contentType: string | null;
  acceptRanges: boolean;
}

export type FetchLike = (input: RequestInfo | URL, init?: RequestInit) => Promise<Response>;

export interface RangeBlockCacheOptions {
  maxCacheBytes?: number;
  blockSizeBytes?: number;
  origin?: string;
  fetchImpl?: FetchLike;
}

/**
 * Strictly validates that {@code rawUrl} resolves to a same-origin run artifact download route
 * {@code /api/v1/runs/<runId>/files/<relPath>} with no query string, fragment, or path traversal.
 */
export function validateArtifactRangeUrl(rawUrl: string, expectedOrigin?: string): string {
  const trimmed = rawUrl.trim();
  if (!trimmed) {
    throw new Error('Artifact URL must not be blank.');
  }
  const resolvedOrigin =
    expectedOrigin ?? (typeof window !== 'undefined' ? window.location.origin : 'http://localhost');

  let parsed: URL;
  try {
    parsed = new URL(trimmed, resolvedOrigin);
  } catch {
    throw new Error(`Invalid artifact URL: ${rawUrl}`);
  }

  if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') {
    throw new Error(`Disallowed protocol for artifact URL: ${parsed.protocol}`);
  }
  if (parsed.origin !== resolvedOrigin) {
    throw new Error(`Cross-origin artifact URL is forbidden: ${parsed.origin}`);
  }
  if (parsed.search || parsed.hash) {
    throw new Error('Artifact range URL must not contain query parameters or fragments.');
  }

  const rawSegments = parsed.pathname.split('/').slice(1);
  // Expect: api / v1 / runs / <runId> / files / <relPath...>
  if (
    rawSegments.length < 6 ||
    rawSegments[0] !== 'api' ||
    rawSegments[1] !== 'v1' ||
    rawSegments[2] !== 'runs' ||
    rawSegments[4] !== 'files'
  ) {
    throw new Error(`Artifact URL must match /api/v1/runs/<runId>/files/<relPath>: ${parsed.pathname}`);
  }

  const targetSegments = [rawSegments[3], ...rawSegments.slice(5)];
  for (const rawSeg of targetSegments) {
    if (!rawSeg) {
      throw new Error(`Artifact URL contains an empty path segment: ${parsed.pathname}`);
    }
    let decoded: string;
    try {
      decoded = decodeURIComponent(rawSeg);
    } catch {
      throw new Error(`Artifact URL contains invalid percent-encoding: ${rawSeg}`);
    }
    for (const candidate of [rawSeg, decoded]) {
      if (
        !candidate ||
        candidate === '.' ||
        candidate === '..' ||
        candidate.includes('\\') ||
        candidate.includes('/') ||
        candidate.includes('\0')
      ) {
        throw new Error(`Unsafe path segment in artifact URL: ${rawSeg}`);
      }
    }
  }

  return parsed.toString();
}

export class RangeBlockCache {
  private readonly maxCacheBytes: number;
  private readonly blockSizeBytes: number;
  private readonly origin?: string;
  private readonly fetchImpl: FetchLike;
  private readonly cache = new Map<string, Uint8Array>();
  private readonly statCache = new Map<string, ArtifactStat>();
  private currentBytes = 0;

  constructor(options: RangeBlockCacheOptions = {}) {
    this.maxCacheBytes = Math.max(1, options.maxCacheBytes ?? MAX_RANGE_CACHE_BYTES);
    this.blockSizeBytes = Math.max(1, options.blockSizeBytes ?? RANGE_BLOCK_SIZE_BYTES);
    this.origin = options.origin;
    this.fetchImpl = options.fetchImpl ?? ((input, init) => fetch(input, init));
  }

  get cachedBytes(): number {
    return this.currentBytes;
  }

  get cachedBlockCount(): number {
    return this.cache.size;
  }

  clear(): void {
    this.cache.clear();
    this.statCache.clear();
    this.currentBytes = 0;
  }

  async stat(rawUrl: string): Promise<ArtifactStat> {
    const url = validateArtifactRangeUrl(rawUrl, this.origin);
    const existing = this.statCache.get(url);
    if (existing) {
      return existing;
    }

    const res = await this.fetchImpl(url, {
      method: 'HEAD',
      credentials: 'same-origin',
    });
    if (!res.ok) {
      throw new Error(`HEAD ${url} failed (${res.status} ${res.statusText})`);
    }

    const lenRaw = res.headers.get('Content-Length');
    const parsedLen = lenRaw !== null ? Number(lenRaw) : -1;
    const totalLength = Number.isFinite(parsedLen) && parsedLen >= 0 ? Math.trunc(parsedLen) : -1;
    const stat: ArtifactStat = {
      url,
      totalLength,
      etag: res.headers.get('ETag'),
      contentType: res.headers.get('Content-Type'),
      acceptRanges: (res.headers.get('Accept-Ranges') ?? '').toLowerCase() === 'bytes',
    };
    this.statCache.set(url, stat);
    return stat;
  }

  /**
   * Reads {@code [start, start + length)} using 1 MB aligned coalescing HTTP Range requests
   * backed by the 64 MB LRU block cache.
   */
  async readRange(rawUrl: string, start: number, length: number): Promise<Uint8Array> {
    const url = validateArtifactRangeUrl(rawUrl, this.origin);
    if (!Number.isInteger(start) || start < 0) {
      throw new Error(`Invalid range start: ${start}`);
    }
    if (!Number.isInteger(length) || length < 0) {
      throw new Error(`Invalid range length: ${length}`);
    }
    if (length === 0) {
      return new Uint8Array(0);
    }

    const knownTotal = this.statCache.get(url)?.totalLength ?? -1;
    const clampedEndExclusive = knownTotal >= 0 ? Math.min(start + length, knownTotal) : start + length;
    if (clampedEndExclusive <= start) {
      return new Uint8Array(0);
    }

    const firstBlock = Math.floor(start / this.blockSizeBytes);
    const lastBlock = Math.floor((clampedEndExclusive - 1) / this.blockSizeBytes);
    const requiredWindowBytes = (lastBlock - firstBlock + 1) * this.blockSizeBytes;
    if (requiredWindowBytes > this.maxCacheBytes) {
      throw new Error(
        `Range read (${clampedEndExclusive - start} bytes across ${lastBlock - firstBlock + 1} blocks) exceeds in-memory Range cache cap (${this.maxCacheBytes} bytes).`
      );
    }

    // Coalesce contiguous missing blocks into minimal Range GET requests
    let runStartBlock: number | null = null;
    for (let b = firstBlock; b <= lastBlock + 1; b++) {
      const missing = b <= lastBlock && !this.hasBlock(url, b);
      if (missing && runStartBlock === null) {
        runStartBlock = b;
      } else if (!missing && runStartBlock !== null) {
        await this.fetchCoalescedBlocks(url, runStartBlock, b - 1, knownTotal);
        runStartBlock = null;
      }
    }

    // Recompute end after fetch in case Content-Range revealed totalLength
    const resolvedTotal = this.statCache.get(url)?.totalLength ?? -1;
    const finalEndExclusive = resolvedTotal >= 0 ? Math.min(clampedEndExclusive, resolvedTotal) : clampedEndExclusive;
    const resultLen = Math.max(0, finalEndExclusive - start);
    const out = new Uint8Array(resultLen);
    let outOffset = 0;

    for (let b = firstBlock; b <= lastBlock && outOffset < resultLen; b++) {
      const block = this.getBlock(url, b);
      if (!block || block.length === 0) break;
      const blockStart = b * this.blockSizeBytes;
      const copyStartInBlock = Math.max(0, start - blockStart);
      const copyEndInBlock = Math.min(block.length, finalEndExclusive - blockStart);
      if (copyEndInBlock <= copyStartInBlock) break;
      const slice = block.subarray(copyStartInBlock, copyEndInBlock);
      out.set(slice, outOffset);
      outOffset += slice.length;
    }

    return outOffset === out.length ? out : out.subarray(0, outOffset);
  }

  /**
   * Reads the entire artifact into memory through 1 MB coalescing block reads when its size fits
   * within {@code maxBytes} (defaults to the 64 MB cache limit).
   */
  async readAll(rawUrl: string, maxBytes = this.maxCacheBytes): Promise<Uint8Array> {
    const info = await this.stat(rawUrl);
    if (info.totalLength === 0) {
      return new Uint8Array(0);
    }
    if (info.totalLength > maxBytes) {
      throw new Error(
        `Artifact size (${info.totalLength} bytes) exceeds in-memory Range cache cap (${maxBytes} bytes).`
      );
    }
    if (info.totalLength > 0) {
      return this.readRange(info.url, 0, info.totalLength);
    }

    // Fallback when server omitted Content-Length
    const res = await this.fetchImpl(info.url, { credentials: 'same-origin' });
    if (!res.ok) {
      throw new Error(`GET ${info.url} failed (${res.status} ${res.statusText})`);
    }
    const buf = new Uint8Array(await res.arrayBuffer());
    if (buf.length > maxBytes) {
      throw new Error(`Artifact size (${buf.length} bytes) exceeds in-memory Range cache cap (${maxBytes} bytes).`);
    }
    return buf;
  }

  private async fetchCoalescedBlocks(
    url: string,
    startBlock: number,
    endBlock: number,
    knownTotal: number
  ): Promise<void> {
    const byteStart = startBlock * this.blockSizeBytes;
    const rawEndInclusive = (endBlock + 1) * this.blockSizeBytes - 1;
    const byteEndInclusive = knownTotal > 0 ? Math.min(rawEndInclusive, knownTotal - 1) : rawEndInclusive;

    const res = await this.fetchImpl(url, {
      method: 'GET',
      headers: { Range: `bytes=${byteStart}-${byteEndInclusive}` },
      credentials: 'same-origin',
    });

    if (res.status !== 206 && res.status !== 200) {
      throw new Error(`Range GET ${url} (${byteStart}-${byteEndInclusive}) failed (${res.status} ${res.statusText})`);
    }

    const bytes = new Uint8Array(await res.arrayBuffer());
    const contentRange = res.headers.get('Content-Range');
    if (contentRange) {
      const m = /^bytes\s+\d+-\d+\/(\d+)$/i.exec(contentRange.trim());
      if (m) {
        const total = Number(m[1]);
        const prev = this.statCache.get(url);
        this.statCache.set(url, {
          url,
          totalLength: total,
          etag: prev?.etag ?? res.headers.get('ETag'),
          contentType: prev?.contentType ?? res.headers.get('Content-Type'),
          acceptRanges: true,
        });
      }
    }

    if (res.status === 200) {
      // Server ignored Range and sent full payload from offset 0
      this.statCache.set(url, {
        url,
        totalLength: bytes.length,
        etag: this.statCache.get(url)?.etag ?? res.headers.get('ETag'),
        contentType: this.statCache.get(url)?.contentType ?? res.headers.get('Content-Type'),
        acceptRanges: false,
      });
      if (bytes.length > this.maxCacheBytes) {
        const requestedBytes = (endBlock - startBlock + 1) * this.blockSizeBytes;
        if (requestedBytes > this.maxCacheBytes) {
          throw new Error(
            `HTTP 200 payload (${bytes.length} bytes) and requested range exceed in-memory Range cache cap (${this.maxCacheBytes} bytes).`
          );
        }
        // Cache only the requested block window so trailing blocks do not evict startBlock..endBlock
        for (let b = startBlock; b <= endBlock; b++) {
          const s = b * this.blockSizeBytes;
          if (s >= bytes.length) break;
          const e = Math.min(bytes.length, s + this.blockSizeBytes);
          this.putBlock(url, b, bytes.slice(s, e));
        }
        return;
      }
      const totalBlocks = Math.ceil(bytes.length / this.blockSizeBytes);
      for (let b = 0; b < totalBlocks; b++) {
        const s = b * this.blockSizeBytes;
        const e = Math.min(bytes.length, s + this.blockSizeBytes);
        this.putBlock(url, b, bytes.slice(s, e));
      }
      return;
    }

    for (let b = startBlock; b <= endBlock; b++) {
      const relStart = (b - startBlock) * this.blockSizeBytes;
      if (relStart >= bytes.length) break;
      const relEnd = Math.min(bytes.length, relStart + this.blockSizeBytes);
      this.putBlock(url, b, bytes.slice(relStart, relEnd));
    }
  }

  private blockKey(url: string, blockIdx: number): string {
    return `${url}#${blockIdx}`;
  }

  private hasBlock(url: string, blockIdx: number): boolean {
    return this.cache.has(this.blockKey(url, blockIdx));
  }

  private getBlock(url: string, blockIdx: number): Uint8Array | undefined {
    const key = this.blockKey(url, blockIdx);
    const val = this.cache.get(key);
    if (!val) return undefined;
    // Refresh LRU order
    this.cache.delete(key);
    this.cache.set(key, val);
    return val;
  }

  private putBlock(url: string, blockIdx: number, data: Uint8Array): void {
    const key = this.blockKey(url, blockIdx);
    const existing = this.cache.get(key);
    if (existing) {
      this.currentBytes -= existing.byteLength;
      this.cache.delete(key);
    }
    if (data.byteLength > this.maxCacheBytes) {
      return;
    }
    this.cache.set(key, data);
    this.currentBytes += data.byteLength;
    while (this.currentBytes > this.maxCacheBytes && this.cache.size > 0) {
      const oldestKey = this.cache.keys().next().value;
      if (oldestKey === undefined) break;
      const oldest = this.cache.get(oldestKey);
      this.cache.delete(oldestKey);
      if (oldest) {
        this.currentBytes -= oldest.byteLength;
      }
    }
  }
}
