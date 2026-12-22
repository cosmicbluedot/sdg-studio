#!/usr/bin/env node
/**
 * Code Hygiene Ratchet for SDG Studio.
 *
 * Enforces two invariants in CI (< 1s, zero external dependencies):
 *   1. Soft source-file size ceiling (default 550 LOC) with a monotonic ratchet
 *      baseline for grandfathered files and documented overrides for cohesive
 *      algorithms/static catalogs.
 *   2. SpotBugs exclusion scope & justification guard: every <Match> in
 *      spotbugs-exclude.xml must carry an explanatory XML comment and an
 *      explicit <Class> or <Package> scope unless every pattern is in the
 *      strictly allowlisted DI/defensive-check list.
 *
 * Usage:
 *   node scripts/check-code-hygiene.mjs            # Verify (CI mode)
 *   node scripts/check-code-hygiene.mjs --tighten  # Monotonically tighten ratchetBaseline
 */
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const SOURCE_FILE_RE = /\.(java|ts|tsx|py)$/;
const TEST_FILE_RE = /\.(test|spec)\.(ts|tsx)$/;
const SKIP_DIRS = new Set(['node_modules', 'dist', 'target', '__pycache__', 'test']);

export function countLines(content) {
  if (!content || content.length === 0) return 0;
  return content.replace(/\r?\n$/, '').split(/\r?\n/).length;
}

export function collectSourceFiles(repoRoot, sourceRoots) {
  const files = [];
  for (const relRoot of sourceRoots) {
    const absRoot = path.join(repoRoot, relRoot);
    if (!fs.existsSync(absRoot)) continue;
    walk(absRoot, repoRoot, files);
  }
  return files.sort();
}

function walk(dir, repoRoot, out) {
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    const abs = path.join(dir, entry.name);
    if (entry.isDirectory()) {
      if (SKIP_DIRS.has(entry.name)) continue;
      walk(abs, repoRoot, out);
    } else if (entry.isFile() && SOURCE_FILE_RE.test(entry.name) && !TEST_FILE_RE.test(entry.name)) {
      out.push(path.relative(repoRoot, abs).split(path.sep).join('/'));
    }
  }
}

export function checkFileSizes(fileLineMap, config) {
  const errors = [];
  const tightenSuggestions = [];
  const defaultMax = config.defaultMaxLines;
  const exemptRes = (config.exemptPatterns ?? []).map((p) => new RegExp(p));
  const overrides = config.overrides ?? {};
  const baseline = config.ratchetBaseline ?? {};

  // Validate override definitions
  for (const [relPath, entry] of Object.entries(overrides)) {
    if (!entry || typeof entry.maxLines !== 'number' || entry.maxLines <= defaultMax) {
      errors.push(
        `Invalid override for ${relPath}: maxLines must be a number > ${defaultMax}.`,
      );
    }
    if (!entry?.reason || typeof entry.reason !== 'string' || entry.reason.trim().length < 8) {
      errors.push(
        `Invalid override for ${relPath}: a non-empty justification "reason" (>= 8 chars) is required.`,
      );
    }
    if (!fileLineMap.has(relPath)) {
      errors.push(`Stale override entry: ${relPath} no longer exists.`);
    }
    if (Object.hasOwn(baseline, relPath)) {
      errors.push(`Duplicate entry: ${relPath} appears in both overrides and ratchetBaseline.`);
    }
  }

  // Validate ratchetBaseline entries still exist
  for (const [relPath, cap] of Object.entries(baseline)) {
    if (typeof cap !== 'number' || cap <= defaultMax) {
      errors.push(
        `Invalid ratchetBaseline entry for ${relPath}: cap (${cap}) must be > ${defaultMax} (run --tighten).`,
      );
    }
    if (!fileLineMap.has(relPath)) {
      errors.push(
        `Stale ratchetBaseline entry: ${relPath} was deleted or moved (run: node scripts/check-code-hygiene.mjs --tighten).`,
      );
    }
  }

  for (const [relPath, lines] of fileLineMap.entries()) {
    if (exemptRes.some((re) => re.test(relPath))) continue;

    if (Object.hasOwn(overrides, relPath)) {
      const { maxLines, reason } = overrides[relPath];
      if (lines > maxLines) {
        errors.push(
          `Override ceiling exceeded: ${relPath} is ${lines} LOC (override max: ${maxLines}; reason: "${reason}"). Decompose or review override.`,
        );
      }
      continue;
    }

    if (Object.hasOwn(baseline, relPath)) {
      const cap = baseline[relPath];
      if (lines > cap) {
        errors.push(
          `Ratchet violation: ${relPath} grew from ${cap} to ${lines} LOC. Extract new logic into a separate module instead of growing a grandfathered file.`,
        );
      } else if (lines < cap) {
        tightenSuggestions.push({
          file: relPath,
          from: cap,
          to: lines <= defaultMax ? null : lines,
        });
      }
      continue;
    }

    if (lines > defaultMax) {
      errors.push(
        `File-size ceiling exceeded: ${relPath} is ${lines} LOC (max: ${defaultMax}). Split into smaller modules or add a documented override in scripts/code-hygiene-baseline.json if genuinely cohesive.`,
      );
    }
  }

  return { errors, tightenSuggestions };
}

export function tightenBaseline(fileLineMap, config) {
  const defaultMax = config.defaultMaxLines;
  const prev = config.ratchetBaseline ?? {};
  const next = {};
  let changed = false;

  for (const relPath of Object.keys(prev).sort()) {
    const oldCap = prev[relPath];
    if (!fileLineMap.has(relPath)) {
      changed = true;
      continue;
    }
    const actual = fileLineMap.get(relPath);
    if (actual <= defaultMax) {
      changed = true;
      continue;
    }
    // Strictly monotonic: NEVER raise an existing cap.
    const newCap = Math.min(oldCap, actual);
    if (newCap < oldCap) changed = true;
    next[relPath] = newCap;
  }

  return { changed, nextBaseline: next };
}

export function checkSpotBugsExclusions(xmlText, allowedGlobalPatterns) {
  const errors = [];
  const allowed = new Set(allowedGlobalPatterns ?? []);

  // Mask XML comments so commented-out <Match> blocks are ignored while preserving positions.
  const masked = xmlText.replace(/<!--[\s\S]*?-->/g, (comment) =>
    comment.replace(/[^\r\n]/g, ' '),
  );

  const matchRe = /<Match\b[^>]*>([\s\S]*?)<\/Match>/g;
  let matchCount = 0;
  let m;

  while ((m = matchRe.exec(masked)) !== null) {
    matchCount++;
    const matchIndex = m.index;
    const lineNo = xmlText.slice(0, matchIndex).split(/\r?\n/).length;
    const body = m[1];

    // 1. Require a justification comment immediately preceding <Match>
    const before = xmlText.slice(0, matchIndex).trimEnd();
    if (!before.endsWith('-->')) {
      errors.push(
        `spotbugs-exclude.xml:${lineNo}: <Match> block is missing an immediately preceding <!-- justification --> comment.`,
      );
    }

    // 2. Require an explicit <Bug .../> filter (never suppress all bugs on a class/package/globally)
    const bugTags = [...body.matchAll(/<Bug\b([^>]*)\/>/g)];
    if (bugTags.length === 0) {
      errors.push(
        `spotbugs-exclude.xml:${lineNo}: <Match> block must specify an explicit <Bug pattern="..."/> filter.`,
      );
      continue;
    }

    // 3. Require <Class .../> or <Package .../> unless every pattern is in allowedGlobalPatterns
    const hasScope = /<(Class|Package)\b/.test(body);
    if (!hasScope) {
      const patterns = [];
      let usesNonPatternAttr = false;
      for (const tag of bugTags) {
        const attrs = tag[1];
        const patMatch = /\bpattern\s*=\s*"([^"]+)"/.exec(attrs);
        if (!patMatch) {
          usesNonPatternAttr = true;
          continue;
        }
        for (const p of patMatch[1].split(',').map((s) => s.trim()).filter(Boolean)) {
          patterns.push(p);
        }
      }

      if (usesNonPatternAttr || patterns.length === 0) {
        errors.push(
          `spotbugs-exclude.xml:${lineNo}: Unscoped global <Match> must use explicit pattern="..." attributes from the allowlist.`,
        );
        continue;
      }

      const forbidden = patterns.filter((p) => !allowed.has(p));
      if (forbidden.length > 0) {
        errors.push(
          `spotbugs-exclude.xml:${lineNo}: Unscoped global SpotBugs suppression is forbidden for [${forbidden.join(', ')}]. Scope it to specific <Class> or <Package> elements or fix in code.`,
        );
      }
    }
  }

  return { errors, matchCount };
}

export function runHygieneCheck(repoRoot, { tighten = false } = {}) {
  const baselinePath = path.join(repoRoot, 'scripts', 'code-hygiene-baseline.json');
  const spotbugsPath = path.join(repoRoot, 'spotbugs-exclude.xml');

  const config = JSON.parse(fs.readFileSync(baselinePath, 'utf8'));
  const relFiles = collectSourceFiles(repoRoot, config.sourceRoots);
  const fileLineMap = new Map();
  for (const rel of relFiles) {
    const text = fs.readFileSync(path.join(repoRoot, rel), 'utf8');
    fileLineMap.set(rel, countLines(text));
  }

  if (tighten) {
    const { changed, nextBaseline } = tightenBaseline(fileLineMap, config);
    if (changed) {
      const updated = { ...config, ratchetBaseline: nextBaseline };
      fs.writeFileSync(baselinePath, `${JSON.stringify(updated, null, 2)}\n`, 'utf8');
      config.ratchetBaseline = nextBaseline;
    }
  }

  const sizeResult = checkFileSizes(fileLineMap, config);
  const xmlText = fs.readFileSync(spotbugsPath, 'utf8');
  const spotbugsResult = checkSpotBugsExclusions(xmlText, config.allowedGlobalSpotBugsPatterns);

  return {
    scannedFiles: fileLineMap.size,
    baselinedFiles: Object.keys(config.ratchetBaseline ?? {}).length,
    overrideFiles: Object.keys(config.overrides ?? {}).length,
    spotbugsMatches: spotbugsResult.matchCount,
    tightenSuggestions: sizeResult.tightenSuggestions,
    errors: [...sizeResult.errors, ...spotbugsResult.errors],
  };
}

const isMain = process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url);
if (isMain) {
  const repoRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
  const tighten = process.argv.includes('--tighten');
  const result = runHygieneCheck(repoRoot, { tighten });

  console.log(
    `Code hygiene check: scanned ${result.scannedFiles} source files (${result.baselinedFiles} ratcheted, ${result.overrideFiles} overrides) and ${result.spotbugsMatches} SpotBugs <Match> rules.`,
  );

  if (result.tightenSuggestions.length > 0) {
    console.log('Ratchet can be tightened (run: node scripts/check-code-hygiene.mjs --tighten):');
    for (const s of result.tightenSuggestions) {
      const target = s.to === null ? 'remove (<= default ceiling)' : `${s.to} LOC`;
      console.log(`  - ${s.file}: ${s.from} -> ${target}`);
    }
  }

  if (result.errors.length > 0) {
    console.error('\nCode hygiene violations:');
    for (const err of result.errors) {
      console.error(`  FAIL: ${err}`);
    }
    process.exit(1);
  }

  console.log('Code hygiene ratchet passed.');
}
