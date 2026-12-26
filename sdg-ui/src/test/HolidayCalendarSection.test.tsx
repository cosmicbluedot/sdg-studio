import { MantineProvider } from '@mantine/core';
import { fireEvent, render, screen } from '@testing-library/react';
import { useState } from 'react';
import { describe, expect, it, vi } from 'vitest';
import { ProjectGeneralTab } from '../components/settings/ProjectGeneralTab';
import type { ProjectConfig } from '../types';

const BASE_CONFIG: ProjectConfig = {
  name: 'treasury',
  dialect: 'POSTGRESQL',
  locale: 'en-US',
  seed: 42,
  defaultRows: 100,
  edgeCaseRate: 0.05,
  chunkCommitSize: 1000,
  ddlFiles: ['schema.sql'],
  tables: {},
};

function GeneralTabHarness({
  initialConfig = BASE_CONFIG,
  canEdit = true,
  onChangeSpy = vi.fn(),
}: {
  initialConfig?: ProjectConfig;
  canEdit?: boolean;
  onChangeSpy?: (cfg: ProjectConfig) => void;
}) {
  const [cfg, setCfg] = useState(initialConfig);
  return (
    <MantineProvider env="test">
      <ProjectGeneralTab
        workspace="treasury"
        config={cfg}
        isDirty={false}
        canEdit={canEdit}
        canManage
        allowProjectDelete={false}
        onConfigChange={(next) => {
          setCfg(next);
          onChangeSpy(next);
        }}
        onSaveConfig={vi.fn().mockResolvedValue(undefined)}
        onRevertConfig={vi.fn()}
        onRequestDelete={vi.fn()}
      />
    </MantineProvider>
  );
}

describe('HolidayCalendarSection inside ProjectGeneralTab', () => {
  it('toggles calendar presets and commits valid YYYY-MM-DD custom and excluded dates', () => {
    const spy = vi.fn();
    render(<GeneralTabHarness onChangeSpy={spy} />);

    fireEvent.click(screen.getByLabelText(/NYSE \(US Equities\)/i));
    fireEvent.click(screen.getByLabelText(/TARGET2 \(Eurozone\)/i));

    expect(spy.mock.calls.at(-1)?.[0].holidayCalendar).toEqual({
      presets: ['NYSE', 'TARGET2'],
    });

    const customInput = screen.getByRole('textbox', { name: /Custom Holiday Dates/i });
    fireEvent.change(customInput, { target: { value: '2026-12-24, 2026-12-31' } });
    fireEvent.blur(customInput);

    const excludeInput = screen.getByRole('textbox', { name: /Excluded Dates/i });
    fireEvent.change(excludeInput, { target: { value: '2026-06-19' } });
    fireEvent.blur(excludeInput);

    expect(spy.mock.calls.at(-1)?.[0].holidayCalendar).toEqual({
      presets: ['NYSE', 'TARGET2'],
      customDates: ['2026-12-24', '2026-12-31'],
      excludeDates: ['2026-06-19'],
    });
  });

  it('rejects malformed calendar dates with inline validation error and supports read-only mode', () => {
    const spy = vi.fn();
    const { rerender } = render(<GeneralTabHarness onChangeSpy={spy} />);

    const customInput = screen.getByRole('textbox', { name: /Custom Holiday Dates/i });
    fireEvent.change(customInput, { target: { value: '2026-02-30' } });
    fireEvent.blur(customInput);

    expect(screen.getByText(/Invalid date \(expected YYYY-MM-DD\): 2026-02-30/i)).toBeVisible();

    rerender(
      <MantineProvider env="test">
        <ProjectGeneralTab
          workspace="treasury"
          config={{ ...BASE_CONFIG, holidayCalendar: { presets: ['US_FEDERAL', 'UK_BANK'] } }}
          isDirty={false}
          canEdit={false}
          canManage={false}
          allowProjectDelete={false}
          onConfigChange={vi.fn()}
          onSaveConfig={vi.fn().mockResolvedValue(undefined)}
          onRevertConfig={vi.fn()}
          onRequestDelete={vi.fn()}
        />
      </MantineProvider>
    );
    expect(screen.getByLabelText(/US Federal/i)).toBeDisabled();
    expect(screen.getByLabelText(/UK Bank Holidays/i)).toBeDisabled();
  });
});
