import {
  Button,
  Group,
  MultiSelect,
  NumberInput,
  Select,
  SimpleGrid,
  Stack,
  Switch,
  Text,
  Textarea,
  TextInput,
} from '@mantine/core';
import type { Dispatch, SetStateAction } from 'react';
import type { SaveVendScenarioRequest, VendOutputFormat, VendSeedMode } from '../../types';
import { RuleExamplePopover } from '../RuleExamplePopover';
import { StudioDrawer } from '../ui';

interface ScenarioFormModalProps {
  opened: boolean;
  editingSlug: string | null;
  form: SaveVendScenarioRequest;
  tableOptions: string[];
  saving: boolean;
  onChangeForm: Dispatch<SetStateAction<SaveVendScenarioRequest>>;
  onSave: () => void;
  onClose: () => void;
}

export function ScenarioFormModal({
  opened,
  editingSlug,
  form,
  tableOptions,
  saving,
  onChangeForm,
  onSave,
  onClose,
}: ScenarioFormModalProps) {
  return (
    <StudioDrawer
      opened={opened}
      onClose={onClose}
      tier="medium"
      title={
        <Group gap="xs">
          <Text fw={700} size="sm">
            {editingSlug ? `Edit Scenario · ${editingSlug}` : 'New Vending Scenario'}
          </Text>
          <RuleExamplePopover ruleId="vending-pools" size="sm" />
        </Group>
      }
      footer={
        <>
          <Button size="xs" variant="default" onClick={onClose}>
            Cancel
          </Button>
          <Button size="xs" color="indigo" loading={saving} onClick={onSave}>
            {editingSlug ? 'Save Changes' : 'Create Scenario'}
          </Button>
        </>
      }
    >
      <Stack gap="xs">
        <SimpleGrid cols={2} spacing="xs">
          <TextInput
            size="xs"
            required
            label="Display Name"
            placeholder="Enterprise Customer"
            value={form.displayName}
            onChange={(e) => onChangeForm((f) => ({ ...f, displayName: e.currentTarget.value }))}
          />
          <TextInput
            size="xs"
            label="Slug (optional)"
            placeholder="enterprise-customer"
            value={form.slug ?? ''}
            onChange={(e) => onChangeForm((f) => ({ ...f, slug: e.currentTarget.value }))}
          />
        </SimpleGrid>
        <Textarea
          size="xs"
          autosize
          minRows={1}
          maxRows={3}
          label="Description"
          value={form.description ?? ''}
          onChange={(e) => onChangeForm((f) => ({ ...f, description: e.currentTarget.value }))}
        />
        <MultiSelect
          size="xs"
          searchable
          clearable
          label="Subset Tables (optional)"
          data={tableOptions}
          value={form.subsetTables ?? []}
          onChange={(v) => onChangeForm((f) => ({ ...f, subsetTables: v }))}
        />
        <SimpleGrid cols={3} spacing="xs">
          <NumberInput
            size="xs"
            label="Rows / Table"
            min={1}
            max={1000}
            value={form.rowsPerTable ?? 1}
            onChange={(v) => onChangeForm((f) => ({ ...f, rowsPerTable: typeof v === 'number' ? v : 1 }))}
          />
          <Select
            size="xs"
            label="Output Format"
            data={['JSON', 'SQL', 'CSV']}
            value={form.outputFormat ?? 'JSON'}
            onChange={(v) => onChangeForm((f) => ({ ...f, outputFormat: (v as VendOutputFormat) ?? 'JSON' }))}
          />
          <Select
            size="xs"
            label="Seed Mode"
            data={['SEQUENTIAL', 'RANDOM', 'FIXED']}
            value={form.seedMode ?? 'SEQUENTIAL'}
            onChange={(v) => onChangeForm((f) => ({ ...f, seedMode: (v as VendSeedMode) ?? 'SEQUENTIAL' }))}
          />
        </SimpleGrid>
        <SimpleGrid cols={3} spacing="xs">
          <NumberInput
            size="xs"
            label="Default TTL (sec)"
            min={30}
            max={86400}
            value={form.defaultTtlSeconds ?? 900}
            onChange={(v) => onChangeForm((f) => ({ ...f, defaultTtlSeconds: typeof v === 'number' ? v : 900 }))}
          />
          <NumberInput
            size="xs"
            label="Pool Target Size"
            min={0}
            max={200}
            value={form.poolTargetSize ?? 0}
            onChange={(v) => onChangeForm((f) => ({ ...f, poolTargetSize: typeof v === 'number' ? v : 0 }))}
          />
          {form.seedMode === 'FIXED' && (
            <NumberInput
              size="xs"
              label="Fixed Seed"
              value={form.fixedSeed ?? ''}
              onChange={(v) => onChangeForm((f) => ({ ...f, fixedSeed: typeof v === 'number' ? v : null }))}
            />
          )}
        </SimpleGrid>
        <Group gap="md" mt={4}>
          <Switch
            size="xs"
            label="Include child tables"
            checked={form.includeChildren ?? true}
            onChange={(e) => onChangeForm((f) => ({ ...f, includeChildren: e.currentTarget.checked }))}
          />
          <Switch
            size="xs"
            label="Burn after use"
            checked={Boolean(form.burnAfterUse)}
            onChange={(e) => onChangeForm((f) => ({ ...f, burnAfterUse: e.currentTarget.checked }))}
          />
          <Switch
            size="xs"
            label="Auto-replenish"
            checked={form.autoReplenish ?? true}
            onChange={(e) => onChangeForm((f) => ({ ...f, autoReplenish: e.currentTarget.checked }))}
          />
        </Group>
      </Stack>
    </StudioDrawer>
  );
}
