import { expect, type Page, test } from '@playwright/test';

const OIDC_USER = process.env.SDG_E2E_USER ?? 'admin@sdg.local';
const OIDC_PASS = process.env.SDG_E2E_PASSWORD ?? 'sdg123';

async function authenticateIfNeeded(page: Page) {
  await page.goto('/', { waitUntil: 'domcontentloaded' });
  const signInBtn = page.getByRole('link', { name: /Sign in with/i });
  const projectSelect = page.getByRole('textbox', { name: 'Active project' });

  await Promise.race([
    signInBtn.waitFor({ state: 'visible', timeout: 15_000 }).catch(() => {}),
    projectSelect.waitFor({ state: 'visible', timeout: 15_000 }).catch(() => {}),
  ]);

  if (await signInBtn.isVisible()) {
    await signInBtn.click();
    await page.locator('#username').waitFor({ state: 'visible', timeout: 15_000 });
    await page.locator('#username').fill(OIDC_USER);
    await page.locator('#password').fill(OIDC_PASS);
    await page.locator('#kc-login').click();
    await projectSelect.waitFor({ state: 'visible', timeout: 25_000 });
  } else {
    await expect(projectSelect).toBeVisible({ timeout: 15_000 });
  }
}

async function selectProject(page: Page, projectLabel: string) {
  const projectInput = page.getByRole('textbox', { name: 'Active project' });
  const current = await projectInput.inputValue();
  if (current.includes(projectLabel)) return;
  await projectInput.click();
  await page.getByRole('option', { name: new RegExp(projectLabel, 'i') }).first().click();
  await page.waitForTimeout(400);
}

test.describe('SDG Studio End-to-End Smoke Suite', () => {
  test('verifies readiness, OpenAPI 3.1 contract, and secret providers API', async ({ request }) => {
    const healthRes = await request.get('/actuator/health/readiness');
    expect(healthRes.status()).toBe(200);
    const health = await healthRes.json();
    expect(health.status).toBe('UP');

    const openApiRes = await request.get('/api/v1/openapi.json');
    expect(openApiRes.status()).toBe(200);
    const spec = await openApiRes.json();
    expect(spec.openapi).toBe('3.1.0');
    expect(spec.paths['/api/v1/secrets/providers']).toBeTruthy();
    expect(spec.paths['/api/v1/projects/{project}/runs']).toBeTruthy();

    const docsRes = await request.get('/api/v1/docs');
    expect(docsRes.status()).toBe(200);
    const docsHtml = await docsRes.text();
    expect(docsHtml).toContain('SDG Studio Platform API');
    expect(docsHtml).not.toContain('<script');
  });

  test('walks core workspace surfaces, secret-ref modal, docked inspector, rules, live run, and admin portal with zero errors', async ({
    page,
  }) => {
    const consoleErrors: string[] = [];
    const pageErrors: string[] = [];
    page.on('console', (msg) => {
      if (msg.type() === 'error') consoleErrors.push(msg.text());
    });
    page.on('pageerror', (err) => pageErrors.push(String(err)));

    await authenticateIfNeeded(page);

    // 1. Authenticated secrets providers endpoint exposes capabilities with zero secret values
    const providers = await page.evaluate(async () => {
      const res = await fetch('/api/v1/secrets/providers');
      return { status: res.status, body: await res.json() };
    });
    expect(providers.status).toBe(200);
    expect(providers.body.envEnabled).toBe(true);
    expect(Array.isArray(providers.body.examples)).toBe(true);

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
    expect(box!.y).toBeCloseTo(62, 1);
    expect(box!.height).toBeCloseTo(vp!.height - 62, 2);
    await inspector.getByRole('button', { name: 'Done' }).click();
    await expect(inspector).toBeHidden();

    // 4. ER Graph (Rules overlay toggle + edge click -> Relationship Inspector Drawer without React #185 errors)
    await page.locator('nav').getByText('Graph', { exact: true }).click();
    await expect(page.locator('.react-flow__node').first()).toBeVisible({ timeout: 15_000 });
    // Wait for initial fitView animation (70ms delay + 220ms duration) to settle before inspecting edges
    await page.waitForTimeout(500);
    const edgeLabel = page.locator('.react-flow__edge-textwrapper').first();
    if (await edgeLabel.isVisible()) {
      await edgeLabel.dispatchEvent('click');
      await expect(page.getByRole('dialog')).toBeVisible({ timeout: 10_000 });
      await page.keyboard.press('Escape');
    }

    // 5. Business Rules overview + Rule Editor Drawer on enterprise-invariants
    await selectProject(page, 'enterprise-invariants');
    await page.locator('nav').getByText('Rules', { exact: true }).click();
    await expect(page.getByText(/Add a New Business Rule/i)).toBeVisible();
    const editRuleBtn = page.getByRole('button', { name: /Edit Rule/i }).first();
    await expect(editRuleBtn).toBeVisible();
    await editRuleBtn.click();
    await expect(page.getByRole('dialog')).toBeVisible();
    await page.keyboard.press('Escape');

    // 6. Runs: launch real SQL + CSV generation run and verify Quality Report
    await page.locator('nav').getByText('Runs', { exact: true }).click();
    const runBtn = page.getByRole('button', { name: /Run Generator|Generate Synthetic Data|Start Generation/i }).first();
    await expect(runBtn).toBeVisible();
    await runBtn.click();
    await expect(page.getByText('COMPLETED').first()).toBeVisible({ timeout: 30_000 });
    await expect(page.getByText(/Quality Report|Quality-Gate Assertions/i).first()).toBeVisible();

    // 7. Command Palette (Ctrl+K / Meta+K)
    await page.keyboard.press(process.platform === 'darwin' ? 'Meta+k' : 'Control+k');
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

    expect(pageErrors, `Uncaught page errors: ${pageErrors.join('\n')}`).toEqual([]);
    expect(consoleErrors, `Console errors: ${consoleErrors.join('\n')}`).toEqual([]);
  });
});
