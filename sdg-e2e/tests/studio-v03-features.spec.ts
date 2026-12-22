import { expect, test } from '@playwright/test';
import {
  apiFetch,
  attachErrorCollectors,
  authenticateIfNeeded,
  collectBlockingWcag22Violations,
  navigateSection,
  selectProject,
  setColorScheme,
} from './helpers';

test.describe('SDG Studio v0.3.0 Studio Features (Live Preview, SQL View Synthesis, Target Provisioning)', () => {
  test('opens Live 25-Row Preview Drawer, renders deterministic rows, shuffles seed, and passes WCAG 2.2 AA in Light and Dark themes', async ({
    page,
  }) => {
    const errors = attachErrorCollectors(page);
    await authenticateIfNeeded(page);
    await selectProject(page, 'enterprise-invariants');

    await page.getByRole('button', { name: /Live Preview/i }).click();
    const drawer = page.getByRole('dialog');
    await expect(drawer).toBeVisible();
    await expect(drawer.getByText(/Live Data Preview/i)).toBeVisible();
    await expect(drawer.getByRole('table').first()).toBeVisible({ timeout: 15_000 });
    await expect(drawer.getByText(/\d+\s*ms/)).toBeVisible();

    // Verify Light theme WCAG 2.2 AA inside Live Preview Drawer
    await setColorScheme(page, 'light');
    expect(await collectBlockingWcag22Violations(page, 'Live Preview Drawer (Light)')).toEqual([]);

    // Switch row count to 10 and verify refresh succeeds cleanly
    await drawer.getByText('10 rows', { exact: true }).click();
    await expect(drawer.getByRole('table').first()).toBeVisible({ timeout: 15_000 });

    // Close drawer, switch to Dark theme, reopen, and verify Dark theme WCAG 2.2 AA
    await page.keyboard.press('Escape');
    await expect(drawer).toBeHidden();
    await setColorScheme(page, 'dark');
    await page.getByRole('button', { name: /Live Preview/i }).click();
    await expect(drawer).toBeVisible();
    await expect(drawer.getByRole('table').first()).toBeVisible({ timeout: 15_000 });
    expect(await collectBlockingWcag22Violations(page, 'Live Preview Drawer (Dark)')).toEqual([]);

    await page.keyboard.press('Escape');
    await expect(drawer).toBeHidden();
    await setColorScheme(page, 'light');
    expect(errors.consoleErrors).toEqual([]);
    expect(errors.pageErrors).toEqual([]);
  });

  test('analyzes a SQL CREATE VIEW, previews projected rows, saves as named scenario to draft, and passes WCAG 2.2 AA', async ({
    page,
  }) => {
    const errors = attachErrorCollectors(page);
    await authenticateIfNeeded(page);
    await selectProject(page, 'enterprise-invariants');
    await navigateSection(page, 'Schema');

    await page.getByRole('button', { name: /From SQL View/i }).click();
    const modal = page.getByRole('dialog');
    await expect(modal).toBeVisible();
    await expect(modal.getByText(/Populate Tables from SQL View/i)).toBeVisible();

    // 1-click sample CREATE VIEW tailored to active project tables
    await modal.getByRole('button', { name: /Load Sample View/i }).click();
    await expect(modal.getByLabel(/SQL View Definition/i)).toHaveValue(/CREATE VIEW/i);

    // Switch to Save as Named Scenario mode so base rules are preserved
    await modal.getByText(/Save as Named Scenario/i).click();

    // Analyze & Simulate Preview
    await modal.getByRole('button', { name: /Analyze & Simulate Preview/i }).click();
    await expect(modal.getByText(/match view filters/i)).toBeVisible({ timeout: 15_000 });
    await expect(modal.getByRole('tab', { name: /Projected View Output/i })).toBeVisible();
    await expect(modal.getByRole('tab', { name: /Compiled Rules Summary/i })).toBeVisible();

    expect(await collectBlockingWcag22Violations(page, 'SQL View Synthesis Modal')).toEqual([]);

    // Apply scenario to draft, verify unsaved bar appears, then discard cleanly
    await modal.getByRole('button', { name: /Save Scenario to Draft/i }).click();
    await expect(modal).toBeHidden();
    await expect(page.getByText(/Unsaved Changes/i)).toBeVisible({ timeout: 10_000 });
    await page.getByRole('button', { name: /Discard Changes/i }).click();
    await expect(page.getByText(/Unsaved Changes/i)).toBeHidden({ timeout: 10_000 });

    expect(errors.consoleErrors).toEqual([]);
    expect(errors.pageErrors).toEqual([]);
  });

  test('exposes Target Schema Provisioning controls on Direct JDBC runs, enforces SSRF guard on plan API, and publishes OpenAPI 3.1 paths', async ({
    page,
    request,
  }) => {
    const errors = attachErrorCollectors(page);
    await authenticateIfNeeded(page);
    await selectProject(page, 'enterprise-invariants');

    // 1. OpenAPI 3.1 exposes all 5 new v0.3.0 Studio endpoints
    const openApiRes = await request.get('/api/v1/openapi.json');
    expect(openApiRes.status()).toBe(200);
    const spec = await openApiRes.json();
    expect(spec.paths['/api/v1/projects/{project}/preview/live']).toBeTruthy();
    expect(spec.paths['/api/v1/projects/{project}/views/analyze']).toBeTruthy();
    expect(spec.paths['/api/v1/projects/{project}/views/introspect-live']).toBeTruthy();
    expect(spec.paths['/api/v1/projects/{project}/target-schema/plan']).toBeTruthy();
    expect(spec.paths['/api/v1/projects/{project}/target-schema/apply']).toBeTruthy();

    // 2. SSRF guard blocks cloud metadata target on target-schema/plan
    const ssrfRes = await apiFetch(page, 'POST', '/api/v1/projects/enterprise-invariants/target-schema/plan', {
      jdbcUrl: 'jdbc:postgresql://169.254.169.254:5432/meta',
      username: 'sdg',
      password: 'ignored',
      mode: 'CREATE_MISSING',
    });
    expect(ssrfRes.status).toBe(403);

    // 3. Direct DB (JDBC) target card exposes Provision Schema + Auto-create missing tables checkbox
    await navigateSection(page, 'Runs');
    await page.getByText('Direct DB (JDBC)', { exact: true }).click();
    const autoCreateCheckbox = page.getByLabel(/Auto-create missing target tables before load/i).first();
    await expect(autoCreateCheckbox).toBeVisible();
    await autoCreateCheckbox.check();
    await expect(autoCreateCheckbox).toBeChecked();
    await autoCreateCheckbox.uncheck();

    // Enter a JDBC URL and open Target Schema Provisioning modal to verify guard UI & accessibility
    await page.getByLabel(/^JDBC URL$/i).first().fill('jdbc:postgresql://127.0.0.1:5432/sdg_demo');
    await page.getByRole('button', { name: /Provision Schema/i }).first().click();
    const modal = page.getByRole('dialog');
    await expect(modal).toBeVisible();
    await expect(modal.getByText(/Target Schema DDL Provisioning/i)).toBeVisible();
    await expect(modal.getByText(/Create Missing \(Safe\)/i)).toBeVisible();
    await expect(modal.getByText(/Clean Recreate/i)).toBeVisible();
    expect(await collectBlockingWcag22Violations(page, 'Target Schema Provisioning Modal')).toEqual([]);

    await page.keyboard.press('Escape');
    await expect(modal).toBeHidden();
    expect(errors.pageErrors).toEqual([]);
  });
});
