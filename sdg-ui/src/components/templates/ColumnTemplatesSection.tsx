import {
  ActionIcon,
  Badge,
  Button,
  Group,
  NumberInput,
  Popover,
  Select,
  Stack,
  Table,
  Text,
  TextInput,
} from '@mantine/core';
import { Layers, Plus, RotateCcw, Save, Search, Sparkles, Trash2, X } from 'lucide-react';
import { useMemo, useState } from 'react';
import type { ColumnRuleConfig, GeneratorType, ProjectConfig } from '../../types';
import { buildFakerSelectData } from '../tables/fakerPresets';
import { StudioDrawer, StudioLedgerTable, StudioPageHeader } from '../ui';

const TEMPLATE_TYPES: { value: GeneratorType; label: string }[] = [
  { value: 'PATTERN', label: 'Pattern Mask (e.g. CUST-#####)' },
  { value: 'SEQUENCE', label: 'Formatted Sequence (%09d)' },
  { value: 'REGEX', label: 'Regular Expression' },
  { value: 'FAKER', label: 'Faker / Enterprise Domain Preset' },
  { value: 'STRING', label: 'Random String (Length + Charset)' },
  { value: 'RANGE', label: 'Numeric Range' },
];

const QUICK_STARTER_TEMPLATES: Array<{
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
  hideInlineSaveActions?: boolean;
  saving: boolean;
  onConfigChange: (updated: ProjectConfig) => void;
  onSave: () => Promise<void>;
  onRevertConfig: () => void;
}

export function ColumnTemplatesSection({
  config,
  isDirty,
  canEdit,
  hideInlineSaveActions = false,
  saving,
  onConfigChange,
  onSave,
  onRevertConfig,
}: ColumnTemplatesSectionProps) {
  const [drawerOpen, setDrawerOpen] = useState(false);
  const [search, setSearch] = useState('');

  // New template drawer state
  const [tplName, setTplName] = useState('');
  const [tplType, setTplType] = useState<GeneratorType>('PATTERN');
  const [tplMask, setTplMask] = useState('ACC-####-????');
  const [tplRegex, setTplRegex] = useState('[A-Z]{3}-[0-9]{6}');
  const [tplStart, setTplStart] = useState<number>(100000001);
  const [tplFormat, setTplFormat] = useState('%09d');
  const [tplProvider, setTplProvider] = useState('finance.luhnCard');
  const [tplMin, setTplMin] = useState<number>(1);
  const [tplMax, setTplMax] = useState<number>(1000);
  const [tplWildcard, setTplWildcard] = useState('');

  // Per-row inline wildcard binding popover
  const [bindingRow, setBindingRow] = useState<string | null>(null);
  const [rowPatternInput, setRowPatternInput] = useState('');

  const templates = useMemo(() => config.templates ?? {}, [config.templates]);
  const patterns = useMemo(() => config.templateColumnPatterns ?? {}, [config.templateColumnPatterns]);
  const entries = useMemo(() => Object.entries(templates), [templates]);
  const templateCount = entries.length;

  const patternsByTemplate = useMemo(() => {
    const map = new Map<string, string[]>();
    for (const [pat, tpl] of Object.entries(patterns)) {
      const list = map.get(tpl) ?? [];
      list.push(pat);
      map.set(tpl, list);
    }
    return map;
  }, [patterns]);

  const filteredEntries = useMemo(() => {
    const q = search.trim().toLowerCase();
    if (!q) return entries;
    return entries.filter(([name, rule]) => {
      const bound = (patternsByTemplate.get(name) ?? []).join(' ').toLowerCase();
      return (
        name.toLowerCase().includes(q) ||
        (rule.type ?? '').toLowerCase().includes(q) ||
        summarizeTemplate(rule).toLowerCase().includes(q) ||
        bound.includes(q)
      );
    });
  }, [entries, patternsByTemplate, search]);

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
    const nextPatterns = tplWildcard.trim() ? { ...patterns, [tplWildcard.trim()]: key } : patterns;
    onConfigChange({
      ...config,
      templates: { ...templates, [key]: rule },
      templateColumnPatterns: nextPatterns,
    });
    setTplName('');
    setTplWildcard('');
    setDrawerOpen(false);
  }

  function handleApplyStarter(starter: (typeof QUICK_STARTER_TEMPLATES)[number]) {
    onConfigChange({
      ...config,
      templates: { ...templates, [starter.key]: starter.rule },
      ...(starter.pattern ? { templateColumnPatterns: { ...patterns, [starter.pattern]: starter.key } } : {}),
    });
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

  function handleBindPattern(templateKey: string) {
    const pat = rowPatternInput.trim();
    if (!pat) return;
    onConfigChange({
      ...config,
      templateColumnPatterns: { ...patterns, [pat]: templateKey },
    });
    setRowPatternInput('');
    setBindingRow(null);
  }

  function handleRemovePattern(pat: string) {
    const next = { ...patterns };
    delete next[pat];
    onConfigChange({ ...config, templateColumnPatterns: next });
  }

  return (
    <section aria-label="Reusable Column Templates">
      <Stack gap="sm">
        <StudioPageHeader
          title="Reusable Column Templates"
          subtitle="Define shared column rules once and reuse them across tables or auto-bind by wildcard name pattern."
          icon={<Layers size={16} aria-hidden="true" />}
          badges={
            <Group gap={6} wrap="nowrap">
              <Badge size="sm" variant="light" color="gray">
                {templateCount}
              </Badge>
              {isDirty && !hideInlineSaveActions && (
                <Badge size="xs" color="orange" variant="light">
                  Unsaved changes
                </Badge>
              )}
            </Group>
          }
          actions={
            canEdit ? (
              <>
                <Button
                  size="xs"
                  color="indigo"
                  leftSection={<Plus size={13} aria-hidden="true" />}
                  onClick={() => setDrawerOpen(true)}
                >
                  New Template
                </Button>
                {!hideInlineSaveActions && (
                  <>
                    <Button
                      size="xs"
                      variant="default"
                      leftSection={<RotateCcw size={13} aria-hidden="true" />}
                      disabled={!isDirty}
                      onClick={onRevertConfig}
                    >
                      Revert
                    </Button>
                    <Button
                      size="xs"
                      color="indigo"
                      leftSection={<Save size={13} aria-hidden="true" />}
                      loading={saving}
                      disabled={!isDirty}
                      onClick={onSave}
                    >
                      Save Changes
                    </Button>
                  </>
                )}
              </>
            ) : null
          }
        />

        <StudioLedgerTable
          ariaLabel="Reusable column templates table"
          isEmpty={templateCount === 0}
          toolbar={
            templateCount >= 5 ? (
              <TextInput
                size="xs"
                w={260}
                aria-label="Filter column templates"
                placeholder="Filter templates or wildcards..."
                leftSection={<Search size={13} aria-hidden="true" />}
                value={search}
                onChange={(e) => setSearch(e.currentTarget.value)}
              />
            ) : null
          }
          emptyContent={
            <Group justify="space-between" align="center" wrap="wrap" gap="xs">
              <Group gap={6} wrap="nowrap">
                <Sparkles size={13} color="var(--mantine-color-indigo-5)" aria-hidden="true" />
                <Text size="xs" c="dimmed">
                  No reusable column templates yet{canEdit ? ' — quick-add a starter or build a custom rule:' : '.'}
                </Text>
              </Group>
              {canEdit && (
                <Group gap={6} wrap="wrap">
                  {QUICK_STARTER_TEMPLATES.map((starter) => (
                    <Button
                      key={starter.key}
                      size="compact-xs"
                      variant="default"
                      leftSection={<Plus size={11} aria-hidden="true" />}
                      onClick={() => handleApplyStarter(starter)}
                    >
                      {starter.label}
                    </Button>
                  ))}
                </Group>
              )}
            </Group>
          }
        >
          <Table striped highlightOnHover fz="xs">
            <Table.Thead>
              <Table.Tr>
                <Table.Th scope="col">Template Name</Table.Th>
                <Table.Th scope="col" w={120}>
                  Generator Type
                </Table.Th>
                <Table.Th scope="col">Configuration</Table.Th>
                <Table.Th scope="col">Auto-Bind Wildcards</Table.Th>
                <Table.Th scope="col" w={48} />
              </Table.Tr>
            </Table.Thead>
            <Table.Tbody>
              {filteredEntries.map(([name, rule]) => {
                const rowPatterns = patternsByTemplate.get(name) ?? [];
                return (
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
                      <Group gap={6} wrap="wrap" align="center">
                        {rowPatterns.map((pat) => (
                          <Badge
                            key={pat}
                            size="xs"
                            variant="light"
                            color="indigo"
                            style={{ textTransform: 'none', fontFamily: 'var(--mantine-font-family-monospace)' }}
                            rightSection={
                              canEdit ? (
                                <ActionIcon
                                  size={16}
                                  variant="transparent"
                                  color="indigo"
                                  aria-label={`Remove wildcard pattern ${pat}`}
                                  onClick={() => handleRemovePattern(pat)}
                                >
                                  <X size={10} />
                                </ActionIcon>
                              ) : undefined
                            }
                          >
                            {pat}
                          </Badge>
                        ))}
                        {canEdit && (
                          <Popover
                            opened={bindingRow === name}
                            onChange={(open) => {
                              setBindingRow(open ? name : null);
                              if (!open) setRowPatternInput('');
                            }}
                            position="bottom-start"
                            withArrow
                            shadow="md"
                            width={240}
                          >
                            <Popover.Target>
                              <Button
                                size="compact-xs"
                                variant="subtle"
                                color="indigo"
                                leftSection={<Plus size={11} aria-hidden="true" />}
                                onClick={() => {
                                  setBindingRow(name);
                                  setRowPatternInput('');
                                }}
                              >
                                Bind
                              </Button>
                            </Popover.Target>
                            <Popover.Dropdown p="xs">
                              <Stack gap="xs">
                                <TextInput
                                  size="xs"
                                  label="Column Name Pattern (wildcard *)"
                                  placeholder="*_MEMBER_ID"
                                  ff="monospace"
                                  value={rowPatternInput}
                                  onChange={(e) => setRowPatternInput(e.currentTarget.value)}
                                  onKeyDown={(e) => {
                                    if (e.key === 'Enter') handleBindPattern(name);
                                  }}
                                />
                                <Group justify="flex-end" gap={6}>
                                  <Button size="compact-xs" variant="default" onClick={() => setBindingRow(null)}>
                                    Cancel
                                  </Button>
                                  <Button
                                    size="compact-xs"
                                    color="indigo"
                                    disabled={!rowPatternInput.trim()}
                                    onClick={() => handleBindPattern(name)}
                                  >
                                    Add Pattern
                                  </Button>
                                </Group>
                              </Stack>
                            </Popover.Dropdown>
                          </Popover>
                        )}
                      </Group>
                    </Table.Td>
                    <Table.Td ta="right">
                      {canEdit && (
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
                      )}
                    </Table.Td>
                  </Table.Tr>
                );
              })}
            </Table.Tbody>
          </Table>
        </StudioLedgerTable>
      </Stack>

      <StudioDrawer
        opened={drawerOpen}
        onClose={() => setDrawerOpen(false)}
        tier="narrow"
        title="New Column Template"
        subtitle="Create a reusable generator rule and optionally auto-bind it to columns matching a wildcard pattern."
        icon={<Layers size={16} aria-hidden="true" />}
        footer={
          <>
            <Button size="xs" variant="default" onClick={() => setDrawerOpen(false)}>
              Cancel
            </Button>
            <Button
              size="xs"
              color="indigo"
              leftSection={<Plus size={13} aria-hidden="true" />}
              disabled={!tplName.trim()}
              onClick={handleAddTemplate}
            >
              Add Template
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
            onChange={(e) => setTplName(e.currentTarget.value)}
          />
          <Select
            size="xs"
            label="Generator Type"
            data={TEMPLATE_TYPES}
            value={tplType}
            onChange={(v) => setTplType((v as GeneratorType) ?? 'PATTERN')}
          />
          {tplType === 'PATTERN' && (
            <TextInput
              size="xs"
              label="Mask"
              ff="monospace"
              value={tplMask}
              onChange={(e) => setTplMask(e.currentTarget.value)}
            />
          )}
          {tplType === 'REGEX' && (
            <TextInput
              size="xs"
              label="Regex"
              ff="monospace"
              value={tplRegex}
              onChange={(e) => setTplRegex(e.currentTarget.value)}
            />
          )}
          {tplType === 'SEQUENCE' && (
            <Group grow>
              <NumberInput size="xs" label="Start" value={tplStart} onChange={(v) => setTplStart(Number(v) || 1)} />
              <TextInput
                size="xs"
                label="Format"
                ff="monospace"
                value={tplFormat}
                onChange={(e) => setTplFormat(e.currentTarget.value)}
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
              onChange={(v) => setTplProvider(v ?? 'finance.luhnCard')}
            />
          )}
          {(tplType === 'RANGE' || tplType === 'STRING') && (
            <Group grow>
              <NumberInput size="xs" label="Min" value={tplMin} onChange={(v) => setTplMin(Number(v) || 1)} />
              <NumberInput size="xs" label="Max" value={tplMax} onChange={(v) => setTplMax(Number(v) || 100)} />
            </Group>
          )}
          <TextInput
            size="xs"
            label="Auto-Bind Wildcard Pattern (optional)"
            description="Automatically applies this template to any matching column name (e.g. *_CARD_NUM)"
            placeholder="*_MEMBER_ID"
            ff="monospace"
            value={tplWildcard}
            onChange={(e) => setTplWildcard(e.currentTarget.value)}
          />
        </Stack>
      </StudioDrawer>
    </section>
  );
}
