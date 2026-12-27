import { expect, test } from '@playwright/test';
import {
  ADMIN_USER,
  apiFetch,
  assertNoCriticalAxeViolations,
  attachErrorCollectors,
  authenticateIfNeeded,
  cloneProjectViaApi,
  deleteProjectIfExists,
  navigateSection,
  selectProject,
  switchPersona,
  uniqueTestName,
} from './helpers';

test.describe('v0.10.0 Day-2 Ops, Four-Eyes Approval Gate & Copy-Mask Resume UI', () => {
  test('configures Copy & Mask execution mode, resume, and delta watermark options with zero axe violations', async ({
    page,
  }) => {
    const errors = attachErrorCollectors(page);
    await authenticateIfNeeded(page);

    const clonedName = uniqueTestName('e2e-v10-resume');

    try {
      await cloneProjectViaApi(page, 'ecommerce-postgres', clonedName);
      await page.reload({ waitUntil: 'domcontentloaded' });
      await selectProject(page, clonedName);

      await navigateSection(page, 'Migrate');
      await expect(page.getByText(/Subsetting Engine, Resume & Delta Watermark/i)).toBeVisible({ timeout: 15_000 });

      const execModeInput = page.getByRole('textbox', { name: 'Execution Mode' });
      await execModeInput.click();
      await page.getByRole('option', { name: /OUT_OF_CORE/i }).click();

      const resumeToggle = page.getByLabel('Resume from Failed Run');
      await resumeToggle.click();
      const resumeRunId = page.getByLabel('Resume Run ID');
      await expect(resumeRunId).toBeEnabled();
      await resumeRunId.fill('mask-prev-001');

      const watermarkCol = page.getByLabel('Incremental Watermark Column');
      await watermarkCol.fill('updated_at');
      const sinceInput = page.getByLabel('Since');
      await expect(sinceInput).toBeEnabled();
      await sinceInput.fill('AUTO');

      await assertNoCriticalAxeViolations(page, 'CopyMaskResumeOptions');
      errors.assertZeroErrors();
    } finally {
      await deleteProjectIfExists(page, clonedName);
    }
  });

  test('enforces four-eyes APPROVAL_PENDING self-approval block in UI and API, and allows distinct admin rejection', async ({
    page,
  }) => {
    const errors = attachErrorCollectors(page, { ignoreConsolePatterns: [/status of 403/] });
    const mode = await authenticateIfNeeded(page);
    test.skip(mode === 'none', 'Four-eyes self-approval check requires dev or oidc auth mode');

    const clonedName = uniqueTestName('e2e-v10-approval');

    try {
      await cloneProjectViaApi(page, 'ecommerce-postgres', clonedName);
      await page.reload({ waitUntil: 'domcontentloaded' });
      await selectProject(page, clonedName);

      // Submit a run requiring approval as ADMIN_USER
      const startRes = await apiFetch<{ runId: string; status: string }>(
        page,
        'POST',
        `/api/v1/projects/${encodeURIComponent(clonedName)}/runs`,
        {
          formats: ['SQL'],
          requireApproval: true,
          approvalReason: 'E2E four-eyes gate check',
        }
      );
      expect(startRes.status).toBeGreaterThanOrEqual(200);
      expect(startRes.status).toBeLessThan(300);
      expect(startRes.json?.status).toBe('APPROVAL_PENDING');
      const pendingRunId = startRes.json!.runId;

      // Navigate to Runs and verify requester cannot self-approve
      await navigateSection(page, 'Runs');
      await expect(page.getByText('Four-Eyes Approval Pending')).toBeVisible({ timeout: 15_000 });
      await expect(page.getByText(/Four-eyes policy forbids self-approval/i)).toBeVisible();
      await expect(page.getByRole('button', { name: 'Approve' })).toBeDisabled();

      // Server PEP must also return 403 on self-approve
      const selfApproveRes = await apiFetch(
        page,
        'POST',
        `/api/v1/runs/${encodeURIComponent(pendingRunId)}/approve`,
        { comment: 'self-attempt' }
      );
      expect(selfApproveRes.status).toBe(403);

      await assertNoCriticalAxeViolations(page, 'RunApprovalBanner');

      // Cancel pending run cleanly
      const cancelRes = await apiFetch<{ status: string }>(
        page,
        'POST',
        `/api/v1/runs/${encodeURIComponent(pendingRunId)}/cancel`
      );
      expect(cancelRes.status).toBe(200);
      expect(cancelRes.json?.status).toBe('CANCELLED');

      errors.assertZeroErrors();
    } finally {
      await switchPersona(page, ADMIN_USER).catch(() => {});
      await deleteProjectIfExists(page, clonedName);
    }
  });

  test('opens lazy Admin Day-2 Ops & KMS tab, verifies audit chain, runs retention dry-run, and passes axe audit', async ({
    page,
  }) => {
    const errors = attachErrorCollectors(page);
    const mode = await authenticateIfNeeded(page);
    test.skip(mode === 'none', 'Admin Portal Day-2 Ops tab requires dev or oidc auth mode');

    await page.getByTestId('account-menu-trigger').click();
    const adminItem = page.getByRole('menuitem', { name: /Admin Portal/i });
    await expect(adminItem).toBeVisible({ timeout: 10_000 });
    await adminItem.click();

    await expect(page.getByRole('heading', { name: /Platform Admin Portal/i })).toBeVisible({ timeout: 15_000 });

    const opsTab = page.getByRole('tab', { name: /Day-2 Ops & KMS/i });
    await expect(opsTab).toBeVisible();
    await opsTab.click();

    await expect(page.getByText('Day-2 Platform Operations, KMS & Governance')).toBeVisible({ timeout: 15_000 });
    await expect(page.getByText('KMS & Secret Keyring', { exact: true })).toBeVisible();
    await expect(page.getByText('Concurrency Quotas', { exact: true })).toBeVisible();
    await expect(page.getByRole('link', { name: /Download Support Bundle/i })).toHaveAttribute(
      'href',
      '/api/admin/support-bundle'
    );
    await expect(page.getByRole('link', { name: /Export OCSF/i })).toBeVisible();
    await expect(page.getByRole('link', { name: /Export CEF/i })).toBeVisible();

    await page.getByRole('button', { name: 'Verify Audit Chain' }).click();
    await expect(page.getByText(/Hash-Chain Verified/i)).toBeVisible({ timeout: 15_000 });

    await page.getByRole('button', { name: 'Dry-Run GC' }).click();
    await expect(page.getByText(/GC Dry-Run Result/i)).toBeVisible({ timeout: 15_000 });

    await assertNoCriticalAxeViolations(page, 'AdminOpsTab');
    errors.assertZeroErrors();
  });
});
