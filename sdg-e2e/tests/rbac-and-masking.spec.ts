import { expect, type Page, test } from '@playwright/test';

const ADMIN_USER = process.env.SDG_E2E_USER ?? 'admin@sdg.local';
const DEMO_PASS = process.env.SDG_E2E_PASSWORD ?? 'sdg123';

async function readCsrfCookie(page: Page): Promise<string | null> {
  const cookies = await page.context().cookies();
  const xsrf = cookies.find((c) => c.name === 'XSRF-TOKEN');
  return xsrf ? decodeURIComponent(xsrf.value) : null;
}

async function loginAs(page: Page, email: string) {
  await page.goto('/', { waitUntil: 'domcontentloaded' });
  const authMe = await page.evaluate(async () => {
    const res = await fetch('/api/auth/me');
    return res.json();
  });

  if (authMe.authMode === 'none') {
    return 'none' as const;
  }

  if (authMe.authMode === 'dev') {
    const token = await readCsrfCookie(page);
    await page.evaluate(
      async ({ persona, csrf }) => {
        const headers: Record<string, string> = { 'Content-Type': 'application/json' };
        if (csrf) headers['X-XSRF-TOKEN'] = csrf;
        await fetch('/api/auth/dev-switch', {
          method: 'POST',
          headers,
          body: JSON.stringify({ persona }),
        });
      },
      { persona: email, csrf: token }
    );
    await page.reload({ waitUntil: 'domcontentloaded' });
    await page.getByRole('textbox', { name: 'Active project' }).waitFor({ state: 'visible', timeout: 15_000 });
    return 'dev' as const;
  }

  // OIDC mode: clear session via logout if signed in as someone else, then log in via Keycloak
  if (authMe.authenticated && authMe.user?.email?.toLowerCase() === email.toLowerCase()) {
    await page.getByRole('textbox', { name: 'Active project' }).waitFor({ state: 'visible', timeout: 15_000 });
    return 'oidc' as const;
  }

  if (authMe.authenticated) {
    const token = await readCsrfCookie(page);
    const logoutRes = await page.evaluate(async (csrf) => {
      const headers: Record<string, string> = {};
      if (csrf) headers['X-XSRF-TOKEN'] = csrf;
      const res = await fetch('/api/auth/logout', { method: 'POST', headers });
      return res.json();
    }, token);
    if (logoutRes.endSessionUrl) {
      await page.goto(logoutRes.endSessionUrl, { waitUntil: 'domcontentloaded' });
    }
    await page.context().clearCookies();
    await page.goto('/', { waitUntil: 'domcontentloaded' });
  }

  const signInBtn = page.getByRole('link', { name: /Sign in with/i });
  await signInBtn.waitFor({ state: 'visible', timeout: 15_000 });
  await signInBtn.click();
  await page.locator('#username').waitFor({ state: 'visible', timeout: 15_000 });
  await page.locator('#username').fill(email);
  await page.locator('#password').fill(DEMO_PASS);
  await page.locator('#kc-login').click();
  await page.getByRole('textbox', { name: 'Active project' }).waitFor({ state: 'visible', timeout: 25_000 });
  return 'oidc' as const;
}

async function apiWriteStatus(page: Page, method: string, url: string, body?: unknown): Promise<number> {
  const csrf = await readCsrfCookie(page);
  return page.evaluate(
    async ({ m, u, b, token }) => {
      const headers: Record<string, string> = { 'Content-Type': 'application/json' };
      if (token) headers['X-XSRF-TOKEN'] = token;
      const res = await fetch(u, {
        method: m,
        headers,
        body: b !== undefined ? JSON.stringify(b) : undefined,
      });
      return res.status;
    },
    { m: method, u: url, b: body, token: csrf }
  );
}

test.describe('Copy & Mask Wizard & RBAC Negative Security Boundaries', () => {
  test('walks Copy & Mask wizard Steps 1 and 2 with secret-ref guidance and zero errors', async ({ page }) => {
    const consoleErrors: string[] = [];
    const pageErrors: string[] = [];
    page.on('console', (msg) => {
      if (msg.type() === 'error') consoleErrors.push(msg.text());
    });
    page.on('pageerror', (err) => pageErrors.push(String(err)));

    await loginAs(page, ADMIN_USER);
    await page.locator('nav').getByText('Migrate', { exact: true }).click();
    await expect(page.getByText(/Copy & Mask/i).first()).toBeVisible();
    await expect(page.getByPlaceholder(/env:|secret ref|Memory only/i).first()).toBeVisible();

    // Advance to Step 2 (PII Masking Policy)
    const step2Btn = page.getByRole('button', { name: /2\.\s*PII Masking|Next: Configure Masking|Masking Policy/i }).first();
    if (await step2Btn.isVisible()) {
      await step2Btn.click();
      await expect(page.getByText(/Auto-Detect PII|PII Masking|Mask Strategy/i).first()).toBeVisible({ timeout: 10_000 });
    }

    expect(pageErrors).toEqual([]);
    expect(consoleErrors).toEqual([]);
  });

  test('enforces VIEWER and RUNNER RBAC lockouts in both UI and API PEP', async ({ page }) => {
    const mode = await loginAs(page, 'auditor@sdg.local');
    test.skip(mode === 'none', 'RBAC enforcement tests require dev or oidc auth mode');

    try {
      // VIEWER: sees read-only banner and is blocked (403) from mutating config, executing runs, or reading Admin Portal
      await expect(page.getByText(/read-only/i)).toBeVisible({ timeout: 15_000 });
      const activeProject = await page.getByRole('textbox', { name: 'Active project' }).inputValue();
      const projectSlug = activeProject.replace(/\s*\(Sample\)\s*$/i, '').trim();

      const viewerSaveStatus = await apiWriteStatus(page, 'PUT', `/api/workspaces/${encodeURIComponent(projectSlug)}/config`, {
        name: projectSlug,
        dialect: 'POSTGRESQL',
      });
      expect(viewerSaveStatus).toBe(403);

      const viewerRunStatus = await apiWriteStatus(page, 'POST', `/api/workspaces/${encodeURIComponent(projectSlug)}/generate`, {
        formats: ['SQL'],
      });
      expect(viewerRunStatus).toBe(403);

      const viewerAdminStatus = await page.evaluate(async () => (await fetch('/api/admin/summary')).status);
      expect(viewerAdminStatus).toBe(403);

      // RUNNER: sees RUNNER banner, can inspect runs (200), but is blocked (403) from editing config/weakening PII masks
      await loginAs(page, 'qa@sdg.local');
      await expect(page.getByText(/RUNNER/i).first()).toBeVisible({ timeout: 15_000 });
      const runnerProject = (await page.getByRole('textbox', { name: 'Active project' }).inputValue())
        .replace(/\s*\(Sample\)\s*$/i, '')
        .trim();

      const runnerRunsStatus = await page.evaluate(
        async (p) => (await fetch(`/api/workspaces/${encodeURIComponent(p)}/runs`)).status,
        runnerProject
      );
      expect(runnerRunsStatus).toBe(200);

      const runnerSaveStatus = await apiWriteStatus(page, 'PUT', `/api/workspaces/${encodeURIComponent(runnerProject)}/config`, {
        name: runnerProject,
        dialect: 'POSTGRESQL',
      });
      expect(runnerSaveStatus).toBe(403);
    } finally {
      await loginAs(page, ADMIN_USER);
    }
  });
});
