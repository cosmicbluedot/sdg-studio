# `@sdg-studio/sdk`

Zero-dependency typed TypeScript client for the SDG Studio Platform API v1 (Node 18+, Deno, Bun, and browsers).

```ts
import { SdgClient } from '@sdg-studio/sdk';

const sdg = new SdgClient({
  baseUrl: process.env.SDG_URL ?? 'http://localhost:8080',
  apiKey: process.env.SDG_API_KEY,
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
