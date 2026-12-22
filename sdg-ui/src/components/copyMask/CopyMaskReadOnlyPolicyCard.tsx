import { Badge, Card, Group, Stack, Table, Text } from '@mantine/core';
import type { MaskingConfig } from '../../types';

interface CopyMaskReadOnlyPolicyCardProps {
  workspace: string;
  masking: MaskingConfig;
  totalConfiguredPiiCols: number;
}

export function CopyMaskReadOnlyPolicyCard({
  workspace,
  masking,
  totalConfiguredPiiCols,
}: CopyMaskReadOnlyPolicyCardProps) {
  return (
    <Card withBorder shadow="xs" padding="md">
      <Stack gap="sm">
        <Group justify="space-between" wrap="wrap">
          <div>
            <Text size="sm" fw={700}>
              Saved PII Masking Policy (Read-Only)
            </Text>
            <Text size="xs" c="dimmed">
              Executing Copy &amp; Mask migrations requires RUNNER access; editing PII policies requires EDITOR or
              PROJECT_ADMIN.
            </Text>
          </div>
          <Group gap="xs">
            <Badge size="xs" variant="light" color="indigo">
              FK Mode: {masking.fkMode ?? 'FK_COHERENT'}
            </Badge>
            <Badge size="xs" variant="light" color="teal">
              {totalConfiguredPiiCols} Masked Column{totalConfiguredPiiCols === 1 ? '' : 's'}
            </Badge>
          </Group>
        </Group>
        {totalConfiguredPiiCols === 0 ? (
          <Text size="xs" c="dimmed" fs="italic" py="sm">
            No PII masking columns are configured for {workspace} yet.
          </Text>
        ) : (
          <Table fz="xs" withTableBorder striped>
            <Table.Thead>
              <Table.Tr>
                <Table.Th scope="col">Table</Table.Th>
                <Table.Th scope="col">Column</Table.Th>
                <Table.Th scope="col">Masking Strategy</Table.Th>
              </Table.Tr>
            </Table.Thead>
            <Table.Tbody>
              {Object.entries(masking.tables ?? {}).flatMap(([tbl, cols]) =>
                Object.entries(cols ?? {}).map(([col, strat]) => (
                  <Table.Tr key={`${tbl}.${col}`}>
                    <Table.Td ff="monospace">{tbl}</Table.Td>
                    <Table.Td ff="monospace" fw={600}>
                      {col}
                    </Table.Td>
                    <Table.Td>
                      <Badge size="xs" color="teal" variant="light">
                        {strat}
                      </Badge>
                    </Table.Td>
                  </Table.Tr>
                ))
              )}
            </Table.Tbody>
          </Table>
        )}
      </Stack>
    </Card>
  );
}
