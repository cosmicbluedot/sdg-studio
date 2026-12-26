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

test.describe('v0.8.0 Domain Packs, Holiday Calendar, Chaos Controls & Graduated Rule Accordions', () => {
  test('browses and applies a Domain Pack via DomainPackPickerDrawer with zero WCAG 2.2 AA violations', async ({
    page,
  }) => {
    const errors = attachErrorCollectors(page);
    await authenticateIfNeeded(page);

    const clonedName = uniqueTestName('e2e-pack');

    try {
      await cloneProjectViaApi(page, 'ecommerce-postgres', clonedName);
      await page.reload({ waitUntil: 'domcontentloaded' });
      await selectProject(page, clonedName);

      await navigateSection(page, 'Templates');
      await expect(page.getByRole('heading', { name: 'Domain Packs' })).toBeVisible();

      await page.getByRole('button', { name: /Domain Packs/i }).click();
      const packDrawer = page.getByRole('dialog');
      await expect(packDrawer).toBeVisible();
      await expect(packDrawer.getByText('Banking & Multi-Currency Ledger')).toBeVisible({ timeout: 15_000 });
      await expect(packDrawer.getByText('Healthcare Claims & Adjudication')).toBeVisible();
      await expect(packDrawer.getByText('Insurance Policies & Heavy-Tail Claims')).toBeVisible();
      await expect(packDrawer.getByText('Retail Orders, FX Payments & Fulfillment')).toBeVisible();
      await expect(packDrawer.getByText('Telecom CDRs, Usage Slabs & Holidays')).toBeVisible();

      await assertNoCriticalAxeViolations(page, 'Domain Pack Picker Drawer');

      await packDrawer.getByRole('button', { name: /Apply Pack: Banking & Multi-Currency Ledger/i }).click();
      await expect(packDrawer).toBeHidden({ timeout: 15_000 });

      // Refreshing project config shows the Banking pack's NYSE holiday preset in Settings
      await navigateSection(page, 'Settings');
      await expect(page.getByRole('heading', { name: 'Holiday Calendar' })).toBeVisible();
      await expect(page.getByLabel('NYSE (US Equities)')).toBeChecked();

      errors.assertZeroErrors();
    } finally {
      await deleteProjectIfExists(page, clonedName);
    }
  });

  test('configures Holiday Calendar presets and custom/excluded ISO dates and persists across reload', async ({
    page,
  }) => {
    const errors = attachErrorCollectors(page);
    await authenticateIfNeeded(page);

    const clonedName = uniqueTestName('e2e-cal');

    try {
      await cloneProjectViaApi(page, 'ecommerce-postgres', clonedName);
      await page.reload({ waitUntil: 'domcontentloaded' });
      await selectProject(page, clonedName);

      await navigateSection(page, 'Settings');
      await expect(page.getByRole('heading', { name: 'Holiday Calendar' })).toBeVisible();

      await page.getByLabel('NYSE (US Equities)').check();
      await page.getByLabel('TARGET2 (Eurozone)').check();

      const customDatesInput = page.getByRole('textbox', { name: /Custom Holiday Dates/i });
      await customDatesInput.fill('2026-12-24');
      await page.keyboard.press('Enter');

      const excludeDatesInput = page.getByRole('textbox', { name: /Excluded Dates/i });
      await excludeDatesInput.fill('2026-06-19');
      await page.keyboard.press('Enter');

      await assertNoCriticalAxeViolations(page, 'Settings Holiday Calendar');

      await page
        .getByRole('button', { name: /^Save Changes$/i })
        .first()
        .click();
      await expect(page.getByText('Unsaved Changes', { exact: true })).toBeHidden({ timeout: 15_000 });

      await page.reload({ waitUntil: 'domcontentloaded' });
      await selectProject(page, clonedName);
      await navigateSection(page, 'Settings');

      await expect(page.getByLabel('NYSE (US Equities)')).toBeChecked();
      await expect(page.getByLabel('TARGET2 (Eurozone)')).toBeChecked();
      await expect(page.getByText('2026-12-24')).toBeVisible();
      await expect(page.getByText('2026-06-19')).toBeVisible();

      errors.assertZeroErrors();
    } finally {
      await deleteProjectIfExists(page, clonedName);
    }
  });

  test('configures Opt-In Chaos Injection with JDBC guard warning, executes SQL run, and inspects ChaosManifestCard', async ({
    page,
  }) => {
    const errors = attachErrorCollectors(page);
    await authenticateIfNeeded(page);

    await selectProject(page, 'ecommerce-postgres');
    await navigateSection(page, 'Runs');

    await page.getByRole('button', { name: /Opt-In Chaos Injection/i }).click();
    await page.getByRole('switch', { name: /Enable Chaos Fault Injection/i }).check({ force: true });

    const rateInput = page.getByLabel(/Injection Rate/i);
    await rateInput.fill('15');
    await page.getByLabel('Bad Date Format').check();

    // Selecting Direct DB (JDBC) triggers JDBC Chaos Guard warning while allowConstraintViolations is off
    const jdbcChip = page.locator('label').filter({ hasText: /^Direct DB \(JDBC\)$/ });
    await jdbcChip.click();
    await expect(page.getByText('JDBC Chaos Guard Active')).toBeVisible();
    await assertNoCriticalAxeViolations(page, 'Chaos Controls with JDBC Guard');

    // Deselect JDBC so SQL run succeeds and populates ChaosManifestCard
    await jdbcChip.click();
    await expect(page.getByText('JDBC Chaos Guard Active')).toBeHidden();

    const runBtn = page.getByRole('button', { name: /^Run Generator$/i });
    await expect(runBtn).toBeEnabled();
    await runBtn.click();

    await expect(page.getByText('COMPLETED').first()).toBeVisible({ timeout: 35_000 });
    await expect(page.getByRole('region', { name: 'Chaos Injection Manifest' })).toBeVisible({ timeout: 15_000 });
    await expect(page.getByText('Chaos Injection Manifest')).toBeVisible();
    await expect(page.getByText(/BAD_DATE_FORMAT/).first()).toBeVisible();

    await assertNoCriticalAxeViolations(page, 'Chaos Manifest Quality Report');

    errors.assertZeroErrors();
  });

  test('audits graduated rule accordions (Cardinality, Splits, Intervals, State Machine) in TableRuleEditorDrawer for WCAG 2.2 AA', async ({
    page,
  }) => {
    const errors = attachErrorCollectors(page);
    await authenticateIfNeeded(page);

    await selectProject(page, 'enterprise-invariants');
    await navigateSection(page, 'Rules');

    // Open Edit Rule on a child table row (workspace_seats) to launch the 2-pane TableRuleEditorDrawer
    await page
      .locator('table tbody tr', { hasText: 'public.workspace_seats' })
      .first()
      .getByRole('button', { name: /Edit Rule/i })
      .click();
    const drawer = page.getByRole('dialog');
    await expect(drawer).toBeVisible();

    // Switch through graduated rule accordion sections in the left rail and verify zero WCAG violations
    const railButtons = drawer.locator('button[aria-pressed]');
    await railButtons.filter({ hasText: /Child Row Count \(By Parent\)/i }).click();
    await assertNoCriticalAxeViolations(page, 'Graduated CardinalityRuleAccordion');

    await railButtons.filter({ hasText: /Add Up to an Exact Total/i }).click();
    await assertNoCriticalAxeViolations(page, 'Graduated SiblingSplitsAccordion');

    await railButtons.filter({ hasText: /Workflow with Branches & Loops/i }).click();
    await assertNoCriticalAxeViolations(page, 'Graduated StateMachineRuleAccordion');

    await railButtons.filter({ hasText: /No Duplicate Values/i }).click();
    await assertNoCriticalAxeViolations(page, 'Graduated RowConstraintsAccordions');

    const intervalsBtn = railButtons.filter({ hasText: /No Double-Booking \(Date Ranges\)/i });
    if (await intervalsBtn.isVisible().catch(() => false)) {
      await intervalsBtn.click();
      await assertNoCriticalAxeViolations(page, 'Graduated NonOverlappingIntervalsAccordion');
      await page.keyboard.press('Escape');
      await expect(drawer).toBeHidden();
    } else {
      await page.keyboard.press('Escape');
      await expect(drawer).toBeHidden();
      await page
        .locator('table tbody tr', { hasText: 'public.organizations' })
        .first()
        .getByRole('button', { name: /Edit Rule/i })
        .click();
      await expect(drawer).toBeVisible();
      await drawer
        .locator('button[aria-pressed]')
        .filter({ hasText: /No Double-Booking \(Date Ranges\)/i })
        .click();
      await assertNoCriticalAxeViolations(page, 'Graduated NonOverlappingIntervalsAccordion');
      await page.keyboard.press('Escape');
      await expect(drawer).toBeHidden();
    }

    errors.assertZeroErrors();
  });
});
