import { Button, Group, NumberInput, Select, Stack, TextInput } from '@mantine/core';
import { Check, Layers, Plus } from 'lucide-react';
import type { ColumnRuleConfig, GeneratorType } from '../../types';
import { buildFakerSelectData } from '../tables/fakerPresets';
import { StudioDrawer } from '../ui';

export const QUICK_STARTER_TEMPLATES: Array<{
  key: string;
  label: string;
  rule: ColumnRuleConfig;
  pattern?: string;
}> = [
  {
    key: 'luhn_card',
    label: 'Luhn Test Card',
    rule: { type: 'FAKER', provider: 'finance.luhnCard' },
    pattern: '*_CARD_NUM',
  },
  {
    key: 'aba_routing',
    label: 'ABA Routing',
    rule: { type: 'FAKER', provider: 'finance.routingNumber' },
    pattern: '*_ROUTING*',
  },
  { key: 'valid_iban', label: 'ISO IBAN', rule: { type: 'FAKER', provider: 'finance.validIban' }, pattern: '*_IBAN' },
  { key: 'test_ssn', label: 'Test SSN (900-xx)', rule: { type: 'FAKER', provider: 'id.testSsn' }, pattern: '*_SSN' },
  {
    key: 'account_code',
    label: 'Account Code',
    rule: { type: 'PATTERN', mask: 'ACC-####-????' },
    pattern: '*_ACCOUNT_CODE',
  },
];

export function summarizeTemplate(r: ColumnRuleConfig): string {
  switch (r.type) {
    case 'PATTERN':
      return r.mask ?? '';
    case 'SEQUENCE':
      return `${r.format || '%d'} from ${r.start ?? 1}`;
    case 'REGEX':
      return r.regex ?? '';
    case 'FAKER':
      return r.provider ?? '';
    case 'RANGE':
      return `${r.min ?? 0} .. ${r.max ?? 1000}`;
    case 'STRING':
      return `${r.minLength ?? 4}–${r.maxLength ?? 16} chars`;
    default:
      return r.type ?? 'AUTO';
  }
}

const TEMPLATE_TYPES: { value: GeneratorType; label: string }[] = [
  { value: 'PATTERN', label: 'Pattern Mask (e.g. CUST-#####)' },
  { value: 'SEQUENCE', label: 'Formatted Sequence (%09d)' },
  { value: 'REGEX', label: 'Regular Expression' },
  { value: 'FAKER', label: 'Faker / Enterprise Domain Preset' },
  { value: 'STRING', label: 'Random String (Length + Charset)' },
  { value: 'RANGE', label: 'Numeric Range' },
];

export interface ColumnTemplateDrawerProps {
  opened: boolean;
  editingKey: string | null;
  tplName: string;
  tplType: GeneratorType;
  tplMask: string;
  tplRegex: string;
  tplStart: number;
  tplFormat: string;
  tplProvider: string;
  tplMin: number;
  tplMax: number;
  tplWildcard: string;
  onNameChange: (v: string) => void;
  onTypeChange: (v: GeneratorType) => void;
  onMaskChange: (v: string) => void;
  onRegexChange: (v: string) => void;
  onStartChange: (v: number) => void;
  onFormatChange: (v: string) => void;
  onProviderChange: (v: string) => void;
  onMinChange: (v: number) => void;
  onMaxChange: (v: number) => void;
  onWildcardChange: (v: string) => void;
  onClose: () => void;
  onSave: () => void;
}

export function ColumnTemplateDrawer({
  opened,
  editingKey,
  tplName,
  tplType,
  tplMask,
  tplRegex,
  tplStart,
  tplFormat,
  tplProvider,
  tplMin,
  tplMax,
  tplWildcard,
  onNameChange,
  onTypeChange,
  onMaskChange,
  onRegexChange,
  onStartChange,
  onFormatChange,
  onProviderChange,
  onMinChange,
  onMaxChange,
  onWildcardChange,
  onClose,
  onSave,
}: ColumnTemplateDrawerProps) {
  const isEditing = editingKey != null;

  return (
    <StudioDrawer
      opened={opened}
      onClose={onClose}
      tier="narrow"
      title={isEditing ? `Edit Column Template — ${editingKey}` : 'New Column Template'}
      subtitle={
        isEditing
          ? 'Update the reusable generator rule. Existing wildcard bindings are preserved.'
          : 'Create a reusable generator rule and optionally auto-bind it to columns matching a wildcard pattern.'
      }
      icon={<Layers size={16} aria-hidden="true" />}
      footer={
        <>
          <Button size="xs" variant="default" onClick={onClose}>
            Cancel
          </Button>
          <Button
            size="xs"
            color="indigo"
            leftSection={isEditing ? <Check size={13} aria-hidden="true" /> : <Plus size={13} aria-hidden="true" />}
            disabled={!tplName.trim()}
            onClick={onSave}
          >
            {isEditing ? 'Save Template' : 'Add Template'}
          </Button>
        </>
      }
    >
      <Stack gap="sm">
        <TextInput
          size="xs"
          label="Template Name"
          placeholder="luhn_test_card"
          value={tplName}
          onChange={(e) => onNameChange(e.currentTarget.value)}
        />
        <Select
          size="xs"
          label="Generator Type"
          data={TEMPLATE_TYPES}
          value={tplType}
          onChange={(v) => onTypeChange((v as GeneratorType) ?? 'PATTERN')}
        />
        {tplType === 'PATTERN' && (
          <TextInput
            size="xs"
            label="Mask"
            ff="monospace"
            value={tplMask}
            onChange={(e) => onMaskChange(e.currentTarget.value)}
          />
        )}
        {tplType === 'REGEX' && (
          <TextInput
            size="xs"
            label="Regex"
            ff="monospace"
            value={tplRegex}
            onChange={(e) => onRegexChange(e.currentTarget.value)}
          />
        )}
        {tplType === 'SEQUENCE' && (
          <Group grow>
            <NumberInput size="xs" label="Start" value={tplStart} onChange={(v) => onStartChange(Number(v) || 1)} />
            <TextInput
              size="xs"
              label="Format"
              ff="monospace"
              value={tplFormat}
              onChange={(e) => onFormatChange(e.currentTarget.value)}
            />
          </Group>
        )}
        {tplType === 'FAKER' && (
          <Select
            size="xs"
            label="Provider / Domain Preset"
            searchable
            maxDropdownHeight={320}
            data={buildFakerSelectData(tplProvider)}
            value={tplProvider}
            onChange={(v) => onProviderChange(v ?? 'finance.luhnCard')}
          />
        )}
        {(tplType === 'RANGE' || tplType === 'STRING') && (
          <Group grow>
            <NumberInput size="xs" label="Min" value={tplMin} onChange={(v) => onMinChange(Number(v) || 1)} />
            <NumberInput size="xs" label="Max" value={tplMax} onChange={(v) => onMaxChange(Number(v) || 100)} />
          </Group>
        )}
        <TextInput
          size="xs"
          label={isEditing ? 'Add Auto-Bind Wildcard Pattern (optional)' : 'Auto-Bind Wildcard Pattern (optional)'}
          description="Automatically applies this template to any matching column name (e.g. *_CARD_NUM)"
          placeholder="*_MEMBER_ID"
          ff="monospace"
          value={tplWildcard}
          onChange={(e) => onWildcardChange(e.currentTarget.value)}
        />
      </Stack>
    </StudioDrawer>
  );
}
