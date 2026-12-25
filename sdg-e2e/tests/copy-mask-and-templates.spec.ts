import { expect, test } from '@playwright/test';
import {
  assertNoCriticalAxeViolations,
  attachErrorCollectors,
  authenticateIfNeeded,
  cloneProjectViaApi,
  deleteProjectIfExists,
  navigateSection,
  selectProject,
  uniqueTestName,
} from './helpers';

test.describe('Copy & Mask Migration Wizard, Smart Subsetting & Templates', () => {
  test('walks Copy & Mask wizard Steps 1-3, verifies secret-ref persistence and zero plaintext password storage', async ({
    page,
  }) => {
    const errors = attachErrorCollectors(page);
    await authenticateIfNeeded(page);

    const project = 'ecommerce-postgres';
    const storageKey = `sdg.copyMaskCreds.${project}`;

    try {
      await selectProject(page, project);
      await navigateSection(page, 'Migrate');
      await expect(page.getByText(/Copy & Mask Migration/i)).toBeVisible();
      await expect(page.getByText(/Zero Saved Passwords/i)).toBeVisible();

      // Step 1: Enter connection URL + literal password and assert plaintext NEVER enters sessionStorage/localStorage
      const literalSecret = 'PlaintextNeverPersist_9941!';
      await page.getByLabel('Source JDBC URL').fill('jdbc:postgresql://qa-src:5432/shop');
      await page.getByLabel('Read-Only Username').fill('readonly_user');
      const passInput = page.getByLabel('Password or Secret Ref', { exact: true });
      await passInput.fill(literalSecret);

      const storedAfterLiteral = await page.evaluate((key) => {
        const s = window.sessionStorage.getItem(key) ?? '';
        const allLocal = Object.values(window.localStorage).join('\n');
        return { sessionRaw: s, localRaw: allLocal };
      }, storageKey);
      expect(storedAfterLiteral.sessionRaw).not.toContain(literalSecret);
      expect(storedAfterLiteral.localRaw).not.toContain(literalSecret);

      // Replace with server-side secret-ref -> safely persisted as sourcePassRef
      await passInput.fill('env:SDG_SOURCE_DB_PASS');
      const storedAfterRef = await page.evaluate((key) => window.sessionStorage.getItem(key) ?? '', storageKey);
      expect(storedAfterRef).toContain('env:SDG_SOURCE_DB_PASS');
      expect(storedAfterRef).not.toContain(literalSecret);

      // Toggle FK handling strategy options
      await page.getByText('Suspend Target FKs', { exact: true }).click();
      await expect(page.getByText(/Temporarily disables Target DB FK constraints/i)).toBeVisible();
      await page.getByText('FK-Coherent Subset', { exact: true }).click();

      // Advance to Step 2 (Per-Table PII Policy & PII Coverage Matrix)
      await page.getByRole('button', { name: /Next: Configure PII Policy/i }).click();
      await expect(page.getByText('Per-Table PII Masking Policy')).toBeVisible({ timeout: 10_000 });
      await expect(page.getByRole('region', { name: 'PII Coverage Matrix' })).toBeVisible({ timeout: 15_000 });
      await expect(page.getByRole('button', { name: /Auto-Detect PII Columns/i })).toBeVisible();
      await assertNoCriticalAxeViolations(page, 'Copy & Mask Step 2 PII Matrix');

      // Open and dismiss FPE Tester modal
      await page.getByRole('button', { name: /^Test FPE$/i }).click();
      await expect(page.getByRole('dialog')).toBeVisible();
      await page.keyboard.press('Escape');
      await expect(page.getByRole('dialog')).toBeHidden();

      // Advance to Step 3 (Dry-Run Preview)
      await page.getByRole('button', { name: /Next: Dry-Run Preview/i }).click();
      await expect(page.getByText(/Dry-Run Masked Preview/i)).toBeVisible({ timeout: 10_000 });
      await expect(page.getByRole('button', { name: /Run Dry-Run Preview/i })).toBeEnabled();

      // Discard any dirty policy changes so sample project stays untouched
      const discardBtn = page.getByRole('button', { name: /^Discard Changes$/i });
      if (await discardBtn.isVisible().catch(() => false)) {
        await discardBtn.click();
      }

      errors.assertZeroErrors();
    } finally {
      await page.evaluate((key) => window.sessionStorage.removeItem(key), storageKey).catch(() => {});
    }
  });

  test('configures Smart Relational Subsetting panel controls and previews offline graph plan', async ({ page }) => {
    const errors = attachErrorCollectors(page);
    await authenticateIfNeeded(page);

    await selectProject(page, 'enterprise-invariants');
    await navigateSection(page, 'Migrate');
    await expect(page.getByText(/Smart Relational Subsetting/i)).toBeVisible();

    // Enable Smart Relational Subsetting switch
    const subsetSwitch = page.getByRole('switch', { name: /Enable Smart Relational Subsetting/i });
    await subsetSwitch.check({ force: true });

    await expect(page.getByRole('textbox', { name: 'Anchor Table' })).toBeVisible();
    await expect(page.getByText('% of Anchor', { exact: true })).toBeVisible();

    // Verify Sampling Mode transitions
    await page.getByText('Row Count', { exact: true }).click();
    await expect(page.getByLabel('Target Anchor Rows')).toBeVisible();
    await page.getByText('WHERE Only', { exact: true }).click();
    await expect(page.getByLabel('Max Anchor Rows Cap')).toBeVisible();
    await page.getByText('% of Anchor', { exact: true }).click();

    // Preview offline graph plan via server API and inspect insert order table
    await page.getByRole('button', { name: /Preview Graph Plan \(Offline\)/i }).click();
    await expect(page.getByText(/table\(s\) in insert order/i)).toBeVisible({ timeout: 15_000 });
    await expect(page.locator('table').getByText('ANCHOR', { exact: true }).first()).toBeVisible();

    // Discard draft changes cleanly
    const discardBtn = page.getByRole('button', { name: /^Discard Changes$/i });
    if (await discardBtn.isVisible().catch(() => false)) {
      await discardBtn.click();
    }

    errors.assertZeroErrors();
  });

  test('creates reusable column template, wildcard pattern rule, and quality-gate assertion in Templates view', async ({
    page,
  }) => {
    const errors = attachErrorCollectors(page);
    await authenticateIfNeeded(page);

    const clonedName = uniqueTestName('e2e-tpl');

    try {
      await cloneProjectViaApi(page, 'ecommerce-postgres', clonedName);
      await page.reload({ waitUntil: 'domcontentloaded' });
      await selectProject(page, clonedName);

      await navigateSection(page, 'Templates');
      await expect(page.getByRole('heading', { name: /Reusable Column Templates/i })).toBeVisible();

      // Open template creation form if empty state is shown
      const addColTplBtn = page.getByRole('button', { name: /^Add Column Template$/i });
      if (await addColTplBtn.isVisible().catch(() => false)) {
        await addColTplBtn.click();
      }

      await page.getByLabel('Template Name').fill('e2e_acct_code');
      await page.getByLabel('Mask', { exact: true }).fill('ACCT-######');
      await page.getByRole('button', { name: /^Add Template$/i }).click();
      await expect(page.locator('table').getByText('e2e_acct_code', { exact: true })).toBeVisible();

      // Add wildcard auto-apply rule referencing the new template
      await page.getByLabel(/Column Name Pattern/i).fill('*_ACCT_CODE');
      await page.getByRole('textbox', { name: 'Apply Template' }).click();
      await page.getByRole('option', { name: 'e2e_acct_code' }).click();
      await page.getByRole('button', { name: /^Add Pattern Rule$/i }).click();
      await expect(page.getByText(/\*_ACCT_CODE → e2e_acct_code/)).toBeVisible();

      // Add a Quality-Gate Assertion
      const addAssertEmptyBtn = page.getByRole('button', { name: /^Add Quality Assertion$/i });
      if (await addAssertEmptyBtn.isVisible().catch(() => false)) {
        await addAssertEmptyBtn.click();
      }
      await page.getByLabel('Assertion Name').fill('E2E Min Rows Gate');
      await page.getByRole('textbox', { name: 'Table', exact: true }).click();
      await page.getByRole('option').first().click();
      await page.getByLabel('Min Rows').fill('5');
      await page.getByRole('button', { name: /^Add Assertion$/i }).click();
      await expect(page.getByText('E2E Min Rows Gate')).toBeVisible();

      // Save and verify persistence across reload
      await page.getByRole('button', { name: /^Save Changes$/i }).first().click();
      await expect(page.getByText('Unsaved Changes', { exact: true })).toBeHidden({ timeout: 15_000 });

      await page.reload({ waitUntil: 'domcontentloaded' });
      await selectProject(page, clonedName);
      await navigateSection(page, 'Templates');
      await expect(page.locator('table').getByText('e2e_acct_code', { exact: true })).toBeVisible();
      await expect(page.getByText(/\*_ACCT_CODE → e2e_acct_code/)).toBeVisible();
      await expect(page.getByText('E2E Min Rows Gate')).toBeVisible();

      errors.assertZeroErrors();
    } finally {
      await deleteProjectIfExists(page, clonedName);
    }
  });
});
