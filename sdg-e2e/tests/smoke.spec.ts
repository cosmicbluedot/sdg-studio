import { expect, test } from '@playwright/test';
import {
  apiFetch,
  attachErrorCollectors,
  authenticateIfNeeded,
  commandPaletteShortcut,
  navigateSection,
  selectProject,
} from './helpers';

test.describe('SDG Studio End-to-End Smoke Suite', () => {
  test('verifies readiness, OpenAPI 3.1 contract, API docs, and metadata endpoints', async ({ request }) => {
    const healthRes = await request.get('/actuator/health/readiness');
    expect(healthRes.status()).toBe(200);
    const health = await healthRes.json();
    expect(health.status).toBe('UP');

    const openApiRes = await request.get('/api/v1/openapi.json');
    expect(openApiRes.status()).toBe(200);
    const spec = await openApiRes.json();
    expect(spec.openapi).toBe('3.1.0');
    expect(spec.info?.title).toContain('SDG Studio Platform API');
    expect(spec.info?.version).toMatch(/^\d+\.\d+\.\d+/);
    expect(spec.paths['/api/v1/secrets/providers']).toBeTruthy();
    expect(spec.paths['/api/v1/projects/{project}/runs']).toBeTruthy();
    expect(spec.paths['/api/v1/projects/{project}/vend']).toBeTruthy();
    expect(spec.paths['/api/v1/projects/{project}/webhooks']).toBeTruthy();
    expect(spec.paths['/api/v1/projects/{project}/copy-mask']).toBeTruthy();
    expect(spec.paths['/api/v1/projects/{project}/preview/micro']).toBeTruthy();
    expect(spec.paths['/api/v1/projects/{project}/runs/plan-shards']).toBeTruthy();
    expect(spec.paths['/api/v1/runs/{runId}/parquet-preview']).toBeTruthy();

    const docsRes = await request.get('/api/v1/docs');
    expect(docsRes.status()).toBe(200);
    const docsHtml = await docsRes.text();
    expect(docsHtml).toContain('SDG Studio Platform API');
    expect(docsHtml).not.toContain('<script');

    const metaRes = await request.get('/api/metadata');
    expect(metaRes.status()).toBe(200);
    const meta = await metaRes.json();
    expect(Array.isArray(meta.dialects)).toBe(true);
    expect(meta.dialects).toContain('POSTGRESQL');
    expect(Array.isArray(meta.generatorTypes)).toBe(true);
    expect(['none', 'dev', 'oidc']).toContain(meta.authMode);
  });

  test('walks core workspace surfaces, secret-ref modal, docked inspector, rules, live run, and admin portal with zero errors', async ({
    page,
  }) => {
    const errors = attachErrorCollectors(page);
    await authenticateIfNeeded(page);

    // 1. Authenticated secrets providers endpoint exposes capabilities with zero secret values
    const providers = await apiFetch<{ envEnabled: boolean; examples: string[] }>(
      page,
      'GET',
      '/api/v1/secrets/providers'
    );
    expect(providers.status).toBe(200);
    expect(providers.json?.envEnabled).toBe(true);
    expect(Array.isArray(providers.json?.examples)).toBe(true);

    // 2. Schema Hub (Cards/List toggle) & Live DB secret-ref badges
    await selectProject(page, 'banking-db2-zos');
    await page.getByText('List', { exact: true }).click();
    await page.getByText('Cards', { exact: true }).click();
    const connectDbBtn = page.getByRole('button', { name: /^Live DB$/i }).first();
    await expect(connectDbBtn).toBeVisible();
    await connectDbBtn.click();
    await expect(page.getByText('Password or Secret Ref')).toBeVisible();
    await expect(page.getByText(/env:SDG_/)).toBeVisible();
    await page.keyboard.press('Escape');

    // 2b. In-place Rules drawer on Schema (stays on /sources, supports table stepping, Escape closes)
    await page.getByText('List', { exact: true }).click();
    await page.getByRole('button', { name: /^Rules$/i }).first().click();
    const schemaRulesDrawer = page.getByRole('dialog');
    await expect(schemaRulesDrawer.getByText(/Table Business Rules/i)).toBeVisible({ timeout: 10_000 });
    await expect(page).toHaveURL(/\/sources/);
    await schemaRulesDrawer.getByRole('button', { name: 'Next table' }).click();
    await page.keyboard.press('Escape');
    await expect(schemaRulesDrawer).toBeHidden();

    // 3. Table Studio & viewport-docked Column Inspector (1440x900)
    await page.getByText('MEMBER', { exact: true }).first().click();
    await page.getByText('STATUS_CODE', { exact: true }).first().waitFor({ state: 'visible' });
    await page.getByText('STATUS_CODE', { exact: true }).first().click();
    const inspector = page.locator('aside.sdg-studio-inspector');
    await expect(inspector).toBeVisible();
    const box = await inspector.boundingBox();
    const vp = page.viewportSize();
    expect(box).not.toBeNull();
    expect(vp).not.toBeNull();
    expect(box!.y).toBeCloseTo(56, 1);
    expect(box!.height).toBeCloseTo(vp!.height - 56, 2);
    await inspector.getByRole('button', { name: 'Done' }).click();
    await expect(inspector).toBeHidden();

    // 4. ER Graph (Rules overlay toggle + edge click -> Relationship Inspector Drawer without React #185 errors)
    await navigateSection(page, 'Graph');
    await expect(page.locator('.react-flow__node').first()).toBeVisible({ timeout: 15_000 });
    await page.waitForTimeout(500);
    const edgeLabel = page.locator('.react-flow__edge-textwrapper').first();
    if (await edgeLabel.isVisible()) {
      await edgeLabel.dispatchEvent('click');
      await expect(page.getByRole('dialog')).toBeVisible({ timeout: 10_000 });
      await page.keyboard.press('Escape');
    }

    // 5. Business Rules overview + Rule Editor Drawer on enterprise-invariants
    await selectProject(page, 'enterprise-invariants');
    await navigateSection(page, 'Rules');
    await expect(page.getByRole('button', { name: /New Business Rule/i })).toBeVisible();
    const editRuleBtn = page.getByRole('button', { name: /Edit Rule/i }).first();
    await expect(editRuleBtn).toBeVisible();
    await editRuleBtn.click();
    await expect(page.getByRole('dialog')).toBeVisible();
    await page.keyboard.press('Escape');

    // 6. Runs: launch real SQL generation run and verify Quality Report
    await navigateSection(page, 'Runs');
    const runBtn = page.getByRole('button', { name: /Run Generator|Generate Synthetic Data|Start Generation/i }).first();
    await expect(runBtn).toBeVisible();
    await runBtn.click();
    await expect(page.getByText('COMPLETED').first()).toBeVisible({ timeout: 30_000 });
    await expect(page.getByText(/Quality Report|Quality-Gate Assertions/i).first()).toBeVisible();

    // 7. Command Palette (Ctrl+K / Meta+K)
    await page.keyboard.press(commandPaletteShortcut());
    await expect(page.getByRole('dialog')).toBeVisible();
    await page.keyboard.press('Escape');

    // 8. Admin Portal (when running in dev/oidc admin mode)
    const userMenuBtn = page.getByRole('button', { name: /Alex Admin/i });
    if (await userMenuBtn.isVisible()) {
      await userMenuBtn.click();
      const adminItem = page.getByRole('menuitem', { name: /Admin Portal/i });
      if (await adminItem.isVisible()) {
        await adminItem.click();
        await expect(page.getByRole('heading', { name: /Platform Admin Portal|Project Admin Portal/i })).toBeVisible();
        await expect(page.getByRole('tab', { name: /All Projects/i })).toBeVisible();
        await expect(page.getByRole('tab', { name: /Teams/i })).toBeVisible();
        await expect(page.getByRole('tab', { name: /Users/i })).toBeVisible();
        await expect(page.getByRole('tab', { name: /Audit Log/i })).toBeVisible();
        await expect(page.getByRole('tab', { name: /API Tokens/i })).toBeVisible();
      }
    }

    errors.assertZeroErrors();
  });

  test('enforces HTTP security headers and structured 404 ProblemDetail contract', async ({ page }) => {
    const errors = attachErrorCollectors(page, { ignoreConsolePatterns: [/404/] });
    await authenticateIfNeeded(page);

    const authRes = await apiFetch(page, 'GET', '/api/auth/me');
    expect(authRes.status).toBe(200);
    expect(authRes.headers['x-content-type-options']).toBe('nosniff');
    expect(authRes.headers['x-frame-options']).toBe('DENY');
    expect(authRes.headers['content-security-policy']).toContain("default-src 'self'");
    expect(authRes.headers['x-request-id']).toBeTruthy();

    const notFound = await apiFetch<{ status?: number; requestId?: string; message?: string }>(
      page,
      'GET',
      '/api/v1/projects/nonexistent-e2e-project-99999/schema'
    );
    expect(notFound.status).toBe(404);
    expect(notFound.json?.requestId).toBeTruthy();

    errors.assertZeroErrors();
  });
});
