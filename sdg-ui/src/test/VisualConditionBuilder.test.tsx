import { MantineProvider } from '@mantine/core';
import { render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { describe, expect, it, vi } from 'vitest';
import {
  buildCondition,
  formatSpelToPlainEnglish,
  parseSimpleCondition,
  VisualConditionBuilder,
} from '../components/VisualConditionBuilder';

describe('VisualConditionBuilder & SpEL condition helpers', () => {
  it('round-trips row, parent, and FK conditions cleanly', () => {
    const rowExpr = buildCondition('row::STATUS', '==', 'ACTIVE');
    expect(rowExpr).toBe("#row['STATUS'] == 'ACTIVE'");
    expect(parseSimpleCondition(rowExpr, 'row')).toEqual({
      colKey: 'row::STATUS',
      op: '==',
      val: 'ACTIVE',
      rhsIsColumn: false,
    });
    expect(formatSpelToPlainEnglish(rowExpr)).toBe('STATUS = ACTIVE');

    const numExpr = buildCondition('parent::CREDIT_LIMIT', '>=', '5000');
    expect(numExpr).toBe("#parent['CREDIT_LIMIT'] >= 5000");
    expect(formatSpelToPlainEnglish(numExpr)).toBe('parent.CREDIT_LIMIT >= 5000');

    const fkExpr = buildCondition('fk::ACCOUNT_ID::TIER', '==', 'VIP');
    expect(fkExpr).toBe("#fk['ACCOUNT_ID']['TIER'] == 'VIP'");
    expect(parseSimpleCondition(fkExpr, 'parent')).toEqual({
      colKey: 'fk::ACCOUNT_ID::TIER',
      op: '==',
      val: 'VIP',
      rhsIsColumn: false,
    });
    expect(formatSpelToPlainEnglish(fkExpr)).toBe('ACCOUNT_ID → TIER = VIP');

    const colCompareExpr = buildCondition('row::END_DATE', '>=', 'START_DATE', true);
    expect(colCompareExpr).toBe("#row['END_DATE'] >= #row['START_DATE']");
    expect(parseSimpleCondition(colCompareExpr, 'row')).toEqual({
      colKey: 'row::END_DATE',
      op: '>=',
      val: 'START_DATE',
      rhsIsColumn: true,
    });

    expect(formatSpelToPlainEnglish('')).toBe('Always (every record)');
  });

  it('emits SpEL when editing values visually and toggles Advanced SpEL mode', async () => {
    const user = userEvent.setup();
    const onChange = vi.fn();

    render(
      <MantineProvider env="test">
        <VisualConditionBuilder
          variable="row"
          columns={['STATUS', 'AMOUNT']}
          value="#row['STATUS'] == 'OPEN'"
          onChange={onChange}
          label="When row matches"
        />
      </MantineProvider>
    );

    const valInput = screen.getByDisplayValue('OPEN');
    await user.clear(valInput);
    expect(onChange).toHaveBeenCalledWith('');

    await user.click(screen.getByRole('switch', { name: 'Custom expression' }));
    const rawInput = screen.getByDisplayValue("#row['STATUS'] == 'OPEN'");
    expect(rawInput).toBeVisible();

    // Compact 1-click Raw SpEL toggle switches back to visual and back to raw SpEL
    const rawBtn = screen.getByRole('button', { name: 'Raw SpEL' });
    await user.click(rawBtn);
    expect(rawBtn).toHaveAttribute('aria-pressed', 'false');
    await user.click(rawBtn);
    expect(rawBtn).toHaveAttribute('aria-pressed', 'true');
    expect(screen.getByDisplayValue("#row['STATUS'] == 'OPEN'")).toBeVisible();
  });
});
