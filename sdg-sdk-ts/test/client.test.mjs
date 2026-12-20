import assert from 'node:assert/strict';
import { createHmac } from 'node:crypto';
import { describe, it } from 'node:test';
import { SdgApiError, SdgClient, verifyWebhookSignature } from '../dist/index.js';

function jsonRes(body, status = 200, statusText = 'OK', extraHeaders = {}) {
  return new Response(JSON.stringify(body), {
    status,
    statusText,
    headers: { 'Content-Type': 'application/json', ...extraHeaders },
  });
}

describe('@sdg-studio/sdk', () => {
  describe('constructor, auth headers & transport errors', () => {
    it('strips multiple trailing slashes from baseUrl and sends API key when configured', async () => {
      const calls = [];
      const client = new SdgClient({
        baseUrl: 'https://sdg.example.test///',
        apiKey: 'sdg_pat_test123',
        bearerToken: 'should-be-ignored-when-api-key-present',
        fetchImpl: async (url, init) => {
          calls.push({ url, init });
          return jsonRes({
            runId: 'run-42',
            status: 'PENDING',
            workspace: 'demo',
            exportedFiles: [],
            rowsEmitted: 0,
            startedAt: '2026-01-01T00:00:00Z',
          }, 202);
        },
      });

      const run = await client.runs.start('demo project', { formats: ['SQL'] }, { idempotencyKey: 'ci-1' });
      assert.equal(run.runId, 'run-42');
      assert.equal(calls.length, 1);
      assert.equal(calls[0].url, 'https://sdg.example.test/api/v1/projects/demo%20project/runs');
      assert.equal(calls[0].init.method, 'POST');
      assert.equal(calls[0].init.headers.Accept, 'application/json, application/problem+json');
      assert.equal(calls[0].init.headers['X-SDG-API-Key'], 'sdg_pat_test123');
      assert.equal(calls[0].init.headers.Authorization, undefined);
      assert.equal(calls[0].init.headers['Idempotency-Key'], 'ci-1');
      assert.equal(calls[0].init.headers['Content-Type'], 'application/json');
      assert.deepEqual(JSON.parse(calls[0].init.body), { formats: ['SQL'] });
    });

    it('sends Bearer token when bearerToken is set without apiKey', async () => {
      const client = new SdgClient({
        baseUrl: 'https://sdg.example.test',
        bearerToken: 'jwt-abc',
        fetchImpl: async (url, init) => {
          assert.equal(url, 'https://sdg.example.test/api/v1/secrets/providers');
          assert.equal(init.method, 'GET');
          assert.equal(init.headers.Authorization, 'Bearer jwt-abc');
          assert.equal(init.headers['X-SDG-API-Key'], undefined);
          assert.equal(init.headers['Content-Type'], undefined);
          assert.equal(init.body, undefined);
          return jsonRes({
            envEnabled: true,
            fileEnabled: true,
            vaultEnabled: false,
            awsSecretsEnabled: false,
            allowedEnvPrefixes: ['SDG_DB_'],
            filesBaseDir: '/run/secrets',
            examples: ['env:SDG_DB_PASS'],
          });
        },
      });
      const providers = await client.security.listSecretProviders();
      assert.equal(providers.envEnabled, true);
      assert.deepEqual(providers.examples, ['env:SDG_DB_PASS']);
    });

    it('omits auth headers when neither apiKey nor bearerToken is provided and binds globalThis.fetch by default', async () => {
      const originalFetch = globalThis.fetch;
      let capturedInit;
      globalThis.fetch = async (url, init) => {
        capturedInit = { url, init };
        return jsonRes({ data: [], nextCursor: null, hasMore: false, total: 0 });
      };
      try {
        const client = new SdgClient({ baseUrl: 'https://sdg.example.test' });
        const page = await client.projects.list();
        assert.deepEqual(page.data, []);
        assert.equal(capturedInit.url, 'https://sdg.example.test/api/v1/projects');
        assert.equal(capturedInit.init.headers['X-SDG-API-Key'], undefined);
        assert.equal(capturedInit.init.headers.Authorization, undefined);
      } finally {
        globalThis.fetch = originalFetch;
      }
    });

    it('throws SdgApiError with RFC 9457 ProblemDetail fields including version conflict metadata', async () => {
      const client = new SdgClient({
        baseUrl: 'https://sdg.example.test',
        fetchImpl: async () =>
          jsonRes(
            {
              type: 'urn:sdg:error:validation',
              title: 'Validation Failed',
              status: 422,
              detail: 'Invalid project name',
              code: 'validation_error',
              requestId: 'req-99',
              fieldErrors: [{ field: 'name', message: 'must match slug pattern', rejectedValue: 'bad name!' }],
              currentVersion: 5,
              expectedVersion: 4,
            },
            422,
            'Unprocessable Entity',
            { 'Content-Type': 'application/problem+json' }
          ),
      });

      await assert.rejects(
        () => client.projects.create({ name: 'bad name!' }),
        (err) => {
          assert.ok(err instanceof SdgApiError);
          assert.ok(err instanceof Error);
          assert.equal(err.name, 'SdgApiError');
          assert.equal(err.status, 422);
          assert.equal(err.message, 'Invalid project name');
          assert.equal(err.code, 'validation_error');
          assert.equal(err.requestId, 'req-99');
          assert.equal(err.fieldErrors.length, 1);
          assert.equal(err.fieldErrors[0].field, 'name');
          assert.equal(err.problem?.currentVersion, 5);
          assert.equal(err.problem?.expectedVersion, 4);
          return true;
        }
      );
    });

    it('falls back cleanly on non-JSON error responses and JSON responses missing detail/code', async () => {
      const client = new SdgClient({
        baseUrl: 'https://sdg.example.test',
        fetchImpl: async (url) => {
          if (String(url).endsWith('/html')) {
            return new Response('<html>502 Bad Gateway</html>', {
              status: 502,
              statusText: 'Bad Gateway',
              headers: { 'Content-Type': 'text/html' },
            });
          }
          return jsonRes({ title: 'Internal Error' }, 500, 'Internal Server Error');
        },
      });

      await assert.rejects(
        () => client.projects.get('html'),
        (err) => {
          assert.ok(err instanceof SdgApiError);
          assert.equal(err.status, 502);
          assert.equal(err.code, 'http_502');
          assert.equal(err.message, '502 Bad Gateway');
          assert.equal(err.requestId, undefined);
          assert.deepEqual(err.fieldErrors, []);
          assert.equal(err.problem, undefined);
          return true;
        }
      );

      await assert.rejects(
        () => client.projects.get('json-minimal'),
        (err) => {
          assert.ok(err instanceof SdgApiError);
          assert.equal(err.status, 500);
          assert.equal(err.code, 'http_500');
          assert.equal(err.message, '500 Internal Server Error');
          assert.deepEqual(err.fieldErrors, []);
          return true;
        }
      );
    });

    it('propagates network failures and AbortSignal cancellations', async () => {
      const controller = new AbortController();
      const client = new SdgClient({
        baseUrl: 'https://sdg.example.test',
        fetchImpl: async (_url, init) => {
          if (init?.signal?.aborted) {
            throw new DOMException('Request aborted', 'AbortError');
          }
          throw new TypeError('fetch failed: ECONNREFUSED');
        },
      });

      await assert.rejects(() => client.projects.list(), /ECONNREFUSED/);

      controller.abort();
      await assert.rejects(
        () => client.runs.start('demo', { formats: ['JSON'] }, { signal: controller.signal }),
        (err) => err.name === 'AbortError'
      );
    });
  });

  describe('projects resource', () => {
    it('supports list with cursor & limit pagination, get, create, rename, clone, and delete (204)', async () => {
      const calls = [];
      const summary = {
        name: 'billing',
        dialect: 'POSTGRESQL',
        seed: 42,
        ddlFileCount: 1,
        tableCount: 4,
        dataSourceCount: 1,
        sample: false,
        version: 1,
      };
      const client = new SdgClient({
        baseUrl: 'https://sdg.example.test',
        apiKey: 'k1',
        fetchImpl: async (url, init) => {
          calls.push({ url, method: init.method, body: init.body ? JSON.parse(init.body) : undefined });
          if (init.method === 'DELETE') {
            return new Response(null, { status: 204 });
          }
          if (String(url).includes('/api/v1/projects?')) {
            return jsonRes({ data: [summary], nextCursor: 'cur-2', hasMore: true, total: 10 });
          }
          return jsonRes(summary);
        },
      });

      const page = await client.projects.list({ cursor: 'cur-1', limit: 5 });
      assert.equal(page.nextCursor, 'cur-2');
      assert.equal(page.hasMore, true);
      assert.equal(page.total, 10);

      await client.projects.list({ limit: 0 });
      await client.projects.get('billing/v1');
      await client.projects.create({ name: 'billing', dialect: 'POSTGRESQL', seed: 42, defaultRows: 250 });
      await client.projects.rename('billing/v1', 'billing-v2');
      await client.projects.clone('billing-v2', 'billing-copy');
      const deleted = await client.projects.delete('billing-copy');
      assert.equal(deleted, undefined);

      assert.deepEqual(
        calls.map((c) => [c.method, c.url, c.body]),
        [
          ['GET', 'https://sdg.example.test/api/v1/projects?cursor=cur-1&limit=5', undefined],
          ['GET', 'https://sdg.example.test/api/v1/projects?limit=0', undefined],
          ['GET', 'https://sdg.example.test/api/v1/projects/billing%2Fv1', undefined],
          [
            'POST',
            'https://sdg.example.test/api/v1/projects',
            { name: 'billing', dialect: 'POSTGRESQL', seed: 42, defaultRows: 250 },
          ],
          ['PATCH', 'https://sdg.example.test/api/v1/projects/billing%2Fv1', { name: 'billing-v2' }],
          ['POST', 'https://sdg.example.test/api/v1/projects/billing-v2/clone', { targetName: 'billing-copy' }],
          ['DELETE', 'https://sdg.example.test/api/v1/projects/billing-copy', undefined],
        ]
      );
    });
  });

  describe('runs resource', () => {
    it('supports start (default payload), list (with and without cursor/limit), get, cancel, and rollback', async () => {
      const calls = [];
      const runBase = {
        runId: 'run/1',
        workspace: 'shop',
        status: 'COMPLETED',
        startedAt: '2026-01-01T00:00:00Z',
        finishedAt: '2026-01-01T00:00:05Z',
        rowsEmitted: 500,
        error: null,
        exportedFiles: ['shop.sql'],
      };
      const client = new SdgClient({
        baseUrl: 'https://sdg.example.test',
        fetchImpl: async (url, init) => {
          calls.push({ url, method: init.method, body: init.body ? JSON.parse(init.body) : undefined, headers: init.headers });
          if (String(url).includes('/runs?')) {
            return jsonRes({ data: [runBase], nextCursor: null, hasMore: false, total: 1 });
          }
          if (String(url).endsWith('/runs') && init.method === 'GET') {
            return jsonRes({ data: [runBase], nextCursor: null, hasMore: false, total: 1 });
          }
          if (String(url).endsWith('/rollback')) {
            return jsonRes({ runId: 'run/1', totalDeleted: 500 });
          }
          return jsonRes(runBase);
        },
      });

      await client.runs.start('shop');
      await client.runs.list('shop');
      await client.runs.list('shop', { cursor: 'r-1', limit: 10 });
      await client.runs.get('run/1');
      await client.runs.cancel('run/1');
      const rb = await client.runs.rollback('run/1', { jdbcUrl: 'jdbc:postgresql://localhost/test', chunkSize: 100 });
      assert.equal(rb.totalDeleted, 500);

      assert.deepEqual(
        calls.map((c) => [c.method, c.url, c.body]),
        [
          ['POST', 'https://sdg.example.test/api/v1/projects/shop/runs', {}],
          ['GET', 'https://sdg.example.test/api/v1/projects/shop/runs', undefined],
          ['GET', 'https://sdg.example.test/api/v1/projects/shop/runs?cursor=r-1&limit=10', undefined],
          ['GET', 'https://sdg.example.test/api/v1/runs/run%2F1', undefined],
          ['POST', 'https://sdg.example.test/api/v1/runs/run%2F1/cancel', undefined],
          [
            'POST',
            'https://sdg.example.test/api/v1/runs/run%2F1/rollback',
            { jdbcUrl: 'jdbc:postgresql://localhost/test', chunkSize: 100 },
          ],
        ]
      );
      assert.equal(calls[4].headers['Content-Type'], undefined);
    });

    it('waitForCompletion polls across non-terminal states and resolves on terminal state', async () => {
      const states = ['PENDING', 'RUNNING', 'CANCELLING', 'COMPLETED'];
      let idx = 0;
      const client = new SdgClient({
        baseUrl: 'https://sdg.example.test',
        fetchImpl: async () => {
          const status = states[Math.min(idx++, states.length - 1)];
          return jsonRes({
            runId: 'run-poll',
            workspace: 'demo',
            status,
            startedAt: '2026-01-01T00:00:00Z',
            rowsEmitted: idx * 10,
            exportedFiles: [],
          });
        },
      });

      const finalRun = await client.runs.waitForCompletion('run-poll', 5, 5_000);
      assert.equal(finalRun.status, 'COMPLETED');
      assert.equal(idx, 4);
    });

    it('waitForCompletion throws timeout error when deadline expires', async () => {
      const client = new SdgClient({
        baseUrl: 'https://sdg.example.test',
        fetchImpl: async () =>
          jsonRes({
            runId: 'run-stuck',
            workspace: 'demo',
            status: 'RUNNING',
            startedAt: '2026-01-01T00:00:00Z',
            rowsEmitted: 0,
            exportedFiles: [],
          }),
      });

      await assert.rejects(
        () => client.runs.waitForCompletion('run-stuck', 10, 15),
        /Timed out waiting for run run-stuck/
      );
    });
  });

  describe('vending & lease lifecycle resource', () => {
    it('supports vend, checkout, renew (with & without ttlSeconds), release (with & without payload), and listLeases', async () => {
      const calls = [];
      const client = new SdgClient({
        baseUrl: 'https://sdg.example.test',
        apiKey: 'sdg_vend_key',
        fetchImpl: async (url, init) => {
          calls.push({
            url,
            method: init.method,
            headers: init.headers,
            body: init.body ? JSON.parse(init.body) : undefined,
          });
          if (String(url).includes('/leases?')) {
            return jsonRes({ data: [{ leaseId: 'l-1', status: 'CHECKED_OUT' }], nextCursor: 'next-l', hasMore: true, total: 2 });
          }
          if (String(url).endsWith('/leases')) {
            return jsonRes({ data: [], nextCursor: null, hasMore: false, total: 0 });
          }
          if (String(url).endsWith('/renew')) {
            return jsonRes({ leaseId: 'l-1', status: 'CHECKED_OUT', expiresAt: '2026-01-01T01:00:00Z' });
          }
          if (String(url).endsWith('/release')) {
            return jsonRes({ leaseId: 'l-1', rolledBackRows: 4 });
          }
          if (String(url).endsWith('/checkout')) {
            return jsonRes({ lease: { leaseId: 'l-1', status: 'CHECKED_OUT' }, servedFromPool: true, format: 'JSON' });
          }
          return jsonRes({ vendId: 'v-1', workspace: 'shop', format: 'JSON', qualityPassed: true });
        },
      });

      await client.vending.vend('my shop');
      await client.vending.vend('my shop', { rowsPerTable: 5, format: 'SQL' }, { idempotencyKey: 'vend-k1' });
      await client.vending.checkout('my shop', 'vip/tier');
      await client.vending.checkout('my shop', 'vip/tier', { holder: 'ci-worker', ttlSeconds: 300 }, { idempotencyKey: 'chk-1' });
      const renewedDefault = await client.vending.renew('my shop', 'lease/1');
      assert.equal(renewedDefault.leaseId, 'l-1');
      await client.vending.renew('my shop', 'lease/1', 900);
      await client.vending.release('my shop', 'lease/1');
      const released = await client.vending.release('my shop', 'lease/1', { burn: true, skipRollback: false });
      assert.equal(released.rolledBackRows, 4);
      await client.vending.listLeases('my shop');
      const leasesPage = await client.vending.listLeases('my shop', { scenario: 'vip', cursor: 'c0', limit: 25 });
      assert.equal(leasesPage.nextCursor, 'next-l');

      assert.deepEqual(
        calls.map((c) => [c.method, c.url, c.body, c.headers['Idempotency-Key']]),
        [
          ['POST', 'https://sdg.example.test/api/v1/projects/my%20shop/vend', {}, undefined],
          ['POST', 'https://sdg.example.test/api/v1/projects/my%20shop/vend', { rowsPerTable: 5, format: 'SQL' }, 'vend-k1'],
          ['POST', 'https://sdg.example.test/api/v1/projects/my%20shop/scenarios/vip%2Ftier/checkout', {}, undefined],
          [
            'POST',
            'https://sdg.example.test/api/v1/projects/my%20shop/scenarios/vip%2Ftier/checkout',
            { holder: 'ci-worker', ttlSeconds: 300 },
            'chk-1',
          ],
          ['POST', 'https://sdg.example.test/api/v1/projects/my%20shop/leases/lease%2F1/renew', {}, undefined],
          [
            'POST',
            'https://sdg.example.test/api/v1/projects/my%20shop/leases/lease%2F1/renew',
            { ttlSeconds: 900 },
            undefined,
          ],
          ['POST', 'https://sdg.example.test/api/v1/projects/my%20shop/leases/lease%2F1/release', {}, undefined],
          [
            'POST',
            'https://sdg.example.test/api/v1/projects/my%20shop/leases/lease%2F1/release',
            { burn: true, skipRollback: false },
            undefined,
          ],
          ['GET', 'https://sdg.example.test/api/v1/projects/my%20shop/leases', undefined, undefined],
          [
            'GET',
            'https://sdg.example.test/api/v1/projects/my%20shop/leases?scenario=vip&cursor=c0&limit=25',
            undefined,
            undefined,
          ],
        ]
      );
    });
  });

  describe('webhooks resource', () => {
    it('supports list, create, test, and delete (204)', async () => {
      const calls = [];
      const webhook = {
        webhookId: 'wh/1',
        projectName: 'shop',
        targetUrl: 'https://hooks.example.test/sdg',
        signingSecret: 'whsec_abc',
        events: ['run.completed', 'run.failed'],
        enabled: true,
        createdBy: 'admin',
        createdAt: '2026-01-01T00:00:00Z',
        updatedAt: '2026-01-01T00:00:00Z',
      };
      const client = new SdgClient({
        baseUrl: 'https://sdg.example.test',
        fetchImpl: async (url, init) => {
          calls.push({ url, method: init.method, body: init.body ? JSON.parse(init.body) : undefined });
          if (init.method === 'DELETE') return new Response(null, { status: 204 });
          if (String(url).endsWith('/webhooks') && init.method === 'GET') return jsonRes([webhook]);
          if (String(url).endsWith('/test')) return jsonRes({ delivered: true, statusCode: 200 });
          return jsonRes(webhook, 201);
        },
      });

      const list = await client.webhooks.list('shop');
      assert.equal(list.length, 1);
      const created = await client.webhooks.create('shop', {
        targetUrl: 'https://hooks.example.test/sdg',
        events: ['run.completed', 'run.failed'],
        signingSecret: 'whsec_abc',
        enabled: true,
      });
      assert.equal(created.webhookId, 'wh/1');
      const testRes = await client.webhooks.test('shop', 'wh/1');
      assert.equal(testRes.delivered, true);
      const delRes = await client.webhooks.delete('shop', 'wh/1');
      assert.equal(delRes, undefined);

      assert.deepEqual(
        calls.map((c) => [c.method, c.url, c.body]),
        [
          ['GET', 'https://sdg.example.test/api/v1/projects/shop/webhooks', undefined],
          [
            'POST',
            'https://sdg.example.test/api/v1/projects/shop/webhooks',
            {
              targetUrl: 'https://hooks.example.test/sdg',
              events: ['run.completed', 'run.failed'],
              signingSecret: 'whsec_abc',
              enabled: true,
            },
          ],
          ['POST', 'https://sdg.example.test/api/v1/projects/shop/webhooks/wh%2F1/test', undefined],
          ['DELETE', 'https://sdg.example.test/api/v1/projects/shop/webhooks/wh%2F1', undefined],
        ]
      );
    });
  });

  describe('verifyWebhookSignature', () => {
    const secret = 'whsec_test_secret_value';
    const ts = '1760000000';
    const body = '{"event":"run.completed","runId":"run-1"}';
    const digest = createHmac('sha256', secret).update(`${ts}.${body}`).digest('hex');
    const validSig = `sha256=${digest}`;

    it('accepts valid lowercase and trimmed uppercase signatures', async () => {
      assert.equal(await verifyWebhookSignature(secret, ts, body, validSig), true);
      assert.equal(await verifyWebhookSignature(secret, ts, body, `sha256=  ${digest.toUpperCase()}  `), true);
    });

    it('rejects wrong secret, tampered body, mismatched/stale timestamp, missing prefix, and malformed headers', async () => {
      assert.equal(await verifyWebhookSignature('wrong-secret', ts, body, validSig), false);
      assert.equal(await verifyWebhookSignature(secret, ts, `${body} `, validSig), false);
      assert.equal(await verifyWebhookSignature(secret, '1750000000', body, validSig), false);
      assert.equal(await verifyWebhookSignature('', ts, body, validSig), false);
      assert.equal(await verifyWebhookSignature(secret, '', body, validSig), false);
      assert.equal(await verifyWebhookSignature(secret, ts, body, ''), false);
      assert.equal(await verifyWebhookSignature(secret, ts, body, digest), false);
      assert.equal(await verifyWebhookSignature(secret, ts, body, 'sha1=' + digest), false);
      assert.equal(await verifyWebhookSignature(secret, ts, body, 'sha256=short'), false);
      assert.equal(await verifyWebhookSignature(secret, ts, body, `sha256=${'z'.repeat(64)}`), false);
      assert.equal(await verifyWebhookSignature(secret, ts, body, `sha256=${'0'.repeat(64)}`), false);
    });
  });
});
