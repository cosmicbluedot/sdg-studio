import { expect, test } from '@playwright/test';
import {
  assertNoCriticalAxeViolations,
  attachErrorCollectors,
  authenticateIfNeeded,
  cloneProjectViaApi,
  commandPaletteShortcut,
  deleteProjectIfExists,
  navigateSection,
  openSchemaAccelerator,
  selectProject,
  uniqueTestName,
} from './helpers';

test.describe('v0.9.0 DuckDB-WASM Workbench, 0-Byte Browser Profiler & Cmd+K /rule', () => {
  test('compiles /rule via Cmd+K, reviews Visual + YAML diff, and applies to project draft', async ({ page }) => {
    const errors = attachErrorCollectors(page);
    await authenticateIfNeeded(page);

    const clonedName = uniqueTestName('e2e-v09-rule');

    try {
      await cloneProjectViaApi(page, 'ecommerce-postgres', clonedName);
      await page.reload({ waitUntil: 'domcontentloaded' });
      await selectProject(page, clonedName);

      await page.keyboard.press(commandPaletteShortcut());
      const cmdDialog = page.getByRole('dialog');
      await expect(cmdDialog).toBeVisible();

      const cmdInput = cmdDialog.getByPlaceholder(/Search tables, table\.column, views, or actions/i);
      await cmdInput.fill('/rule assert at least 10 rows in orders');
      await expect(cmdDialog.getByText(/Compile rule: "assert at least 10 rows in orders"/i)).toBeVisible();
      await cmdInput.press('Enter');

      const diffDrawer = page.getByRole('dialog');
      await expect(diffDrawer.getByText(/Compile Rule \(\/rule\) · Visual & YAML Diff/i)).toBeVisible({
        timeout: 15_000,
      });
      await expect(diffDrawer.getByText('Visual Rule Summary')).toBeVisible({ timeout: 15_000 });
      await expect(diffDrawer.getByText(/AssertionConfig/i)).toBeVisible();
      await expect(diffDrawer.getByText(/YAML Rule Patch/i)).toBeVisible();

      await assertNoCriticalAxeViolations(page, 'RuleCompileDiffModal');

      await diffDrawer.getByRole('button', { name: /Apply to Draft/i }).click();
      await expect(diffDrawer).toBeHidden({ timeout: 10_000 });
      await expect(page.getByText('Unsaved Changes', { exact: true })).toBeVisible();

      errors.assertZeroErrors();
    } finally {
      await deleteProjectIfExists(page, clonedName);
    }
  });

  test('runs 0-byte-upload DuckDB-WASM Browser Profiler and SQL Workbench with Promote Metric to Quality Gate', async ({
    page,
  }) => {
    const errors = attachErrorCollectors(page);
    await authenticateIfNeeded(page);

    const clonedName = uniqueTestName('e2e-v09-wasm');
    let serverCsvUploadCalled = false;
    await page.route('**/api/v1/projects/*/profile/csv', async (route) => {
      serverCsvUploadCalled = true;
      await route.abort();
    });

    try {
      await cloneProjectViaApi(page, 'ecommerce-postgres', clonedName);
      await page.reload({ waitUntil: 'domcontentloaded' });
      await selectProject(page, clonedName);

      // 1. Zero-Upload Browser CKS20 Profiler
      await navigateSection(page, 'Schema');
      await openSchemaAccelerator(page, /Zero-PII Profile/i);
      const profilerDialog = page.getByRole('dialog');
      await expect(profilerDialog).toBeVisible();
      await expect(profilerDialog.getByText('100% In-Browser · 0 Bytes Uploaded').first()).toBeVisible();

      await assertNoCriticalAxeViolations(page, 'ZeroPiiProfilerModal');

      const csvBytes = Buffer.from(
        [
          'first_name,last_name,email,status',
          'Alice,Smith,alice@example.com,ACTIVE',
          'Bob,Jones,bob@example.com,ACTIVE',
          'Carol,Lee,carol@example.com,PENDING',
          'Dave,Kim,dave@example.com,ACTIVE',
          'Erin,Patel,erin@example.com,ACTIVE',
          'Frank,Chen,frank@example.com,SUSPENDED',
        ].join('\n'),
        'utf8'
      );
      await profilerDialog.locator('input[type="file"][accept*=".csv"]').setInputFiles({
        name: 'customers.csv',
        mimeType: 'text/csv',
        buffer: csvBytes,
      });

      await profilerDialog.getByRole('button', { name: /Profile Locally \(0 Bytes Uploaded\)/i }).click();
      await expect(profilerDialog.getByText('CLIENT_SELF_ATTESTED_ZCDP')).toBeVisible({ timeout: 30_000 });
      expect(serverCsvUploadCalled).toBe(false);

      await profilerDialog.getByRole('button', { name: /Apply to Project Draft/i }).click();
      await expect(profilerDialog).toBeHidden({ timeout: 10_000 });

      // 2. Generate Parquet artifact & query via Air-Gapped SQL Workbench
      await navigateSection(page, 'Runs');
      const parquetChip = page.locator('label').filter({ hasText: /^Parquet$/ });
      await parquetChip.click();
      const runBtn = page.getByRole('button', { name: /^(Save & Run|Run Generator)$/i });
      await expect(runBtn).toBeEnabled({ timeout: 10_000 });
      await runBtn.click();
      await expect(page.getByText('COMPLETED').first()).toBeVisible({ timeout: 40_000 });

      await page.getByRole('tab', { name: /Downloads/i }).click();
      const parquetRow = page.locator('tr').filter({ has: page.locator('td', { hasText: /\.parquet$/i }) }).first();
      const workbenchBtn = parquetRow.getByRole('button', { name: /Query in SQL Workbench/i });
      await expect(workbenchBtn).toBeVisible({ timeout: 15_000 });
      await workbenchBtn.click();

      const wbDrawer = page.getByRole('dialog');
      await expect(wbDrawer.getByText('SQL Workbench')).toBeVisible();
      await expect(wbDrawer.getByText('DuckDB-WASM · Range LRU')).toBeVisible();

      await assertNoCriticalAxeViolations(page, 'SqlWorkbenchDrawer');

      await wbDrawer.getByRole('button', { name: /Run Query/i }).click();
      await expect(wbDrawer.getByText(/Returned \d+ row\(s\)/i)).toBeVisible({ timeout: 30_000 });

      await wbDrawer.getByRole('button', { name: /Promote Metric to Quality Gate/i }).click();
      await wbDrawer.getByRole('button', { name: /Add Gate to Project Draft/i }).click();
      await expect(page.getByText(/Promoted Metric to Quality Gate/i)).toBeVisible({ timeout: 10_000 });

      await wbDrawer.getByRole('button', { name: /^Close$/i }).click();
      await expect(wbDrawer).toBeHidden({ timeout: 10_000 });

      errors.assertZeroErrors();
    } finally {
      await deleteProjectIfExists(page, clonedName);
    }
  });
});
