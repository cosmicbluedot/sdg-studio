import { useState } from 'react';
import {
  ActionIcon,
  Badge,
  Button,
  Card,
  Divider,
  Group,
  NumberInput,
  Select,
  SimpleGrid,
  Stack,
  Table,
  Text,
  TextInput,
  Title,
} from '@mantine/core';
import { Globe, Layers, Plus, RotateCcw, Save, ShieldCheck, Trash2, Wand2 } from 'lucide-react';
import {
  formatTableId,
  type AssertionConfig,
  type ColumnRuleConfig,
  type GeneratorType,
  type ProjectConfig,
  type SchemaResponse,
} from '../types';

const LOCALE_OPTIONS = [
  { value: 'en-US', label: 'English (United States) — en-US' },
  { value: 'en-GB', label: 'English (United Kingdom) — en-GB' },
  { value: 'en-IN', label: 'English (India) — en-IN' },
  { value: 'de-DE', label: 'German (Germany) — de-DE' },
  { value: 'fr-FR', label: 'French (France) — fr-FR' },
  { value: 'es-MX', label: 'Spanish (Mexico) — es-MX' },
  { value: 'pt-BR', label: 'Portuguese (Brazil) — pt-BR' },
  { value: 'ja-JP', label: 'Japanese (Japan) — ja-JP' },
];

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
  'finance.iban',
  'id.testSsn',
  'id.testEin',
  'name.fullName',
  'company.name',
  'commerce.productName',
  'internet.emailAddress',
  'phone.phoneNumber',
];

interface TemplatesViewProps {
  schema: SchemaResponse;
  config: ProjectConfig;
  isDirty: boolean;
  canEdit?: boolean;
  onConfigChange: (updated: ProjectConfig) => void;
  onSaveConfig: (updated: ProjectConfig) => Promise<void>;
  onRevertConfig: () => void;
}

export function TemplatesView({
  schema,
  config,
  isDirty,
  canEdit = true,
  onConfigChange,
  onSaveConfig,
  onRevertConfig,
}: TemplatesViewProps) {
  const [saving, setSaving] = useState(false);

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

  // New quality assertion state
  const [asName, setAsName] = useState('');
  const [asTable, setAsTable] = useState<string | null>(null);
  const [asMinRows, setAsMinRows] = useState<number | string>('');
  const [asMaxRows, setAsMaxRows] = useState<number | string>('');
  const [asCol, setAsCol] = useState<string | null>(null);
  const [asMaxNullPct, setAsMaxNullPct] = useState<number | string>('');
  const [asMinDistinct, setAsMinDistinct] = useState<number | string>('');

  const templates = config.templates ?? {};
  const patterns = config.templateColumnPatterns ?? {};
  const assertions = config.assertions ?? [];
  const tableOptions = schema.tables.map((t) => formatTableId(t.id));
  const selectedAsTableDef = schema.tables.find((t) => formatTableId(t.id) === asTable);

  async function handleSave() {
    setSaving(true);
    try {
      await onSaveConfig(config);
    } finally {
      setSaving(false);
    }
  }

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

  function handleAddAssertion() {
    if (!asTable) return;
    const next: AssertionConfig = {
      name: asName.trim() || `Check ${asTable}`,
      table: asTable,
      column: asCol || undefined,
      minRows: asMinRows !== '' ? Number(asMinRows) : undefined,
      maxRows: asMaxRows !== '' ? Number(asMaxRows) : undefined,
      maxNullRate: asMaxNullPct !== '' ? Number(asMaxNullPct) / 100 : undefined,
      minDistinct: asMinDistinct !== '' ? Number(asMinDistinct) : undefined,
    };
    onConfigChange({ ...config, assertions: [...assertions, next] });
    setAsName('');
    setAsMinRows('');
    setAsMaxRows('');
    setAsCol(null);
    setAsMaxNullPct('');
    setAsMinDistinct('');
  }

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

  return (
    <fieldset disabled={!canEdit} style={{ border: 0, padding: 0, margin: 0, minWidth: 0 }}>
    <Stack gap="lg">
      {/* Global Project Settings: Locale, Seed, Default Rows, Edge-Case Rate */}
      <Card withBorder padding="md">
        <Stack gap="sm">
          <Group justify="space-between" wrap="wrap">
            <Group gap="xs">
              <Globe size={17} color="var(--mantine-color-indigo-6)" />
              <Title order={5}>Project Defaults &amp; Datafaker Locale</Title>
              {isDirty && (
                <Badge size="xs" color="orange" variant="light">
                  Unsaved changes
                </Badge>
              )}
            </Group>
            {canEdit && (
              <Group gap="xs">
                <Button size="xs" variant="default" leftSection={<RotateCcw size={13} />} disabled={!isDirty} onClick={onRevertConfig}>
                  Revert
                </Button>
                <Button size="xs" leftSection={<Save size={13} />} loading={saving} disabled={!isDirty} onClick={handleSave}>
                  Save Project Settings
                </Button>
              </Group>
            )}
          </Group>

          <SimpleGrid cols={{ base: 1, sm: 2, md: 5 }} spacing="sm">
            <Select
              size="xs"
              label="Datafaker Locale"
              data={LOCALE_OPTIONS}
              value={config.locale ?? 'en-US'}
              onChange={(v) => onConfigChange({ ...config, locale: v ?? 'en-US' })}
            />
            <TextInput
              size="xs"
              label="Reference Date (for TODAY)"
              placeholder="Live today (or YYYY-MM-DD)"
              value={config.referenceDate ?? ''}
              onChange={(e) => {
                const v = e.currentTarget.value.trim();
                onConfigChange({ ...config, referenceDate: v || undefined });
              }}
            />
            <NumberInput
              size="xs"
              label="Default Seed"
              value={config.seed}
              onChange={(v) => onConfigChange({ ...config, seed: Number(v) || 42 })}
            />
            <NumberInput
              size="xs"
              label="Default Rows / Table"
              min={1}
              value={config.defaultRows}
              onChange={(v) => onConfigChange({ ...config, defaultRows: Number(v) || 100 })}
            />
            <NumberInput
              size="xs"
              label="Edge-Case Injection (%)"
              min={0}
              max={50}
              value={Math.round((config.edgeCaseRate ?? 0) * 100)}
              onChange={(v) => onConfigChange({ ...config, edgeCaseRate: (Number(v) || 0) / 100 })}
            />
          </SimpleGrid>
        </Stack>
      </Card>

      {/* Reusable Rule Templates */}
      <Card withBorder padding="md">
        <Stack gap="md">
          <div>
            <Group gap="xs">
              <Layers size={17} color="var(--mantine-color-violet-6)" />
              <Title order={5}>Reusable Column Templates ({Object.keys(templates).length})</Title>
            </Group>
            <Text size="xs" c="dimmed">
              Define reusable rules once (e.g., 9-digit member IDs, Luhn-valid test cards, ABA routing numbers) and apply them across tables or auto-match by column name pattern.
            </Text>
          </div>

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
                      <Badge size="xs" variant="light" color="violet">
                        {rule.type}
                      </Badge>
                    </Table.Td>
                    <Table.Td ff="monospace" c="dimmed">
                      {summarizeTemplate(rule)}
                    </Table.Td>
                    <Table.Td>
                      <ActionIcon size="sm" variant="subtle" color="red" onClick={() => handleDeleteTemplate(name)}>
                        <Trash2 size={14} />
                      </ActionIcon>
                    </Table.Td>
                  </Table.Tr>
                ))}
              </Table.Tbody>
            </Table>
          )}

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
              <TextInput size="xs" label="Mask" w={170} ff="monospace" value={tplMask} onChange={(e) => setTplMask(e.currentTarget.value)} />
            )}
            {tplType === 'REGEX' && (
              <TextInput size="xs" label="Regex" w={180} ff="monospace" value={tplRegex} onChange={(e) => setTplRegex(e.currentTarget.value)} />
            )}
            {tplType === 'SEQUENCE' && (
              <>
                <NumberInput size="xs" label="Start" w={120} value={tplStart} onChange={(v) => setTplStart(Number(v) || 1)} />
                <TextInput size="xs" label="Format" w={100} ff="monospace" value={tplFormat} onChange={(e) => setTplFormat(e.currentTarget.value)} />
              </>
            )}
            {tplType === 'FAKER' && (
              <Select size="xs" label="Provider / Domain Preset" w={210} searchable data={ENTERPRISE_FAKER_PRESETS} value={tplProvider} onChange={(v) => setTplProvider(v ?? 'finance.luhnCard')} />
            )}
            {(tplType === 'RANGE' || tplType === 'STRING') && (
              <>
                <NumberInput size="xs" label="Min" w={90} value={tplMin} onChange={(v) => setTplMin(Number(v) || 1)} />
                <NumberInput size="xs" label="Max" w={90} value={tplMax} onChange={(v) => setTplMax(Number(v) || 100)} />
              </>
            )}
            <Button size="xs" variant="light" leftSection={<Plus size={13} />} disabled={!tplName.trim()} onClick={handleAddTemplate}>
              Add Template
            </Button>
          </Group>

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
                      size="xs"
                      variant="transparent"
                      color="indigo"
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
              disabled={Object.keys(templates).length === 0}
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
        </Stack>
      </Card>

      {/* Quality-Gate Assertions for CI/CD */}
      <Card withBorder padding="md">
        <Stack gap="md">
          <div>
            <Group gap="xs">
              <ShieldCheck size={17} color="var(--mantine-color-teal-6)" />
              <Title order={5}>Quality-Gate Assertions ({assertions.length})</Title>
            </Group>
            <Text size="xs" c="dimmed">
              Evaluated after every generation run in the Quality Report — and causes <code>sdg-cli</code> to fail CI builds if any assertion is violated.
            </Text>
          </div>

          {assertions.length > 0 && (
            <Table striped withTableBorder fz="xs">
              <Table.Thead>
                <Table.Tr>
                  <Table.Th>Name</Table.Th>
                  <Table.Th>Table</Table.Th>
                  <Table.Th>Checks</Table.Th>
                  <Table.Th w={48} />
                </Table.Tr>
              </Table.Thead>
              <Table.Tbody>
                {assertions.map((a, idx) => (
                  <Table.Tr key={idx}>
                    <Table.Td fw={600}>{a.name || `Assertion ${idx + 1}`}</Table.Td>
                    <Table.Td ff="monospace">{a.table}</Table.Td>
                    <Table.Td ff="monospace" c="dimmed">
                      {[
                        a.minRows != null ? `minRows >= ${a.minRows}` : null,
                        a.maxRows != null ? `maxRows <= ${a.maxRows}` : null,
                        a.column && a.maxNullRate != null ? `${a.column} null <= ${Math.round(a.maxNullRate * 100)}%` : null,
                        a.column && a.minDistinct != null ? `${a.column} distinct >= ${a.minDistinct}` : null,
                      ]
                        .filter(Boolean)
                        .join(' · ')}
                    </Table.Td>
                    <Table.Td>
                      <ActionIcon
                        size="sm"
                        variant="subtle"
                        color="red"
                        onClick={() => onConfigChange({ ...config, assertions: assertions.filter((_, i) => i !== idx) })}
                      >
                        <Trash2 size={14} />
                      </ActionIcon>
                    </Table.Td>
                  </Table.Tr>
                ))}
              </Table.Tbody>
            </Table>
          )}

          <Group align="flex-end" gap="xs" wrap="wrap">
            <TextInput size="xs" label="Assertion Name" placeholder="At least 50 orders" w={170} value={asName} onChange={(e) => setAsName(e.currentTarget.value)} />
            <Select
              size="xs"
              label="Table"
              placeholder="Select table"
              searchable
              w={210}
              data={tableOptions}
              value={asTable}
              onChange={(v) => {
                setAsTable(v);
                setAsCol(null);
              }}
            />
            <NumberInput size="xs" label="Min Rows" w={95} min={0} value={asMinRows} onChange={setAsMinRows} />
            <NumberInput size="xs" label="Max Rows" w={95} min={0} value={asMaxRows} onChange={setAsMaxRows} />
            <Select
              size="xs"
              label="Column (opt)"
              clearable
              w={140}
              data={(selectedAsTableDef?.columns ?? []).map((c) => c.name)}
              value={asCol}
              onChange={setAsCol}
              disabled={!selectedAsTableDef}
            />
            <NumberInput size="xs" label="Max Null %" w={90} min={0} max={100} value={asMaxNullPct} onChange={setAsMaxNullPct} disabled={!asCol} />
            <NumberInput size="xs" label="Min Distinct" w={100} min={1} value={asMinDistinct} onChange={setAsMinDistinct} disabled={!asCol} />
            <Button size="xs" variant="light" color="teal" leftSection={<Plus size={13} />} disabled={!asTable} onClick={handleAddAssertion}>
              Add Assertion
            </Button>
          </Group>
        </Stack>
      </Card>
    </Stack>
    </fieldset>
  );
}
