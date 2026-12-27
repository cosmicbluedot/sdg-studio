import { MantineProvider } from '@mantine/core';
import { render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { describe, expect, it, vi } from 'vitest';
import { RuleCompileDiffModal } from '../components/modals/RuleCompileDiffModal';
import type { CompileRuleResponse, ProjectConfig } from '../types';

const CANDIDATE_CONFIG: ProjectConfig = {
  name: 'shop',
  dialect: 'POSTGRESQL',
  seed: 42,
  defaultRows: 100,
  edgeCaseRate: 0.05,
  chunkCommitSize: 1000,
  ddlFiles: ['schema.sql'],
  tables: {
    'PUBLIC.ORDERS': {
      mode: 'GENERATE',
      columns: {
        AMOUNT: { type: 'RANGE', min: 10, max: 500 },
      },
    },
  },
};

const COMPILE_RESULT: CompileRuleResponse = {
  matched: true,
  summary: 'Set PUBLIC.ORDERS.AMOUNT range to [10, 500]',
  ruleKind: 'COLUMN_RULE',
  targetTable: 'PUBLIC.ORDERS',
  targetColumns: ['AMOUNT'],
  candidateConfig: CANDIDATE_CONFIG,
  candidateYaml:
    'name: shop\ntables:\n  PUBLIC.ORDERS:\n    columns:\n      AMOUNT:\n        min: 10\n        max: 500\n',
  patchYaml: 'tables:\n  PUBLIC.ORDERS:\n    columns:\n      AMOUNT:\n        min: 10\n        max: 500',
  issues: [
    {
      severity: 'WARNING',
      code: 'CHECK_NOTE',
      table: 'PUBLIC.ORDERS',
      column: 'AMOUNT',
      ruleType: 'RANGE',
      message: 'Verify currency precision matches DECIMAL(12,2)',
      precedenceNote: null,
      quickFix: null,
    },
  ],
  confidence: 0.94,
  warnings: ['Rounded bounds to 2 decimals'],
};

describe('RuleCompileDiffModal Visual + YAML Diff Review', () => {
  it('displays visual summary, validation warnings, YAML patch + line diff, and applies to draft', async () => {
    const user = userEvent.setup();
    const onApply = vi.fn();
    const onClose = vi.fn();

    render(
      <MantineProvider env="test">
        <RuleCompileDiffModal
          opened
          prompt="orders.amount between 10 and 500"
          beforeYaml={'name: shop\ntables: {}\n'}
          loading={false}
          error={null}
          result={COMPILE_RESULT}
          canEdit
          onClose={onClose}
          onApplyToDraft={onApply}
        />
      </MantineProvider>
    );

    expect(screen.getByText(/Compile Rule \(\/rule\) · Visual & YAML Diff/i)).toBeVisible();
    expect(screen.getByText('/rule orders.amount between 10 and 500')).toBeVisible();
    expect(screen.getByText(/Set PUBLIC\.ORDERS\.AMOUNT range to \[10, 500\]/)).toBeVisible();
    expect(screen.getByText(/Matched · 94% confidence/)).toBeVisible();
    expect(screen.getByText(/Rounded bounds to 2 decimals/)).toBeVisible();
    expect(screen.getByText(/Verify currency precision/)).toBeVisible();
    expect(screen.getByLabelText('YAML diff preview')).toBeVisible();

    await user.click(screen.getByRole('button', { name: /Apply to Draft/i }));
    expect(onApply).toHaveBeenCalledWith(COMPILE_RESULT);
  });

  it('disables Apply to Draft when unmatched or read-only and shows compiler errors', () => {
    render(
      <MantineProvider env="test">
        <RuleCompileDiffModal
          opened
          prompt="unknown phrase"
          beforeYaml=""
          loading={false}
          error="Compile failed (422)"
          result={{ ...COMPILE_RESULT, matched: false, confidence: 0.1 }}
          canEdit={false}
          onClose={vi.fn()}
          onApplyToDraft={vi.fn()}
        />
      </MantineProvider>
    );

    expect(screen.getByText('Compile failed (422)')).toBeVisible();
    expect(screen.getByRole('button', { name: /Apply to Draft/i })).toBeDisabled();
  });
});
