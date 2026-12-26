import { expect, type Page, test } from '@playwright/test';
import {
  attachErrorCollectors,
  authenticateIfNeeded,
  collectBlockingWcag22Violations,
  commandPaletteShortcut,
  navigateSection,
  openNewProjectModal,
  selectProject,
  setColorScheme,
} from './helpers';

async function auditAllMajorRoutes(page: Page, themeLabel: 'Light' | 'Dark'): Promise<string[]> {
  const failures: string[] = [];

  // 1. Schema
  await navigateSection(page, 'Schema');
  await expect(page.getByText(/Data Sources & Tables/i)).toBeVisible();
  await page.waitForTimeout(200);
  failures.push(...(await collectBlockingWcag22Violations(page, `Schema (${themeLabel})`)));

  // 2. Graph (ER Map)
  await navigateSection(page, 'Graph');
  await expect(page.locator('.react-flow__node').first()).toBeVisible({ timeout: 15_000 });
  await page.waitForTimeout(300);
  failures.push(...(await collectBlockingWcag22Violations(page, `Graph (${themeLabel})`)));

  // 3. Cross-Table Rules
  await navigateSection(page, 'Rules');
  await expect(page.getByRole('heading', { name: /Cross-Table Rules & Lifecycles/i })).toBeVisible();
  await page.waitForTimeout(200);
  failures.push(...(await collectBlockingWcag22Violations(page, `Rules (${themeLabel})`)));

  // 4. Column Templates
  await navigateSection(page, 'Templates');
  await expect(page.getByRole('heading', { name: /Reusable Column Templates/i })).toBeVisible();
  await page.waitForTimeout(200);
  failures.push(...(await collectBlockingWcag22Violations(page, `Column Templates (${themeLabel})`)));

  // 4b. Quality Gates
  await navigateSection(page, 'Quality Gates');
  await expect(page.getByRole('heading', { name: /Quality-Gate Assertions/i })).toBeVisible();
  await page.waitForTimeout(200);
  failures.push(...(await collectBlockingWcag22Violations(page, `Quality Gates (${themeLabel})`)));

  // 5. Integrate (YAML / CI-CD / Vending / Webhooks)
  await navigateSection(page, 'Integrate');
  await expect(page.getByRole('tab', { name: /sdg-project\.yaml/i })).toBeVisible();
  await page.waitForTimeout(250);
  failures.push(...(await collectBlockingWcag22Violations(page, `Integrate (${themeLabel})`)));

  // 6. Runs
  await navigateSection(page, 'Runs');
  await expect(page.getByRole('button', { name: /Run Generator/i })).toBeVisible();
  await page.waitForTimeout(200);
  failures.push(...(await collectBlockingWcag22Violations(page, `Runs (${themeLabel})`)));

  // 7. Migrate (Copy & Mask — Connections & Scope + PII Policy)
  await navigateSection(page, 'Migrate');
  await expect(page.getByText(/Copy & Mask/i).first()).toBeVisible();
  await page.waitForTimeout(200);
  failures.push(...(await collectBlockingWcag22Violations(page, `Migrate Connections (${themeLabel})`)));
  const piiPolicyTab = page.getByRole('tab', { name: /PII Policy/i });
  if (await piiPolicyTab.isVisible().catch(() => false)) {
    await piiPolicyTab.click();
    await page.waitForTimeout(200);
    failures.push(...(await collectBlockingWcag22Violations(page, `Migrate PII Policy (${themeLabel})`)));
  }

  // 8. Vending (Top-level Test Data Vending API & Pools)
  await navigateSection(page, 'Vending');
  await expect(page.getByRole('heading', { name: /Test Data Vending API/i })).toBeVisible({ timeout: 15_000 });
  await page.waitForTimeout(200);
  failures.push(...(await collectBlockingWcag22Violations(page, `Vending (${themeLabel})`)));

  // 9. Settings
  await navigateSection(page, 'Settings');
  await expect(page.getByRole('heading', { name: /Settings & Access/i })).toBeVisible();
  await page.waitForTimeout(200);
  failures.push(...(await collectBlockingWcag22Violations(page, `Settings (${themeLabel})`)));

  // 9. Admin Portal (when authenticated in dev/oidc admin mode)
  const userMenuBtn = page.getByRole('button', { name: /Alex Admin/i });
  if (await userMenuBtn.isVisible().catch(() => false)) {
    await userMenuBtn.click();
    const adminItem = page.getByRole('menuitem', { name: /Admin Portal/i });
    if (await adminItem.isVisible().catch(() => false)) {
      await adminItem.click();
      await expect(page.getByRole('heading', { name: /Platform Admin Portal|Project Admin Portal/i })).toBeVisible({
        timeout: 15_000,
      });
      await page.waitForTimeout(250);
      failures.push(...(await collectBlockingWcag22Violations(page, `Admin Portal (${themeLabel})`)));
      await page.getByRole('button', { name: /Back to Project/i }).click();
    } else {
      await page.keyboard.press('Escape');
    }
  }

  return failures;
}

test.describe('WCAG 2.2 AA Accessibility Audit & Keyboard Navigation', () => {
  test('has zero critical/serious WCAG 2.2 AA violations across all 10 major routes in Light theme', async ({ page }) => {
    const errors = attachErrorCollectors(page);
    await authenticateIfNeeded(page);
    await setColorScheme(page, 'light');
    await selectProject(page, 'enterprise-invariants');

    const failures = await auditAllMajorRoutes(page, 'Light');
    expect(failures, `Blocking WCAG 2.2 AA violations (Light):\n\n${failures.join('\n\n')}`).toEqual([]);
    errors.assertZeroErrors();
  });

  test('has zero critical/serious WCAG 2.2 AA violations across all 10 major routes in Dark theme', async ({ page }) => {
    const errors = attachErrorCollectors(page);
    await authenticateIfNeeded(page);
    await selectProject(page, 'enterprise-invariants');

    try {
      await setColorScheme(page, 'dark');
      const failures = await auditAllMajorRoutes(page, 'Dark');
      expect(failures, `Blocking WCAG 2.2 AA violations (Dark):\n\n${failures.join('\n\n')}`).toEqual([]);
      errors.assertZeroErrors();
    } finally {
      await setColorScheme(page, 'light').catch(() => {});
    }
  });

  test('supports keyboard-only navigation, Command Palette search & jump, Escape dismissal, Tab focus, and ER Graph aria labels', async ({
    page,
  }) => {
    const errors = attachErrorCollectors(page);
    await authenticateIfNeeded(page);
    await selectProject(page, 'banking-db2-zos');

    // 1. Open Command Palette with Cmd/Ctrl+K, filter via keyboard, and dismiss with Escape
    await page.keyboard.press(commandPaletteShortcut());
    const cmdDialog = page.getByRole('dialog');
    await expect(cmdDialog).toBeVisible();
    const cmdInput = cmdDialog.getByPlaceholder(/Search tables, table\.column, views, or actions/i);
    await expect(cmdInput).toBeFocused();
    await page.keyboard.type('Generate');
    await expect(cmdDialog.getByText(/Generate \(Synthetic Runs & History\)/i)).toBeVisible();
    await page.keyboard.press('Escape');
    await expect(cmdDialog).toBeHidden();

    // 2. Re-open Command Palette, search Templates, and jump to destination
    await page.keyboard.press(commandPaletteShortcut());
    await expect(cmdDialog).toBeVisible();
    await page.keyboard.type('Templates');
    const templatesLink = cmdDialog.getByText(/Column Templates/i).first();
    await expect(templatesLink).toBeVisible();
    await templatesLink.click();
    await expect(cmdDialog).toBeHidden();
    await expect(page.getByRole('heading', { name: /Reusable Column Templates/i })).toBeVisible();

    // 3. Modal Tab focus management & Escape dismissal (New Project modal)
    await openNewProjectModal(page);
    const newProjDialog = page.getByRole('dialog');
    await expect(newProjDialog).toBeVisible();
    await page.keyboard.press('Tab');
    const focusInsideDialog = await page.evaluate(() =>
      Boolean(document.activeElement?.closest('[role="dialog"]'))
    );
    expect(focusInsideDialog).toBe(true);
    await page.keyboard.press('Escape');
    await expect(newProjDialog).toBeHidden();

    // 4. ER Graph accessible controls (aria-labels on React Flow controls, interactive column buttons, Escape closes drawer)
    await navigateSection(page, 'Graph');
    await expect(page.locator('.react-flow__node').first()).toBeVisible({ timeout: 15_000 });
    const controlButtons = page.locator('.react-flow__controls button');
    const controlCount = await controlButtons.count();
    expect(controlCount).toBeGreaterThanOrEqual(3);
    for (let i = 0; i < controlCount; i++) {
      const ariaLabel = await controlButtons.nth(i).getAttribute('aria-label');
      const title = await controlButtons.nth(i).getAttribute('title');
      expect(Boolean(ariaLabel || title), `ER Graph control button #${i} missing accessible name`).toBe(true);
    }

    // Clicking a node opens Table Inspector Drawer, Escape closes it cleanly
    await page.locator('.react-flow__node .sdg-er-node-header').first().click();
    await expect(page.getByRole('dialog')).toBeVisible({ timeout: 10_000 });
    await page.keyboard.press('Escape');
    await expect(page.getByRole('dialog')).toBeHidden();

    // ER Graph | Table toggle renders accessible relationships table with zero WCAG violations
    const erViewToggle = page.locator('[aria-label="ER view mode"]');
    await expect(erViewToggle).toBeVisible();
    await erViewToggle.getByText('Table', { exact: true }).click();
    await expect(page.getByRole('region', { name: 'Entity-Relationship foreign key relationships' })).toBeVisible();
    expect(await collectBlockingWcag22Violations(page, 'ER Relationships Table')).toEqual([]);
    await erViewToggle.getByText('Graph', { exact: true }).click();

    // 5. Table Studio keyboard column navigation (ArrowDown / Enter opens labeled inspector, Escape closes)
    await navigateSection(page, 'Schema');
    await page.getByText('MEMBER', { exact: true }).first().click();
    await expect(page.getByText('STATUS_CODE', { exact: true }).first()).toBeVisible({ timeout: 15_000 });
    await page.getByText('STATUS_CODE', { exact: true }).first().click();
    const inspector = page.locator('aside.sdg-studio-inspector');
    await expect(inspector).toBeVisible();
    const inspectorAriaLabel = await inspector.getAttribute('aria-label');
    expect(inspectorAriaLabel).toContain('Column inspector for');
    await page.keyboard.press('Escape');
    await expect(inspector).toBeHidden();

    errors.assertZeroErrors();
  });
});
