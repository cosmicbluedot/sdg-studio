import {
  ActionIcon,
  Badge,
  Button,
  Card,
  Divider,
  Group,
  NumberInput,
  Select,
  Stack,
  Table,
  Text,
  TextInput,
  Title,
} from '@mantine/core';
import { Layers, Plus, RotateCcw, Save, Trash2, Wand2 } from 'lucide-react';
import { useState } from 'react';
import type { ColumnRuleConfig, GeneratorType, ProjectConfig } from '../../types';
import { EmptyState } from '../ui/EmptyState';

const TEMPLATE_TYPES: { value: GeneratorType; label: string }[] = [
  { value: 'PATTERN', label: 'Pattern Mask (e.g. CUST-#####)' },
  { value: 'SEQUENCE', label: 'Formatted Sequence (%09d)' },
  { value: 'REGEX', label: 'Regular Expression' },
  { value: 'FAKER', label: 'Faker / Enterprise Domain Preset' },
  { value: 'STRING', label: 'Random String (Length + Charset)' },
  { value: 'RANGE', label: 'Numeric Range' },
];

const ENTERPRISE_FAKER_PRESETS = [
  'finance.luhnCard',
  'finance.routingNumber',
  'finance.validIban',
  'finance.cusip',
  'finance.isin',
  'healthcare.npi',
  'auto.vin',
  'id.validSsn',
  'id.testSsn',
  'id.testEin',
  'name.fullName',
  'company.name',
  'commerce.productName',
  'internet.emailAddress',
  'phone.phoneNumber',
];

function summarizeTemplate(r: ColumnRuleConfig): string {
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

interface ColumnTemplatesSectionProps {
  config: ProjectConfig;
  isDirty: boolean;
  canEdit: boolean;
  saving: boolean;
  onConfigChange: (updated: ProjectConfig) => void;
  onSave: () => Promise<void>;
  onRevertConfig: () => void;
}

export function ColumnTemplatesSection({
  config,
  isDirty,
  canEdit,
  saving,
  onConfigChange,
  onSave,
  onRevertConfig,
}: ColumnTemplatesSectionProps) {
  const [showTemplateForm, setShowTemplateForm] = useState(false);

  // New template state
  const [tplName, setTplName] = useState('');
  const [tplType, setTplType] = useState<GeneratorType>('PATTERN');
  const [tplMask, setTplMask] = useState('ACC-####-????');
  const [tplRegex, setTplRegex] = useState('[A-Z]{3}-[0-9]{6}');
  const [tplStart, setTplStart] = useState<number>(100000001);
  const [tplFormat, setTplFormat] = useState('%09d');
  const [tplProvider, setTplProvider] = useState('finance.luhnCard');
  const [tplMin, setTplMin] = useState<number>(1);
  const [tplMax, setTplMax] = useState<number>(1000);

  // New wildcard column pattern state
  const [colPattern, setColPattern] = useState('');
  const [patternTemplate, setPatternTemplate] = useState<string | null>(null);

  const templates = config.templates ?? {};
  const patterns = config.templateColumnPatterns ?? {};

  function handleAddTemplate() {
    const key = tplName.trim().replace(/[^a-zA-Z0-9_-]+/g, '_');
    if (!key) return;
    const rule: ColumnRuleConfig = { type: tplType };
    if (tplType === 'PATTERN') rule.mask = tplMask;
    else if (tplType === 'REGEX') rule.regex = tplRegex;
    else if (tplType === 'SEQUENCE') {
      rule.start = tplStart;
      rule.step = 1;
      rule.format = tplFormat;
    } else if (tplType === 'FAKER') rule.provider = tplProvider;
    else if (tplType === 'RANGE') {
      rule.min = tplMin;
      rule.max = tplMax;
    } else if (tplType === 'STRING') {
      rule.minLength = Math.max(1, tplMin);
      rule.maxLength = Math.max(1, tplMax);
      rule.charset = 'ALPHANUMERIC_UPPER';
    }
    onConfigChange({
      ...config,
      templates: { ...templates, [key]: rule },
    });
    setTplName('');
  }

  function handleDeleteTemplate(key: string) {
    const nextTpls = { ...templates };
    delete nextTpls[key];
    const nextPats = { ...patterns };
    for (const [p, t] of Object.entries(nextPats)) {
      if (t === key) delete nextPats[p];
    }
    onConfigChange({ ...config, templates: nextTpls, templateColumnPatterns: nextPats });
  }

  function handleAddPattern() {
    if (!colPattern.trim() || !patternTemplate) return;
    onConfigChange({
      ...config,
      templateColumnPatterns: { ...patterns, [colPattern.trim()]: patternTemplate },
    });
    setColPattern('');
    setPatternTemplate(null);
  }

  return (
    <Card withBorder padding="md">
      <Stack gap="md">
        <Group justify="space-between" align="flex-start" wrap="wrap" gap="xs">
          <div>
            <Group gap="xs">
              <Layers size={17} color="var(--mantine-color-gray-6)" />
              <Title order={5}>Reusable Column Templates ({Object.keys(templates).length})</Title>
              {isDirty && (
                <Badge size="xs" color="orange" variant="light">
                  Unsaved changes
                </Badge>
              )}
            </Group>
            <Text size="xs" c="dimmed">
              Define reusable rules once (e.g., 9-digit member IDs, Luhn-valid test cards, ABA routing numbers) and
              apply them across tables or auto-match by column name pattern.
            </Text>
          </div>
          {canEdit && (
            <Group gap="xs">
              <Button
                size="xs"
                variant="default"
                leftSection={<RotateCcw size={13} />}
                disabled={!isDirty}
                onClick={onRevertConfig}
              >
                Revert
              </Button>
              <Button size="xs" leftSection={<Save size={13} />} loading={saving} disabled={!isDirty} onClick={onSave}>
                Save Changes
              </Button>
            </Group>
          )}
        </Group>

        {Object.keys(templates).length > 0 && (
          <Table striped withTableBorder fz="xs">
            <Table.Thead>
              <Table.Tr>
                <Table.Th>Template Name</Table.Th>
                <Table.Th>Generator Type</Table.Th>
                <Table.Th>Configuration</Table.Th>
                <Table.Th w={48} />
              </Table.Tr>
            </Table.Thead>
            <Table.Tbody>
              {Object.entries(templates).map(([name, rule]) => (
                <Table.Tr key={name}>
                  <Table.Td fw={600} ff="monospace">
                    {name}
                  </Table.Td>
                  <Table.Td>
                    <Badge size="xs" variant="light" color="gray">
                      {rule.type}
                    </Badge>
                  </Table.Td>
                  <Table.Td ff="monospace" c="dimmed">
                    {summarizeTemplate(rule)}
                  </Table.Td>
                  <Table.Td>
                    <ActionIcon
                      className="sdg-danger-hover"
                      size={24}
                      variant="subtle"
                      color="gray"
                      aria-label={`Delete template ${name}`}
                      onClick={() => handleDeleteTemplate(name)}
                    >
                      <Trash2 size={14} />
                    </ActionIcon>
                  </Table.Td>
                </Table.Tr>
              ))}
            </Table.Tbody>
          </Table>
        )}

        {Object.keys(templates).length === 0 && !showTemplateForm ? (
          <EmptyState
            compact
            icon={<Layers size={16} />}
            title="No reusable column templates yet"
            description="Define shared masks, Luhn card generators, or domain patterns once and apply them across any table."
            action={
              canEdit ? (
                <Button
                  size="xs"
                  variant="light"
                  leftSection={<Plus size={13} />}
                  onClick={() => setShowTemplateForm(true)}
                >
                  Add Column Template
                </Button>
              ) : undefined
            }
          />
        ) : (
          <>
            <Group align="flex-end" gap="xs" wrap="wrap">
              <TextInput
                size="xs"
                label="Template Name"
                placeholder="luhn_test_card"
                w={170}
                value={tplName}
                onChange={(e) => setTplName(e.currentTarget.value)}
              />
              <Select
                size="xs"
                label="Generator Type"
                w={220}
                data={TEMPLATE_TYPES}
                value={tplType}
                onChange={(v) => setTplType((v as GeneratorType) ?? 'PATTERN')}
              />
              {tplType === 'PATTERN' && (
                <TextInput
                  size="xs"
                  label="Mask"
                  w={170}
                  ff="monospace"
                  value={tplMask}
                  onChange={(e) => setTplMask(e.currentTarget.value)}
                />
              )}
              {tplType === 'REGEX' && (
                <TextInput
                  size="xs"
                  label="Regex"
                  w={180}
                  ff="monospace"
                  value={tplRegex}
                  onChange={(e) => setTplRegex(e.currentTarget.value)}
                />
              )}
              {tplType === 'SEQUENCE' && (
                <>
                  <NumberInput
                    size="xs"
                    label="Start"
                    w={120}
                    value={tplStart}
                    onChange={(v) => setTplStart(Number(v) || 1)}
                  />
                  <TextInput
                    size="xs"
                    label="Format"
                    w={100}
                    ff="monospace"
                    value={tplFormat}
                    onChange={(e) => setTplFormat(e.currentTarget.value)}
                  />
                </>
              )}
              {tplType === 'FAKER' && (
                <Select
                  size="xs"
                  label="Provider / Domain Preset"
                  w={210}
                  searchable
                  data={ENTERPRISE_FAKER_PRESETS}
                  value={tplProvider}
                  onChange={(v) => setTplProvider(v ?? 'finance.luhnCard')}
                />
              )}
              {(tplType === 'RANGE' || tplType === 'STRING') && (
                <>
                  <NumberInput
                    size="xs"
                    label="Min"
                    w={90}
                    value={tplMin}
                    onChange={(v) => setTplMin(Number(v) || 1)}
                  />
                  <NumberInput
                    size="xs"
                    label="Max"
                    w={90}
                    value={tplMax}
                    onChange={(v) => setTplMax(Number(v) || 100)}
                  />
                </>
              )}
              <Button
                size="xs"
                variant="light"
                leftSection={<Plus size={13} />}
                disabled={!tplName.trim()}
                onClick={handleAddTemplate}
              >
                Add Template
              </Button>
              {Object.keys(templates).length === 0 && (
                <Button size="xs" variant="subtle" color="gray" onClick={() => setShowTemplateForm(false)}>
                  Cancel
                </Button>
              )}
            </Group>

            {Object.keys(templates).length > 0 && (
              <>
                <Divider label="Auto-Apply by Column Name Wildcard" labelPosition="left" />

                {Object.keys(patterns).length > 0 && (
                  <Group gap="xs" wrap="wrap">
                    {Object.entries(patterns).map(([pat, tpl]) => (
                      <Badge
                        key={pat}
                        size="md"
                        variant="light"
                        color="indigo"
                        rightSection={
                          <ActionIcon
                            size={24}
                            variant="transparent"
                            color="indigo"
                            aria-label={`Remove wildcard pattern ${pat}`}
                            onClick={() => {
                              const next = { ...patterns };
                              delete next[pat];
                              onConfigChange({ ...config, templateColumnPatterns: next });
                            }}
                          >
                            <Trash2 size={11} />
                          </ActionIcon>
                        }
                      >
                        {pat} → {tpl}
                      </Badge>
                    ))}
                  </Group>
                )}

                <Group align="flex-end" gap="xs" wrap="wrap">
                  <TextInput
                    size="xs"
                    label="Column Name Pattern (wildcard *)"
                    placeholder="*_MEMBER_ID"
                    w={210}
                    ff="monospace"
                    value={colPattern}
                    onChange={(e) => setColPattern(e.currentTarget.value)}
                  />
                  <Select
                    size="xs"
                    label="Apply Template"
                    placeholder="Pick template"
                    w={190}
                    data={Object.keys(templates)}
                    value={patternTemplate}
                    onChange={setPatternTemplate}
                  />
                  <Button
                    size="xs"
                    variant="light"
                    leftSection={<Wand2 size={13} />}
                    disabled={!colPattern.trim() || !patternTemplate}
                    onClick={handleAddPattern}
                  >
                    Add Pattern Rule
                  </Button>
                </Group>
              </>
            )}
          </>
        )}
      </Stack>
    </Card>
  );
}
