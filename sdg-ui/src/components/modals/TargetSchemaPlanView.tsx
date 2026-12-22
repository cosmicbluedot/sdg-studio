import { Alert, Badge, Button, Code, CopyButton, Group, Stack, Table, Text } from '@mantine/core';
import { AlertTriangle, Check, ChevronDown, ChevronUp, Copy } from 'lucide-react';
import type { ProvisionPlan, TableProvisionStatus } from '../../types';
import { withStableKeys } from '../../utils/listKeys';

interface TargetSchemaPlanViewProps {
  plan: ProvisionPlan;
  sqlScript: string;
  sqlExpanded: boolean;
  onToggleSql: () => void;
}

function statusBadge(status: TableProvisionStatus): { color: string; label: string } {
  switch (status) {
    case 'MISSING':
      return { color: 'indigo', label: 'Missing' };
    case 'EXISTS_COMPATIBLE':
      return { color: 'teal', label: 'Exists · Compatible' };
    case 'EXISTS_WITH_DRIFT':
      return { color: 'orange', label: 'Exists · Drift' };
    case 'WILL_RECREATE':
      return { color: 'red', label: 'Will Drop & Recreate' };
  }
}

export function TargetSchemaPlanView({ plan, sqlScript, sqlExpanded, onToggleSql }: TargetSchemaPlanViewProps) {
  const hasPendingChanges = sqlScript.length > 0;

  return (
    <Stack gap="sm">
      {plan.warnings.length > 0 && (
        <Alert color="orange" variant="light" py={6} icon={<AlertTriangle size={15} aria-hidden="true" />}>
          <Stack gap={2}>
            {withStableKeys(plan.warnings, (w) => w).map(({ item: w, key }) => (
              <Text key={key} size="xs">
                • {w}
              </Text>
            ))}
          </Stack>
        </Alert>
      )}

      <section
        // biome-ignore lint/a11y/noNoninteractiveTabindex: Keyboard-scrollable overflow status table (WCAG 2.1.1)
        tabIndex={0}
        aria-label="Target table provisioning status"
        style={{
          overflow: 'auto',
          maxHeight: 220,
          borderRadius: 6,
          border: '1px solid var(--mantine-color-default-border)',
        }}
      >
        <Table striped highlightOnHover fz="xs" style={{ borderCollapse: 'separate', borderSpacing: 0 }}>
          <Table.Thead style={{ position: 'sticky', top: 0, zIndex: 1, background: 'var(--mantine-color-body)' }}>
            <Table.Tr>
              <Table.Th scope="col">Table</Table.Th>
              <Table.Th scope="col">Status</Table.Th>
              <Table.Th scope="col">Notes &amp; Drift Warnings</Table.Th>
            </Table.Tr>
          </Table.Thead>
          <Table.Tbody>
            {plan.tables.map((tbl) => {
              const badge = statusBadge(tbl.status);
              return (
                <Table.Tr key={tbl.table}>
                  <Table.Td ff="monospace" fw={600} style={{ whiteSpace: 'nowrap' }}>
                    {tbl.table}
                  </Table.Td>
                  <Table.Td style={{ whiteSpace: 'nowrap' }}>
                    <Badge size="xs" color={badge.color} variant="light">
                      {badge.label}
                    </Badge>
                  </Table.Td>
                  <Table.Td>
                    {tbl.warnings.length === 0 ? (
                      <Text size="xs" c="dimmed">
                        {tbl.status === 'EXISTS_COMPATIBLE'
                          ? 'All expected columns present'
                          : `${tbl.ddlStatements.length} statement(s) planned`}
                      </Text>
                    ) : (
                      <Stack gap={2}>
                        {withStableKeys(tbl.warnings, (w) => w).map(({ item: w, key }) => (
                          <Text key={key} size="xs" c="orange">
                            • {w}
                          </Text>
                        ))}
                      </Stack>
                    )}
                  </Table.Td>
                </Table.Tr>
              );
            })}
          </Table.Tbody>
        </Table>
      </section>

      <Stack gap={6}>
        <Group justify="space-between" wrap="wrap" gap="xs">
          <Group gap="xs" wrap="wrap">
            <Text size="xs" fw={700}>
              Planned DDL Preview
            </Text>
            <Badge size="xs" color="gray" variant="light">
              {plan.schemaStatements.length} schemas · {plan.dropStatements.length} drops ·{' '}
              {plan.createTableStatements.length} tables · {plan.foreignKeyStatements.length} foreign keys
            </Badge>
          </Group>
          <Group gap="xs">
            <CopyButton value={sqlScript}>
              {({ copied, copy }) => (
                <Button
                  size="compact-xs"
                  variant="default"
                  disabled={!hasPendingChanges}
                  leftSection={copied ? <Check size={12} aria-hidden="true" /> : <Copy size={12} aria-hidden="true" />}
                  onClick={copy}
                >
                  {copied ? 'Copied SQL' : 'Copy SQL'}
                </Button>
              )}
            </CopyButton>
            <Button
              size="compact-xs"
              variant="subtle"
              color="gray"
              aria-expanded={sqlExpanded}
              rightSection={
                sqlExpanded ? <ChevronUp size={12} aria-hidden="true" /> : <ChevronDown size={12} aria-hidden="true" />
              }
              onClick={onToggleSql}
            >
              {sqlExpanded ? 'Hide SQL' : 'Show SQL'}
            </Button>
          </Group>
        </Group>

        {sqlExpanded && (
          <section
            // biome-ignore lint/a11y/noNoninteractiveTabindex: Keyboard-scrollable overflow DDL script region (WCAG 2.1.1)
            tabIndex={0}
            aria-label="Generated target schema DDL statements"
            style={{
              overflow: 'auto',
              maxHeight: 200,
              borderRadius: 6,
              border: '1px solid var(--mantine-color-default-border)',
            }}
          >
            <Code block fz="11px" style={{ margin: 0 }}>
              {hasPendingChanges ? sqlScript : '-- No DDL statements required; all scoped tables already exist.'}
            </Code>
          </section>
        )}
      </Stack>
    </Stack>
  );
}
