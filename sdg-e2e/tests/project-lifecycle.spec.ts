import { expect, test } from '@playwright/test';
import {
  apiFetch,
  attachErrorCollectors,
  authenticateIfNeeded,
  deleteProjectIfExists,
  navigateSection,
  openNewProjectModal,
  selectProject,
  uniqueTestName,
} from './helpers';

const SAMPLE_POSTGRES_DDL = `
CREATE TABLE customers (
  customer_id INTEGER PRIMARY KEY,
  email VARCHAR(120) NOT NULL,
  tier VARCHAR(20) NOT NULL
);

CREATE TABLE orders (
  order_id INTEGER PRIMARY KEY,
  customer_id INTEGER NOT NULL REFERENCES customers(customer_id),
  amount NUMERIC(10, 2) NOT NULL,
  status VARCHAR(20) NOT NULL
);
`;

test.describe('Project Lifecycle, Schema Hub & Revision History', () => {
  test('creates a project from scratch with pasted DDL, edits column rule with dirty/revert/save cycle, and cleans up', async ({
    page,
  }) => {
    const errors = attachErrorCollectors(page);
    await authenticateIfNeeded(page);

    const projectName = uniqueTestName('e2e-life');

    try {
      // 1. Create a new project via Project options menu
      await openNewProjectModal(page);
      const createDialog = page.getByRole('dialog');
      await expect(createDialog).toBeVisible();
      await createDialog.getByLabel('Project Name').fill(projectName);
      await createDialog.getByLabel(/Primary SQL Dialect/i).click();
      await page.getByRole('option', { name: 'PostgreSQL' }).click();
      await createDialog.getByRole('button', { name: /^Create Project$/i }).click();

      await expect(page.getByRole('textbox', { name: 'Active project' })).toHaveValue(
        new RegExp(projectName, 'i'),
        { timeout: 15_000 }
      );

      // 2. Paste DDL into the new project
      await page.getByRole('button', { name: /^Upload DDL$/i }).first().click();
      const ddlDialog = page.getByRole('dialog');
      await expect(ddlDialog).toBeVisible();
      await ddlDialog.locator('textarea').fill(SAMPLE_POSTGRES_DDL);
      await ddlDialog.getByRole('button', { name: /Parse & Save DDL/i }).click();
      await expect(ddlDialog).toBeHidden({ timeout: 15_000 });

      // 3. Verify parsed tables appear in Schema Hub
      await expect(page.getByText('customers', { exact: true }).first()).toBeVisible({ timeout: 15_000 });
      await expect(page.getByText('orders', { exact: true }).first()).toBeVisible();

      // 4. Open Table Studio for customers, edit a column rule, verify Unsaved Changes bar & Discard (revert)
      await page.getByText('customers', { exact: true }).first().click();
      await expect(page.getByText('tier', { exact: true }).first()).toBeVisible({ timeout: 15_000 });
      await page.getByText('tier', { exact: true }).first().click();

      const inspector = page.locator('aside.sdg-studio-inspector');
      await expect(inspector).toBeVisible();
      await expect(inspector.getByText('Before → After')).toBeVisible({ timeout: 15_000 });
      await inspector.getByLabel('Value Generator').click();
      await page.getByRole('option', { name: /Fixed Value/i }).click();

      // Dirty bar must appear
      await expect(page.getByText('Unsaved Changes', { exact: true })).toBeVisible();
      await page.getByRole('button', { name: /^Discard Changes$/i }).click();
      await expect(page.getByText('Unsaved Changes', { exact: true })).toBeHidden();

      // 5. Edit again and Save Changes
      await inspector.getByLabel('Value Generator').click();
      await page.getByRole('option', { name: /Mask \/ Pattern/i }).click();
      await expect(page.getByText('Unsaved Changes', { exact: true })).toBeVisible();
      await page.getByRole('button', { name: /Save Changes/i }).last().click();
      await expect(page.getByText('Unsaved Changes', { exact: true })).toBeHidden({ timeout: 15_000 });

      // Verify saved rule persisted via API
      const cfgRes = await apiFetch<{ tables?: Record<string, { columns?: Record<string, { type?: string }> }> }>(
        page,
        'GET',
        `/api/v1/projects/${encodeURIComponent(projectName)}/config`
      );
      expect(cfgRes.status).toBe(200);
      const savedCustomerCfg = Object.entries(cfgRes.json?.tables ?? {}).find(([k]) =>
        k.toLowerCase().includes('customers')
      )?.[1];
      expect(savedCustomerCfg?.columns?.tier?.type).toBe('PATTERN');

      // 6. Verify calm Table Studio + Capability menu reveals a hidden capability tab
      const capabilityBtn = page.getByRole('button', { name: /^Capability$/i });
      await expect(capabilityBtn).toBeVisible();
      await capabilityBtn.click();
      await page.getByRole('menuitem', { name: /^Rollups$/i }).click();
      await expect(page.getByRole('tab', { name: /^Rollups/i })).toHaveAttribute('aria-selected', 'true');
      await page.getByRole('tab', { name: /^Columns/i }).click();

      errors.assertZeroErrors();
    } finally {
      await deleteProjectIfExists(page, projectName);
    }
  });

  test('duplicates, renames, and deletes a project via Settings UI', async ({ page }) => {
    // Renaming/deleting the currently open project on Settings can briefly trigger background 404 refetches for the old slug
    const errors = attachErrorCollectors(page, { ignoreConsolePatterns: [/status of 404/] });
    await authenticateIfNeeded(page);

    const baseName = uniqueTestName('e2e-dup');
    const copyName = `${baseName}-copy`;
    const renamedName = `${baseName}-ren`;

    try {
      // Seed lightweight disposable project via API
      const createRes = await apiFetch(page, 'POST', '/api/v1/projects', {
        name: baseName,
        dialect: 'POSTGRESQL',
        seed: 77,
        defaultRows: 10,
      });
      expect(createRes.status).toBeLessThan(300);

      const ddlRes = await apiFetch(
        page,
        'POST',
        `/api/v1/projects/${encodeURIComponent(baseName)}/ddls/text?filename=schema.sql`,
        SAMPLE_POSTGRES_DDL
      );
      expect(ddlRes.status).toBeLessThan(300);

      await page.reload({ waitUntil: 'domcontentloaded' });
      await selectProject(page, baseName);

      // 1. Navigate to Settings and Duplicate project
      await navigateSection(page, 'Settings');
      await expect(page.getByRole('heading', { name: new RegExp(`Settings & Access.*${baseName}`, 'i') })).toBeVisible();
      await page.getByRole('button', { name: /^Duplicate$/i }).click();
      const dupDialog = page.getByRole('dialog');
      await expect(dupDialog).toBeVisible();
      await dupDialog.getByLabel('New Copy Name').fill(copyName);
      await dupDialog.getByRole('button', { name: /^Duplicate Project$/i }).click();
      await expect(dupDialog).toBeHidden({ timeout: 15_000 });

      await expect(page.getByRole('textbox', { name: 'Active project' })).toHaveValue(
        new RegExp(copyName, 'i'),
        { timeout: 15_000 }
      );
      await expect(page.getByText('customers', { exact: true }).first()).toBeVisible({ timeout: 15_000 });

      // 2. Rename the duplicated project
      await navigateSection(page, 'Settings');
      await page.getByRole('button', { name: /^Rename$/i }).click();
      const renDialog = page.getByRole('dialog');
      await expect(renDialog).toBeVisible();
      await renDialog.getByLabel('New Project Name').fill(renamedName);
      await renDialog.getByRole('button', { name: /^Rename Project$/i }).click();
      await expect(renDialog).toBeHidden({ timeout: 15_000 });

      await expect(page.getByRole('textbox', { name: 'Active project' })).toHaveValue(
        new RegExp(renamedName, 'i'),
        { timeout: 15_000 }
      );

      // 3. Delete the renamed project via Settings Danger Zone
      await page.getByRole('button', { name: /^Delete Project$/i }).click();
      const delDialog = page.getByRole('dialog');
      await expect(delDialog).toBeVisible();
      await delDialog.getByRole('button', { name: /^Delete Project$/i }).click();
      await expect(delDialog).toBeHidden({ timeout: 15_000 });

      // Verify renamed project no longer exists in project listing
      await expect
        .poll(
          async () => {
            const listRes = await apiFetch<{ data?: Array<{ name: string }> }>(page, 'GET', '/api/v1/projects?limit=200');
            return (listRes.json?.data ?? []).some((p) => p.name === renamedName);
          },
          { timeout: 10_000 }
        )
        .toBe(false);

      errors.assertZeroErrors();
    } finally {
      await deleteProjectIfExists(page, renamedName);
      await deleteProjectIfExists(page, copyName);
      await deleteProjectIfExists(page, baseName);
    }
  });

  test('toggles Schema Hub Cards vs List, filters tables, and inspects Revision History', async ({ page }) => {
    const errors = attachErrorCollectors(page);
    await authenticateIfNeeded(page);

    await selectProject(page, 'enterprise-invariants');
    await navigateSection(page, 'Schema');

    // 1. Toggle Cards <-> List view and confirm table structure switches cleanly
    await page.getByText('List', { exact: true }).click();
    await expect(page.locator('table thead').getByText('Active Business Rules')).toBeVisible();
    await page.getByText('Cards', { exact: true }).click();
    await expect(page.getByRole('button', { name: /^Columns$/i }).first()).toBeVisible();

    // 2. Search filter narrows visible tables and clearing restores full list
    const searchInput = page.getByPlaceholder(/Search tables/i);
    await expect(searchInput).toBeVisible();
    await searchInput.fill('organizations');
    await expect(page.getByText('organizations', { exact: true })).toBeVisible();
    await expect(page.getByText('bank_accounts', { exact: true })).toBeHidden();
    await searchInput.fill('');
    await expect(page.getByText('bank_accounts', { exact: true })).toBeVisible();
    await expect(page.getByRole('tab', { name: /Tables/i })).toBeVisible();

    // 3. Compact Filter dropdown (Root tables / Child tables / With rules / All tables)
    await page.getByRole('button', { name: /^Filter$/i }).click();
    await page.getByRole('menuitem', { name: /Root tables/i }).click();
    await page.getByRole('button', { name: /Root tables/i }).click();
    await page.getByRole('menuitem', { name: /Child tables/i }).click();
    await page.getByRole('button', { name: /Child tables/i }).click();
    await page.getByRole('menuitem', { name: /With rules/i }).click();
    await page.getByRole('button', { name: /With rules/i }).click();
    await page.getByRole('menuitem', { name: /All tables/i }).click();

    // 4. Revision History inspection via Project options menu (or Integrate -> Version History tab)
    const projectOptionsBtn = page.getByRole('button', { name: 'Project options' });
    if (await projectOptionsBtn.isVisible()) {
      await projectOptionsBtn.click();
      const revItem = page.getByRole('menuitem', { name: /Revision History/i });
      if (await revItem.isVisible()) {
        await revItem.click();
      } else {
        await page.keyboard.press('Escape');
        await navigateSection(page, 'Integrate');
        await page.getByRole('tab', { name: /Version History/i }).click();
      }
    } else {
      await navigateSection(page, 'Integrate');
      await page.getByRole('tab', { name: /Version History/i }).click();
    }
    await expect(page.getByRole('tab', { name: /Version History/i })).toHaveAttribute('aria-selected', 'true');
    await expect(page.getByText(/Every saved change to/i)).toBeVisible();

    const revs = await apiFetch<unknown[]>(page, 'GET', '/api/v1/projects/enterprise-invariants/revisions?limit=10');
    expect(revs.status).toBe(200);

    errors.assertZeroErrors();
  });
});
