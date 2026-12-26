import { MantineProvider } from '@mantine/core';
import { fireEvent, render, screen } from '@testing-library/react';
import { useState } from 'react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { api } from '../api';
import {
  ColumnGeneratorControls,
  defaultTieredBrackets,
  defaultWeightedMixVariants,
} from '../components/tables/ColumnGeneratorControls';
import { summarizeColumnRule } from '../components/tables/columnRuleSummary';
import type { ColumnDef, ColumnRuleConfig, TableDef } from '../types';

function makeCol(name: string, logicalType: ColumnDef['logicalType'] = 'VARCHAR'): ColumnDef {
  return {
    name,
    rawSqlType: logicalType,
    logicalType,
    length: logicalType === 'VARCHAR' ? 50 : null,
    precision: null,
    scale: logicalType === 'DECIMAL' ? 2 : null,
    nullable: true,
    defaultExpression: null,
    identity: false,
    computed: false,
    temporal: false,
  };
}

const TABLE: TableDef = {
  id: { dataSource: null, schema: 'CORE', name: 'ORDERS' },
  columns: [
    makeCol('ORDER_ID', 'BIGINT'),
    makeCol('STATUS', 'VARCHAR'),
    makeCol('AMOUNT', 'DECIMAL'),
    makeCol('QTY', 'INTEGER'),
    makeCol('CREATED_AT', 'DATE'),
    makeCol('SHIPPED_AT', 'DATE'),
    makeCol('LEGACY_DT', 'INTEGER'),
  ],
  primaryKeyColumns: ['ORDER_ID'],
  foreignKeys: [],
  checkConstraints: [],
};

function Harness({ col, initialRule }: { col: ColumnDef; initialRule: ColumnRuleConfig }) {
  const [rule, setRule] = useState<ColumnRuleConfig>(initialRule);
  return (
    <MantineProvider env="test">
      <ColumnGeneratorControls col={col} rule={rule} table={TABLE} onPatch={(p) => setRule((r) => ({ ...r, ...p }))} />
      <pre data-testid="rule-json">{JSON.stringify(rule)}</pre>
    </MantineProvider>
  );
}

describe('ColumnGeneratorControls', () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it('builds defaultWeightedMixVariants for both date and numeric columns', () => {
    expect(defaultWeightedMixVariants(makeCol('D', 'DATE'))[0]?.rule?.startDate).toBe('TODAY-90d');
    expect(defaultWeightedMixVariants(makeCol('N', 'DECIMAL'))[0]?.rule?.min).toBe(10);
  });

  it('edits PATTERN, REGEX, SEQUENCE, STRING, PAYLOAD, FAKER, COMPUTED, CONSTANT, and AUTO rules', () => {
    const strCol = TABLE.columns[1];
    const dateCol = TABLE.columns[4];

    // PATTERN
    const { rerender } = render(<Harness key="pattern" col={strCol} initialRule={{ type: 'PATTERN', mask: '' }} />);
    fireEvent.change(screen.getByLabelText('Pattern Mask'), { target: { value: 'INV-####' } });
    fireEvent.click(screen.getByText('CUST-#####'));
    expect(screen.getByTestId('rule-json').textContent).toContain('CUST-#####');

    // REGEX
    rerender(<Harness key="regex" col={strCol} initialRule={{ type: 'REGEX', regex: '' }} />);
    fireEvent.change(screen.getByLabelText('Regular Expression'), { target: { value: '[A-Z]{2}' } });
    expect(screen.getByTestId('rule-json').textContent).toContain('[A-Z]{2}');

    // SEQUENCE
    rerender(<Harness key="seq" col={strCol} initialRule={{ type: 'SEQUENCE', start: 1, step: 1 }} />);
    fireEvent.change(screen.getByLabelText(/String Format/i), { target: { value: '%06d' } });
    expect(screen.getByTestId('rule-json').textContent).toContain('%06d');

    // STRING
    rerender(<Harness key="str" col={strCol} initialRule={{ type: 'STRING', minLength: 4, maxLength: 10 }} />);
    fireEvent.click(screen.getByRole('textbox', { name: 'Character Set' }));
    fireEvent.click(screen.getByRole('option', { name: 'NUMERIC' }));
    expect(screen.getByTestId('rule-json').textContent).toContain('NUMERIC');

    // PAYLOAD
    rerender(<Harness key="payload" col={strCol} initialRule={{ type: 'PAYLOAD', payloadFormat: 'JSON' }} />);
    fireEvent.click(screen.getByRole('textbox', { name: 'Format' }));
    fireEvent.click(screen.getByRole('option', { name: 'XML' }));
    fireEvent.change(screen.getByLabelText('Template'), { target: { value: '<order/>' } });
    expect(screen.getByTestId('rule-json').textContent).toContain('<order/>');

    // FAKER
    rerender(<Harness key="faker" col={strCol} initialRule={{ type: 'FAKER', provider: 'name.fullName' }} />);
    fireEvent.click(screen.getByRole('textbox', { name: 'Datafaker Provider' }));
    fireEvent.click(screen.getByRole('option', { name: /address\.city/i }));
    expect(screen.getByTestId('rule-json').textContent).toContain('address.city');

    // COMPUTED with column badge insert
    rerender(<Harness key="computed" col={TABLE.columns[2]} initialRule={{ type: 'COMPUTED', expression: '' }} />);
    fireEvent.click(screen.getByText('+ QTY'));
    expect(screen.getByTestId('rule-json').textContent).toContain("#row['QTY']");

    // CONSTANT (date column with presets and invalid preview)
    rerender(<Harness key="const" col={dateCol} initialRule={{ type: 'CONSTANT', constantValue: 'bad-date' }} />);
    expect(screen.getByText(/Use YYYY-MM-DD/i)).toBeVisible();
    fireEvent.click(screen.getByText('TODAY-30d'));
    expect(screen.getByTestId('rule-json').textContent).toContain('TODAY-30d');

    // AUTO
    rerender(<Harness key="auto" col={strCol} initialRule={{ type: 'AUTO' }} />);
    expect(screen.getByText(/SDG will automatically synthesize/i)).toBeVisible();
  });

  it('edits CODE_SET, DATE RANGE, RELATIVE_DATE, and LEGACY_DATE rules including warnings', () => {
    vi.spyOn(api, 'previewCurve').mockResolvedValue({
      distribution: 'UNIFORM',
      temporal: true,
      points: [{ x: 0, label: 'Jan', density: 1 }],
      samples: ['2026-01-01'],
      summary: { min: 0, p10: 1, median: 5, p90: 9, max: 10, mean: 5, stdDev: 2, zeroRate: 0 },
    });

    // CODE_SET
    const { rerender } = render(<Harness key="codeset" col={TABLE.columns[1]} initialRule={{ type: 'CODE_SET' }} />);
    fireEvent.click(screen.getByRole('button', { name: /Add Code/i }));
    expect(screen.getByDisplayValue('NEW_CODE')).toBeVisible();
    fireEvent.change(screen.getByDisplayValue('NEW_CODE'), { target: { value: 'PENDING' } });
    expect(screen.getByTestId('rule-json').textContent).toContain('PENDING');

    // DATE RANGE with preset click
    rerender(
      <Harness
        key="daterange"
        col={TABLE.columns[4]}
        initialRule={{ type: 'RANGE', startDate: '2025-01-01', endDate: '2025-12-31' }}
      />
    );
    fireEvent.click(screen.getByText('-30d'));
    fireEvent.click(screen.getByText('+90d'));
    expect(screen.getByTestId('rule-json').textContent).toContain('TODAY-30d');
    expect(screen.getByTestId('rule-json').textContent).toContain('TODAY+90d');

    // RELATIVE_DATE with lag curve and business days switch
    rerender(
      <Harness
        key="reldate"
        col={TABLE.columns[5]}
        initialRule={{ type: 'RELATIVE_DATE', afterColumn: 'CREATED_AT' }}
      />
    );
    fireEvent.click(screen.getByRole('textbox', { name: /Gap Curve/i }));
    fireEvent.click(screen.getByRole('option', { name: /Quick then tapering/i }));
    expect(screen.getByLabelText(/Median Days/i)).toBeVisible();
    fireEvent.click(screen.getByLabelText(/Business days only/i));
    expect(screen.getByTestId('rule-json').textContent).toContain('"businessDaysOnly":true');

    // LEGACY_DATE on numeric column triggers leading zero note when format starts with M/d
    rerender(<Harness key="legacy" col={TABLE.columns[6]} initialRule={{ type: 'LEGACY_DATE', format: 'MMddyyyy' }} />);
    expect(screen.getByText(/Leading zero note/i)).toBeVisible();
    fireEvent.click(screen.getByLabelText(/Business days only/i));
  });

  it('edits CONDITIONAL multi-branch and WEIGHTED_MIX slice rules and subrule types', () => {
    // CONDITIONAL
    const { rerender } = render(
      <Harness
        key="cond"
        col={TABLE.columns[2]}
        initialRule={{
          type: 'CONDITIONAL',
          cases: [{ when: "#row['STATUS'] == 'VIP'", thenRule: { type: 'CONSTANT', constantValue: '500' } }],
          elseRule: { type: 'PATTERN', mask: 'ORD-###' },
        }}
      />
    );
    expect(screen.getByText('IF (Branch 1)')).toBeVisible();
    fireEvent.click(screen.getByRole('button', { name: /Add Else If Branch/i }));
    expect(screen.getByText('ELSE IF (Branch 2)')).toBeVisible();
    fireEvent.click(screen.getAllByRole('button', { name: 'Remove branch' })[1]);
    expect(screen.queryByText('ELSE IF (Branch 2)')).not.toBeInTheDocument();

    // WEIGHTED_MIX with all subrule types (RANGE, FAKER, RELATIVE_DATE, CONSTANT)
    rerender(
      <Harness
        key="mix"
        col={TABLE.columns[4]}
        initialRule={{
          type: 'WEIGHTED_MIX',
          variants: [
            { label: 'Recent', weight: 70, rule: { type: 'RANGE', startDate: 'TODAY-30d', endDate: 'TODAY' } },
            {
              label: 'Rel',
              weight: 20,
              rule: { type: 'RELATIVE_DATE', afterColumn: 'SHIPPED_AT', minDays: 1, maxDays: 5 },
            },
            { label: 'Fake', weight: 10, rule: { type: 'FAKER', provider: 'internet.emailAddress' } },
          ],
        }}
      />
    );
    expect(screen.getByText('70%')).toBeVisible();
    fireEvent.click(screen.getByRole('button', { name: /Add Weighted Slice/i }));
    expect(screen.getByDisplayValue('Slice 4')).toBeVisible();
    fireEvent.change(screen.getByDisplayValue('Slice 4'), { target: { value: 'Spikes' } });
    fireEvent.click(screen.getAllByRole('button', { name: 'Remove variant' })[3]);
    expect(screen.queryByDisplayValue('Spikes')).not.toBeInTheDocument();
  });

  it('edits TIERED_BRACKET inputColumn and marginal slabs and summarizes rule', () => {
    const initialBrackets = defaultTieredBrackets();
    render(
      <Harness
        key="tiered"
        col={TABLE.columns[2]}
        initialRule={{ type: 'TIERED_BRACKET', inputColumn: 'QTY', brackets: initialBrackets }}
      />
    );

    expect(screen.getByText(/Marginal Brackets \(2\)/)).toBeVisible();
    fireEvent.click(screen.getByRole('button', { name: /Add Bracket/i }));
    expect(screen.getByText(/Marginal Brackets \(3\)/)).toBeVisible();
    expect(screen.getByTestId('rule-json').textContent).toContain('"inputColumn":"QTY"');

    fireEvent.click(screen.getAllByRole('button', { name: 'Remove bracket' })[2]);
    expect(screen.getByText(/Marginal Brackets \(2\)/)).toBeVisible();

    const summary = summarizeColumnRule(
      TABLE.columns[2],
      { type: 'TIERED_BRACKET', inputColumn: 'QTY', brackets: initialBrackets },
      TABLE,
      new Set(),
      new Map()
    );
    expect(summary.badge).toBe('Tiered Bracket');
    expect(summary.detail).toBe('QTY · 2 slabs');
  });
});
