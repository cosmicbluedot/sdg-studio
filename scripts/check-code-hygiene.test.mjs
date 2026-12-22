import assert from 'node:assert/strict';
import path from 'node:path';
import test from 'node:test';
import { fileURLToPath } from 'node:url';
import {
  checkFileSizes,
  checkSpotBugsExclusions,
  countLines,
  runHygieneCheck,
  tightenBaseline,
} from './check-code-hygiene.mjs';

const REPO_ROOT = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');

test('countLines counts lines accurately with or without trailing newline', () => {
  assert.equal(countLines(''), 0);
  assert.equal(countLines('single'), 1);
  assert.equal(countLines('a\nb\n'), 2);
  assert.equal(countLines('a\r\nb\r\nc'), 3);
});

test('repository currently passes full code hygiene ratchet', () => {
  const result = runHygieneCheck(REPO_ROOT);
  assert.deepEqual(result.errors, []);
  assert.ok(result.scannedFiles > 200);
  assert.ok(result.spotbugsMatches >= 10);
});

test('file-size ratchet rejects new files > defaultMaxLines and growing baselined files', () => {
  const config = {
    defaultMaxLines: 550,
    exemptPatterns: ['^sdg-ui/src/generated/'],
    overrides: {
      'sdg-core/src/main/java/Algo.java': {
        maxLines: 650,
        reason: 'Self-contained cryptographic algorithm',
      },
    },
    ratchetBaseline: {
      'sdg-server/src/main/java/BigStore.java': 700,
    },
  };

  // Passing case (including exempt generated file at 2000 LOC)
  const ok = checkFileSizes(
    new Map([
      ['sdg-ui/src/generated/openapi-types.ts', 2000],
      ['sdg-core/src/main/java/Algo.java', 640],
      ['sdg-server/src/main/java/BigStore.java', 700],
      ['sdg-core/src/main/java/Small.java', 200],
    ]),
    config,
  );
  assert.deepEqual(ok.errors, []);

  // Failing cases: new big file, baselined file grew by 1 line, override exceeded
  const bad = checkFileSizes(
    new Map([
      ['sdg-core/src/main/java/Algo.java', 651],
      ['sdg-server/src/main/java/BigStore.java', 701],
      ['sdg-core/src/main/java/NewGodClass.java', 551],
    ]),
    config,
  );
  assert.equal(bad.errors.length, 3);
  assert.match(bad.errors[0], /Override ceiling exceeded/);
  assert.match(bad.errors[1], /Ratchet violation/);
  assert.match(bad.errors[2], /File-size ceiling exceeded/);
});

test('file-size ratchet detects stale baseline entries and missing override reasons', () => {
  const badConfig = {
    defaultMaxLines: 550,
    exemptPatterns: [],
    overrides: {
      'sdg-core/src/main/java/Algo.java': { maxLines: 650, reason: '' },
    },
    ratchetBaseline: {
      'sdg-server/src/main/java/Deleted.java': 600,
    },
  };
  const res = checkFileSizes(new Map([['sdg-core/src/main/java/Algo.java', 600]]), badConfig);
  assert.equal(res.errors.length, 2);
  assert.match(res.errors[0], /justification "reason"/);
  assert.match(res.errors[1], /Stale ratchetBaseline entry/);
});

test('tightenBaseline monotonically shrinks caps, drops files <= ceiling, and never raises caps', () => {
  const config = {
    defaultMaxLines: 550,
    ratchetBaseline: {
      'a.java': 700,
      'b.java': 620,
      'c.java': 610,
      'deleted.java': 590,
    },
  };
  const files = new Map([
    ['a.java', 640], // shrank -> lowers to 640
    ['b.java', 540], // now <= 550 -> removed
    ['c.java', 650], // grew -> cap must NOT increase; stays 610 so CI still fails!
  ]);
  const { changed, nextBaseline } = tightenBaseline(files, config);
  assert.equal(changed, true);
  assert.deepEqual(nextBaseline, {
    'a.java': 640,
    'c.java': 610,
  });
});

test('SpotBugs scope guard enforces comments, <Bug> filters, and bans unscoped global bug patterns', () => {
  const allowed = ['EI_EXPOSE_REP', 'EI_EXPOSE_REP2', 'CT_CONSTRUCTOR_THROW'];

  const validXml = `
    <FindBugsFilter>
      <!-- Spring DI beans intentionally store injected collaborators -->
      <Match>
        <Bug pattern="EI_EXPOSE_REP,EI_EXPOSE_REP2"/>
      </Match>
      <!-- Scoped exclusion for documented JDBC helper -->
      <Match>
        <Class name="dev.sdg.Foo"/>
        <Bug pattern="SQL_INJECTION_JDBC"/>
      </Match>
    </FindBugsFilter>
  `;
  assert.deepEqual(checkSpotBugsExclusions(validXml, allowed).errors, []);

  const forbiddenGlobalXml = `
    <FindBugsFilter>
      <!-- Trying to suppress NPE globally -->
      <Match>
        <Bug pattern="NP_NULL_ON_SOME_PATH_FROM_RETURN_VALUE,REC_CATCH_EXCEPTION"/>
      </Match>
    </FindBugsFilter>
  `;
  const r1 = checkSpotBugsExclusions(forbiddenGlobalXml, allowed);
  assert.equal(r1.errors.length, 1);
  assert.match(r1.errors[0], /Unscoped global SpotBugs suppression is forbidden/);

  const missingCommentAndBugXml = `
    <FindBugsFilter>
      <Match>
        <Class name="dev.sdg.Bar"/>
      </Match>
    </FindBugsFilter>
  `;
  const r2 = checkSpotBugsExclusions(missingCommentAndBugXml, allowed);
  assert.equal(r2.errors.length, 2);
  assert.match(r2.errors[0], /missing an immediately preceding <!-- justification --> comment/);
  assert.match(r2.errors[1], /must specify an explicit <Bug/);
});
