import AxeBuilder from '@axe-core/playwright';
import { expect, type Page } from '@playwright/test';

export const ADMIN_USER = process.env.SDG_E2E_USER ?? 'admin@sdg.local';
export const DEMO_PASS = process.env.SDG_E2E_PASSWORD ?? 'sdg123';

export const WCAG_22_AA_TAGS = ['wcag2a', 'wcag2aa', 'wcag21a', 'wcag21aa', 'wcag22aa'];

export type AuthMode = 'none' | 'dev' | 'oidc';

export interface ErrorCollector {
  consoleErrors: string[];
  pageErrors: string[];
  assertZeroErrors: () => void;
}

/**
 * Attaches listeners for uncaught page errors and console.error messages.
 * Optionally ignores specific expected network-403/400 console messages during negative security tests.
 */
export function attachErrorCollectors(page: Page, options?: { ignoreConsolePatterns?: RegExp[] }): ErrorCollector {
  const consoleErrors: string[] = [];
  const pageErrors: string[] = [];
  const ignore = options?.ignoreConsolePatterns ?? [];

  page.on('console', (msg) => {
    if (msg.type() !== 'error') return;
    const text = msg.text();
    if (ignore.some((re) => re.test(text))) return;
    consoleErrors.push(text);
  });

  page.on('pageerror', (err) => {
    pageErrors.push(String(err));
  });

  return {
    consoleErrors,
    pageErrors,
    assertZeroErrors() {
      expect(pageErrors, `Uncaught page errors:\n${pageErrors.join('\n')}`).toEqual([]);
      expect(consoleErrors, `Console errors:\n${consoleErrors.join('\n')}`).toEqual([]);
    },
  };
}

export async function readCsrfCookie(page: Page): Promise<string | null> {
  const cookies = await page.context().cookies();
  const xsrf = cookies.find((c) => c.name === 'XSRF-TOKEN');
  return xsrf ? decodeURIComponent(xsrf.value) : null;
}

export interface ApiFetchResult<T = unknown> {
  status: number;
  ok: boolean;
  text: string;
  json: T | null;
  headers: Record<string, string>;
}

/**
 * Performs an authenticated, CSRF-aware fetch inside the current browser page context.
 */
export async function apiFetch<T = unknown>(
  page: Page,
  method: string,
  url: string,
  body?: unknown,
  extraHeaders?: Record<string, string>
): Promise<ApiFetchResult<T>> {
  const csrf = await readCsrfCookie(page);
  return page.evaluate(
    async ({ m, u, b, token, extra }) => {
      const headers: Record<string, string> = { ...(extra ?? {}) };
      const isStringBody = typeof b === 'string';
      if (b !== undefined && !headers['Content-Type']) {
        headers['Content-Type'] = isStringBody ? 'text/plain' : 'application/json';
      }
      if (token && !['GET', 'HEAD', 'OPTIONS'].includes(m.toUpperCase())) {
        headers['X-XSRF-TOKEN'] = token;
      }
      const res = await fetch(u, {
        method: m,
        headers,
        body: b === undefined ? undefined : isStringBody ? b : JSON.stringify(b),
      });
      const text = await res.text();
      let parsed: unknown = null;
      try {
        parsed = text ? JSON.parse(text) : null;
      } catch {
        parsed = null;
      }
      const resHeaders: Record<string, string> = {};
      res.headers.forEach((v, k) => {
        resHeaders[k.toLowerCase()] = v;
      });
      return { status: res.status, ok: res.ok, text, json: parsed, headers: resHeaders };
    },
    { m: method, u: url, b: body, token: csrf, extra: extraHeaders }
  ) as Promise<ApiFetchResult<T>>;
}

export async function apiWriteStatus(page: Page, method: string, url: string, body?: unknown): Promise<number> {
  const res = await apiFetch(page, method, url, body);
  return res.status;
}

/**
 * Authenticates as the specified persona in either `dev` (via /api/auth/dev-switch)
 * or `oidc` (via Keycloak sign-in form) mode, and handles `none` mode transparently.
 */
export async function switchPersona(page: Page, email: string): Promise<AuthMode> {
  await page.goto('/', { waitUntil: 'domcontentloaded' });
  const authMe = await page.evaluate(async () => {
    const res = await fetch('/api/auth/me');
    return res.json();
  });

  if (authMe.authMode === 'none') {
    await page.getByRole('textbox', { name: 'Active project' }).waitFor({ state: 'visible', timeout: 15_000 });
    return 'none';
  }

  if (authMe.authMode === 'dev') {
    const currentEmail = String(authMe.user?.email ?? '').toLowerCase();
    if (currentEmail !== email.toLowerCase()) {
      const token = await readCsrfCookie(page);
      await page.evaluate(
        async ({ persona, csrf }) => {
          const headers: Record<string, string> = { 'Content-Type': 'application/json' };
          if (csrf) headers['X-XSRF-TOKEN'] = csrf;
          const res = await fetch('/api/auth/dev-switch', {
            method: 'POST',
            headers,
            body: JSON.stringify({ persona }),
          });
          if (!res.ok) {
            throw new Error(`dev-switch failed (${res.status}): ${await res.text()}`);
          }
        },
        { persona: email, csrf: token }
      );
      await page.reload({ waitUntil: 'domcontentloaded' });
    }
    await page.getByRole('textbox', { name: 'Active project' }).waitFor({ state: 'visible', timeout: 15_000 });
    return 'dev';
  }

  // OIDC mode
  if (authMe.authenticated && String(authMe.user?.email ?? '').toLowerCase() === email.toLowerCase()) {
    await page.getByRole('textbox', { name: 'Active project' }).waitFor({ state: 'visible', timeout: 15_000 });
    return 'oidc';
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
  return 'oidc';
}

/**
 * Ensures the browser session is authenticated as the default Admin persona in both
 * `dev` and `oidc` modes (and passes through cleanly in `none` mode).
 */
export async function authenticateIfNeeded(page: Page): Promise<AuthMode> {
  return switchPersona(page, ADMIN_USER);
}

/**
 * Selects a project from the header `Active project` combobox.
 */
export async function selectProject(page: Page, projectLabel: string): Promise<void> {
  const projectInput = page.getByRole('textbox', { name: 'Active project' });
  await expect(projectInput).toBeVisible({ timeout: 15_000 });
  const current = await projectInput.inputValue();
  if (current.toLowerCase().includes(projectLabel.toLowerCase())) return;
  await projectInput.click();
  const option = page.getByRole('option', { name: new RegExp(projectLabel, 'i') }).first();
  await expect(option).toBeVisible({ timeout: 10_000 });
  await option.click();
  await expect(projectInput).toHaveValue(new RegExp(projectLabel, 'i'), { timeout: 15_000 });
  await page.waitForTimeout(300);
}

/**
 * Navigates to a sidebar section (`Schema`, `Graph`, `Rules`, `Rules & Gates`, `Templates`,
 * `Integrate`, `Runs`, `Generate`, `Migrate`, `Copy & Mask`, `Vending`, `Settings`).
 */
export async function navigateSection(
  page: Page,
  sectionLabel:
    | 'Schema'
    | 'Graph'
    | 'Rules'
    | 'Rules & Gates'
    | 'Templates'
    | 'Quality Gates'
    | 'Integrate'
    | 'Runs'
    | 'Generate'
    | 'Migrate'
    | 'Copy & Mask'
    | 'Vending'
    | 'Settings'
): Promise<void> {
  const testIdMap: Record<string, string> = {
    Schema: 'nav-sources',
    Graph: 'nav-diagram',
    Rules: 'nav-business-rules',
    'Rules & Gates': 'nav-business-rules',
    Templates: 'nav-business-rules',
    'Quality Gates': 'nav-business-rules',
    Runs: 'nav-runs',
    Generate: 'nav-runs',
    Migrate: 'nav-copy-mask',
    'Copy & Mask': 'nav-copy-mask',
    Vending: 'nav-vending',
    Integrate: 'nav-yaml',
    Settings: 'nav-settings',
  };
  await page.getByTestId(testIdMap[sectionLabel]).click();
  if (sectionLabel === 'Rules') {
    const rulesTab = page.getByRole('tab', { name: /Cross-Table Rules/i });
    if (await rulesTab.isVisible().catch(() => false)) {
      await rulesTab.click();
    }
  } else if (sectionLabel === 'Templates') {
    const tplTab = page.getByRole('tab', { name: /Column Templates/i });
    await expect(tplTab).toBeVisible({ timeout: 10_000 });
    await tplTab.click();
  } else if (sectionLabel === 'Quality Gates') {
    const gatesTab = page.getByRole('tab', { name: /Quality Gates/i });
    await expect(gatesTab).toBeVisible({ timeout: 10_000 });
    await gatesTab.click();
  }
}

/**
 * Opens the Create New Project modal via the consolidated Header `Project options` menu.
 */
export async function openNewProjectModal(page: Page): Promise<void> {
  await page.getByRole('button', { name: 'Project options' }).click();
  await page.getByRole('menuitem', { name: /^New Project$/i }).click();
}

/**
 * Opens a schema accelerator action from the Schema Hub `Accelerate` menu.
 */
export async function openSchemaAccelerator(page: Page, itemName: RegExp): Promise<void> {
  await page.getByRole('button', { name: 'Accelerate' }).click();
  await page.getByRole('menuitem', { name: itemName }).click();
}

export function uniqueTestName(prefix: string): string {
  const rand = Math.random().toString(36).slice(2, 6);
  return `${prefix}-${Date.now().toString(36)}-${rand}`.toLowerCase();
}

/**
 * Clones an existing project via API and reloads workspace state so the new clone is selectable.
 */
export async function cloneProjectViaApi(page: Page, sourceName: string, targetName: string): Promise<void> {
  const res = await apiFetch(page, 'POST', `/api/v1/projects/${encodeURIComponent(sourceName)}/clone`, {
    targetName,
  });
  expect(res.status, `Clone ${sourceName} -> ${targetName} failed: ${res.text}`).toBeGreaterThanOrEqual(200);
  expect(res.status).toBeLessThan(300);
}

/**
 * Deletes a test project via API if it exists (idempotent cleanup for `finally` blocks).
 */
export async function deleteProjectIfExists(page: Page, name: string): Promise<void> {
  try {
    await apiFetch(page, 'DELETE', `/api/v1/projects/${encodeURIComponent(name)}`);
  } catch {
    // Ignore cleanup errors if page already navigated or project was already deleted
  }
}

/**
 * Runs an axe-core WCAG 2.2 AA audit on the current page and returns formatted violation strings
 * for any critical or serious issues.
 */
export async function collectBlockingWcag22Violations(
  page: Page,
  surfaceName: string,
  options?: { exclude?: string[] }
): Promise<string[]> {
  // Wait for any open modal/drawer CSS enter transition to reach full opacity (1.0) so axe measures final colors
  await expect
    .poll(
      () =>
        page.evaluate(() => {
          const dialogs = Array.from(
            document.querySelectorAll<HTMLElement>('[role="dialog"], .mantine-Modal-content, .mantine-Drawer-content')
          );
          return dialogs.every((el) => {
            const style = window.getComputedStyle(el);
            return (
              style.display === 'none' || style.visibility === 'hidden' || Number.parseFloat(style.opacity) >= 0.99
            );
          });
        }),
      { timeout: 2_000, intervals: [50, 100, 150] }
    )
    .toBe(true);
  await page.evaluate(async () => {
    const finite = document
      .getAnimations()
      .filter((a) => a.playState === 'running' && a.effect?.getComputedTiming().iterations !== Number.POSITIVE_INFINITY);
    if (finite.length === 0) return;
    await Promise.race([
      Promise.allSettled(finite.map((a) => a.finished)),
      new Promise((resolve) => setTimeout(resolve, 400)),
    ]);
  });

  let builder = new AxeBuilder({ page })
    .withTags(WCAG_22_AA_TAGS)
    // React Flow internal SVG canvas handles/edges & CodeMirror 6 internal editor DOM are third-party primitives
    .exclude('.react-flow__renderer')
    .exclude('.cm-editor');

  for (const selector of options?.exclude ?? []) {
    builder = builder.exclude(selector);
  }

  const results = await builder.analyze();
  const blocking = results.violations.filter((v) => v.impact === 'critical' || v.impact === 'serious');
  return blocking.map((v) => {
    const sampleNodes = v.nodes
      .slice(0, 4)
      .map((n) => `${n.target.join(' ')} :: ${n.failureSummary?.replace(/\s+/g, ' ').slice(0, 140) ?? ''}`)
      .join('\n    ');
    return `${surfaceName} -> [${v.impact}] ${v.id} (${v.nodes.length} node(s)): ${v.help}\n    ${sampleNodes}`;
  });
}

/**
 * Convenience assertion wrapper around `collectBlockingWcag22Violations`.
 */
export async function assertNoCriticalAxeViolations(
  page: Page,
  surfaceName: string,
  options?: { exclude?: string[] }
): Promise<void> {
  const violations = await collectBlockingWcag22Violations(page, surfaceName, options);
  expect(violations, `Blocking WCAG 2.2 AA violations on ${surfaceName}:\n\n${violations.join('\n\n')}`).toEqual([]);
}

/**
 * Sets Mantine color scheme cleanly to 'light' or 'dark' via the consolidated Header account & appearance menu.
 */
export async function setColorScheme(page: Page, desired: 'light' | 'dark'): Promise<void> {
  const current = await page.evaluate(() => document.documentElement.getAttribute('data-mantine-color-scheme'));
  if (current === desired) return;
  await page.getByTestId('account-menu-trigger').click();
  await page.getByRole('menuitem', { name: /Toggle theme/i }).click();
  await expect
    .poll(() => page.evaluate(() => document.documentElement.getAttribute('data-mantine-color-scheme')), {
      timeout: 5_000,
    })
    .toBe(desired);
}

/**
 * Platform-independent Command Palette shortcut (`Control+k` is handled on all platforms alongside `Meta+k`).
 */
export function commandPaletteShortcut(): string {
  return process.platform === 'darwin' ? 'Meta+k' : 'Control+k';
}
