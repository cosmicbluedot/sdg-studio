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
  Stack,
  Table,
  Text,
  TextInput,
  Title,
} from '@mantine/core';
import { Layers, Plus, RotateCcw, Save, ShieldCheck, Trash2, Wand2 } from 'lucide-react';
import {
  formatTableId,
  type AssertionConfig,
  type ColumnRuleConfig,
  type GeneratorType,
  type ProjectConfig,
  type SchemaResponse,
} from '../types';
import { formatSpelToPlainEnglish } from './VisualConditionBuilder';
import { INVARIANT_TYPE_LABELS } from './RuleExamplePopover';
import { withStableKeys } from '../utils/listKeys';
import { EmptyState } from './ui/EmptyState';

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

interface TemplatesViewProps {
  schema: SchemaResponse;
  config: ProjectConfig;
  isDirty: boolean;
  canEdit?: boolean;
  onConfigChange: (updated: ProjectConfig) => void;
  onSaveConfig: (updated: ProjectConfig) => Promise<void>;
  onRevertConfig: () => void;
  onOpenBusinessRules?: () => void;
}

export function TemplatesView({
  schema,
  config,
  isDirty,
  canEdit = true,
  onConfigChange,
  onSaveConfig,
  onRevertConfig,
  onOpenBusinessRules,
}: TemplatesViewProps) {
  const [saving, setSaving] = useState(false);
  const [showTemplateForm, setShowTemplateForm] = useState(false);
  const [showAssertionForm, setShowAssertionForm] = useState(false);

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
  const invariants = config.invariants ?? [];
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
        {/* Reusable Rule Templates */}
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
                  <Button
                    size="xs"
                    leftSection={<Save size={13} />}
                    loading={saving}
                    disabled={!isDirty}
                    onClick={handleSave}
                  >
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

        {/* Quality-Gate Assertions for CI/CD */}
        <Card withBorder padding="md">
          <Stack gap="md">
            <div>
              <Group gap="xs">
                <ShieldCheck size={17} color="var(--mantine-color-teal-6)" />
                <Title order={5}>Quality-Gate Assertions ({assertions.length})</Title>
              </Group>
              <Text size="xs" c="dimmed">
                Evaluated after every generation run in the Quality Report — and causes <code>sdg-cli</code> to fail CI
                builds if any assertion is violated.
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
                  {withStableKeys(assertions, (a) => `${a.name ?? ''}|${a.table}|${a.column ?? ''}`).map(
                    ({ item: a, key, index: idx }) => (
                      <Table.Tr key={key}>
                        <Table.Td fw={600}>{a.name || `Assertion ${idx + 1}`}</Table.Td>
                        <Table.Td ff="monospace">{a.table}</Table.Td>
                        <Table.Td ff="monospace" c="dimmed">
                          {[
                            a.minRows != null ? `minRows >= ${a.minRows}` : null,
                            a.maxRows != null ? `maxRows <= ${a.maxRows}` : null,
                            a.column && a.maxNullRate != null
                              ? `${a.column} null <= ${Math.round(a.maxNullRate * 100)}%`
                              : null,
                            a.column && a.minDistinct != null ? `${a.column} distinct >= ${a.minDistinct}` : null,
                          ]
                            .filter(Boolean)
                            .join(' · ')}
                        </Table.Td>
                        <Table.Td>
                          <ActionIcon
                            className="sdg-danger-hover"
                            size={24}
                            variant="subtle"
                            color="gray"
                            aria-label={`Delete assertion for ${a.table}`}
                            onClick={() =>
                              onConfigChange({ ...config, assertions: assertions.filter((_, i) => i !== idx) })
                            }
                          >
                            <Trash2 size={14} />
                          </ActionIcon>
                        </Table.Td>
                      </Table.Tr>
                    )
                  )}
                </Table.Tbody>
              </Table>
            )}

            {assertions.length === 0 && !showAssertionForm ? (
              <EmptyState
                compact
                icon={<ShieldCheck size={16} />}
                title="No quality-gate assertions configured"
                description="Add row-count, null-rate, or distinct-value thresholds enforced in Quality Reports and CI builds."
                action={
                  canEdit ? (
                    <Button
                      size="xs"
                      variant="light"
                      leftSection={<Plus size={13} />}
                      onClick={() => setShowAssertionForm(true)}
                    >
                      Add Quality Assertion
                    </Button>
                  ) : undefined
                }
              />
            ) : (
              <Group align="flex-end" gap="xs" wrap="wrap">
                <TextInput
                  size="xs"
                  label="Assertion Name"
                  placeholder="At least 50 orders"
                  w={170}
                  value={asName}
                  onChange={(e) => setAsName(e.currentTarget.value)}
                />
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
                <NumberInput
                  size="xs"
                  label="Max Null %"
                  w={90}
                  min={0}
                  max={100}
                  value={asMaxNullPct}
                  onChange={setAsMaxNullPct}
                  disabled={!asCol}
                />
                <NumberInput
                  size="xs"
                  label="Min Distinct"
                  w={100}
                  min={1}
                  value={asMinDistinct}
                  onChange={setAsMinDistinct}
                  disabled={!asCol}
                />
                <Button
                  size="xs"
                  variant="light"
                  leftSection={<Plus size={13} />}
                  disabled={!asTable}
                  onClick={handleAddAssertion}
                >
                  Add Assertion
                </Button>
                {assertions.length === 0 && (
                  <Button size="xs" variant="subtle" color="gray" onClick={() => setShowAssertionForm(false)}>
                    Cancel
                  </Button>
                )}
              </Group>
            )}
          </Stack>
        </Card>

        {/* Active Business-Rule Verification Checks (managed from Business Rules & Lifecycles) */}
        <Card withBorder padding="md">
          <Stack gap="md">
            <Group justify="space-between" align="flex-start" wrap="wrap" gap="xs">
              <div>
                <Group gap="xs">
                  <ShieldCheck size={17} color="var(--mantine-color-indigo-6)" />
                  <Title order={5}>Active Business-Rule Verification Checks ({invariants.length})</Title>
                </Group>
                <Text size="xs" c="dimmed">
                  Automatically verified after every generation run in the Quality Report &amp; CI pipeline. Create or
                  edit rules in <strong>Business Rules &amp; Lifecycles</strong> — checks are attached automatically.
                </Text>
              </div>
              {onOpenBusinessRules && (
                <Button size="xs" variant="light" color="indigo" onClick={onOpenBusinessRules}>
                  Manage in Business Rules →
                </Button>
              )}
            </Group>

            {invariants.length === 0 ? (
              <EmptyState
                compact
                icon={<ShieldCheck size={16} />}
                title="No business-rule verification checks attached"
                description="Add rules in Business Rules & Lifecycles with Auto-Verify enabled to check them on every run."
              />
            ) : (
              <Table striped withTableBorder fz="xs">
                <Table.Thead>
                  <Table.Tr>
                    <Table.Th>Verification Check</Table.Th>
                    <Table.Th>Type</Table.Th>
                    <Table.Th>Target</Table.Th>
                    <Table.Th>Condition</Table.Th>
                    <Table.Th w={48} />
                  </Table.Tr>
                </Table.Thead>
                <Table.Tbody>
                  {withStableKeys(
                    invariants,
                    (inv) => `${inv.name ?? ''}|${inv.type}|${inv.table}|${inv.childTable ?? ''}`
                  ).map(({ item: inv, key, index: idx }) => (
                    <Table.Tr key={key}>
                      <Table.Td fw={600}>{inv.name || `Check ${idx + 1}`}</Table.Td>
                      <Table.Td>
                        <Badge size="xs" color={INVARIANT_TYPE_LABELS[inv.type]?.color ?? 'indigo'} variant="light">
                          {INVARIANT_TYPE_LABELS[inv.type]?.label ?? inv.type}
                        </Badge>
                      </Table.Td>
                      <Table.Td ff="monospace">
                        {inv.table}
                        {inv.childTable ? ` → ${inv.childTable}` : ''}
                      </Table.Td>
                      <Table.Td c="dimmed">
                        {[
                          inv.when ? `when ${formatSpelToPlainEnglish(inv.when)}` : null,
                          inv.minCount != null ? `min ${inv.minCount}` : null,
                          inv.maxCount != null ? `max ${inv.maxCount}` : null,
                          inv.expression ? formatSpelToPlainEnglish(inv.expression) : null,
                          inv.firstMatchExpression
                            ? `starts with ${formatSpelToPlainEnglish(inv.firstMatchExpression)}`
                            : null,
                          inv.sumColumn
                            ? `SUM(${inv.sumColumn}) = ${inv.expectedTotalExpression ? formatSpelToPlainEnglish(inv.expectedTotalExpression) : inv.expectedTotal}`
                            : null,
                          inv.type === 'SCOPED_FK' && inv.localColumn && inv.matchColumn
                            ? `FK [${(inv.fkColumns ?? []).join(', ')}] matches ${inv.localColumn} = parent.${inv.matchColumn}`
                            : null,
                          inv.type === 'STATE_MACHINE'
                            ? `state col ${inv.stateColumn || 'status'}${inv.initialState ? ` starts at ${inv.initialState}` : ''}`
                            : null,
                          inv.type === 'NON_OVERLAPPING_RANGE' && inv.startColumn && inv.endColumn
                            ? `[${inv.startColumn} .. ${inv.endColumn}] max ${inv.maxConcurrent ?? 1} concurrent${inv.columns?.length ? ` per (${inv.columns.join(', ')})` : ''}`
                            : null,
                          inv.type !== 'NON_OVERLAPPING_RANGE' && inv.columns?.length
                            ? `columns: [${inv.columns.join(', ')}]`
                            : null,
                        ]
                          .filter(Boolean)
                          .join(' · ')}
                      </Table.Td>
                      <Table.Td>
                        <ActionIcon
                          className="sdg-danger-hover"
                          size={24}
                          variant="subtle"
                          color="gray"
                          aria-label={`Delete invariant ${inv.name || inv.type}`}
                          onClick={() =>
                            onConfigChange({ ...config, invariants: invariants.filter((_, i) => i !== idx) })
                          }
                        >
                          <Trash2 size={14} />
                        </ActionIcon>
                      </Table.Td>
                    </Table.Tr>
                  ))}
                </Table.Tbody>
              </Table>
            )}
          </Stack>
        </Card>
      </Stack>
    </fieldset>
  );
}
