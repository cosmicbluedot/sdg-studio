import { expect, test } from '@playwright/test';
import {
  apiFetch,
  assertNoCriticalAxeViolations,
  attachErrorCollectors,
  authenticateIfNeeded,
  cloneProjectViaApi,
  deleteProjectIfExists,
  navigateSection,
  openNewProjectModal,
  selectProject,
  uniqueTestName,
} from './helpers';

const DBT_MANIFEST_SAMPLE = JSON.stringify(
  {
    nodes: {
      'model.analytics.customers': {
        resource_type: 'model',
        name: 'customers',
        schema: 'analytics',
        columns: {
          customer_id: { name: 'customer_id', data_type: 'BIGINT' },
          segment_score: { name: 'segment_score', data_type: 'DOUBLE' },
          lifetime_spend: { name: 'lifetime_spend', data_type: 'DOUBLE' },
        },
      },
      'model.analytics.orders': {
        resource_type: 'model',
        name: 'orders',
        schema: 'analytics',
        columns: {
          order_id: { name: 'order_id', data_type: 'BIGINT' },
          customer_id: { name: 'customer_id', data_type: 'BIGINT' },
          amount: { name: 'amount', data_type: 'DOUBLE' },
          quantity: { name: 'quantity', data_type: 'INTEGER' },
        },
      },
    },
  },
  null,
  2
);

test.describe('v0.11.0 Tier-A Dialects, dbt Schema Import, Warehouse DDL & Correlation Heatmap', () => {
  test('creates a DuckDB project, imports a dbt manifest.json schema, previews Warehouse DDL, and passes axe WCAG 2.2 AA', async ({
    page,
  }) => {
    const errors = attachErrorCollectors(page);
    await authenticateIfNeeded(page);

    const projectName = uniqueTestName('e2e-v11-duck');

    try {
      await openNewProjectModal(page);
      const newProjDialog = page.getByRole('dialog');
      await expect(newProjDialog).toBeVisible();
      await newProjDialog.getByLabel('Project Name').fill(projectName);

      const dialectInput = newProjDialog.getByRole('textbox', { name: /Primary SQL Dialect/i });
      await dialectInput.click();
      await page.getByRole('option', { name: /^DuckDB$/i }).click();

      await newProjDialog.getByRole('button', { name: 'Create Project' }).click();
      await expect(newProjDialog).toBeHidden({ timeout: 15_000 });

      await expect(page.getByText('DuckDB', { exact: true }).first()).toBeVisible({ timeout: 15_000 });

      // Upload dbt manifest.json via UploadDdlModal
      const onboarding = page.getByTestId('day0-onboarding');
      await onboarding.getByRole('button', { name: 'Upload DDL' }).click();
      const ddlDialog = page.getByRole('dialog');
      await expect(ddlDialog).toBeVisible();

      await ddlDialog.getByText('dbt manifest', { exact: true }).click();
      await expect(ddlDialog.getByLabel('Or paste DDL as filename')).toHaveValue('manifest.json');
      await ddlDialog.getByLabel(/Schema Definition/i).fill(DBT_MANIFEST_SAMPLE);
      await ddlDialog.getByRole('button', { name: /Parse & Save DDL/i }).click();
      await expect(ddlDialog).toBeHidden({ timeout: 15_000 });

      await expect(page.getByText('customers', { exact: true }).first()).toBeVisible({ timeout: 15_000 });
      await expect(page.getByText('orders', { exact: true }).first()).toBeVisible();

      // Open Runs -> Warehouse DDL generator for Snowflake & Databricks
      await navigateSection(page, 'Runs');
      await page.getByRole('button', { name: 'Warehouse DDL' }).click();
      const whDialog = page.getByRole('dialog');
      await expect(whDialog).toBeVisible();

      await whDialog.getByLabel('Schema (optional)').fill('ANALYTICS');
      await whDialog.getByRole('button', { name: 'Generate Warehouse DDL' }).click();
      await expect(whDialog.getByTestId('warehouse-ddl-sql-output')).toContainText(/COPY INTO/i, {
        timeout: 15_000,
      });

      await assertNoCriticalAxeViolations(page, 'WarehouseDdlModal (Snowflake)');

      await whDialog.getByText('Databricks', { exact: true }).click();
      await whDialog.getByRole('button', { name: 'Generate Warehouse DDL' }).click();
      await expect(whDialog.getByTestId('warehouse-ddl-sql-output')).toContainText(/USING DELTA/i, {
        timeout: 15_000,
      });

      await whDialog.getByRole('button', { name: 'Close' }).first().click();
      await expect(whDialog).toBeHidden();

      errors.assertZeroErrors();
    } finally {
      await deleteProjectIfExists(page, projectName);
    }
  });

  test('runs Delta + SQL generation with linked correlations, inspects Correlation Heatmap canvas & Accessible Matrix Table, and passes axe audit', async ({
    page,
  }) => {
    const errors = attachErrorCollectors(page);
    await authenticateIfNeeded(page);

    const clonedName = uniqueTestName('e2e-v11-heatmap');

    try {
      await cloneProjectViaApi(page, 'ecommerce-postgres', clonedName);
      const cfgRes = await apiFetch<Record<string, unknown>>(
        page,
        'GET',
        `/api/v1/projects/${encodeURIComponent(clonedName)}/config`
      );
      expect(cfgRes.status).toBe(200);
      const cfg = cfgRes.json!;
      const tables = (cfg.tables as Record<string, Record<string, unknown>>) ?? {};
      const orderKey = Object.keys(tables).find((k) => k.toLowerCase().endsWith('orders')) ?? 'orders';
      const existingOrder = tables[orderKey] ?? {};

      // Ensure linkedColumns + maxSlicedWasserstein assertion exist so QualityReport populates heatmap + SW2
      const updatedCfg = {
        ...cfg,
        assertions: [
          ...((cfg.assertions as unknown[]) ?? []),
          { name: 'Orders SW2 Gate', table: orderKey, maxSlicedWasserstein: 2.0 },
        ],
        tables: {
          ...tables,
          [orderKey]: {
            ...existingOrder,
            columns: {
              ...((existingOrder.columns as Record<string, unknown>) ?? {}),
              quantity: { type: 'RANGE', distribution: 'NORMAL', mean: 15, stdDev: 6, min: 1, max: 50 },
              unit_price: { type: 'RANGE', distribution: 'LOG_NORMAL', median: 120, p10: 25, p90: 600, min: 1, max: 2500 },
            },
            linkedColumns: [
              {
                name: 'qty_price_corr',
                columns: ['quantity', 'unit_price'],
                correlations: [{ columnA: 'quantity', columnB: 'unit_price', r: 0.75 }],
              },
            ],
          },
        },
      };

      const saveRes = await apiFetch(
        page,
        'PUT',
        `/api/v1/projects/${encodeURIComponent(clonedName)}/config`,
        updatedCfg
      );
      expect(saveRes.status).toBe(200);

      await page.reload({ waitUntil: 'domcontentloaded' });
      await selectProject(page, clonedName);
      await navigateSection(page, 'Runs');

      // Enable Delta Lake output format alongside SQL Script
      await page.locator('label', { hasText: /^Delta Lake$/ }).click();
      await page.getByRole('button', { name: /^Run Generator$/i }).click();

      await expect(page.getByText('COMPLETED').first()).toBeVisible({ timeout: 35_000 });

      const heatmapPanel = page.getByTestId('correlation-heatmap-panel');
      await expect(heatmapPanel).toBeVisible({ timeout: 15_000 });

      const canvas = heatmapPanel.locator('canvas');
      await expect(canvas).toBeVisible();
      await canvas.focus();
      await page.keyboard.press('ArrowRight');
      await expect(page.getByTestId('correlation-heatmap-readout')).toBeVisible();

      await assertNoCriticalAxeViolations(page, 'CorrelationHeatmapCanvas');

      // Toggle Accessible Matrix Table and verify WCAG 2.2 AA compliance
      await heatmapPanel.getByRole('button', { name: 'Show Accessible Matrix Table' }).click();
      await expect(heatmapPanel.getByRole('table')).toBeVisible();
      await assertNoCriticalAxeViolations(page, 'CorrelationHeatmap Accessible Matrix Table');

      // Verify Sliced Wasserstein multivariate fidelity table is rendered
      await expect(page.getByRole('table', { name: 'Sliced Wasserstein multivariate fidelity' })).toBeVisible();

      errors.assertZeroErrors();
    } finally {
      await deleteProjectIfExists(page, clonedName);
    }
  });
});
