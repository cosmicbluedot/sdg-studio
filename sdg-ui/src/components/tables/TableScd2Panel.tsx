import { Group, NumberInput, Select, SimpleGrid, Stack, Switch, Text, TextInput } from '@mantine/core';
import type { TableConfig, TableDef } from '../../types';
import type { BaseTabProps } from './tableAdvancedShared';

interface Scd2TabProps extends BaseTabProps {
  table: TableDef;
}

export function Scd2Tab({ table, tableCfg, allColNames, canEdit, onUpdateTableConfig }: Scd2TabProps) {
  const dateCols = table.columns
    .filter((c) => c.logicalType === 'DATE' || c.logicalType === 'TIMESTAMP')
    .map((c) => c.name);
  const scd2 = tableCfg.scd2;
  const patchScd2 = (patch: Partial<NonNullable<TableConfig['scd2']>>) =>
    onUpdateTableConfig({ scd2: { ...scd2!, ...patch } });

  return (
    <fieldset disabled={!canEdit} style={{ border: 0, padding: 0, margin: 0, minWidth: 0 }}>
      <Stack gap="sm">
        <Group justify="space-between" align="center">
          <Text size="xs" c="dimmed">
            Generate non-overlapping Slowly Changing Dimension (SCD Type 2) effective-dated history chains per entity,
            with <code>9999-12-31</code> and current flag on the latest version.
          </Text>
          <Switch
            size="xs"
            label="Enable SCD Type 2"
            checked={scd2 != null}
            onChange={(e) => {
              if (e.currentTarget.checked) {
                onUpdateTableConfig({
                  scd2: {
                    entityKeyColumn: allColNames[0],
                    effectiveDateColumn: dateCols[0] ?? '',
                    expirationDateColumn: dateCols[1] ?? dateCols[0] ?? '',
                    openEndDate: '9999-12-31',
                    minVersions: 2,
                    maxVersions: 4,
                    startDate: 'TODAY-2y',
                    currentFlagTrue: 'Y',
                    currentFlagFalse: 'N',
                  },
                });
              } else {
                onUpdateTableConfig({ scd2: undefined });
              }
            }}
          />
        </Group>

        {scd2 && (
          <SimpleGrid cols={{ base: 1, sm: 2, md: 3 }} spacing="xs">
            <Select
              size="xs"
              label="Entity Key Column (shared across versions)"
              clearable
              data={allColNames}
              value={scd2.entityKeyColumn ?? null}
              onChange={(v) => patchScd2({ entityKeyColumn: v ?? undefined })}
            />
            <Select
              size="xs"
              label="Effective Date Column"
              data={dateCols}
              value={scd2.effectiveDateColumn || null}
              onChange={(v) => patchScd2({ effectiveDateColumn: v ?? '' })}
            />
            <Select
              size="xs"
              label="Expiration Date Column"
              data={dateCols}
              value={scd2.expirationDateColumn || null}
              onChange={(v) => patchScd2({ expirationDateColumn: v ?? '' })}
            />
            <Select
              size="xs"
              label="Current Flag Column (optional)"
              clearable
              data={allColNames}
              value={scd2.currentFlagColumn ?? null}
              onChange={(v) => patchScd2({ currentFlagColumn: v ?? undefined })}
            />
            <TextInput
              size="xs"
              label="Open End Date"
              ff="monospace"
              value={scd2.openEndDate ?? '9999-12-31'}
              onChange={(e) => patchScd2({ openEndDate: e.currentTarget.value })}
            />
            <TextInput
              size="xs"
              label="History Start Date"
              ff="monospace"
              value={scd2.startDate ?? 'TODAY-2y'}
              onChange={(e) => patchScd2({ startDate: e.currentTarget.value })}
            />
            <NumberInput
              size="xs"
              label="Min Versions / Entity"
              min={1}
              max={20}
              value={scd2.minVersions ?? 2}
              onChange={(v) => patchScd2({ minVersions: Number(v) || 1 })}
            />
            <NumberInput
              size="xs"
              label="Max Versions / Entity"
              min={1}
              max={20}
              value={scd2.maxVersions ?? 4}
              onChange={(v) => patchScd2({ maxVersions: Number(v) || 2 })}
            />
            <Group grow>
              <TextInput
                size="xs"
                label="Current = True"
                value={scd2.currentFlagTrue ?? 'Y'}
                onChange={(e) => patchScd2({ currentFlagTrue: e.currentTarget.value })}
              />
              <TextInput
                size="xs"
                label="Current = False"
                value={scd2.currentFlagFalse ?? 'N'}
                onChange={(e) => patchScd2({ currentFlagFalse: e.currentTarget.value })}
              />
            </Group>
          </SimpleGrid>
        )}
      </Stack>
    </fieldset>
  );
}
