# `@sdg-studio/sdk`

Zero-dependency typed TypeScript client for the **SDG Studio Platform API v1** (Node 18+, Deno, Bun, and browsers), verified against `sdg-ui/openapi/platform-openapi.json` (21 canonical endpoint contracts).

## Quick Start

```ts
import {
  SdgClient,
  SdgRateLimitError,
  SdgValidationError,
  verifyWebhookSignature,
} from '@sdg-studio/sdk';

const sdg = new SdgClient({
  baseUrl: process.env.SDG_URL ?? 'http://localhost:8080',
  apiKey: process.env.SDG_API_KEY,
  timeoutMs: 30_000,         // Per-request timeout (default: 30000 ms; <= 0 disables)
  maxRetries: 2,             // Automatic retries on 429/502/503/504 for safe/idempotent requests
  retryBaseDelayMs: 200,     // Exponential backoff base when Retry-After is absent
  retryMaxDelayMs: 5_000,    // Backoff ceiling
});

const lease = await sdg.vending.checkout('ecommerce-postgres', 'active-customer', {
  holder: 'playwright-worker-1',
  ttlSeconds: 600,
});
try {
  console.log(lease.tables);
} finally {
  await sdg.vending.release('ecommerce-postgres', lease.lease.leaseId);
}
```

## Typed Error Hierarchy & Automatic Retries

- **`SdgError`** (base class)
  - **`SdgTimeoutError`** — request or `waitForRun` timeout exceeded (`timeoutMs`)
  - **`SdgApiError`** — non-2xx RFC 9457 `ProblemDetail` (`status`, `code`, `requestId`, `fieldErrors`, `problem`, `retryAfter`)
    - **`SdgAuthenticationError`** (`401`, `403`)
    - **`SdgNotFoundError`** (`404`)
    - **`SdgValidationError`** (`400`, `422`)
    - **`SdgRateLimitError`** (`429`, parses HTTP `Retry-After` delta-seconds or HTTP-date)
    - **`SdgServerError`** (`5xx`)
- Safe methods (`GET`, `HEAD`, `OPTIONS`, `PUT`, `DELETE`) and `POST` requests carrying an `Idempotency-Key` automatically retry transient `429/502/503/504` responses, honoring `Retry-After`.

## Running SDK Tests Locally

```bash
podman run --rm -v .:/repo -w /repo node:26-alpine sh -c \
  "./sdg-ui/node_modules/.bin/tsc -p sdg-sdk-ts/tsconfig.json && node --test sdg-sdk-ts/test/*.test.mjs"
```
