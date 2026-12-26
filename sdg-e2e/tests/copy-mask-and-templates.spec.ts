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

      // Step 1: Open Source Configure Drawer, enter URL + literal password, and assert plaintext NEVER enters storage
      const literalSecret = 'PlaintextNeverPersist_9941!';
      await page.getByRole('button', { name: /Configure Source Database/i }).click();
      const sourceDrawer = page.getByRole('dialog');
      await expect(sourceDrawer).toBeVisible();
      await sourceDrawer.getByLabel('Source JDBC URL').fill('jdbc:postgresql://qa-src:5432/shop');
      await sourceDrawer.getByLabel('Read-Only Username').fill('readonly_user');
      const passInput = sourceDrawer.getByLabel('Password or Secret Ref', { exact: true });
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
      await sourceDrawer.getByRole('button', { name: 'Done' }).click();
      await expect(sourceDrawer).toBeHidden();
      await expect(page.getByText(/jdbc:postgresql:\/\/qa-src:5432\/shop/)).toBeVisible();

      // Toggle FK handling strategy options
      await page.getByText('Suspend Target FKs', { exact: true }).click();
      await expect(page.getByText(/temporarily disables Target DB FK constraints/i)).toBeVisible();
      await page.getByText('FK-Coherent Subset', { exact: true }).click();

      // Switch to PII Policy underline tab
      await page.getByRole('tab', { name: /PII Policy/i }).click();
      await expect(page.getByText('Per-Table PII Masking Policy')).toBeVisible({ timeout: 10_000 });
      await expect(page.getByRole('region', { name: 'PII Coverage Matrix' })).toBeVisible({ timeout: 15_000 });
      await expect(page.getByRole('button', { name: /Auto-Detect PII Columns/i })).toBeVisible();
      await assertNoCriticalAxeViolations(page, 'Copy & Mask PII Policy Tab');

      // Auto-Detect PII Columns opens Review & Apply drawer (no silent draft mutation)
      await page.getByRole('button', { name: /Auto-Detect PII Columns/i }).click();
      const piiDrawer = page.getByRole('dialog');
      await expect(piiDrawer).toBeVisible({ timeout: 10_000 });
      await page.keyboard.press('Escape');
      await expect(piiDrawer).toBeHidden();

      // Open and dismiss FPE Tester Drawer
      await page.getByRole('button', { name: /^Test FPE$/i }).click();
      await expect(page.getByRole('dialog')).toBeVisible();
      await page.keyboard.press('Escape');
      await expect(page.getByRole('dialog')).toBeHidden();

      // Full-width Pre-Flight & Launch bar exposes CLI popover + always-reachable Dry-Run Preview Drawer
      const preFlightBar = page.getByRole('region', { name: /Migration pre-flight and launch/i });
      await expect(preFlightBar.getByRole('button', { name: /^Dry-Run Preview$/i })).toBeEnabled();
      await preFlightBar.getByRole('button', { name: /^CLI$/i }).click();
      await expect(page.getByText(/CI \/ CLI Command/i)).toBeVisible();
      await page.keyboard.press('Escape');
      await expect(page.getByText(/CI \/ CLI Command/i)).toBeHidden();

      // Filling Target JDBC URL surfaces Provision Schema directly on Row 2
      await page.getByRole('tab', { name: /Connections & Scope/i }).click();
      await page.getByRole('button', { name: /Configure Target Destination/i }).click();
      const targetDrawer = page.getByRole('dialog');
      await expect(targetDrawer).toBeVisible();
      await targetDrawer.getByLabel('Target Dev/QA JDBC URL').fill('jdbc:postgresql://qa-tgt:5432/shop');
      await targetDrawer.getByRole('button', { name: 'Done' }).click();
      await expect(targetDrawer).toBeHidden();
      await expect(
        page.getByRole('tabpanel', { name: /Connections & Scope/i }).getByRole('button', { name: /^Provision Schema$/i })
      ).toBeVisible();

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

      // Create template via narrow StudioDrawer
      await page.getByRole('button', { name: /^New Template$/i }).click();
      const tplDrawer = page.getByRole('dialog');
      await expect(tplDrawer).toBeVisible();
      await tplDrawer.getByLabel('Template Name').fill('e2e_acct_code');
      await tplDrawer.getByLabel('Mask', { exact: true }).fill('ACCT-######');
      await tplDrawer.getByRole('button', { name: /^Add Template$/i }).click();
      await expect(tplDrawer).toBeHidden();
      await expect(page.locator('table').getByText('e2e_acct_code', { exact: true })).toBeVisible();

      // Bind wildcard pattern directly on the template row via inline Bind popover
      await page.getByRole('button', { name: /^Bind$/i }).first().click();
      await page.getByLabel(/Column Name Pattern/i).fill('*_ACCT_CODE');
      await page.getByRole('button', { name: /^Add Pattern$/i }).click();
      await expect(page.getByText('*_ACCT_CODE', { exact: true })).toBeVisible();

      // Switch to Quality Gates tab and add a Quality-Gate Assertion via narrow StudioDrawer
      await navigateSection(page, 'Quality Gates');
      await expect(page.getByRole('heading', { name: /Quality-Gate Assertions/i })).toBeVisible();
      await page.getByRole('button', { name: /^Add Assertion$/i }).click();
      const gateDrawer = page.getByRole('dialog');
      await expect(gateDrawer).toBeVisible();
      await gateDrawer.getByLabel('Assertion Name').fill('E2E Min Rows Gate');
      await gateDrawer.getByRole('textbox', { name: 'Table', exact: true }).click();
      await page.getByRole('option').first().click();
      await gateDrawer.getByLabel('Min Rows').fill('5');
      await gateDrawer.getByRole('button', { name: /^Add Assertion$/i }).click();
      await expect(gateDrawer).toBeHidden();
      await expect(page.getByText('E2E Min Rows Gate')).toBeVisible();

      // Save via unified global Save Changes bar and verify persistence across reload
      await page.getByRole('button', { name: /^Save Changes$/i }).first().click();
      await expect(page.getByText('Unsaved Changes', { exact: true })).toBeHidden({ timeout: 15_000 });

      await page.reload({ waitUntil: 'domcontentloaded' });
      await selectProject(page, clonedName);
      await navigateSection(page, 'Templates');
      await expect(page.locator('table').getByText('e2e_acct_code', { exact: true })).toBeVisible();
      await expect(page.getByText('*_ACCT_CODE', { exact: true })).toBeVisible();
      await navigateSection(page, 'Quality Gates');
      await expect(page.getByText('E2E Min Rows Gate')).toBeVisible();

      errors.assertZeroErrors();
    } finally {
      await deleteProjectIfExists(page, clonedName);
    }
  });
});
