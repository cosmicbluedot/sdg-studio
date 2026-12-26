import type { SaveVendScenarioRequest, VendOutputFormat } from '../../types';

export const EMPTY_VEND_SCENARIO_FORM: SaveVendScenarioRequest = {
  slug: '',
  displayName: '',
  description: '',
  subsetTables: [],
  includeChildren: true,
  rowsPerTable: 1,
  outputFormat: 'JSON',
  seedMode: 'SEQUENTIAL',
  fixedSeed: null,
  defaultTtlSeconds: 900,
  burnAfterUse: false,
  poolTargetSize: 5,
  autoReplenish: true,
};

export function formatLeaseStatus(status: string): string {
  switch (status) {
    case 'ACTIVE':
      return 'Active';
    case 'CHECKED_OUT':
      return 'Checked Out';
    case 'AVAILABLE':
      return 'Available';
    case 'EXPIRED_PENDING_ROLLBACK':
      return 'Expired (Pending Rollback)';
    case 'CONSUMED':
      return 'Consumed';
    case 'RELEASED':
      return 'Released';
    default:
      return status
        .toLowerCase()
        .split('_')
        .map((w) => (w ? w[0].toUpperCase() + w.slice(1) : ''))
        .join(' ');
  }
}

export function leaseStatusColor(status: string): string {
  switch (status) {
    case 'AVAILABLE':
      return 'teal';
    case 'CHECKED_OUT':
      return 'indigo';
    case 'EXPIRED_PENDING_ROLLBACK':
      return 'orange';
    default:
      return 'gray';
  }
}

export function summarizeRowCounts(counts: Record<string, number>): string {
  const entries = Object.entries(counts ?? {});
  if (entries.length === 0) return '0 rows';
  const total = entries.reduce((sum, [, n]) => sum + n, 0);
  return `${total} rows (${entries.length} tbl)`;
}

export function formatOutputPreview(
  fmt: VendOutputFormat,
  tablesObj: Record<string, Record<string, unknown>[]>,
  formattedText?: string | null,
  formattedFiles?: Record<string, string>
): string {
  if (fmt === 'SQL') return formattedText ?? '';
  if (fmt === 'CSV') {
    return Object.entries(formattedFiles ?? {})
      .map(([k, v]) => `--- ${k} ---\n${v}`)
      .join('\n\n');
  }
  return JSON.stringify(tablesObj, null, 2);
}

export interface VendingSnippetOptions {
  rowsPerTable?: number;
  seed?: number;
  format?: VendOutputFormat;
}

export function buildVendingSnippets(
  origin: string,
  workspace: string,
  sampleSlug: string,
  options?: VendingSnippetOptions
) {
  const rows = options?.rowsPerTable ?? 1;
  const format = options?.format ?? 'JSON';
  const seedPart = options?.seed != null ? `, "seed": ${options.seed}` : '';
  const javaSeedPart = options?.seed != null ? `,\\"seed\\":${options.seed}` : '';
  const curl = `# 1. Stateless on-demand vend (unique seed per call, optional Idempotency-Key):
curl -sS -X POST "${origin}/api/v1/projects/${workspace}/vend" \\
  -H "X-SDG-API-Key: sdg_pat_YOUR_TOKEN" \\
  -H "Content-Type: application/json" \\
  -H "Idempotency-Key: run-001" \\
  -d '{"rowsPerTable": ${rows}, "format": "${format}"${seedPart}, "includeChildTables": true}'

# 2. Atomic exclusive checkout from a saved pool:
curl -sS -X POST "${origin}/api/v1/projects/${workspace}/scenarios/${sampleSlug}/checkout" \\
  -H "X-SDG-API-Key: sdg_pat_YOUR_TOKEN" \\
  -H "Content-Type: application/json" \\
  -d '{"holder": "ci-worker-1", "ttlSeconds": 900}'

# 3. Release (or pass ephemeral targetJdbc to trigger surgical rollback):
curl -sS -X POST "${origin}/api/v1/projects/${workspace}/leases/<LEASE_ID>/release" \\
  -H "X-SDG-API-Key: sdg_pat_YOUR_TOKEN" \\
  -H "Content-Type: application/json" -d '{}'`;

  const playwright = `import { test, expect } from '@playwright/test';

const API = '${origin}/api/v1/projects/${workspace}';
const HEADERS = { 'X-SDG-API-Key': process.env.SDG_API_KEY!, 'Content-Type': 'application/json' };

test('uses an exclusive vended dataset', async ({ request }, info) => {
  const co = await request.post(\`\${API}/scenarios/${sampleSlug}/checkout\`, {
    headers: HEADERS,
    data: { holder: \`pw-worker-\${info.parallelIndex}\`, ttlSeconds: 600 },
  });
  expect(co.ok()).toBeTruthy();
  const { lease, tables } = await co.json();
  try {
    console.log('Vended tables:', Object.keys(tables));
  } finally {
    await request.post(\`\${API}/leases/\${lease.leaseId}/release\`, { headers: HEADERS, data: {} });
  }
});`;

  const junit = `var client = HttpClient.newHttpClient();
var req = HttpRequest.newBuilder(URI.create("${origin}/api/v1/projects/${workspace}/vend"))
    .header("X-SDG-API-Key", System.getenv("SDG_API_KEY"))
    .header("Content-Type", "application/json")
    .header("Idempotency-Key", "junit-order-test-1")
    .POST(HttpRequest.BodyPublishers.ofString("{\\"rowsPerTable\\":${rows},\\"format\\":\\"${format}\\"${javaSeedPart}}"))
    .build();
String json = client.send(req, HttpResponse.BodyHandlers.ofString()).body();`;

  return { curl, playwright, junit };
}
