import assert from 'node:assert/strict';
import { describe, it } from 'node:test';
import {
  createPlaywrightSdgFixture,
  expectSdgSliceValid,
  useSdgSlice,
  vendLocalSlice,
  vendSlice,
} from '../dist/index.js';

describe('@sdg-studio/test', () => {
  it('vendLocalSlice invokes local sdg CLI with expected flags and parses JSON payload', async () => {
    const calls = [];
    const slice = await vendLocalSlice(
      {
        projectFile: 'examples/demo/sdg-project.yaml',
        rows: 5,
        seed: 2026,
        tables: ['customers', 'orders'],
        includeChildren: false,
        format: 'SQL',
        sdgBin: '/usr/local/bin/sdg',
      },
      async (file, args) => {
        calls.push({ file, args });
        return {
          stdout: JSON.stringify({
            vendId: 'local-1234',
            seed: 2026,
            durationMs: 12,
            format: 'SQL',
            qualityPassed: true,
            truncated: false,
            rowCounts: { customers: 5, orders: 5 },
            columns: { customers: ['id', 'tier'] },
            tables: { customers: [{ id: 1, tier: 'GOLD' }], orders: [{ id: 10, customer_id: 1 }] },
            formattedText: 'INSERT INTO customers VALUES (1);',
          }),
          stderr: '',
        };
      }
    );

    assert.equal(calls.length, 1);
    assert.equal(calls[0].file, '/usr/local/bin/sdg');
    assert.deepEqual(calls[0].args, [
      'vend',
      '-p',
      'examples/demo/sdg-project.yaml',
      '--rows',
      '5',
      '--format',
      'SQL',
      '--local',
      '--json',
      '--seed',
      '2026',
      '--tables',
      'customers,orders',
      '--no-include-children',
    ]);
    assert.equal(slice.mode, 'local');
    assert.equal(slice.vendId, 'local-1234');
    assert.equal(slice.rowCounts.customers, 5);
    assert.equal(slice.formattedText, 'INSERT INTO customers VALUES (1);');
  });

  it('vendLocalSlice falls back to java -jar when sdg binary is missing on PATH', async () => {
    const calls = [];
    const slice = await vendLocalSlice(
      { projectFile: 'sdg-project.yaml', sdgCliJar: '/opt/sdg-cli.jar' },
      async (file, args) => {
        calls.push({ file, args });
        if (file === 'sdg') {
          const err = new Error('spawn sdg ENOENT');
          err.code = 'ENOENT';
          throw err;
        }
        return {
          stdout: JSON.stringify({
            vendId: 'local-jar',
            seed: 1,
            durationMs: 8,
            format: 'JSON',
            qualityPassed: true,
            rowCounts: { users: 1 },
            tables: { users: [{ id: 1 }] },
          }),
          stderr: '',
        };
      }
    );

    assert.equal(calls[0].file, 'sdg');
    assert.equal(calls[1].file, 'java');
    assert.deepEqual(calls[1].args.slice(0, 2), ['-jar', '/opt/sdg-cli.jar']);
    assert.equal(slice.vendId, 'local-jar');
  });

  it('vendLocalSlice rejects empty stdout and missing binary/jar', async () => {
    await assert.rejects(
      () =>
        vendLocalSlice({ sdgBin: '/bin/sdg' }, async () => ({
          stdout: '   ',
          stderr: '',
        })),
      /empty stdout/i
    );

    const prevJar = process.env.SDG_CLI_JAR;
    const prevBin = process.env.SDG_BIN;
    delete process.env.SDG_CLI_JAR;
    delete process.env.SDG_BIN;
    const origCwd = process.cwd();
    try {
      process.chdir('/tmp');
      await assert.rejects(
        () =>
          vendLocalSlice({}, async () => {
            const err = new Error('ENOENT');
            err.code = 'ENOENT';
            throw err;
          }),
        /Unable to locate local sdg CLI/i
      );
    } finally {
      process.chdir(origCwd);
      if (prevJar !== undefined) process.env.SDG_CLI_JAR = prevJar;
      if (prevBin !== undefined) process.env.SDG_BIN = prevBin;
    }
  });

  it('vendSlice uses @sdg-studio/sdk SdgClient when serverUrl/SDG_URL is set and releases scenario lease', async () => {
    const requests = [];
    const slice = await vendSlice({
      serverUrl: 'https://sdg.example.test',
      apiKey: 'sdg_pat_ts',
      project: 'shop',
      scenario: 'vip-checkout',
      ttlSeconds: 180,
      burnAfterUse: true,
      skipRollback: true,
      fetchImpl: async (url, init) => {
        requests.push({ url: String(url), method: init.method, body: JSON.parse(init.body) });
        if (String(url).endsWith('/checkout')) {
          return new Response(
            JSON.stringify({
              lease: { leaseId: 'lease-ts-1', seed: 99, rowCounts: { 'public.users': 1 } },
              servedFromPool: true,
              format: 'JSON',
              qualityPassed: true,
              columns: { 'public.users': ['id', 'email'] },
              tables: { 'public.users': [{ id: 1, email: 'a@b.test' }] },
            }),
            { status: 200, headers: { 'Content-Type': 'application/json' } }
          );
        }
        return new Response(JSON.stringify({ rolledBackRows: 0 }), {
          status: 200,
          headers: { 'Content-Type': 'application/json' },
        });
      },
    });

    assert.equal(slice.mode, 'http');
    assert.equal(slice.leaseId, 'lease-ts-1');
    assert.equal(slice.servedFromPool, true);
    await slice.release();
    await slice.release(); // idempotent second release

    assert.equal(requests.length, 2);
    assert.equal(requests[0].url, 'https://sdg.example.test/api/v1/projects/shop/scenarios/vip-checkout/checkout');
    assert.equal(requests[0].body.ttlSeconds, 180);
    assert.equal(requests[1].url, 'https://sdg.example.test/api/v1/projects/shop/leases/lease-ts-1/release');
    assert.deepEqual(requests[1].body, { burn: true, skipRollback: true });
  });

  it('vendSlice calls stateless /vend when scenario is omitted and respects forceLocal', async () => {
    const requests = [];
    const slice = await vendSlice({
      serverUrl: 'https://sdg.example.test',
      project: 'shop',
      rows: 3,
      seed: 42,
      tables: ['orders'],
      includeChildren: false,
      fetchImpl: async (url, init) => {
        requests.push({ url: String(url), body: JSON.parse(init.body) });
        return new Response(
          JSON.stringify({
            vendId: 'v-ts-1',
            seed: 42,
            durationMs: 4,
            format: 'JSON',
            qualityPassed: true,
            truncated: false,
            rowCounts: { orders: 3 },
            columns: { orders: ['id'] },
            tables: { orders: [{ id: 1 }, { id: 2 }, { id: 3 }] },
          }),
          { status: 200, headers: { 'Content-Type': 'application/json' } }
        );
      },
    });
    assert.equal(slice.vendId, 'v-ts-1');
    assert.equal(requests[0].url, 'https://sdg.example.test/api/v1/projects/shop/vend');
    assert.equal(requests[0].body.rowsPerTable, 3);
    assert.deepEqual(requests[0].body.subsetTables, ['orders']);
    assert.equal(requests[0].body.includeChildTables, false);

    await assert.rejects(
      () => vendSlice({ serverUrl: 'https://sdg.example.test' }),
      /requires options\.project/i
    );

    const localSlice = await vendSlice(
      { serverUrl: 'https://sdg.example.test', forceLocal: true, sdgBin: '/bin/sdg' },
      async () => ({
        stdout: JSON.stringify({ vendId: 'forced-local', seed: 1, qualityPassed: true }),
        stderr: '',
      })
    );
    assert.equal(localSlice.mode, 'local');
  });

  it('useSdgSlice and createPlaywrightSdgFixture release leases even when test callback throws', async () => {
    let releaseCount = 0;
    const mockClient = {
      vending: {
        vend: async () => ({}),
        checkout: async (_p, slug) => ({
          lease: { leaseId: `lease-${slug}`, seed: 7, rowCounts: { users: 1 } },
          tables: { users: [{ id: 1 }] },
          qualityPassed: true,
        }),
        release: async () => {
          releaseCount++;
          return {};
        },
      },
    };

    await assert.rejects(
      () =>
        useSdgSlice(
          { serverUrl: 'https://sdg.example.test', project: 'demo', scenario: 's1', client: mockClient },
          async (slice) => {
            assert.equal(slice.leaseId, 'lease-s1');
            throw new Error('test failed');
          }
        ),
      /test failed/
    );
    assert.equal(releaseCount, 1);

    const disposable = await useSdgSlice({
      serverUrl: 'https://sdg.example.test',
      project: 'demo',
      scenario: 's2',
      client: mockClient,
    });
    assert.equal(disposable.leaseId, 'lease-s2');
    await disposable[Symbol.asyncDispose]();
    assert.equal(releaseCount, 2);

    const fixture = createPlaywrightSdgFixture({
      serverUrl: 'https://sdg.example.test',
      project: 'demo',
      scenario: 'default',
      client: mockClient,
    });
    let capturedLeaseId;
    await fixture.sdgSlice(
      { sdgOptions: fixture.sdgOptions },
      async (slice) => {
        capturedLeaseId = slice.leaseId;
      },
      { annotations: [{ type: 'sdg', description: JSON.stringify({ scenario: 'pw-override' }) }] }
    );
    assert.equal(capturedLeaseId, 'lease-pw-override');
    assert.equal(releaseCount, 3);
  });

  it('expectSdgSliceValid validates rowCounts, minRows, notNull, foreignKeys, and predicates', () => {
    const validSlice = {
      mode: 'local',
      vendId: 'local-1',
      seed: 1,
      durationMs: 2,
      format: 'JSON',
      qualityPassed: true,
      truncated: false,
      servedFromPool: false,
      rowCounts: { 'public.users': 2, 'public.orders': 2 },
      columns: { 'public.users': ['id', 'tier'], 'public.orders': ['id', 'user_id', 'total'] },
      tables: {
        'public.users': [
          { id: 1, tier: 'GOLD' },
          { id: 2, tier: 'SILVER' },
        ],
        'public.orders': [
          { id: 10, user_id: 1, total: 50 },
          { id: 11, user_id: null, total: 20 },
        ],
      },
    };

    expectSdgSliceValid(validSlice, {
      rowCounts: { users: 2, orders: 2 },
      minRows: { users: 1 },
      notNull: { users: ['id', 'tier'] },
      foreignKeys: [
        {
          name: 'fk_orders_user',
          childTable: 'orders',
          childColumns: ['user_id'],
          parentTable: 'users',
          parentColumns: ['id'],
        },
      ],
      columnPredicates: [
        {
          table: 'orders',
          column: 'total',
          predicate: (v) => typeof v === 'number' && v > 0,
        },
      ],
    });

    assert.throws(
      () => expectSdgSliceValid({ ...validSlice, qualityPassed: false }),
      /qualityPassed=false/
    );
    assert.throws(
      () => expectSdgSliceValid(validSlice, { rowCounts: { users: 9 } }),
      /Expected table 'users' to have 9 rows/
    );
    assert.throws(
      () => expectSdgSliceValid(validSlice, { minRows: { users: 5 } }),
      /Expected table 'users' to have >= 5 rows/
    );
    assert.throws(
      () => expectSdgSliceValid(validSlice, { notNull: { orders: ['user_id'] } }),
      /Null\/undefined value in 'orders.user_id'/
    );
    assert.throws(
      () =>
        expectSdgSliceValid(
          {
            ...validSlice,
            tables: {
              ...validSlice.tables,
              'public.orders': [{ id: 10, user_id: 999, total: 50 }],
            },
          },
          {
            foreignKeys: [
              {
                name: 'fk_orders_user',
                childTable: 'orders',
                childColumns: ['user_id'],
                parentTable: 'users',
                parentColumns: ['id'],
              },
            ],
          }
        ),
      /fk_orders_user/
    );
    assert.throws(
      () =>
        expectSdgSliceValid(validSlice, {
          columnPredicates: [{ table: 'orders', column: 'total', predicate: (v) => Number(v) > 100 }],
        }),
      /Predicate failed/
    );
  });
});
