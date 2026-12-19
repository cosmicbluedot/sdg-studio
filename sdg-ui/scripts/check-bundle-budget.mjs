import fs from 'node:fs';
import path from 'node:path';
import zlib from 'node:zlib';

const distDir = path.resolve(process.cwd(), 'dist');
const indexHtmlPath = path.join(distDir, 'index.html');
const html = fs.readFileSync(indexHtmlPath, 'utf8');

const assetRefs = [...html.matchAll(/(?:src|href)="(\/assets\/[^"]+\.js)"/g)].map((m) => m[1]);
const uniqueRefs = [...new Set(assetRefs)];

const FORBIDDEN_EAGER = ['ruleGuidesData', 'vendor-xyflow', 'vendor-codemirror', 'vendor-dropzone', 'AdminPortalView', 'CopyMaskView'];
let entryGzip = 0;
let totalEagerGzip = 0;
let failed = false;

for (const ref of uniqueRefs) {
  const filePath = path.join(distDir, ref.replace(/^\//, ''));
  if (!fs.existsSync(filePath)) {
    console.error(`Missing referenced asset: ${ref}`);
    failed = true;
    continue;
  }
  const raw = fs.readFileSync(filePath);
  const gz = zlib.gzipSync(raw).length;
  const base = path.basename(ref);
  totalEagerGzip += gz;
  if (base.startsWith('index-')) {
    entryGzip = gz;
  }
  for (const forbidden of FORBIDDEN_EAGER) {
    if (base.includes(forbidden)) {
      console.error(`FAIL: Lazy-only chunk "${base}" was eagerly referenced in dist/index.html`);
      failed = true;
    }
  }
  console.log(`  eager: ${base.padEnd(36)} ${(raw.length / 1024).toFixed(1).padStart(6)} kB raw | ${(gz / 1024).toFixed(1).padStart(5)} kB gzip`);
}

const MAX_ENTRY_GZIP_KB = 40;
const MAX_TOTAL_EAGER_GZIP_KB = 260;

console.log(`Entry JS gzip: ${(entryGzip / 1024).toFixed(1)} kB (budget <= ${MAX_ENTRY_GZIP_KB} kB)`);
console.log(`Total eager JS gzip: ${(totalEagerGzip / 1024).toFixed(1)} kB (budget <= ${MAX_TOTAL_EAGER_GZIP_KB} kB)`);

if (entryGzip / 1024 > MAX_ENTRY_GZIP_KB) {
  console.error(`FAIL: Entry JS gzip exceeded budget of ${MAX_ENTRY_GZIP_KB} kB`);
  failed = true;
}
if (totalEagerGzip / 1024 > MAX_TOTAL_EAGER_GZIP_KB) {
  console.error(`FAIL: Total eager JS gzip exceeded budget of ${MAX_TOTAL_EAGER_GZIP_KB} kB`);
  failed = true;
}

if (failed) {
  process.exit(1);
}
console.log('Bundle budget check passed.');
