import fs from 'node:fs';
import path from 'node:path';
import zlib from 'node:zlib';

const distDir = path.resolve(process.cwd(), 'dist');
const indexHtmlPath = path.join(distDir, 'index.html');
const html = fs.readFileSync(indexHtmlPath, 'utf8');

const assetRefs = [...html.matchAll(/(?:src|href)="(\/assets\/[^"]+\.js)"/g)].map((m) => m[1]);
const wasmHtmlRefs = [...html.matchAll(/(?:src|href)="(\/assets\/[^"]+\.wasm)"/g)].map((m) => m[1]);
const uniqueRefs = [...new Set(assetRefs)];

const FORBIDDEN_EAGER = [
  'ruleGuidesData',
  'vendor-xyflow',
  'vendor-codemirror',
  'vendor-dropzone',
  'vendor-duckdb',
  'AdminPortalView',
  'CopyMaskView',
];
let entryGzip = 0;
let totalEagerGzip = 0;
let failed = false;

if (wasmHtmlRefs.length > 0) {
  console.error(`FAIL: WASM asset(s) eagerly referenced in dist/index.html: ${wasmHtmlRefs.join(', ')}`);
  failed = true;
}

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

const assetsDir = path.join(distDir, 'assets');
const MAX_WASM_RAW_BYTES = 40 * 1024 * 1024;
const MAX_WASM_GZIP_BYTES = 13 * 1024 * 1024;
const wasmFiles = fs.existsSync(assetsDir)
  ? fs.readdirSync(assetsDir).filter((f) => f.endsWith('.wasm')).sort()
  : [];

if (wasmFiles.length > 1) {
  console.error(`FAIL: Expected <= 1 .wasm asset in dist/assets, found ${wasmFiles.length}: ${wasmFiles.join(', ')}`);
  failed = true;
}
for (const wf of wasmFiles) {
  if (!/^duckdb-eh-.*\.wasm$/.test(wf) || wf.includes('mvp') || wf.includes('coi')) {
    console.error(`FAIL: Unexpected .wasm bundle "${wf}" (only duckdb-eh-*.wasm is permitted)`);
    failed = true;
  }
  const rawWasm = fs.readFileSync(path.join(assetsDir, wf));
  const gzWasm = zlib.gzipSync(rawWasm).length;
  console.log(
    `  wasm:  ${wf.padEnd(36)} ${(rawWasm.length / (1024 * 1024)).toFixed(2).padStart(6)} MB raw | ${(gzWasm / (1024 * 1024)).toFixed(2).padStart(5)} MB gzip`,
  );
  if (rawWasm.length > MAX_WASM_RAW_BYTES) {
    console.error(`FAIL: ${wf} raw size ${rawWasm.length} exceeded ${MAX_WASM_RAW_BYTES} bytes`);
    failed = true;
  }
  if (gzWasm > MAX_WASM_GZIP_BYTES) {
    console.error(`FAIL: ${wf} gzip size ${gzWasm} exceeded ${MAX_WASM_GZIP_BYTES} bytes`);
    failed = true;
  }
}

if (failed) {
  process.exit(1);
}
console.log('Bundle budget check passed.');
