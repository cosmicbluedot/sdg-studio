import { MantineProvider } from '@mantine/core';
import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { describe, expect, it } from 'vitest';
import { RULE_GUIDE_META, RuleExamplePopover } from '../components/RuleExamplePopover';

describe('RuleExamplePopover', () => {
  it('lazily loads worked example content on click and closes cleanly', async () => {
    const user = userEvent.setup();
    render(
      <MantineProvider env="test">
        <RuleExamplePopover ruleId="cardinality" withinPortal={false} />
      </MantineProvider>
    );

    const trigger = screen.getByRole('button', {
      name: `See example for ${RULE_GUIDE_META.cardinality.title}`,
    });
    expect(screen.queryByText('Box / Field')).not.toBeInTheDocument();

    await user.click(trigger);

    const closeBtn = await screen.findByRole('button', { name: 'Close example' });
    await waitFor(() => {
      expect(screen.getByText('Box / Field')).toBeVisible();
      expect(screen.getByText('Example Value')).toBeVisible();
    });

    await user.click(closeBtn);
    await waitFor(() => {
      expect(screen.queryByRole('button', { name: 'Close example' })).toBeNull();
    });
  });
});
