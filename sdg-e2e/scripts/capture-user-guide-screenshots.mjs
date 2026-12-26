import fs from 'node:fs';
import path from 'node:path';
import { chromium } from 'playwright';

const BASE_URL = process.env.SDG_BASE_URL ?? 'http://localhost:8080';
const OUT_DIR = process.env.SDG_SCREENSHOT_DIR ?? '/docs-images';
const ADMIN_USER = process.env.SDG_E2E_USER ?? 'admin@sdg.local';
const ADMIN_PASS = process.env.SDG_E2E_PASSWORD ?? 'sdg123';

const capturedFiles = new Set();

async function snap(page, filename, opts = {}) {
  await page.waitForTimeout(opts.delay ?? 350);
  const fullPath = path.join(OUT_DIR, filename);
  await page.screenshot({ path: fullPath, fullPage: opts.fullPage ?? false });
  capturedFiles.add(filename);
  console.log(`✓ captured ${filename}`);
}

async function readCsrfCookie(page) {
  const cookies = await page.context().cookies();
  const xsrf = cookies.find((c) => c.name === 'XSRF-TOKEN');
  return xsrf ? decodeURIComponent(xsrf.value) : null;
}

async function authenticatePersona(page, email, password = ADMIN_PASS) {
  await page.goto(BASE_URL, { waitUntil: 'domcontentloaded' });
  const authMe = await page.evaluate(async () => {
    const res = await fetch('/api/auth/me');
    return res.json();
  });

  if (authMe.authMode === 'none') {
    await page.getByRole('textbox', { name: 'Active project' }).waitFor({ state: 'visible', timeout: 15_000 });
    return 'none';
  }

  if (authMe.authMode === 'dev') {
    const currentEmail = String(authMe.user?.email ?? '').toLowerCase();
    if (currentEmail !== email.toLowerCase()) {
      const token = await readCsrfCookie(page);
      await page.evaluate(
        async ({ persona, csrf }) => {
          const headers = { 'Content-Type': 'application/json' };
          if (csrf) headers['X-XSRF-TOKEN'] = csrf;
          const res = await fetch('/api/auth/dev-switch', {
            method: 'POST',
            headers,
            body: JSON.stringify({ persona }),
          });
          if (!res.ok) {
            throw new Error(`dev-switch failed (${res.status}): ${await res.text()}`);
          }
        },
        { persona: email, csrf: token }
      );
      await page.reload({ waitUntil: 'domcontentloaded' });
    }
    await page.getByRole('textbox', { name: 'Active project' }).waitFor({ state: 'visible', timeout: 15_000 });
    await page.waitForTimeout(450);
    return 'dev';
  }

  // OIDC mode
  const signInBtn = page.getByRole('link', { name: /Sign in with/i });
  const projectSelect = page.getByRole('textbox', { name: 'Active project' });
  await Promise.race([
    signInBtn.waitFor({ state: 'visible', timeout: 15_000 }).catch(() => {}),
    projectSelect.waitFor({ state: 'visible', timeout: 15_000 }).catch(() => {}),
  ]);

  if (await signInBtn.isVisible().catch(() => false)) {
    await signInBtn.click();
    await page.locator('#username').waitFor({ state: 'visible', timeout: 15_000 });
    await page.locator('#username').fill(email);
    await page.locator('#password').fill(password);
    await page.locator('#kc-login').click();
    await projectSelect.waitFor({ state: 'visible', timeout: 25_000 });
    await page.waitForTimeout(600);
  }
  return 'oidc';
}

async function setColorScheme(page, desired) {
  const current = await page.evaluate(() => document.documentElement.getAttribute('data-mantine-color-scheme'));
  if (current === desired) return;
  await page.getByTestId('account-menu-trigger').click();
  await page.getByRole('menuitem', { name: /Toggle theme/i }).click();
  await page.waitForFunction(
    (expected) => document.documentElement.getAttribute('data-mantine-color-scheme') === expected,
    desired,
    { timeout: 5_000 }
  );
  await page.waitForTimeout(250);
}

async function selectProject(page, query) {
  const input = page.getByRole('textbox', { name: 'Active project' });
  const current = await input.inputValue();
  if (current.toLowerCase().includes(query.toLowerCase())) return;
  await input.click();
  await page.getByRole('option', { name: new RegExp(query, 'i') }).first().click();
  await page.waitForTimeout(550);
}

async function closeTopOverlay(page) {
  await page.keyboard.press('Escape');
  await page.waitForTimeout(250);
}

async function openSchemaAccelerator(page, itemPattern) {
  await page.getByRole('button', { name: 'Accelerate' }).click();
  await page.getByRole('menuitem', { name: itemPattern }).click();
}

async function main() {
  const browser = await chromium.launch();
  const context = await browser.newContext({
    viewport: { width: 1440, height: 900 },
    deviceScaleFactor: 2,
  });
  const page = await context.newPage();

  // 1. OIDC Sign-In Gate (preserve existing image when running against dev auth mode)
  await page.goto(BASE_URL, { waitUntil: 'networkidle' });
  const signInBtn = page.getByRole('link', { name: /Sign in with/i });
  if (await signInBtn.isVisible().catch(() => false)) {
    await snap(page, '16-sso-signin-gate.png', { delay: 500 });
  } else if (fs.existsSync(path.join(OUT_DIR, '16-sso-signin-gate.png'))) {
    capturedFiles.add('16-sso-signin-gate.png');
    console.log('• preserved existing 16-sso-signin-gate.png (server is not in oidc mode)');
  }

  // Authenticate as Alex Admin and start in Light Mode
  await authenticatePersona(page, ADMIN_USER);
  await setColorScheme(page, 'light');

  // 2. Schema Hub — enterprise-invariants
  await selectProject(page, 'enterprise-invariants');
  await page.getByTestId('nav-sources').click();
  await page.getByText('organizations', { exact: true }).first().waitFor({ state: 'visible', timeout: 15_000 });
  await snap(page, '01-datasources.png', { delay: 400 });

  // 3. Connect Live DB modal (with Password or Secret Ref badges)
  await page.getByRole('button', { name: 'Live DB', exact: true }).first().click();
  await page.getByText(/Password or Secret Ref/i).waitFor({ state: 'visible', timeout: 10_000 });
  await snap(page, '44-live-db-secret-refs.png', { delay: 400 });
  await closeTopOverlay(page);

  // 4. Zero-PII Profiler modal (via Accelerate menu)
  await openSchemaAccelerator(page, /Zero-PII Profile/i);
  await page.getByRole('dialog').waitFor({ state: 'visible', timeout: 10_000 });
  await snap(page, '36-zero-pii-profiler.png', { delay: 400 });
  await closeTopOverlay(page);

  // 5. Auto-PII Discovery modal (via Accelerate menu)
  await openSchemaAccelerator(page, /Auto-PII Scan/i);
  await page.getByRole('dialog').waitFor({ state: 'visible', timeout: 10_000 });
  await page.waitForTimeout(800);
  await snap(page, '37-auto-pii-modal.png', { delay: 400 });
  await closeTopOverlay(page);

  // 6. Multi-DB Data Sources & Cross-DB Logical Key Mappings (live-pg-mysql-multi-db)
  await selectProject(page, 'live-pg-mysql-multi-db');
  await page.getByTestId('nav-sources').click();
  const mappingsTab = page.getByRole('tab', { name: /Logical Mappings/i });
  await mappingsTab.waitFor({ state: 'visible', timeout: 10_000 });
  await mappingsTab.click();
  await page.waitForTimeout(500);
  await snap(page, '01b-datasources-mappings.png', { delay: 400 });

  // Back to enterprise-invariants for the rest of the guide tour
  await selectProject(page, 'enterprise-invariants');

  // 7. ER Schema Map (Light)
  await page.getByTestId('nav-diagram').click();
  await page.locator('.react-flow__node').first().waitFor({ state: 'visible', timeout: 15_000 });
  await page.waitForTimeout(700);
  await snap(page, '02-er-schema-map.png', { delay: 400 });

  // 8. ER Relationship / Table Inspector Drawer
  const edgeLabel = page.locator('.react-flow__edge-textwrapper').first();
  if (await edgeLabel.isVisible().catch(() => false)) {
    await edgeLabel.click({ force: true });
  } else {
    await page.locator('.react-flow__node').first().click();
  }
  const erDialog = page.getByRole('dialog').first();
  await erDialog.waitFor({ state: 'visible', timeout: 8_000 });
  await snap(page, '49-er-relationship-drawer.png', { delay: 400 });
  await closeTopOverlay(page);
  if (await erDialog.isVisible().catch(() => false)) {
    const closeBtn = erDialog.getByRole('button', { name: /Close|Done/i }).first();
    if (await closeBtn.isVisible().catch(() => false)) await closeBtn.click();
    await page.waitForTimeout(250);
  }

  // 9. Dark Mode ER Schema Map + Rules overlay
  await setColorScheme(page, 'dark');
  const rulesOverlayBtn = page.locator('main').getByRole('button', { name: /^Rules$/i }).first();
  if (await rulesOverlayBtn.isVisible().catch(() => false)) {
    const variant = await rulesOverlayBtn.getAttribute('data-variant');
    if (variant !== 'light') {
      await rulesOverlayBtn.click();
      await page.waitForTimeout(300);
    }
  }
  await snap(page, '15-dark-mode-er-map.png', { delay: 400 });

  // 10. Dark Mode Command Palette over Schema
  await page.getByTestId('nav-sources').click();
  await page.waitForTimeout(350);
  await page.keyboard.press('Control+k');
  await page.getByRole('dialog').waitFor({ state: 'visible', timeout: 8_000 });
  await snap(page, '47-command-palette-dark.png', { delay: 350 });
  await closeTopOverlay(page);

  // 11. Dark Mode Viewport-Docked Column Inspector (entitlements.activated_on)
  await page.getByText('entitlements', { exact: true }).first().click();
  await page.getByText('activated_on', { exact: true }).first().waitFor({ state: 'visible', timeout: 10_000 });
  await page.getByText('activated_on', { exact: true }).first().click();
  await page.locator('aside.sdg-studio-inspector').waitFor({ state: 'visible', timeout: 10_000 });
  await snap(page, '34-dark-dynamic-date-drawer.png', { delay: 500 });

  // Switch back to Light Mode for remaining Table Studio shots
  await setColorScheme(page, 'light');
  await page.locator('aside.sdg-studio-inspector').getByRole('button', { name: 'Done' }).click();
  await page.waitForTimeout(250);

  // 12. Table Studio — Columns overview (Light)
  await snap(page, '03-table-rules-editor.png', { delay: 400 });

  // 13. Column Inspector — Weighted / Code Set + Extra Checks (entitlements.status)
  await page.getByText('status', { exact: true }).first().click();
  await page.locator('aside.sdg-studio-inspector').waitFor({ state: 'visible', timeout: 10_000 });
  await snap(page, '32-column-drawer-weighted-checks.png', { delay: 450 });
  await page.locator('aside.sdg-studio-inspector').getByRole('button', { name: 'Done' }).click();
  await page.waitForTimeout(200);

  // 14. Column Inspector — Statistical Curve Preview (settlements.amount)
  await page.getByTestId('nav-sources').click();
  await page.getByText('settlements', { exact: true }).first().click();
  await page.getByText('amount', { exact: true }).first().waitFor({ state: 'visible', timeout: 10_000 });
  await page.getByText('amount', { exact: true }).first().click();
  await page.locator('aside.sdg-studio-inspector').waitFor({ state: 'visible', timeout: 10_000 });
  await page.waitForTimeout(800);
  await snap(page, '38-statistical-curve-drawer.png', { delay: 450 });
  await page.locator('aside.sdg-studio-inspector').getByRole('button', { name: 'Done' }).click();
  await page.waitForTimeout(200);

  // 15. Table Studio — Presets tab
  const presetsTab = page.getByRole('tab', { name: /Built-In Presets|Presets/i }).first();
  await presetsTab.waitFor({ state: 'visible', timeout: 10_000 });
  await presetsTab.click();
  await snap(page, '07-qa-scenarios.png', { delay: 400 });

  // 16. Rules & Gates — Cross-Table Rules ledger
  await page.getByTestId('nav-business-rules').click();
  await page.getByRole('button', { name: /New Business Rule/i }).waitFor({ state: 'visible', timeout: 10_000 });
  await snap(page, '22-business-rules-overview.png', { delay: 450 });

  // 17. New Business Rule 2-pane composer drawer + (i) worked example popover
  await page.getByRole('button', { name: /New Business Rule/i }).click();
  const composerDialog = page.getByRole('dialog').first();
  await composerDialog.waitFor({ state: 'visible', timeout: 8_000 });
  await snap(page, '24-business-rules-wizard.png', { delay: 400 });

  const infoBtn = composerDialog.getByRole('button', { name: /See example for/i }).first();
  if (await infoBtn.isVisible().catch(() => false)) {
    await infoBtn.click();
    await page.waitForTimeout(450);
    await snap(page, '30-business-rules-info-popover.png', { delay: 300 });
    const closeInfo = page.getByRole('button', { name: 'Close example' });
    if (await closeInfo.isVisible().catch(() => false)) await closeInfo.click();
    else await page.keyboard.press('Escape');
    await page.waitForTimeout(250);
  }
  const cancelComposer = composerDialog.getByRole('button', { name: /Cancel/i }).first();
  if (await cancelComposer.isVisible().catch(() => false)) await cancelComposer.click();
  else await closeTopOverlay(page);
  await page.waitForTimeout(250);

  // 18. Shared in-place Table Business Rules drawer (from Cross-Table Rules ledger)
  const editRuleBtn = page.getByRole('button', { name: /Edit Rule/i }).first();
  await editRuleBtn.waitFor({ state: 'visible', timeout: 8_000 });
  await editRuleBtn.click();
  const rulesDrawer = page.getByRole('dialog').first();
  await rulesDrawer.waitFor({ state: 'visible', timeout: 8_000 });
  await snap(page, '23-business-rules-drawer.png', { delay: 450 });
  const doneDrawer = rulesDrawer.getByRole('button', { name: /^Done$/i }).first();
  if (await doneDrawer.isVisible().catch(() => false)) await doneDrawer.click();
  else await closeTopOverlay(page);
  await page.waitForTimeout(250);

  // 19. Rules & Gates — Quality Gates tab
  await page.getByRole('tab', { name: /Quality Gates/i }).click();
  await page.waitForTimeout(450);
  await snap(page, '08-templates-quality-gates.png', { delay: 400 });

  // 20. Integrate — YAML & Webhooks tabs
  await page.getByTestId('nav-yaml').click();
  await page.waitForTimeout(600);
  await snap(page, '09-yaml-cicd.png', { delay: 450 });

  const hooksTab = page.getByRole('tab', { name: /Webhooks/i });
  await hooksTab.waitFor({ state: 'visible', timeout: 8_000 });
  await hooksTab.click();
  await page.waitForTimeout(450);
  await snap(page, '33-integrate-webhooks.png', { delay: 400 });

  // 21. Data Vending (top-level DELIVER route)
  await page.getByTestId('nav-vending').click();
  await page.waitForTimeout(500);
  await snap(page, '39-integrate-vending-api.png', { delay: 400 });

  // 22. Generate (Runs) — Completed Quality Report, Attestation, JDBC launcher, Live Preview
  await page.getByTestId('nav-runs').click();
  await page.getByRole('button', { name: /Run Generator/i }).waitFor({ state: 'visible', timeout: 10_000 });
  await page.getByRole('button', { name: /Run Generator/i }).click();
  await page.getByText('ALL PASS').first().waitFor({ state: 'visible', timeout: 25_000 }).catch(() => {});
  await page.waitForTimeout(600);
  await snap(page, '48-runs-quality-report.png', { delay: 450 });

  const attLink = page.locator('a[href*="/attestation?format=html"]').first();
  let attHref = (await attLink.isVisible().catch(() => false)) ? await attLink.getAttribute('href') : null;
  if (!attHref) {
    const latestRunId = await page.evaluate(async () => {
      const res = await fetch('/api/v1/projects/enterprise-invariants/runs?limit=5');
      if (!res.ok) return null;
      const body = await res.json();
      const list = Array.isArray(body) ? body : (body.data ?? body.items ?? body.runs ?? []);
      const completed = list.find((r) => r.status === 'COMPLETED') ?? list[0];
      return completed?.runId ?? null;
    });
    if (latestRunId) {
      attHref = `/api/v1/runs/${encodeURIComponent(latestRunId)}/attestation?format=html`;
    }
  }
  if (!attHref) {
    throw new Error('Failed to resolve attestation URL for 35-compliance-attestation.png');
  }
  const attPage = await context.newPage();
  await attPage.goto(attHref.startsWith('http') ? attHref : `${BASE_URL}${attHref}`, {
    waitUntil: 'networkidle',
  });
  await attPage.getByText(/Compliance Attestation Certificate/i).waitFor({ state: 'visible', timeout: 10_000 });
  await snap(attPage, '35-compliance-attestation.png', { delay: 400 });
  await attPage.close();

  const jdbcChip = page.getByText('Direct DB (JDBC)', { exact: true }).first();
  if (await jdbcChip.isVisible().catch(() => false)) {
    await jdbcChip.click();
    await page.waitForTimeout(400);
  }
  await snap(page, '11-generate-runs.png', { delay: 400 });
  if (await jdbcChip.isVisible().catch(() => false)) {
    await jdbcChip.click();
  }

  const livePreviewBtn = page.getByRole('banner').getByRole('button', { name: /^Live Preview$/i });
  await livePreviewBtn.click();
  const previewDrawer = page.getByRole('dialog').first();
  await previewDrawer.waitFor({ state: 'visible', timeout: 10_000 });
  await previewDrawer.getByRole('table').first().waitFor({ state: 'visible', timeout: 15_000 });
  const flowTab = previewDrawer.getByText('Parent → Child Flow', { exact: true });
  if (await flowTab.isVisible().catch(() => false)) {
    await flowTab.click();
    await page.waitForTimeout(450);
  }
  await snap(page, '12-connected-graph-preview.png', { delay: 400 });
  await closeTopOverlay(page);

  // 23. Copy & Mask — 2-tab full-width layout with horizontal Pre-Flight & Launch bar
  await page.getByTestId('nav-copy-mask').click();
  await page.getByRole('tab', { name: /Connections & Scope/i }).waitFor({ state: 'visible', timeout: 10_000 });
  await snap(page, '13-copy-mask-step1.png', { delay: 450 });

  const subsetSwitch = page.getByLabel('Enable Smart Relational Subsetting');
  await subsetSwitch.scrollIntoViewIfNeeded();
  const wasChecked = await subsetSwitch.isChecked().catch(() => false);
  if (!wasChecked) {
    await subsetSwitch.click({ force: true });
    await page.waitForTimeout(450);
  }
  const previewPlanBtn = page.getByRole('button', { name: /Preview Graph Plan/i }).first();
  if (await previewPlanBtn.isVisible().catch(() => false)) {
    await previewPlanBtn.scrollIntoViewIfNeeded();
  }
  await page.evaluate(() => window.scrollBy(0, 120));
  await snap(page, '41-migrate-smart-subset.png', { delay: 400 });
  if (!wasChecked) {
    const discardBtn = page.getByRole('button', { name: /Discard Changes/i }).first();
    if (await discardBtn.isVisible().catch(() => false)) {
      await discardBtn.click();
      await page.waitForTimeout(350);
    } else {
      await subsetSwitch.click({ force: true });
      await page.waitForTimeout(250);
    }
  }
  await page.evaluate(() => window.scrollTo(0, 0));

  await page.getByRole('tab', { name: /PII Policy/i }).click();
  await page.waitForTimeout(500);
  await snap(page, '14-copy-mask-step2.png', { delay: 400 });

  const fpeTestBtn = page.getByRole('button', { name: /Test FPE|FPE Tester/i }).first();
  if (await fpeTestBtn.isVisible().catch(() => false)) {
    await fpeTestBtn.click();
    const dialog = page.getByRole('dialog').first();
    await dialog.waitFor({ state: 'visible', timeout: 8_000 });
    const runPreviewBtn = dialog.getByRole('button', { name: /Run Preview/i });
    if (await runPreviewBtn.isVisible().catch(() => false)) {
      await runPreviewBtn.click();
      await page.waitForTimeout(800);
    }
    await snap(page, '42-fpe-tester-modal.png', { delay: 400 });
    await closeTopOverlay(page);
  }

  // Live Dry-Run Preview drawer + Pre-Flight Bar CLI popover on ecommerce-postgres
  await selectProject(page, 'ecommerce-postgres');
  await page.getByTestId('nav-copy-mask').click();
  await page.getByRole('tab', { name: /Connections & Scope/i }).waitFor({ state: 'visible', timeout: 10_000 });
  await page.getByRole('button', { name: /Source: Missing URL|Source: Ready/i }).click();
  const srcDrawer = page.getByRole('dialog').first();
  await srcDrawer.waitFor({ state: 'visible', timeout: 8_000 });
  await srcDrawer.getByLabel('Source JDBC URL').fill('jdbc:postgresql://sdg-postgres:5432/sdg_demo');
  await srcDrawer.getByLabel('Read-Only Username').fill('sdg');
  await srcDrawer.getByLabel('Password or Secret Ref').fill('sdg_dev_password');
  await srcDrawer.getByRole('button', { name: /^Done$/i }).click();
  await page.waitForTimeout(250);

  await page.getByRole('button', { name: /Dry-Run Preview/i }).click();
  const dryRunDrawer = page.getByRole('dialog').first();
  await dryRunDrawer.waitFor({ state: 'visible', timeout: 10_000 });
  await dryRunDrawer
    .getByText(/Zero PII Leak Verified|Review Possible PII Echo|0 rows found/i)
    .first()
    .waitFor({ state: 'visible', timeout: 15_000 })
    .catch(() => {});
  await snap(page, '45-migrate-step3-dry-run.png', { delay: 500 });
  await closeTopOverlay(page);

  await page.getByRole('button', { name: /^CLI$/i }).click();
  await page.getByText('CI / CLI Command').waitFor({ state: 'visible', timeout: 5_000 });
  await snap(page, '46-migrate-step4-preflight.png', { delay: 400 });
  await closeTopOverlay(page);

  // Switch back to enterprise-invariants
  await selectProject(page, 'enterprise-invariants');

  // 24. Settings — Members & Access + JDBC Drivers
  await page.getByTestId('nav-settings').click();
  const accessTab = page.getByRole('tab', { name: /Members & Access|Access/i }).first();
  await accessTab.waitFor({ state: 'visible', timeout: 10_000 });
  await accessTab.click();
  await page.waitForTimeout(450);
  await snap(page, '20-project-settings-access.png', { delay: 400 });

  const driversTab = page.getByRole('tab', { name: /JDBC Drivers|Drivers/i }).first();
  await driversTab.click();
  await page.waitForTimeout(450);
  await snap(page, '20b-settings-drivers.png', { delay: 400 });

  // 25. Platform Admin Portal
  await page.getByTestId('account-menu-trigger').click();
  await page.getByRole('menuitem', { name: /Admin Portal/i }).click();
  await page.getByRole('tab', { name: /All Projects/i }).waitFor({ state: 'visible', timeout: 10_000 });
  await page.waitForTimeout(600);
  await snap(page, '17-admin-portal-projects.png', { delay: 450 });

  // 26. OpenAPI 3.1 Interactive Docs (/api/v1/docs)
  const docsPage = await context.newPage();
  await docsPage.goto(`${BASE_URL}/api/v1/docs`, { waitUntil: 'networkidle' });
  await snap(docsPage, '40-openapi-docs.png', { delay: 450 });
  await docsPage.close();

  // 27. VIEWER RBAC lockout screenshot (auditor@sdg.local in fresh isolated browser context)
  const viewerCtx = await browser.newContext({
    viewport: { width: 1440, height: 900 },
    deviceScaleFactor: 2,
  });
  const viewerPage = await viewerCtx.newPage();
  await authenticatePersona(viewerPage, 'auditor@sdg.local');
  await viewerPage.getByTestId('nav-copy-mask').click();
  await viewerPage.waitForTimeout(500);
  await snap(viewerPage, '21-viewer-readonly-pii.png', { delay: 450 });
  await viewerCtx.close();

  await browser.close();
  console.log(`Captured ${capturedFiles.size} unique screenshots.`);
  if (capturedFiles.size !== 38) {
    throw new Error(
      `Expected 38 screenshots, but captured ${capturedFiles.size}: ${[...capturedFiles].sort().join(', ')}`
    );
  }
  console.log('ALL 38 TEXTBOOK SCREENSHOTS CAPTURED SUCCESSFULLY!');
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
