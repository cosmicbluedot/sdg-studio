import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';
import { fileURLToPath } from 'node:url';
import { checkVersionSync, resolveExpectedVersion, stripTagPrefix } from './check-version-sync.mjs';

const REPO_ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');

const MANIFEST_FILES = [
  'pom.xml',
  'sdg-core/pom.xml',
  'sdg-exporters/pom.xml',
  'sdg-exporter-parquet/pom.xml',
  'sdg-cli/pom.xml',
  'sdg-server/pom.xml',
  'sdg-spring-boot-starter/pom.xml',
  'sdg-junit5/pom.xml',
  'sdg-it/pom.xml',
  'sdg-ui/package.json',
  'sdg-ui/package-lock.json',
  'sdg-sdk-ts/package.json',
  'sdg-test-ts/package.json',
  'sdg-sdk-python/pyproject.toml',
  'pytest-sdg/pyproject.toml',
  'charts/sdg-studio/Chart.yaml',
  'sdg-cli/src/main/java/dev/sdg/cli/SdgCli.java',
  'sdg-server/src/main/java/dev/sdg/server/api/PlatformOpenApiBuilder.java',
  'sdg-server/src/main/java/dev/sdg/server/api/PlatformDocsController.java',
  'sdg-ui/openapi/platform-openapi.json',
  'sdg-ui/src/generated/openapi-types.ts',
];

function copyManifestsToTempDir() {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'sdg-ver-sync-'));
  for (const relPath of MANIFEST_FILES) {
    const dest = path.join(tmpDir, relPath);
    fs.mkdirSync(path.dirname(dest), { recursive: true });
    fs.copyFileSync(path.join(REPO_ROOT, relPath), dest);
  }
  return tmpDir;
}

test('repository currently passes full version sync across all 19 manifests', () => {
  const res = checkVersionSync(REPO_ROOT);
  assert.deepEqual(res.errors, []);
  assert.equal(res.checkedEntries, 23);
  assert.match(res.version ?? '', /^\d+\.\d+\.\d+/);
});

test('stripTagPrefix and resolveExpectedVersion handle flags and GitHub tag refs', () => {
  assert.equal(stripTagPrefix('v0.6.0'), '0.6.0');
  assert.equal(stripTagPrefix('0.6.0'), '0.6.0');
  assert.equal(stripTagPrefix('v1.2.3-rc.1'), '1.2.3-rc.1');

  assert.equal(resolveExpectedVersion([], {}), null);
  assert.equal(resolveExpectedVersion(['--expected', '0.6.0'], {}), '0.6.0');
  assert.equal(resolveExpectedVersion(['--expected=v0.7.0'], {}), '0.7.0');
  assert.equal(
    resolveExpectedVersion(['--from-github-ref'], { GITHUB_REF_NAME: 'v0.6.0' }),
    '0.6.0',
  );
  assert.equal(
    resolveExpectedVersion([], { GITHUB_REF_TYPE: 'tag', GITHUB_REF_NAME: 'v0.8.0-rc.2' }),
    '0.8.0-rc.2',
  );

  assert.throws(() => resolveExpectedVersion(['--expected'], {}), /--expected requires a version argument/);
  assert.throws(() => resolveExpectedVersion(['--from-github-ref'], {}), /GITHUB_REF_NAME is required/);
});

test('checkVersionSync rejects --expected mismatch against repo state', () => {
  const current = checkVersionSync(REPO_ROOT).version;
  const wrong = current === '0.0.1' ? '0.0.2' : '0.0.1';
  const res = checkVersionSync(REPO_ROOT, { expected: wrong });
  assert.equal(res.errors.length, 23);
  assert.match(res.errors[0], new RegExp(`Version mismatch in pom\\.xml: found "${current}", expected "${wrong}"`));
});

test('checkVersionSync catches single-manifest drift in isolated temp repository', () => {
  const current = checkVersionSync(REPO_ROOT).version;
  const driftCases = [
    {
      file: 'sdg-core/pom.xml',
      mutate: (text) => text.replace(`<version>${current}</version>`, '<version>0.0.1</version>'),
      expectedErr: /Version mismatch in sdg-core\/pom\.xml/,
    },
    {
      file: 'sdg-sdk-python/pyproject.toml',
      mutate: (text) => text.replace(`version = "${current}"`, 'version = "0.0.1"'),
      expectedErr: /Version mismatch in sdg-sdk-python\/pyproject\.toml/,
    },
    {
      file: 'sdg-junit5/pom.xml',
      mutate: (text) => text.replace(`<version>${current}</version>`, '<version>0.0.1</version>'),
      expectedErr: /Version mismatch in sdg-junit5\/pom\.xml/,
    },
    {
      file: 'sdg-test-ts/package.json',
      mutate: (text) => text.replace(`"version": "${current}"`, '"version": "0.0.1"'),
      expectedErr: /Version mismatch in sdg-test-ts\/package\.json/,
    },
    {
      file: 'pytest-sdg/pyproject.toml',
      mutate: (text) => text.replace(`version = "${current}"`, 'version = "0.0.1"'),
      expectedErr: /Version mismatch in pytest-sdg\/pyproject\.toml/,
    },
    {
      file: 'charts/sdg-studio/Chart.yaml',
      mutate: (text) => text.replace(`appVersion: "${current}"`, 'appVersion: "0.0.1"'),
      expectedErr: /Version mismatch in charts\/sdg-studio\/Chart\.yaml \(appVersion\)/,
    },
    {
      file: 'sdg-ui/package-lock.json',
      mutate: (text) => {
        const parsed = JSON.parse(text);
        parsed.packages[''].version = '0.0.1';
        return JSON.stringify(parsed, null, 2);
      },
      expectedErr: /Version mismatch in sdg-ui\/package-lock\.json \(packages\[""\]\.version\)/,
    },
    {
      file: 'sdg-cli/src/main/java/dev/sdg/cli/SdgCli.java',
      mutate: (text) => text.replace(`version = "sdg ${current}"`, 'version = "sdg 0.0.1"'),
      expectedErr: /Version mismatch in sdg-cli\/src\/main\/java\/dev\/sdg\/cli\/SdgCli\.java/,
    },
    {
      file: 'sdg-ui/src/generated/openapi-types.ts',
      mutate: (text) => text.replace(`OPENAPI_API_VERSION = '${current}'`, "OPENAPI_API_VERSION = '0.0.1'"),
      expectedErr: /Version mismatch in sdg-ui\/src\/generated\/openapi-types\.ts/,
    },
  ];

  const tmpDir = copyManifestsToTempDir();
  try {
    assert.deepEqual(checkVersionSync(tmpDir).errors, []);

    for (const tc of driftCases) {
      const targetPath = path.join(tmpDir, tc.file);
      const original = fs.readFileSync(targetPath, 'utf8');
      try {
        fs.writeFileSync(targetPath, tc.mutate(original), 'utf8');
        const res = checkVersionSync(tmpDir);
        assert.equal(res.errors.length, 1, `Expected 1 error for drift in ${tc.file}, got ${res.errors.length}`);
        assert.match(res.errors[0], tc.expectedErr);
      } finally {
        fs.writeFileSync(targetPath, original, 'utf8');
      }
    }
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});

test('checkVersionSync rejects non-SemVer versions', () => {
  const current = checkVersionSync(REPO_ROOT).version;
  const tmpDir = copyManifestsToTempDir();
  try {
    const pkgPath = path.join(tmpDir, 'sdg-sdk-ts/package.json');
    const original = fs.readFileSync(pkgPath, 'utf8');
    fs.writeFileSync(pkgPath, original.replace(`"${current}"`, '"not-semver"'), 'utf8');

    const res = checkVersionSync(tmpDir);
    assert.ok(res.errors.some((e) => /non-SemVer version "not-semver"/.test(e)));
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});
