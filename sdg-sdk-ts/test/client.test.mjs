import assert from 'node:assert/strict';
import { createHmac } from 'node:crypto';
import { describe, it } from 'node:test';
import { SdgApiError, SdgClient, verifyWebhookSignature } from '../dist/index.js';

describe('@sdg-studio/sdk', () => {
  it('sends API key and Idempotency-Key headers and parses JSON responses', async () => {
    const calls = [];
    const client = new SdgClient({
      baseUrl: 'https://sdg.example.test/',
      apiKey: 'sdg_pat_test123',
      fetchImpl: async (url, init) => {
        calls.push({ url, init });
        return new Response(
          JSON.stringify({ runId: 'run-42', status: 'PENDING', workspace: 'demo', exportedFiles: [], rowsEmitted: 0, startedAt: '2026-01-01T00:00:00Z' }),
          { status: 202, headers: { 'Content-Type': 'application/json' } }
        );
      },
    });

    const run = await client.runs.start('demo project', { formats: ['SQL'] }, { idempotencyKey: 'ci-1' });
    assert.equal(run.runId, 'run-42');
    assert.equal(calls.length, 1);
    assert.equal(calls[0].url, 'https://sdg.example.test/api/v1/projects/demo%20project/runs');
    assert.equal(calls[0].init.headers['X-SDG-API-Key'], 'sdg_pat_test123');
    assert.equal(calls[0].init.headers['Idempotency-Key'], 'ci-1');
  });

  it('lists enabled server secret providers via /api/v1/secrets/providers', async () => {
    const client = new SdgClient({
      baseUrl: 'https://sdg.example.test',
      bearerToken: 'jwt-abc',
      fetchImpl: async (url, init) => {
        assert.equal(url, 'https://sdg.example.test/api/v1/secrets/providers');
        assert.equal(init.headers.Authorization, 'Bearer jwt-abc');
        return new Response(
          JSON.stringify({ envEnabled: true, fileEnabled: true, vaultEnabled: false, awsSecretsEnabled: false, allowedEnvPrefixes: ['SDG_DB_'], filesBaseDir: '/run/secrets', examples: ['env:SDG_DB_PASS'] }),
          { status: 200, headers: { 'Content-Type': 'application/json' } }
        );
      },
    });
    const providers = await client.security.listSecretProviders();
    assert.equal(providers.envEnabled, true);
    assert.deepEqual(providers.examples, ['env:SDG_DB_PASS']);
  });

  it('throws SdgApiError with RFC 9457 ProblemDetail fields', async () => {
    const client = new SdgClient({
      baseUrl: 'https://sdg.example.test',
      fetchImpl: async () =>
        new Response(
          JSON.stringify({
            title: 'Validation Failed',
            status: 422,
            detail: 'Invalid project name',
            code: 'validation_error',
            requestId: 'req-99',
            fieldErrors: [{ field: 'name', message: 'must match slug pattern' }],
          }),
          { status: 422, headers: { 'Content-Type': 'application/problem+json' } }
        ),
    });

    await assert.rejects(
      () => client.projects.create({ name: 'bad name!' }),
      (err) => {
        assert.ok(err instanceof SdgApiError);
        assert.equal(err.status, 422);
        assert.equal(err.code, 'validation_error');
        assert.equal(err.requestId, 'req-99');
        assert.equal(err.fieldErrors.length, 1);
        return true;
      }
    );
  });

  it('verifies HMAC-SHA256 webhook signatures in constant time', async () => {
    const secret = 'whsec_test_secret_value';
    const ts = '1760000000';
    const body = '{"event":"run.completed","runId":"run-1"}';
    const sig = `sha256=${createHmac('sha256', secret).update(`${ts}.${body}`).digest('hex')}`;

    assert.equal(await verifyWebhookSignature(secret, ts, body, sig), true);
    assert.equal(await verifyWebhookSignature(secret, ts, `${body} `, sig), false);
    assert.equal(await verifyWebhookSignature('wrong-secret', ts, body, sig), false);
    assert.equal(await verifyWebhookSignature(secret, ts, body, 'invalid'), false);
  });
});
