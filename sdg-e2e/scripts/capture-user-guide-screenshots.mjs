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

async function selectProject(page, query) {
  const input = page.getByRole('textbox', { name: 'Active project' });
  await input.click();
  await page.getByRole('option', { name: new RegExp(query, 'i') }).first().click();
  await page.waitForTimeout(500);
}

async function loginViaKeycloak(page, username, password = ADMIN_PASS) {
  await page.goto(BASE_URL, { waitUntil: 'domcontentloaded' });
  const signInBtn = page.getByRole('link', { name: /Sign in with/i });
  const projectSelect = page.getByRole('textbox', { name: 'Active project' });

  await Promise.race([
    signInBtn.waitFor({ state: 'visible', timeout: 15_000 }).catch(() => {}),
    projectSelect.waitFor({ state: 'visible', timeout: 15_000 }).catch(() => {}),
  ]);

  if (await signInBtn.isVisible()) {
    await signInBtn.click();
    await page.locator('#username').waitFor({ state: 'visible', timeout: 15_000 });
    await page.locator('#username').fill(username);
    await page.locator('#password').fill(password);
    await page.locator('#kc-login').click();
    await projectSelect.waitFor({ state: 'visible', timeout: 25_000 });
    await page.waitForTimeout(600);
  }
}

async function main() {
  const browser = await chromium.launch();
  const context = await browser.newContext({
    viewport: { width: 1440, height: 900 },
    deviceScaleFactor: 2,
  });
  const page = await context.newPage();

  // 1. OIDC Sign-In Gate (hero SDG Studio logo)
  await page.goto(BASE_URL, { waitUntil: 'networkidle' });
  const signInBtn = page.getByRole('link', { name: /Sign in with/i });
  if (await signInBtn.isVisible().catch(() => false)) {
    await snap(page, '16-sso-signin-gate.png', { delay: 500 });
  }

  // Authenticate as Alex Admin
  await loginViaKeycloak(page, ADMIN_USER);

  // 2. Schema Hub — enterprise-invariants
  await selectProject(page, 'enterprise-invariants');
  await page.locator('nav').getByText('Schema', { exact: true }).click();
  await page.getByText('organizations', { exact: true }).first().waitFor({ state: 'visible', timeout: 15_000 });
  await snap(page, '01-datasources.png', { delay: 400 });

  // 3. Connect Live DB modal (with Password or Secret Ref badges)
  await page.getByRole('button', { name: 'Live DB', exact: true }).first().click();
  await page.getByText(/Password or Secret Ref/i).waitFor({ state: 'visible', timeout: 10_000 });
  await snap(page, '44-live-db-secret-refs.png', { delay: 400 });
  await page.keyboard.press('Escape');
  await page.waitForTimeout(250);

  // 4. Zero-PII Profiler modal
  const profilerBtn = page.getByRole('button', { name: /Zero-PII Profile/i }).first();
  if (await profilerBtn.isVisible().catch(() => false)) {
    await profilerBtn.click();
    await page.getByRole('dialog').waitFor({ state: 'visible', timeout: 10_000 });
    await snap(page, '36-zero-pii-profiler.png', { delay: 400 });
    await page.keyboard.press('Escape');
    await page.waitForTimeout(250);
  }

  // 5. Auto-PII Discovery modal
  const autoPiiBtn = page.getByRole('button', { name: /Auto-PII Scan/i }).first();
  if (await autoPiiBtn.isVisible().catch(() => false)) {
    await autoPiiBtn.click();
    await page.getByRole('dialog').waitFor({ state: 'visible', timeout: 10_000 });
    await page.waitForTimeout(800);
    await snap(page, '37-auto-pii-modal.png', { delay: 400 });
    await page.keyboard.press('Escape');
    await page.waitForTimeout(250);
  }

  // 6. Multi-DB Data Sources & Cross-DB Logical Key Mappings (live-pg-mysql-multi-db)
  await selectProject(page, 'live-pg-mysql-multi-db');
  await page.locator('nav').getByText('Schema', { exact: true }).click();
  await page.waitForTimeout(600);
  await snap(page, '01b-datasources-mappings.png', { delay: 400 });

  // Back to enterprise-invariants for deep studio tour
  await selectProject(page, 'enterprise-invariants');

  // 7. ER Schema Map (Light)
  await page.locator('nav').getByText('Graph', { exact: true }).click();
  await page.locator('.react-flow__node').first().waitFor({ state: 'visible', timeout: 15_000 });
  await page.waitForTimeout(700);
  await snap(page, '02-er-schema-map.png', { delay: 400 });

  // 8. ER Relationship Inspector Drawer
  const edgeLabel = page.locator('.react-flow__edge-textwrapper').first();
  if (await edgeLabel.isVisible().catch(() => false)) {
    await edgeLabel.click({ force: true });
    await page.getByRole('dialog').waitFor({ state: 'visible', timeout: 8_000 });
    await snap(page, '49-er-relationship-drawer.png', { delay: 400 });
    await page.keyboard.press('Escape');
    await page.waitForTimeout(250);
  }

  // 9. Dark Mode ER Schema Map + Rules overlay
  await page.getByRole('button', { name: 'Toggle theme' }).click();
  await page.waitForTimeout(350);
  const rulesOverlayBtn = page.getByRole('button', { name: /Rules/i }).first();
  if (await rulesOverlayBtn.isVisible().catch(() => false)) {
    await rulesOverlayBtn.click();
    await page.waitForTimeout(300);
  }
  await snap(page, '15-dark-mode-er-map.png', { delay: 400 });

  // 10. Dark Mode Command Palette over Schema
  await page.locator('nav').getByText('Schema', { exact: true }).click();
  await page.waitForTimeout(350);
  await page.getByRole('button', { name: /Search or jump/i }).click();
  await page.getByRole('dialog').waitFor({ state: 'visible', timeout: 8_000 });
  await snap(page, '47-command-palette-dark.png', { delay: 350 });
  await page.keyboard.press('Escape');
  await page.waitForTimeout(250);

  // 11. Dark Mode Viewport-Docked Column Inspector (Dynamic Date + #fk bounds on entitlements.activated_on)
  await page.getByText('entitlements', { exact: true }).first().click();
  await page.getByText('activated_on', { exact: true }).first().waitFor({ state: 'visible', timeout: 10_000 });
  await page.getByText('activated_on', { exact: true }).first().click();
  await page.locator('aside.sdg-studio-inspector').waitFor({ state: 'visible', timeout: 10_000 });
  await snap(page, '34-dark-dynamic-date-drawer.png', { delay: 500 });

  // Switch back to Light Mode
  await page.getByRole('button', { name: 'Toggle theme' }).click();
  await page.waitForTimeout(350);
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

  // 14. Column Inspector — Statistical Curve Preview on numeric column (settlements.amount)
  await page.locator('nav').getByText('Schema', { exact: true }).click();
  await page.getByText('settlements', { exact: true }).first().click();
  await page.getByText('amount', { exact: true }).first().waitFor({ state: 'visible', timeout: 10_000 });
  await page.getByText('amount', { exact: true }).first().click();
  await page.locator('aside.sdg-studio-inspector').waitFor({ state: 'visible', timeout: 10_000 });
  await page.waitForTimeout(800);
  await snap(page, '38-statistical-curve-drawer.png', { delay: 450 });
  await page.locator('aside.sdg-studio-inspector').getByRole('button', { name: 'Done' }).click();
  await page.waitForTimeout(200);

  // 15. Table Studio — Built-In Presets / QA Scenarios tab
  const presetsTab = page.getByRole('tab', { name: /Built-In Presets|Presets/i }).first();
  await presetsTab.waitFor({ state: 'visible', timeout: 10_000 });
  await presetsTab.click();
  await snap(page, '07-qa-scenarios.png', { delay: 400 });

  // 17. Project-Wide Business Rules Hub
  await page.locator('nav').getByText('Rules', { exact: true }).click();
  await page.getByText(/Add a New Business Rule/i).waitFor({ state: 'visible', timeout: 10_000 });
  await snap(page, '22-business-rules-overview.png', { delay: 450 });

  // 18. Click-to-open (i) Rule Example Popover
  const infoBtn = page.getByRole('button', { name: /See example for/i }).first();
  if (await infoBtn.isVisible().catch(() => false)) {
    await infoBtn.click();
    await page.waitForTimeout(450);
    await snap(page, '30-business-rules-info-popover.png', { delay: 300 });
    const closeInfo = page.getByRole('button', { name: 'Close example' });
    if (await closeInfo.isVisible().catch(() => false)) await closeInfo.click();
    else await page.keyboard.press('Escape');
    await page.waitForTimeout(250);
  }

  // 19. Business Rule Creation Wizard Modal
  const cardBtn = page.getByText(/Child Row Count/i).first();
  if (await cardBtn.isVisible().catch(() => false)) {
    await cardBtn.click();
    await page.getByRole('dialog').first().waitFor({ state: 'visible', timeout: 8_000 });
    await snap(page, '24-business-rules-wizard.png', { delay: 400 });
    await page.keyboard.press('Escape');
    await page.waitForTimeout(250);
  }

  // 20. Slide-Over Rule Editor Drawer
  const editRuleBtn = page.getByRole('button', { name: /Edit Rule/i }).first();
  if (await editRuleBtn.isVisible().catch(() => false)) {
    await editRuleBtn.click();
    await page.getByRole('dialog').first().waitFor({ state: 'visible', timeout: 8_000 });
    await snap(page, '23-business-rules-drawer.png', { delay: 450 });
    await page.keyboard.press('Escape');
    await page.waitForTimeout(250);
  }

  // 21. Templates & Quality Gates
  await page.locator('nav').getByText('Templates', { exact: true }).click();
  await page.waitForTimeout(500);
  await snap(page, '08-templates-quality-gates.png', { delay: 400 });

  // 22. Integrate — YAML Editor, Data Vending API, Webhooks
  await page.locator('nav').getByText('Integrate', { exact: true }).click();
  await page.waitForTimeout(600);
  await snap(page, '09-yaml-cicd.png', { delay: 450 });

  const vendTab = page.getByRole('tab', { name: /Data Vending|Vending/i });
  if (await vendTab.isVisible().catch(() => false)) {
    await vendTab.click();
    await page.waitForTimeout(500);
    await snap(page, '39-integrate-vending-api.png', { delay: 400 });
  }

  const hooksTab = page.getByRole('tab', { name: /Webhooks/i });
  if (await hooksTab.isVisible().catch(() => false)) {
    await hooksTab.click();
    await page.waitForTimeout(450);
    await snap(page, '33-integrate-webhooks.png', { delay: 400 });
  }

  // 23. Runs — Connected Graph Preview, Direct DB JDBC Launcher, and Completed Quality Report
  await page.locator('nav').getByText('Runs', { exact: true }).click();
  await page.getByRole('button', { name: /Run Generator/i }).waitFor({ state: 'visible', timeout: 10_000 });

  // Launch a fresh SQL run so the latest run is Completed with full Quality Report & Fidelity
  await page.getByRole('button', { name: /Run Generator/i }).click();
  await page.getByText('ALL PASS').first().waitFor({ state: 'visible', timeout: 25_000 }).catch(() => {});
  await page.waitForTimeout(600);
  await snap(page, '48-runs-quality-report.png', { delay: 450 });

  // Capture PII Compliance Attestation HTML Certificate for the completed run
  const attLink = page.locator('a[href*="/attestation?format=html"]').first();
  let attHref = (await attLink.isVisible().catch(() => false))
    ? await attLink.getAttribute('href')
    : null;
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

  // Toggle Direct DB (JDBC) chip to show JDBC target card + Load Engine + offset RunHistoryList
  const jdbcChip = page.getByText('Direct DB (JDBC)', { exact: true }).first();
  if (await jdbcChip.isVisible().catch(() => false)) {
    await jdbcChip.click();
    await page.waitForTimeout(400);
  }
  await snap(page, '11-generate-runs.png', { delay: 400 });
  if (await jdbcChip.isVisible().catch(() => false)) {
    await jdbcChip.click();
  }

  // Unified Live Preview Drawer (Parent -> Child Flow topological insert order)
  const livePreviewBtn = page.getByRole('banner').getByRole('button', { name: /^Live Preview$/i });
  if (await livePreviewBtn.isVisible().catch(() => false)) {
    await livePreviewBtn.click();
    const drawer = page.getByRole('dialog').first();
    await drawer.waitFor({ state: 'visible', timeout: 10_000 });
    await drawer.getByRole('table').first().waitFor({ state: 'visible', timeout: 15_000 });
    const flowTab = drawer.getByText('Parent → Child Flow', { exact: true });
    if (await flowTab.isVisible().catch(() => false)) {
      await flowTab.click();
      await page.waitForTimeout(450);
    }
    await snap(page, '12-connected-graph-preview.png', { delay: 400 });
    await page.keyboard.press('Escape');
    await page.waitForTimeout(250);
  }

  // 24. Migrate (Copy & Mask) Steps 1, 2, FPE Tester, 3, 4 (Pre-Flight Strip!)
  await page.locator('nav').getByText('Migrate', { exact: true }).click();
  await page.getByText(/1\. Connections & Scope/i).waitFor({ state: 'visible', timeout: 10_000 });
  await snap(page, '13-copy-mask-step1.png', { delay: 450 });

  // Expand Smart Relational Subsetting toggle on Step 1 to show full subsetting panel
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

  await page.getByText(/2\. Per-Table PII Policy/i).click();
  await page.waitForTimeout(500);
  await snap(page, '14-copy-mask-step2.png', { delay: 400 });

  // Open FPE Tester modal and run live in-memory preview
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
    await page.keyboard.press('Escape');
    await page.waitForTimeout(200);
  }

  await page.getByText(/3\. Dry-Run Preview/i).click();
  await page.waitForTimeout(450);
  await snap(page, '45-migrate-step3-dry-run.png', { delay: 350 });

  await page.getByText(/4\. Run & Audit/i).click();
  await page.waitForTimeout(450);
  await snap(page, '46-migrate-step4-preflight.png', { delay: 400 });

  // 25. Settings — Access Control & JDBC Drivers
  await page.locator('nav').getByText('Settings', { exact: true }).click();
  await page.waitForTimeout(500);
  await snap(page, '20-project-settings-access.png', { delay: 400 });

  const driversTab = page.getByRole('tab', { name: /JDBC Drivers|Drivers/i });
  if (await driversTab.isVisible().catch(() => false)) {
    await driversTab.click();
    await page.waitForTimeout(450);
    await snap(page, '20b-settings-drivers.png', { delay: 400 });
  }

  // 26. Platform Admin Portal
  await page.getByRole('button', { name: /Alex Admin/i }).click();
  await page.getByRole('menuitem', { name: /Admin Portal/i }).click();
  await page.getByRole('tab', { name: /All Projects/i }).waitFor({ state: 'visible', timeout: 10_000 });
  await page.waitForTimeout(600);
  await snap(page, '17-admin-portal-projects.png', { delay: 450 });

  // 27. OpenAPI 3.1 Interactive Docs (/api/v1/docs)
  const docsPage = await context.newPage();
  await docsPage.goto(`${BASE_URL}/api/v1/docs`, { waitUntil: 'networkidle' });
  await snap(docsPage, '40-openapi-docs.png', { delay: 450 });
  await docsPage.close();

  // 28. VIEWER RBAC lockout screenshot (auditor@sdg.local in fresh isolated browser context)
  const viewerCtx = await browser.newContext({
    viewport: { width: 1440, height: 900 },
    deviceScaleFactor: 2,
  });
  const viewerPage = await viewerCtx.newPage();
  await loginViaKeycloak(viewerPage, 'auditor@sdg.local');
  await viewerPage.locator('nav').getByText('Migrate', { exact: true }).click();
  await viewerPage.waitForTimeout(500);
  await snap(viewerPage, '21-viewer-readonly-pii.png', { delay: 450 });
  await viewerCtx.close();

  await browser.close();
  console.log(`Captured ${capturedFiles.size} unique screenshots.`);
  if (capturedFiles.size !== 38) {
    throw new Error(`Expected 38 screenshots, but captured ${capturedFiles.size}: ${[...capturedFiles].sort().join(', ')}`);
  }
  console.log('ALL 38 TEXTBOOK SCREENSHOTS CAPTURED SUCCESSFULLY!');
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
