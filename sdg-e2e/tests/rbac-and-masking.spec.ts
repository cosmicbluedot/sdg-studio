import { expect, test } from '@playwright/test';
import {
  ADMIN_USER,
  apiFetch,
  apiWriteStatus,
  attachErrorCollectors,
  navigateSection,
  selectProject,
  switchPersona,
} from './helpers';

test.describe('RBAC Persona Switching, Security Boundaries & Admin Portal', () => {
  test('enforces VIEWER read-only lockouts across UI surfaces and API PEP', async ({ page }) => {
    const errors = attachErrorCollectors(page, { ignoreConsolePatterns: [/status of 403/] });
    const mode = await switchPersona(page, 'auditor@sdg.local');
    test.skip(mode === 'none', 'RBAC enforcement tests require dev or oidc auth mode');

    try {
      // Read-only banner visible & project creation hidden
      await expect(page.getByText(/read-only/i)).toBeVisible({ timeout: 15_000 });
      await expect(page.getByRole('button', { name: /^New Project$/i })).toBeHidden();
      const projectOptionsBtn = page.getByRole('button', { name: 'Project options' });
      if (await projectOptionsBtn.isVisible()) {
        await projectOptionsBtn.click();
        await expect(page.getByRole('menuitem', { name: /^New Project$/i })).toBeHidden();
        await page.keyboard.press('Escape');
      }

      const activeProject = await page.getByRole('textbox', { name: 'Active project' }).inputValue();
      const projectSlug = activeProject.replace(/\s*\(Sample\)\s*$/i, '').trim();

      // Runs view disables execution for VIEWER
      await navigateSection(page, 'Runs');
      await expect(page.getByRole('button', { name: /^Run Generator$/i })).toBeDisabled();

      // Migrate view shows strictly read-only PII policy table
      await navigateSection(page, 'Migrate');
      await expect(page.getByText(/Saved PII Masking Policy \(Read-Only\)/i)).toBeVisible();

      // API PEP strictly returns 403 on write, run, webhook, and admin endpoints
      expect(
        await apiWriteStatus(page, 'PUT', `/api/v1/projects/${encodeURIComponent(projectSlug)}/config`, {
          name: projectSlug,
          dialect: 'POSTGRESQL',
        })
      ).toBe(403);

      expect(
        await apiWriteStatus(page, 'POST', `/api/v1/projects/${encodeURIComponent(projectSlug)}/runs`, {
          formats: ['SQL'],
        })
      ).toBe(403);

      expect(
        await apiWriteStatus(page, 'POST', `/api/v1/projects/${encodeURIComponent(projectSlug)}/webhooks`, {
          targetUrl: 'https://ci.example.com/viewer-blocked',
          events: ['run.completed'],
        })
      ).toBe(403);

      expect((await apiFetch(page, 'GET', '/api/admin/summary')).status).toBe(403);

      errors.assertZeroErrors();
    } finally {
      await switchPersona(page, ADMIN_USER);
    }
  });

  test('enforces RUNNER and EDITOR RBAC boundaries in UI and API PEP', async ({ page }) => {
    const errors = attachErrorCollectors(page, { ignoreConsolePatterns: [/status of 403/] });
    const mode = await switchPersona(page, 'qa@sdg.local');
    test.skip(mode === 'none', 'RBAC enforcement tests require dev or oidc auth mode');

    try {
      // RUNNER: sees RUNNER banner, can list/trigger runs, but blocked from editing schema or opening Admin Portal
      await expect(page.getByText(/RUNNER/i).first()).toBeVisible({ timeout: 15_000 });
      const runnerProject = (await page.getByRole('textbox', { name: 'Active project' }).inputValue())
        .replace(/\s*\(Sample\)\s*$/i, '')
        .trim();

      await navigateSection(page, 'Runs');
      await expect(page.getByRole('button', { name: /^Run Generator$/i })).toBeEnabled();

      expect((await apiFetch(page, 'GET', `/api/v1/projects/${encodeURIComponent(runnerProject)}/runs`)).status).toBe(
        200
      );
      expect(
        await apiWriteStatus(page, 'PUT', `/api/v1/projects/${encodeURIComponent(runnerProject)}/config`, {
          name: runnerProject,
          dialect: 'POSTGRESQL',
        })
      ).toBe(403);
      expect((await apiFetch(page, 'GET', '/api/admin/summary')).status).toBe(403);

      // EDITOR: can edit rules/schema (no read-only/RUNNER banner), still blocked from Admin Portal & project deletion
      await switchPersona(page, 'dev@sdg.local');
      await expect(page.getByText(/read-only/i)).toBeHidden();
      await navigateSection(page, 'Rules');
      await expect(page.getByRole('button', { name: /New Business Rule/i })).toBeVisible();

      const editorProject = (await page.getByRole('textbox', { name: 'Active project' }).inputValue())
        .replace(/\s*\(Sample\)\s*$/i, '')
        .trim();
      expect((await apiFetch(page, 'GET', '/api/admin/summary')).status).toBe(403);
      expect(await apiWriteStatus(page, 'DELETE', `/api/v1/projects/${encodeURIComponent(editorProject)}`)).toBe(403);

      errors.assertZeroErrors();
    } finally {
      await switchPersona(page, ADMIN_USER);
    }
  });

  test('switches dev personas via header menu and inspects all 5 Admin Portal tabs as APP_ADMIN', async ({ page }) => {
    const errors = attachErrorCollectors(page);
    const mode = await switchPersona(page, ADMIN_USER);
    test.skip(mode === 'none', 'Admin Portal requires dev or oidc auth mode');

    try {
      // Select a project accessible to Sam Developer before switching via dev menu
      await selectProject(page, 'ecommerce-postgres');

      // In dev mode, verify UI persona switcher menu lists all roles and switches cleanly
      if (mode === 'dev') {
        await page.getByRole('button', { name: /Alex Admin/i }).click();
        await expect(page.getByText('Switch Dev Persona', { exact: false })).toBeVisible();
        await expect(page.getByRole('menuitem', { name: /Sam Developer/i })).toBeVisible();
        await expect(page.getByRole('menuitem', { name: /Jordan QA/i })).toBeVisible();
        await expect(page.getByRole('menuitem', { name: /Morgan Auditor/i })).toBeVisible();

        // Switch via UI menu to Sam Developer and back to Alex Admin
        await page.getByRole('menuitem', { name: /Sam Developer/i }).click();
        await expect(page.getByRole('button', { name: /Sam Developer/i })).toBeVisible({ timeout: 15_000 });

        await page.getByRole('button', { name: /Sam Developer/i }).click();
        await page.getByRole('menuitem', { name: /Alex Admin/i }).click();
        await expect(page.getByRole('button', { name: /Alex Admin/i })).toBeVisible({ timeout: 15_000 });
      }

      // Open Platform Admin Portal and verify all 5 tabs render cleanly
      await page.getByRole('button', { name: /Alex Admin/i }).click();
      await page.getByRole('menuitem', { name: /Platform Admin Portal|Project Admin Portal/i }).click();
      await expect(page.getByRole('heading', { name: /Platform Admin Portal/i })).toBeVisible({ timeout: 15_000 });

      // Tab 1: Projects
      await page.getByRole('tab', { name: /All Projects/i }).click();
      await expect(page.getByText('banking-db2-zos').first()).toBeVisible({ timeout: 10_000 });

      // Tab 2: Teams & Groups
      await page.getByRole('tab', { name: /Teams & Groups/i }).click();
      await expect(page.getByRole('button', { name: /Create Team|New Team/i }).first()).toBeVisible({
        timeout: 10_000,
      });

      // Tab 3: Users & App Admins
      await page.getByRole('tab', { name: /Users & App Admins/i }).click();
      await expect(page.getByText('admin@sdg.local').first()).toBeVisible({ timeout: 10_000 });

      // Tab 4: Global Audit Log
      await page.getByRole('tab', { name: /Audit Log/i }).click();
      await expect(page.getByPlaceholder(/Search actor, project, or action/i)).toBeVisible({ timeout: 10_000 });
      await expect(page.getByRole('columnheader', { name: 'Event' })).toBeVisible();

      // Tab 5: CI/CD API Tokens
      await page.getByRole('tab', { name: /CI\/CD API Tokens/i }).click();
      await expect(page.getByRole('button', { name: /Create.*Token|Generate.*Token/i }).first()).toBeVisible({
        timeout: 10_000,
      });

      // Role Guide Drawer
      await page.getByRole('button', { name: /^Role Guide$/i }).click();
      await expect(page.getByText(/RBAC Role Permissions Guide/i)).toBeVisible();
      await page.keyboard.press('Escape');

      errors.assertZeroErrors();
    } finally {
      await switchPersona(page, ADMIN_USER);
    }
  });
});
