import AxeBuilder from '@axe-core/playwright';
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

async function collectBlockingWcagViolations(page: Page, surfaceName: string): Promise<string[]> {
  const results = await new AxeBuilder({ page })
    .withTags(['wcag2a', 'wcag2aa', 'wcag21a', 'wcag21aa'])
    // React Flow internal SVG canvas handles/edges are third-party graph primitives
    .exclude('.react-flow__renderer')
    .analyze();

  const blocking = results.violations.filter((v) => v.impact === 'critical' || v.impact === 'serious');
  return blocking.map((v) => {
    const sampleNodes = v.nodes
      .slice(0, 4)
      .map((n) => `${n.target.join(' ')} :: ${n.failureSummary?.replace(/\s+/g, ' ').slice(0, 140) ?? ''}`)
      .join('\n    ');
    return `${surfaceName} -> [${v.impact}] ${v.id} (${v.nodes.length} node(s)): ${v.help}\n    ${sampleNodes}`;
  });
}

test.describe('WCAG 2.1 AA Automated Accessibility Audit (Light & Dark)', () => {
  test('has zero critical/serious axe-core violations across core views in Light and Dark themes', async ({
    page,
  }) => {
    await authenticateIfNeeded(page);
    const failures: string[] = [];

    // Light theme audit across all core workspace surfaces
    failures.push(...(await collectBlockingWcagViolations(page, 'Schema (Light)')));

    await page.locator('nav').getByText('Rules', { exact: true }).click();
    await expect(page.getByText(/Add a New Business Rule/i)).toBeVisible();
    failures.push(...(await collectBlockingWcagViolations(page, 'Rules (Light)')));

    await page.locator('nav').getByText('Runs', { exact: true }).click();
    await expect(page.getByRole('button', { name: /Run Generator/i })).toBeVisible();
    failures.push(...(await collectBlockingWcagViolations(page, 'Runs (Light)')));

    await page.locator('nav').getByText('Migrate', { exact: true }).click();
    await expect(page.getByText(/Copy & Mask/i).first()).toBeVisible();
    failures.push(...(await collectBlockingWcagViolations(page, 'Migrate (Light)')));

    // Dark theme audit across all core workspace surfaces
    await page.getByRole('button', { name: 'Toggle theme' }).click();
    await page.locator('nav').getByText('Schema', { exact: true }).click();
    await page.waitForTimeout(250);
    failures.push(...(await collectBlockingWcagViolations(page, 'Schema (Dark)')));

    await page.locator('nav').getByText('Rules', { exact: true }).click();
    await page.waitForTimeout(250);
    failures.push(...(await collectBlockingWcagViolations(page, 'Rules (Dark)')));

    await page.locator('nav').getByText('Runs', { exact: true }).click();
    await page.waitForTimeout(250);
    failures.push(...(await collectBlockingWcagViolations(page, 'Runs (Dark)')));

    await page.locator('nav').getByText('Migrate', { exact: true }).click();
    await page.waitForTimeout(250);
    failures.push(...(await collectBlockingWcagViolations(page, 'Migrate (Dark)')));

    // Return to Light theme
    await page.getByRole('button', { name: 'Toggle theme' }).click();

    expect(failures, `Blocking WCAG 2.1 AA violations found:\n\n${failures.join('\n\n')}`).toEqual([]);
  });
});
