import { expect, test } from '@playwright/test';
import {
  apiFetch,
  attachErrorCollectors,
  authenticateIfNeeded,
  cloneProjectViaApi,
  deleteProjectIfExists,
  navigateSection,
  selectProject,
  uniqueTestName,
} from './helpers';

test.describe('Data Vending API & Signed Webhooks', () => {
  test('triggers stateless Data Vending with Idempotency-Key and verifies deterministic JSON replay', async ({
    page,
  }) => {
    const errors = attachErrorCollectors(page);
    await authenticateIfNeeded(page);

    await selectProject(page, 'ecommerce-postgres');
    await navigateSection(page, 'Vending');
    await expect(page.getByRole('heading', { name: /Test Data Vending API/i })).toBeVisible({ timeout: 15_000 });

    // Verify Scenarios & Leases sub-tabs render cleanly
    await expect(page.getByRole('tab', { name: /Scenarios & Pools/i })).toBeVisible();
    await page.getByRole('tab', { name: /Leases & Pool Items/i }).click();
    await expect(page.getByPlaceholder(/Filter by scenario/i)).toBeVisible();

    // Switch to Try It & Snippets and run deterministic stateless vend with Idempotency-Key
    await page.getByRole('tab', { name: /Try It & Snippets/i }).click();
    const idemKey = uniqueTestName('e2e-idem');
    await page.getByLabel('Rows / Table').fill('2');
    await page.getByLabel('Seed (optional)').fill('424242');
    await page.getByLabel('Idempotency-Key (opt)').fill(idemKey);

    const vendBtn = page.getByRole('button', { name: /^Vend Now$/i });
    await expect(vendBtn).toBeEnabled();
    await vendBtn.click();

    await expect(page.getByText('seed 424242')).toBeVisible({ timeout: 20_000 });
    const tryPanel = page.getByRole('tabpanel', { name: /Try It & Snippets/i });
    const outputPre = tryPanel.locator('pre').first();
    const firstJsonText = (await outputPre.textContent()) ?? '';
    expect(firstJsonText.trim().startsWith('{')).toBe(true);
    const firstParsed = JSON.parse(firstJsonText) as Record<string, unknown[]>;
    expect(Object.keys(firstParsed).length).toBeGreaterThan(0);

    // Trigger a second time with identical Idempotency-Key -> Idempotent Replay + identical rows
    await vendBtn.click();
    await expect(page.getByText('Idempotent Replay')).toBeVisible({ timeout: 15_000 });
    const replayJsonText = (await outputPre.textContent()) ?? '';
    expect(replayJsonText).toBe(firstJsonText);

    // Verify client snippet tabs render cleanly
    await page.getByRole('tab', { name: /Playwright \(TS\)/i }).click();
    await expect(page.getByText(/Idempotency-Key/i).first()).toBeVisible();
    await page.getByRole('tab', { name: /JUnit 5 \(Java\)/i }).click();
    await expect(page.getByText(/HttpClient/i).first()).toBeVisible();

    errors.assertZeroErrors();
  });

  test('creates a vending scenario, refills pool, checks out and releases lease, and cleans up', async ({ page }) => {
    const errors = attachErrorCollectors(page);
    await authenticateIfNeeded(page);

    const clonedName = uniqueTestName('e2e-vend');
    const slug = uniqueTestName('scen');

    try {
      await cloneProjectViaApi(page, 'ecommerce-postgres', clonedName);
      await page.reload({ waitUntil: 'domcontentloaded' });
      await selectProject(page, clonedName);

      await navigateSection(page, 'Vending');
      await expect(page.getByRole('button', { name: /^New Scenario$/i })).toBeVisible({ timeout: 15_000 });

      // 1. Create a reusable scenario
      await page.getByRole('button', { name: /^New Scenario$/i }).click();
      const modal = page.getByRole('dialog');
      await expect(modal).toBeVisible();
      await modal.getByLabel(/Display Name/i).fill('E2E Pool Scenario');
      await modal.getByLabel(/Slug/i).fill(slug);
      await modal.getByLabel('Rows / Table').fill('1');
      await modal.getByLabel('Pool Target Size').fill('1');
      await modal.getByRole('button', { name: /^Create Scenario$/i }).click();
      await expect(modal).toBeHidden({ timeout: 15_000 });

      const row = page.locator('table tbody tr', { hasText: slug }).first();
      await expect(row).toBeVisible({ timeout: 10_000 });

      // 2. Refill pool and check out a lease
      await row.getByRole('button', { name: /^Refill$/i }).click();
      await expect(row.getByText(/1 avail/i)).toBeVisible({ timeout: 20_000 });

      await row.getByRole('button', { name: /^Checkout$/i }).click();
      const checkoutDialog = page.getByRole('dialog');
      await expect(checkoutDialog).toBeVisible({ timeout: 15_000 });
      await page.keyboard.press('Escape');
      await expect(checkoutDialog).toBeHidden();

      // 3. Inspect active lease on Leases tab and release it
      await page.getByRole('tab', { name: /Leases & Pool Items/i }).click();
      const leaseRow = page.locator('table tbody tr', { hasText: /Checked Out|CHECKED_OUT/i }).first();
      await expect(leaseRow).toBeVisible({ timeout: 10_000 });
      await leaseRow.getByRole('button', { name: /^Release$/i }).click();
      await expect(leaseRow).toBeHidden({ timeout: 15_000 });

      // 4. Delete scenario via UI (confirm inside StudioConfirmModal)
      await page.getByRole('tab', { name: /Scenarios & Pools/i }).click();
      await page.getByRole('button', { name: new RegExp(`Delete ${slug}`, 'i') }).click();
      const confirmDelete = page.getByRole('dialog');
      await expect(confirmDelete).toBeVisible();
      await confirmDelete.getByRole('button', { name: /^Delete/i }).click();
      await expect(page.locator('table tbody tr', { hasText: slug })).toHaveCount(0, { timeout: 10_000 });

      errors.assertZeroErrors();
    } finally {
      await deleteProjectIfExists(page, clonedName);
    }
  });

  test('validates webhook URLs (SSRF/scheme blocking) and runs full webhook CRUD lifecycle cleanly', async ({
    page,
  }) => {
    const errors = attachErrorCollectors(page, { ignoreConsolePatterns: [/status of (400|403|422)/] });
    await authenticateIfNeeded(page);

    const clonedName = uniqueTestName('e2e-hook');
    const hookUrl = `https://ci.example.com/hooks/${uniqueTestName('wh')}`;

    try {
      await cloneProjectViaApi(page, 'ecommerce-postgres', clonedName);
      await page.reload({ waitUntil: 'domcontentloaded' });
      await selectProject(page, clonedName);

      await navigateSection(page, 'Integrate');
      await page.getByRole('tab', { name: /^Webhooks$/i }).click();
      await expect(page.getByText(/Outbound Webhooks \(HMAC-SHA256\)/i)).toBeVisible({ timeout: 15_000 });

      // 1. Open Add Webhook StudioDrawer and verify submit is disabled until Endpoint URL is provided
      await page.getByRole('button', { name: /^Add Webhook$/i }).click();
      const hookDrawer = page.getByRole('dialog');
      await expect(hookDrawer).toBeVisible();
      const submitBtn = hookDrawer.getByRole('button', { name: /^Register Webhook$/i });
      await expect(submitBtn).toBeDisabled();

      // 2. Verify backend rejects invalid schemes, embedded credentials, and cloud metadata SSRF hosts
      const invalidCases: Array<{ url: string; allowedStatuses: number[] }> = [
        { url: 'ftp://ci.example.com/hook', allowedStatuses: [400, 422] },
        { url: 'https://user:pass@ci.example.com/hook', allowedStatuses: [400, 422] },
        { url: 'http://169.254.169.254/latest/meta-data/', allowedStatuses: [400, 403, 422] },
      ];
      for (const { url: badUrl, allowedStatuses } of invalidCases) {
        const badRes = await apiFetch(
          page,
          'POST',
          `/api/v1/projects/${encodeURIComponent(clonedName)}/webhooks`,
          { targetUrl: badUrl, events: ['run.completed'] }
        );
        expect(allowedStatuses, `Unexpected status ${badRes.status} for invalid webhook URL ${badUrl}`).toContain(
          badRes.status
        );
      }

      // 3. Register valid webhook via UI drawer and verify one-time signing secret reveal
      await hookDrawer.getByLabel('Endpoint URL').fill(hookUrl);
      await expect(submitBtn).toBeEnabled();
      await submitBtn.click();
      await expect(hookDrawer).toBeHidden({ timeout: 10_000 });

      await expect(page.getByText(/Copy your signing secret \(shown once\)/i)).toBeVisible({ timeout: 10_000 });
      await expect(page.locator('code', { hasText: /^whsec_/ }).first()).toBeVisible();

      const hookRow = page.locator('table tbody tr', { hasText: hookUrl }).first();
      await expect(hookRow).toBeVisible();

      // 4. Subsequent GET masks signing secret (never exposes full secret again)
      const listRes = await apiFetch<Array<{ webhookId: string; targetUrl: string; signingSecret: string }>>(
        page,
        'GET',
        `/api/v1/projects/${encodeURIComponent(clonedName)}/webhooks`
      );
      expect(listRes.status).toBe(200);
      const savedHook = (listRes.json ?? []).find((h) => h.targetUrl === hookUrl);
      expect(savedHook).toBeTruthy();
      expect(savedHook!.signingSecret).toMatch(/•|\*|…|\.\.\./);
      expect(savedHook!.signingSecret.length).toBeLessThan(24);

      // 5. Delete webhook via UI and confirm removal inside StudioConfirmModal
      await hookRow.getByRole('button', { name: /Delete webhook/i }).click();
      const confirmDelete = page.getByRole('dialog');
      await expect(confirmDelete).toBeVisible();
      await confirmDelete.getByRole('button', { name: /^Delete/i }).click();
      await expect(page.locator('table tbody tr', { hasText: hookUrl })).toHaveCount(0, { timeout: 10_000 });

      errors.assertZeroErrors();
    } finally {
      await deleteProjectIfExists(page, clonedName);
    }
  });
});
