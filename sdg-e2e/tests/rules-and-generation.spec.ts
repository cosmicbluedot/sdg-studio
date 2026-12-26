import { expect, test } from '@playwright/test';
import {
  apiFetch,
  attachErrorCollectors,
  authenticateIfNeeded,
  cloneProjectViaApi,
  collectBlockingWcag22Violations,
  deleteProjectIfExists,
  navigateSection,
  selectProject,
  uniqueTestName,
} from './helpers';

test.describe('Business Rules, YAML/Diff, Multi-Format Generation & Scope Picker', () => {
  test('explores Pattern Catalog, creates a rule via Rule Wizard modal, and opens Edit Rule drawer', async ({
    page,
  }) => {
    const errors = attachErrorCollectors(page);
    await authenticateIfNeeded(page);

    const clonedName = uniqueTestName('e2e-rules');

    try {
      await cloneProjectViaApi(page, 'banking-db2-zos', clonedName);
      await page.reload({ waitUntil: 'domcontentloaded' });
      await selectProject(page, clonedName);

      await navigateSection(page, 'Rules');
      await expect(page.getByRole('button', { name: /New Business Rule/i })).toBeVisible();

      // Open 2-pane Rule Composer Drawer and select No Duplicates / Unique
      await page.getByRole('button', { name: /New Business Rule/i }).click();
      const wizard = page.getByRole('dialog');
      await expect(wizard).toBeVisible();
      await wizard.getByText(/Prevent duplicate combinations/i).click();
      await wizard.getByLabel(/Rule Name/i).fill('E2E Unique Member Code');

      // Select a column in the MultiSelect (click PillsInput wrapper; dismiss dropdown via dialog heading)
      const colMultiInput = wizard.locator('.mantine-MultiSelect-input').first();
      await expect(colMultiInput).toBeVisible();
      await colMultiInput.click();
      await page.getByRole('option').first().click();
      await wizard.getByText('New Business Rule', { exact: true }).click();

      await wizard.getByRole('button', { name: /Create Business Rule/i }).click();
      await expect(wizard).toBeHidden({ timeout: 10_000 });

      // Rule appears in overview and marks draft dirty
      await expect(page.getByText('Unsaved Changes', { exact: true })).toBeVisible();

      // Open Edit Rule slide-over drawer
      const editBtn = page.getByRole('button', { name: /Edit Rule/i }).first();
      await expect(editBtn).toBeVisible();
      await editBtn.click();
      await expect(page.getByRole('dialog')).toBeVisible();
      await page.keyboard.press('Escape');
      await expect(page.getByRole('dialog')).toBeHidden();

      // Discard draft cleanly
      await page.getByRole('button', { name: /^Discard Changes$/i }).click();
      await expect(page.getByText('Unsaved Changes', { exact: true })).toBeHidden();

      errors.assertZeroErrors();
    } finally {
      await deleteProjectIfExists(page, clonedName);
    }
  });

  test('inspects YAML, validates project config, checks CI/CD snippets, and saves via Config Diff modal', async ({
    page,
  }) => {
    const errors = attachErrorCollectors(page);
    await authenticateIfNeeded(page);

    const clonedName = uniqueTestName('e2e-yaml');

    try {
      await cloneProjectViaApi(page, 'ecommerce-postgres', clonedName);
      await page.reload({ waitUntil: 'domcontentloaded' });
      await selectProject(page, clonedName);

      // 1. Inspect YAML and CI/CD tabs
      await navigateSection(page, 'Integrate');
      await expect(page.getByText(/Project Specification \(sdg-project\.yaml\)/i)).toBeVisible();
      await expect(page.locator('.cm-content')).toContainText('tables:', { timeout: 15_000 });

      await page.getByRole('tab', { name: /CI\/CD & Spring Boot/i }).click();
      await expect(page.getByText(/sdg-cli validate/i)).toBeVisible();
      await page.getByRole('tab', { name: /GitHub Actions/i }).click();
      await expect(page.getByText(/actions\/checkout/i)).toBeVisible();
      await page.getByRole('tab', { name: /Spring Boot 4/i }).click();
      await expect(page.locator('pre.sdg-code-editor', { hasText: /@SdgSeed/i })).toBeVisible();

      // 2. Validate project config via API (0 blocking ERRORs)
      const valRes = await apiFetch<Array<{ severity: string; message: string }>>(
        page,
        'POST',
        `/api/v1/projects/${encodeURIComponent(clonedName)}/validate`,
        null
      );
      expect(valRes.status).toBe(200);
      expect(Array.isArray(valRes.json)).toBe(true);
      const blockingErrors = (valRes.json ?? []).filter((i) => i.severity === 'ERROR');
      expect(blockingErrors).toEqual([]);

      // 3. Make a config change in Settings, inspect Config Diff modal, and Save from Diff modal
      await navigateSection(page, 'Settings');
      const seedInput = page.getByLabel('Default Seed');
      await seedInput.fill('98765');
      await expect(page.getByText('Unsaved Changes', { exact: true })).toBeVisible();

      await page.getByRole('button', { name: /^Review diff$/i }).click();
      const diffModal = page.getByRole('dialog');
      await expect(diffModal).toBeVisible();
      await expect(diffModal.getByText(/98765/)).toBeVisible();
      await diffModal.getByRole('button', { name: /^Save Changes$/i }).click();
      await expect(diffModal).toBeHidden({ timeout: 15_000 });
      await expect(page.getByText('Unsaved Changes', { exact: true })).toBeHidden({ timeout: 15_000 });

      errors.assertZeroErrors();
    } finally {
      await deleteProjectIfExists(page, clonedName);
    }
  });

  test('runs multi-format generation (SQL + CSV + JSON), inspects Quality Report, and downloads valid SQL artifact', async ({
    page,
  }) => {
    const errors = attachErrorCollectors(page);
    await authenticateIfNeeded(page);

    await selectProject(page, 'ecommerce-postgres');
    await navigateSection(page, 'Runs');

    // Select CSV and JSON in addition to default SQL Script
    await page.locator('label', { hasText: /^CSV$/ }).click();
    await page.locator('label', { hasText: /^JSON$/ }).click();

    const runBtn = page.getByRole('button', { name: /^Run Generator$/i });
    await expect(runBtn).toBeEnabled();
    await runBtn.click();

    // Wait for run completion and inspect Quality Report
    await expect(page.getByText('COMPLETED').first()).toBeVisible({ timeout: 35_000 });
    await expect(page.getByText('Total Rows')).toBeVisible();
    await expect(page.getByText('100% Pass')).toBeVisible();

    // Switch to Downloads tab and verify SQL, CSV, and JSON files exist
    const downloadsTab = page.getByRole('tab', { name: /^Downloads/i });
    await downloadsTab.click();
    await expect(page.locator('table').getByText(/\.sql$/i).first()).toBeVisible({ timeout: 10_000 });
    await expect(page.locator('table').getByText(/\.csv$/i).first()).toBeVisible();
    await expect(page.locator('table').getByText(/\.json$/i).first()).toBeVisible();

    // Inspect SQL artifact inline in modal
    const sqlRow = page
      .locator('table tbody tr')
      .filter({ has: page.locator('td', { hasText: /\.sql$/i }) })
      .first();
    await sqlRow.getByRole('button', { name: /^Inspect$/i }).click();
    const previewModal = page.getByRole('dialog');
    await expect(previewModal).toBeVisible();
    await expect(previewModal.locator('pre')).toContainText(/INSERT INTO/i, { timeout: 10_000 });
    await page.keyboard.press('Escape');
    await expect(previewModal).toBeHidden();

    // Download the SQL file via its real download href and verify non-empty valid SQL
    const sqlHref = await sqlRow.getByRole('link', { name: /^Download$/i }).getAttribute('href');
    expect(sqlHref).toBeTruthy();
    const sqlDownload = await apiFetch(page, 'GET', sqlHref!);
    expect(sqlDownload.status).toBe(200);
    expect(sqlDownload.text.length).toBeGreaterThan(50);
    expect(sqlDownload.text).toMatch(/INSERT\s+INTO/i);

    // Also verify ZIP bundle download endpoint works
    const zipHref = await page.getByRole('link', { name: /Download All \(\.zip\)/i }).getAttribute('href');
    expect(zipHref).toBeTruthy();
    const zipStatus = await page.evaluate(async (href) => {
      const res = await fetch(href);
      const buf = await res.arrayBuffer();
      return { status: res.status, byteLength: buf.byteLength };
    }, zipHref!);
    expect(zipStatus.status).toBe(200);
    expect(zipStatus.byteLength).toBeGreaterThan(100);

    errors.assertZeroErrors();
  });

  test('configures Custom Table Slice in Runs, previews connected graph, and inspects Table Scope Picker', async ({
    page,
  }) => {
    const errors = attachErrorCollectors(page);
    await authenticateIfNeeded(page);

    await selectProject(page, 'enterprise-invariants');
    await navigateSection(page, 'Runs');

    // Switch to Custom Slice mode and pick a child table to see FK parent auto-inclusion badges
    await page.getByText('Custom Slice', { exact: true }).click();
    const slicePicker = page.getByPlaceholder(/Pick target tables for this run/i);
    await expect(slicePicker).toBeVisible();
    await slicePicker.click();
    await page.getByRole('option', { name: /subscriptions|invoices|allocations|line_items/i }).first().click();
    await page.keyboard.press('Escape');

    await expect(page.getByText(/total table.* will run/i)).toBeVisible();
    await expect(page.getByText(/auto-included parent/i)).toBeVisible();

    // Preview Horizontal Sharding Plan treemap + Helm values inside RunLauncherCard
    await page.getByRole('button', { name: /Horizontal Sharding Plan/i }).click();
    await page.getByRole('button', { name: /Preview Shard Plan/i }).click();
    const shardDrawer = page.getByRole('dialog');
    await expect(shardDrawer).toBeVisible({ timeout: 15_000 });
    await expect(shardDrawer.getByText('Horizontal Shard Plan Preview')).toBeVisible();
    await expect(shardDrawer.locator('svg[role="img"]')).toBeVisible();
    await expect(shardDrawer.getByText(/shardedJob:/i)).toBeVisible();
    expect(await collectBlockingWcag22Violations(page, 'Shard Plan Preview Drawer')).toEqual([]);
    await page.keyboard.press('Escape');
    await expect(shardDrawer).toBeHidden();

    // Single top-bar Live Preview button (no duplicate button in Runs card) automatically picks up Run Custom Slice
    await expect(page.getByRole('main').getByRole('button', { name: /Live Preview|Preview Graph/i })).toHaveCount(0);
    await page.getByRole('banner').getByRole('button', { name: /^Live Preview$/i }).click();
    const previewDrawer = page.getByRole('dialog');
    await expect(previewDrawer).toBeVisible();
    await expect(previewDrawer.getByText(/Custom Slice/i).first()).toBeVisible();
    await expect(previewDrawer.getByRole('table').first()).toBeVisible({ timeout: 20_000 });
    // Toggle to Parent -> Child Flow layout inside the same unified drawer
    await previewDrawer.getByText('Parent → Child Flow', { exact: true }).click();
    await expect(previewDrawer.getByText(/Topological Parent → Child insert order/i)).toBeVisible({ timeout: 20_000 });
    await page.keyboard.press('Escape');
    await expect(previewDrawer).toBeHidden();

    // Also verify Table Scope Picker bulk-paste flow inside Live DB modal on Schema Hub
    await navigateSection(page, 'Schema');
    await page.getByRole('button', { name: /^Live DB$/i }).first().click();
    const liveDbDialog = page.getByRole('dialog');
    await expect(liveDbDialog.getByText('Table Scope Picker')).toBeVisible();
    await liveDbDialog.locator('label', { hasText: 'Bulk Paste Table List' }).click();
    await liveDbDialog.locator('textarea').fill('organizations, subscriptions');
    await expect(liveDbDialog.getByText(/Matched 2 tables/i)).toBeVisible();
    await page.keyboard.press('Escape');

    errors.assertZeroErrors();
  });
});
