import { Button, Group, Paper, Text, Title } from '@mantine/core';
import { Package } from 'lucide-react';
import { lazy, Suspense, useState } from 'react';
import type { ProjectConfig } from '../../types';

const DomainPackPickerDrawer = lazy(() =>
  import('./DomainPackPickerDrawer').then((m) => ({ default: m.DomainPackPickerDrawer }))
);

export interface DomainPacksSectionProps {
  workspace: string;
  canEdit: boolean;
  onConfigChange: (updated: ProjectConfig) => void;
  onRefreshProject?: () => Promise<void>;
}

export function DomainPacksSection({ workspace, canEdit, onConfigChange, onRefreshProject }: DomainPacksSectionProps) {
  const [drawerOpen, setDrawerOpen] = useState(false);

  return (
    <section aria-label="Domain Packs">
      <Paper withBorder p="sm" radius="md" style={{ background: 'var(--sdg-surface-subtle)' }}>
        <Group justify="space-between" align="center" wrap="wrap" gap="sm">
          <div style={{ flex: '1 1 280px', minWidth: 220 }}>
            <Group gap={6}>
              <Package size={15} color="var(--mantine-color-indigo-6)" aria-hidden="true" />
              <Title order={5} fz="sm" fw={600}>
                Domain Packs
              </Title>
            </Group>
            <Text size="xs" c="dimmed" mt={2}>
              Apply curated industry rule packs (Banking Ledger, Healthcare Claims, Insurance Policy, Retail Inventory,
              Telco CDR) non-destructively to matching tables and holiday calendars.
            </Text>
          </div>
          <Button
            size="xs"
            variant="light"
            color="indigo"
            leftSection={<Package size={13} aria-hidden="true" />}
            onClick={() => setDrawerOpen(true)}
          >
            Domain Packs
          </Button>
        </Group>
      </Paper>

      {drawerOpen && (
        <Suspense fallback={null}>
          <DomainPackPickerDrawer
            opened={drawerOpen}
            workspace={workspace}
            canEdit={canEdit}
            onClose={() => setDrawerOpen(false)}
            onConfigChange={onConfigChange}
            onRefreshProject={onRefreshProject}
          />
        </Suspense>
      )}
    </section>
  );
}
