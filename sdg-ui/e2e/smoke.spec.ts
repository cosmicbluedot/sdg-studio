import { expect, test } from '@playwright/test';

const BASE_URL = process.env.SDG_E2E_BASE_URL ?? 'http://localhost:8080';
const USER_EMAIL = process.env.SDG_E2E_USER ?? 'admin@sdg.local';
const USER_PASSWORD = process.env.SDG_E2E_PASSWORD ?? 'sdg123';

test.describe('SDG Studio critical journey', () => {
  test('sign in, navigate clean project routes, inspect schema & rules, review integrate & runs', async ({ page }) => {
    await page.goto(BASE_URL);

    // Handle optional Keycloak OIDC sign-in screen
    const signInBtn = page.getByRole('button', { name: /sign in/i });
    if (await signInBtn.isVisible({ timeout: 3000 }).catch(() => false)) {
      await signInBtn.click();
      const usernameInput = page.locator('#username');
      if (await usernameInput.isVisible({ timeout: 5000 }).catch(() => false)) {
        await usernameInput.fill(USER_EMAIL);
        await page.locator('#password').fill(USER_PASSWORD);
        await page.locator('#kc-login').click();
      }
    }

    await expect(page).toHaveURL(/\/projects\//, { timeout: 15_000 });
    await expect(page.getByText('SDG Studio')).toBeVisible();

    // Navigate sidebar sections and confirm clean History API URLs (no hashbang)
    await page.getByRole('link', { name: 'Graph' }).click();
    await expect(page).toHaveURL(/\/projects\/[^/]+\/diagram$/);

    await page.getByRole('link', { name: 'Rules' }).click();
    await expect(page).toHaveURL(/\/projects\/[^/]+\/business-rules$/);

    await page.getByRole('link', { name: 'Integrate' }).click();
    await expect(page).toHaveURL(/\/projects\/[^/]+\/yaml$/);

    await page.getByRole('link', { name: 'Runs' }).click();
    await expect(page).toHaveURL(/\/projects\/[^/]+\/runs$/);

    // Legacy hash URL should still resolve cleanly and upgrade path
    const projectMatch = page.url().match(/\/projects\/([^/]+)/);
    const project = projectMatch?.[1] ?? 'banking-db2-zos';
    await page.goto(`${BASE_URL}/#/p/${project}/settings`);
    await expect(page).toHaveURL(new RegExp(`/projects/${project}/settings$`));
  });
});
