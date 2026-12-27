#!/usr/bin/env node
/**
 * Version Sync Guard for SDG Studio.
 *
 * Verifies that all 19 release manifests (9 Maven POMs, UI package.json + lockfile,
 * TypeScript SDK + Test helper, Python SDK + pytest plugin, Helm Chart version + appVersion,
 * CLI annotation, OpenAPI builder/docs controller, committed OpenAPI JSON, and generated TS types)
 * share a single SemVer release version.
 *
 * Usage:
 *   node scripts/check-version-sync.mjs
 *   node scripts/check-version-sync.mjs --expected 0.6.0
 *   node scripts/check-version-sync.mjs --from-github-ref
 */
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const SEMVER_RE = /^\d+\.\d+\.\d+(?:-[0-9A-Za-z.-]+)?(?:\+[0-9A-Za-z.-]+)?$/;

export function stripTagPrefix(raw) {
  if (typeof raw !== 'string') return '';
  return raw.trim().replace(/^v(?=\d)/, '');
}

export function resolveExpectedVersion(argv = [], env = {}) {
  let explicit;
  let fromGithubRef = false;

  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if (arg === '--from-github-ref') {
      fromGithubRef = true;
    } else if (arg === '--expected') {
      explicit = argv[i + 1];
      if (explicit === undefined || explicit.startsWith('--')) {
        throw new Error('--expected requires a version argument.');
      }
      i++;
    } else if (arg.startsWith('--expected=')) {
      explicit = arg.slice('--expected='.length);
    }
  }

  if (explicit !== undefined) {
    const normalized = stripTagPrefix(explicit);
    if (!normalized) {
      throw new Error('--expected value cannot be empty.');
    }
    return normalized;
  }

  if (fromGithubRef || env.GITHUB_REF_TYPE === 'tag') {
    const refName = stripTagPrefix(env.GITHUB_REF_NAME ?? '');
    if (!refName) {
      throw new Error('GITHUB_REF_NAME is required when --from-github-ref or GITHUB_REF_TYPE=tag is set.');
    }
    return refName;
  }

  return null;
}

function readUtf8(repoRoot, relPath) {
  return fs.readFileSync(path.join(repoRoot, relPath), 'utf8');
}

function extractRootPomVersion(xml) {
  const match = /<artifactId>sdg-parent<\/artifactId>\s*<version>([^<]+)<\/version>/.exec(xml);
  return match ? match[1].trim() : null;
}

function extractChildPomParentVersion(xml) {
  const parentMatch = /<parent>([\s\S]*?)<\/parent>/.exec(xml);
  if (!parentMatch) return null;
  const verMatch = /<version>([^<]+)<\/version>/.exec(parentMatch[1]);
  return verMatch ? verMatch[1].trim() : null;
}

function extractChartVersions(yaml) {
  const versionMatch = /^version:\s*["']?([^"'\s#]+)["']?/m.exec(yaml);
  const appVersionMatch = /^appVersion:\s*["']?([^"'\s#]+)["']?/m.exec(yaml);
  return {
    version: versionMatch ? versionMatch[1].trim() : null,
    appVersion: appVersionMatch ? appVersionMatch[1].trim() : null,
  };
}

function extractPyprojectVersion(toml) {
  const projectSection = /\[project\]([\s\S]*?)(?:\n\[|$)/.exec(toml);
  if (!projectSection) return null;
  const verMatch = /^version\s*=\s*["']([^"']+)["']/m.exec(projectSection[1]);
  return verMatch ? verMatch[1].trim() : null;
}

export function collectManifestVersions(repoRoot) {
  const entries = [];

  const add = (source, version) => {
    entries.push({ source, version });
  };

  // 1. Root pom.xml
  add('pom.xml', extractRootPomVersion(readUtf8(repoRoot, 'pom.xml')));

  // 2-9. Child Maven modules
  const childPoms = [
    'sdg-core/pom.xml',
    'sdg-exporters/pom.xml',
    'sdg-exporter-parquet/pom.xml',
    'sdg-cli/pom.xml',
    'sdg-server/pom.xml',
    'sdg-spring-boot-starter/pom.xml',
    'sdg-junit5/pom.xml',
    'sdg-it/pom.xml',
  ];
  for (const relPath of childPoms) {
    add(relPath, extractChildPomParentVersion(readUtf8(repoRoot, relPath)));
  }

  // 9. sdg-ui/package.json + sdg-ui/package-lock.json
  const uiPkg = JSON.parse(readUtf8(repoRoot, 'sdg-ui/package.json'));
  add('sdg-ui/package.json', typeof uiPkg.version === 'string' ? uiPkg.version.trim() : null);

  const uiLock = JSON.parse(readUtf8(repoRoot, 'sdg-ui/package-lock.json'));
  add('sdg-ui/package-lock.json (version)', typeof uiLock.version === 'string' ? uiLock.version.trim() : null);
  const lockRootPkg = uiLock.packages?.[''];
  add(
    'sdg-ui/package-lock.json (packages[""].version)',
    typeof lockRootPkg?.version === 'string' ? lockRootPkg.version.trim() : null,
  );

  // 10. sdg-sdk-ts/package.json & sdg-test-ts/package.json
  const tsPkg = JSON.parse(readUtf8(repoRoot, 'sdg-sdk-ts/package.json'));
  add('sdg-sdk-ts/package.json', typeof tsPkg.version === 'string' ? tsPkg.version.trim() : null);

  const testTsPkg = JSON.parse(readUtf8(repoRoot, 'sdg-test-ts/package.json'));
  add('sdg-test-ts/package.json', typeof testTsPkg.version === 'string' ? testTsPkg.version.trim() : null);

  // 11. sdg-sdk-python/pyproject.toml & pytest-sdg/pyproject.toml
  add('sdg-sdk-python/pyproject.toml', extractPyprojectVersion(readUtf8(repoRoot, 'sdg-sdk-python/pyproject.toml')));
  add('pytest-sdg/pyproject.toml', extractPyprojectVersion(readUtf8(repoRoot, 'pytest-sdg/pyproject.toml')));

  // 12. charts/sdg-studio/Chart.yaml (version & appVersion)
  const chart = extractChartVersions(readUtf8(repoRoot, 'charts/sdg-studio/Chart.yaml'));
  add('charts/sdg-studio/Chart.yaml (version)', chart.version);
  add('charts/sdg-studio/Chart.yaml (appVersion)', chart.appVersion);

  // 13. SdgCli.java
  const cliJava = readUtf8(repoRoot, 'sdg-cli/src/main/java/dev/sdg/cli/SdgCli.java');
  const cliMatch = /version\s*=\s*"sdg\s+([^"]+)"/.exec(cliJava);
  add('sdg-cli/src/main/java/dev/sdg/cli/SdgCli.java', cliMatch ? cliMatch[1].trim() : null);

  // 14. PlatformOpenApiBuilder.java
  const openApiJava = readUtf8(repoRoot, 'sdg-server/src/main/java/dev/sdg/server/api/PlatformOpenApiBuilder.java');
  const openApiJavaMatch = /"version"\s*,\s*"([^"]+)"/.exec(openApiJava);
  add(
    'sdg-server/src/main/java/dev/sdg/server/api/PlatformOpenApiBuilder.java',
    openApiJavaMatch ? openApiJavaMatch[1].trim() : null,
  );

  // 15. PlatformDocsController.java
  const docsJava = readUtf8(repoRoot, 'sdg-server/src/main/java/dev/sdg/server/api/PlatformDocsController.java');
  const docsJavaMatch = /getOrDefault\(\s*"version"\s*,\s*"([^"]+)"\s*\)/.exec(docsJava);
  add(
    'sdg-server/src/main/java/dev/sdg/server/api/PlatformDocsController.java',
    docsJavaMatch ? docsJavaMatch[1].trim() : null,
  );

  // 16. sdg-ui/openapi/platform-openapi.json + sdg-ui/src/generated/openapi-types.ts
  const openApiJson = JSON.parse(readUtf8(repoRoot, 'sdg-ui/openapi/platform-openapi.json'));
  add(
    'sdg-ui/openapi/platform-openapi.json',
    typeof openApiJson.info?.version === 'string' ? openApiJson.info.version.trim() : null,
  );

  const openApiTs = readUtf8(repoRoot, 'sdg-ui/src/generated/openapi-types.ts');
  const openApiTsMatch = /OPENAPI_API_VERSION\s*=\s*'([^']+)'/.exec(openApiTs);
  add(
    'sdg-ui/src/generated/openapi-types.ts',
    openApiTsMatch ? openApiTsMatch[1].trim() : null,
  );

  return entries;
}

export function checkVersionSync(repoRoot, { expected = null } = {}) {
  const entries = collectManifestVersions(repoRoot);
  const errors = [];

  if (expected !== null && !SEMVER_RE.test(expected)) {
    errors.push(`Expected version "${expected}" is not a valid SemVer string.`);
  }

  for (const entry of entries) {
    if (!entry.version) {
      errors.push(`Could not extract version from ${entry.source}.`);
    } else if (!SEMVER_RE.test(entry.version)) {
      errors.push(`${entry.source} has non-SemVer version "${entry.version}".`);
    }
  }

  const targetVersion = expected ?? entries.find((e) => e.version)?.version ?? null;
  if (targetVersion) {
    for (const entry of entries) {
      if (entry.version && entry.version !== targetVersion) {
        errors.push(`Version mismatch in ${entry.source}: found "${entry.version}", expected "${targetVersion}".`);
      }
    }
  }

  return {
    version: targetVersion,
    checkedEntries: entries.length,
    entries,
    errors,
  };
}

const isMain = process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url);
if (isMain) {
  const repoRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
  let expected = null;
  try {
    expected = resolveExpectedVersion(process.argv.slice(2), process.env);
  } catch (err) {
    console.error(`Version sync argument error: ${err.message}`);
    process.exit(1);
  }

  const result = checkVersionSync(repoRoot, { expected });
  if (result.errors.length > 0) {
    console.error(`Version sync check failed across ${result.checkedEntries} manifest targets:`);
    for (const err of result.errors) {
      console.error(`  FAIL: ${err}`);
    }
    process.exit(1);
  }

  console.log(`Version sync check passed: all ${result.checkedEntries} manifest targets match ${result.version}.`);
}
