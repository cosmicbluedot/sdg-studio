import { useEffect, useState } from 'react';
import { Badge, Button, Group, NumberInput, Select, Stack, Text, TextInput } from '@mantine/core';
import { FlaskConical, Plus } from 'lucide-react';
import type { GeneratorType } from '../../types';
import { withStableKeys } from '../../utils/listKeys';
import { EmptyState } from '../ui/EmptyState';
import { type BaseTabProps, RuleListRow } from './tableAdvancedShared';

interface ScenariosTabProps extends BaseTabProps {
  tableKey: string;
}

export function ScenariosTab({ tableKey, tableCfg, allColNames, canEdit, onUpdateTableConfig }: ScenariosTabProps) {
  const [showAddScenarioForm, setShowAddScenarioForm] = useState(false);
  const [scenName, setScenName] = useState('');
  const [scenCount, setScenCount] = useState<number>(10);
  const [scenCol, setScenCol] = useState<string | null>(null);
  const [scenVal, setScenVal] = useState('');

  useEffect(() => {
    if (tableKey) setShowAddScenarioForm(false);
  }, [tableKey]);

  function handleAddScenario() {
    if (!scenName.trim() || !scenCol) return;
    onUpdateTableConfig({
      scenarios: [
        ...(tableCfg.scenarios ?? []),
        {
          name: scenName.trim(),
          count: Math.max(1, scenCount),
          columnOverrides: { [scenCol]: { type: 'CONSTANT' as GeneratorType, constantValue: scenVal } },
        },
      ],
    });
    setScenName('');
    setScenCol(null);
    setScenVal('');
  }

  const scenarios = tableCfg.scenarios ?? [];

  return (
    <Stack gap="sm">
      <Text size="xs" c="dimmed">
        Guarantee a specific number of rows matching targeted QA test personas (e.g., 20 VIP or overdue records).
      </Text>
      {withStableKeys(scenarios, (sc) => `${sc.name}|${sc.count}|${JSON.stringify(sc.columnOverrides ?? {})}`).map(
        ({ item: sc, key, index: idx }) => (
          <RuleListRow
            key={key}
            canEdit={canEdit}
            onRemove={() => onUpdateTableConfig({ scenarios: scenarios.filter((_, i) => i !== idx) })}
          >
            <Group gap="xs">
              <Badge size="xs" color="gray" variant="light">
                {sc.name}
              </Badge>
              <Badge size="xs" color="gray" variant="outline">
                {sc.count} rows
              </Badge>
              <Text size="xs" ff="monospace" c="dimmed">
                {Object.entries(sc.columnOverrides ?? {})
                  .map(([k, v]) => `${k}=${v.constantValue ?? v.type ?? ''}`)
                  .join(', ')}
              </Text>
            </Group>
          </RuleListRow>
        )
      )}

      {!canEdit ? (
        scenarios.length === 0 && (
          <EmptyState
            compact
            icon={<FlaskConical size={16} />}
            title="No QA scenarios configured"
            description="QA scenarios guarantee specific edge-case test personas in every run."
          />
        )
      ) : scenarios.length === 0 && !showAddScenarioForm ? (
        <EmptyState
          compact
          icon={<FlaskConical size={16} />}
          title="No QA scenarios yet"
          description="Guarantee an exact count of targeted records (e.g., 25 delinquent VIPs or overdue invoices) on every run."
          action={
            <Button
              size="xs"
              variant="light"
              leftSection={<Plus size={13} />}
              onClick={() => setShowAddScenarioForm(true)}
            >
              Add QA Scenario
            </Button>
          }
        />
      ) : (
        <Group align="flex-end" gap="xs" wrap="wrap">
          <TextInput
            size="xs"
            label="Scenario Name"
            placeholder="vip_gold_customers"
            w={170}
            value={scenName}
            onChange={(e) => setScenName(e.currentTarget.value)}
          />
          <NumberInput
            size="xs"
            label="Row Count"
            w={90}
            min={1}
            value={scenCount}
            onChange={(v) => setScenCount(Number(v) || 1)}
          />
          <Select size="xs" label="Override Column" w={150} data={allColNames} value={scenCol} onChange={setScenCol} />
          <TextInput
            size="xs"
            label="Fixed Value"
            placeholder="PLATINUM"
            w={140}
            value={scenVal}
            onChange={(e) => setScenVal(e.currentTarget.value)}
          />
          <Button
            size="xs"
            variant="light"
            leftSection={<Plus size={13} />}
            disabled={!scenName.trim() || !scenCol}
            onClick={handleAddScenario}
          >
            Add Scenario
          </Button>
        </Group>
      )}
    </Stack>
  );
}
