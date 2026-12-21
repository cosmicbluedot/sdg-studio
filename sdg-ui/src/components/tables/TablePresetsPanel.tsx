import { useState } from 'react';
import { Badge, Button, Group, Select, Stack, Text, Tooltip } from '@mantine/core';
import { notifications } from '@mantine/notifications';
import { FileSpreadsheet, Plus } from 'lucide-react';
import { withStableKeys } from '../../utils/listKeys';
import { type BaseTabProps, RuleListRow } from './tableAdvancedShared';

interface PresetsTabProps extends BaseTabProps {
  onSwitchToLookups: () => void;
}

export function PresetsTab({
  tableCfg,
  allColNames,
  canEdit,
  onUpdateTableConfig,
  onSwitchToLookups,
}: PresetsTabProps) {
  const [showAddGroupForm, setShowAddGroupForm] = useState(false);
  const [newGroupType, setNewGroupType] = useState<'PERSON_EMAIL' | 'US_ADDRESS'>('PERSON_EMAIL');
  const [grpFirst, setGrpFirst] = useState<string | null>(null);
  const [grpLast, setGrpLast] = useState<string | null>(null);
  const [grpEmail, setGrpEmail] = useState<string | null>(null);
  const [grpStreet, setGrpStreet] = useState<string | null>(null);
  const [grpCity, setGrpCity] = useState<string | null>(null);
  const [grpState, setGrpState] = useState<string | null>(null);
  const [grpZip, setGrpZip] = useState<string | null>(null);

  function handleAddCorrelatedGroup() {
    const cols: Record<string, string> = {};
    if (newGroupType === 'PERSON_EMAIL') {
      if (grpFirst) cols.firstName = grpFirst;
      if (grpLast) cols.lastName = grpLast;
      if (grpEmail) cols.email = grpEmail;
    } else {
      if (grpStreet) cols.street = grpStreet;
      if (grpCity) cols.city = grpCity;
      if (grpState) cols.state = grpState;
      if (grpZip) cols.zip = grpZip;
    }
    if (Object.keys(cols).length < 2) {
      notifications.show({
        title: 'Pick at least 2 columns',
        message: 'A correlated group links 2 or more columns together.',
        color: 'orange',
      });
      return;
    }
    onUpdateTableConfig({
      correlatedGroups: [...(tableCfg.correlatedGroups ?? []), { type: newGroupType, columns: cols }],
    });
    setGrpFirst(null);
    setGrpLast(null);
    setGrpEmail(null);
    setGrpStreet(null);
    setGrpCity(null);
    setGrpState(null);
    setGrpZip(null);
    setShowAddGroupForm(false);
  }

  const groups = tableCfg.correlatedGroups ?? [];

  return (
    <Stack gap="sm">
      <Group justify="space-between" align="center" wrap="wrap" gap="xs">
        <Text size="xs" c="dimmed" style={{ flex: 1, minWidth: 240 }}>
          Built-in smart tuple generators: matching person names + emails (<code>PERSON_EMAIL</code>) or state-accurate
          US cities &amp; ZIP codes (<code>US_ADDRESS</code>). Need your own custom domain columns?
        </Text>
        <Button
          size="compact-xs"
          variant="subtle"
          color="gray"
          leftSection={<FileSpreadsheet size={12} />}
          onClick={onSwitchToLookups}
        >
          Use Custom Lookup CSVs →
        </Button>
      </Group>

      {withStableKeys(groups, (g) => `${g.type}|${JSON.stringify(g.columns ?? {})}`).map(
        ({ item: g, key, index: idx }) => (
          <RuleListRow
            key={key}
            canEdit={canEdit}
            removeLabel="Remove preset"
            onRemove={() => onUpdateTableConfig({ correlatedGroups: groups.filter((_, i) => i !== idx) })}
          >
            <Group gap="xs">
              <Badge size="xs" color="indigo" variant="light">
                {g.type}
              </Badge>
              <Text size="xs" ff="monospace">
                {Object.entries(g.columns ?? {})
                  .map(([k, v]) => `${k} → ${v}`)
                  .join(' · ')}
              </Text>
            </Group>
          </RuleListRow>
        )
      )}

      {!canEdit ? (
        groups.length === 0 && (
          <Text size="xs" c="dimmed" fs="italic">
            No built-in presets configured on this table.
          </Text>
        )
      ) : groups.length > 0 && !showAddGroupForm ? (
        <Group justify="flex-start">
          <Tooltip
            label="Add another preset if this table has multiple addresses (e.g. billing + shipping) or multiple contacts"
            withArrow
          >
            <Button
              size="xs"
              variant="light"
              leftSection={<Plus size={13} />}
              onClick={() => setShowAddGroupForm(true)}
            >
              Add Another Built-in Preset
            </Button>
          </Tooltip>
        </Group>
      ) : (
        <Group
          align="flex-end"
          gap="xs"
          wrap="wrap"
          p={groups.length > 0 ? 'xs' : 0}
          style={groups.length > 0 ? { border: '1px dashed var(--sdg-border)', borderRadius: 8 } : undefined}
        >
          <Select
            size="xs"
            label="Built-in Preset"
            w={190}
            data={[
              { value: 'PERSON_EMAIL', label: 'Person + Email' },
              { value: 'US_ADDRESS', label: 'US City / State / ZIP' },
            ]}
            value={newGroupType}
            onChange={(v) => setNewGroupType((v as 'PERSON_EMAIL' | 'US_ADDRESS') ?? 'PERSON_EMAIL')}
          />
          {newGroupType === 'PERSON_EMAIL' ? (
            <>
              <Select
                size="xs"
                label="First Name"
                w={140}
                clearable
                data={allColNames}
                value={grpFirst}
                onChange={setGrpFirst}
              />
              <Select
                size="xs"
                label="Last Name"
                w={140}
                clearable
                data={allColNames}
                value={grpLast}
                onChange={setGrpLast}
              />
              <Select
                size="xs"
                label="Email"
                w={140}
                clearable
                data={allColNames}
                value={grpEmail}
                onChange={setGrpEmail}
              />
            </>
          ) : (
            <>
              <Select
                size="xs"
                label="Street (opt)"
                w={130}
                clearable
                data={allColNames}
                value={grpStreet}
                onChange={setGrpStreet}
              />
              <Select
                size="xs"
                label="City"
                w={130}
                clearable
                data={allColNames}
                value={grpCity}
                onChange={setGrpCity}
              />
              <Select
                size="xs"
                label="State"
                w={130}
                clearable
                data={allColNames}
                value={grpState}
                onChange={setGrpState}
              />
              <Select size="xs" label="ZIP" w={130} clearable data={allColNames} value={grpZip} onChange={setGrpZip} />
            </>
          )}
          <Button size="xs" variant="light" leftSection={<Plus size={13} />} onClick={handleAddCorrelatedGroup}>
            Add Preset
          </Button>
          {groups.length > 0 && (
            <Button size="xs" variant="subtle" color="gray" onClick={() => setShowAddGroupForm(false)}>
              Cancel
            </Button>
          )}
        </Group>
      )}
    </Stack>
  );
}
