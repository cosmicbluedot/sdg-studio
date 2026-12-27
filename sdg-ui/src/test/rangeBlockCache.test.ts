import { describe, expect, it, vi } from 'vitest';
import {
  MAX_RANGE_CACHE_BYTES,
  RANGE_BLOCK_SIZE_BYTES,
  RangeBlockCache,
  validateArtifactRangeUrl,
} from '../wasm/rangeBlockCache';

describe('rangeBlockCache URL validation & 64 MB 1 MB-coalescing LRU', () => {
  it('validates strict same-origin /api/v1/runs/<runId>/files/<relPath> URLs and rejects traversal', () => {
    expect(MAX_RANGE_CACHE_BYTES).toBe(64 * 1024 * 1024);
    expect(RANGE_BLOCK_SIZE_BYTES).toBe(1_048_576);

    const origin = 'https://studio.example.com';
    expect(validateArtifactRangeUrl('/api/v1/runs/run-1/files/orders.parquet', origin)).toBe(
      'https://studio.example.com/api/v1/runs/run-1/files/orders.parquet'
    );
    expect(validateArtifactRangeUrl('/api/v1/runs/run-1/files/sub/orders.csv', origin)).toBe(
      'https://studio.example.com/api/v1/runs/run-1/files/sub/orders.csv'
    );

    const badUrls = [
      '',
      '   ',
      'ftp://studio.example.com/api/v1/runs/run-1/files/orders.parquet',
      'https://evil.example.org/api/v1/runs/run-1/files/orders.parquet',
      '//evil.com/api/v1/runs/run-1/files/orders.parquet',
      '/api/v1/runs/run-1/files/orders.parquet?maxBytes=100',
      '/api/v1/runs/run-1/files/orders.parquet#frag',
      '/api/v1/runs/run-1/other/orders.parquet',
      '/api/v1/runs//files/orders.parquet',
      '/api/v1/runs/./files/orders.parquet',
      '/api/v1/runs/../files/orders.parquet',
      '/api/v1/runs/run-1/files/../secret.txt',
      '/api/v1/runs/run-1/files/%2e%2e/secret.txt',
      '/api/v1/runs/run-1/files/a%5cb.csv',
      '/api/v1/runs/run-1/files/a%00b.csv',
      '/api/v1/runs/run-1/files/%ZZ',
    ];
    for (const u of badUrls) {
      expect(() => validateArtifactRangeUrl(u, origin), `Expected rejection for: ${u}`).toThrow();
    }
  });

  it('coalesces missing blocks into Range requests, uses credentials: same-origin, and evicts LRU entries', async () => {
    const origin = 'https://studio.example.com';
    // Create a 10-byte file with blockSize=4, maxCache=8 (2 blocks max)
    const backing = new Uint8Array([0, 1, 2, 3, 4, 5, 6, 7, 8, 9]);
    const calls: Array<{ method: string; range: string | null; credentials: RequestCredentials | undefined }> = [];

    const fetchMock = vi.fn(async (_input: RequestInfo | URL, init?: RequestInit) => {
      const method = init?.method ?? 'GET';
      const headers = new Headers(init?.headers);
      const range = headers.get('Range');
      calls.push({ method, range, credentials: init?.credentials });

      if (method === 'HEAD') {
        return new Response(null, {
          status: 200,
          headers: {
            'Content-Length': String(backing.length),
            'Accept-Ranges': 'bytes',
            ETag: '"sdg-etag"',
          },
        });
      }

      if (range) {
        const m = /^bytes=(\d+)-(\d+)$/.exec(range);
        if (!m) return new Response(null, { status: 416 });
        const start = Number(m[1]);
        const end = Math.min(backing.length - 1, Number(m[2]));
        return new Response(backing.slice(start, end + 1), {
          status: 206,
          headers: {
            'Content-Range': `bytes ${start}-${end}/${backing.length}`,
          },
        });
      }
      return new Response(backing, { status: 200 });
    });

    const cache = new RangeBlockCache({
      origin,
      blockSizeBytes: 4,
      maxCacheBytes: 8,
      fetchImpl: fetchMock as unknown as typeof fetch,
    });

    const st = await cache.stat('/api/v1/runs/run-1/files/orders.parquet');
    expect(st.totalLength).toBe(10);
    expect(st.acceptRanges).toBe(true);
    expect(calls[0]).toEqual({ method: 'HEAD', range: null, credentials: 'same-origin' });

    // Cached stat returns immediately
    await cache.stat('/api/v1/runs/run-1/files/orders.parquet');
    expect(calls).toHaveLength(1);

    // Read bytes [1, 7) -> spans block 0 (0..3) and block 1 (4..7) -> single coalesced Range: bytes=0-7
    const slice1 = await cache.readRange('/api/v1/runs/run-1/files/orders.parquet', 1, 6);
    expect(Array.from(slice1)).toEqual([1, 2, 3, 4, 5, 6]);
    expect(calls[1]).toEqual({ method: 'GET', range: 'bytes=0-7', credentials: 'same-origin' });
    expect(cache.cachedBytes).toBe(8);
    expect(cache.cachedBlockCount).toBe(2);

    // Reading [2, 6) hits cache with zero extra network calls
    const sliceHit = await cache.readRange('/api/v1/runs/run-1/files/orders.parquet', 2, 4);
    expect(Array.from(sliceHit)).toEqual([2, 3, 4, 5]);
    expect(calls).toHaveLength(2);

    // Reading [8, 10) fetches block 2 (bytes=8-9) and evicts LRU block 0 so cachedBytes stays <= 8
    const sliceTail = await cache.readRange('/api/v1/runs/run-1/files/orders.parquet', 8, 2);
    expect(Array.from(sliceTail)).toEqual([8, 9]);
    expect(calls[2].range).toBe('bytes=8-9');
    expect(cache.cachedBytes).toBeLessThanOrEqual(8);

    cache.clear();
    expect(cache.cachedBytes).toBe(0);
    expect(cache.cachedBlockCount).toBe(0);
  });

  it('handles readAll caps, 200 full fallback, and error responses cleanly', async () => {
    const origin = 'https://studio.example.com';
    const data = new Uint8Array([10, 20, 30, 40, 50]);

    const cache200 = new RangeBlockCache({
      origin,
      blockSizeBytes: 2,
      maxCacheBytes: 10,
      fetchImpl: (async (_url: RequestInfo | URL, init?: RequestInit) => {
        if (init?.method === 'HEAD') {
          return new Response(null, { status: 200, headers: { 'Content-Length': String(data.length) } });
        }
        return new Response(data, { status: 200 });
      }) as unknown as typeof fetch,
    });

    const all = await cache200.readAll('/api/v1/runs/run-2/files/a.csv');
    expect(Array.from(all)).toEqual([10, 20, 30, 40, 50]);
    await expect(cache200.readAll('/api/v1/runs/run-2/files/a.csv', 4)).rejects.toThrow(/exceeds/);

    const oversized200 = new RangeBlockCache({
      origin,
      blockSizeBytes: 2,
      maxCacheBytes: 4,
      fetchImpl: (async (_url: RequestInfo | URL, init?: RequestInit) => {
        if (init?.method === 'HEAD') {
          return new Response(null, { status: 200 });
        }
        return new Response(new Uint8Array([1, 2, 3, 4, 5, 6, 7, 8]), { status: 200 });
      }) as unknown as typeof fetch,
    });
    const headSlice = await oversized200.readRange('/api/v1/runs/run-3/files/big.parquet', 0, 2);
    expect(Array.from(headSlice)).toEqual([1, 2]);
    await expect(oversized200.readRange('/api/v1/runs/run-3/files/big.parquet', 0, 6)).rejects.toThrow(/exceed/);

    const errCache = new RangeBlockCache({
      origin,
      fetchImpl: (async () =>
        new Response('Forbidden', { status: 403, statusText: 'Forbidden' })) as unknown as typeof fetch,
    });
    await expect(errCache.stat('/api/v1/runs/run-2/files/a.csv')).rejects.toThrow(/403/);
    await expect(errCache.readRange('/api/v1/runs/run-2/files/a.csv', 0, 0)).resolves.toEqual(new Uint8Array(0));
    await expect(errCache.readRange('/api/v1/runs/run-2/files/a.csv', -1, 5)).rejects.toThrow();
    await expect(errCache.readRange('/api/v1/runs/run-2/files/a.csv', 0, -1)).rejects.toThrow();
  });
});
