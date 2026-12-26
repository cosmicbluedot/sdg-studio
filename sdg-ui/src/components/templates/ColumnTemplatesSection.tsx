import { ActionIcon, Badge, Button, Group, Paper, Popover, Stack, Table, Text, TextInput, Title } from '@mantine/core';
import { Layers, Pencil, Plus, RotateCcw, Save, Search, Sparkles, Trash2, X } from 'lucide-react';
import { useMemo, useState } from 'react';
import type { ColumnRuleConfig, GeneratorType, ProjectConfig } from '../../types';
import { StudioLedgerTable, StudioPageHeader } from '../ui';
import { ColumnTemplateDrawer, QUICK_STARTER_TEMPLATES, summarizeTemplate } from './ColumnTemplateDrawer';

interface ColumnTemplatesSectionProps {
  config: ProjectConfig;
  isDirty: boolean;
  canEdit: boolean;
  compactHeader?: boolean;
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
  compactHeader = false,
  hideInlineSaveActions = false,
  saving,
  onConfigChange,
  onSave,
  onRevertConfig,
}: ColumnTemplatesSectionProps) {
  const [drawerOpen, setDrawerOpen] = useState(false);
  const [editingKey, setEditingKey] = useState<string | null>(null);
  const [search, setSearch] = useState('');

  // Template drawer state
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

  function openNewDrawer() {
    setEditingKey(null);
    setTplName('');
    setTplType('PATTERN');
    setTplMask('ACC-####-????');
    setTplRegex('[A-Z]{3}-[0-9]{6}');
    setTplStart(100000001);
    setTplFormat('%09d');
    setTplProvider('finance.luhnCard');
    setTplMin(1);
    setTplMax(1000);
    setTplWildcard('');
    setDrawerOpen(true);
  }

  function openEditDrawer(name: string, rule: ColumnRuleConfig) {
    setEditingKey(name);
    setTplName(name);
    setTplType(rule.type ?? 'PATTERN');
    setTplMask(rule.mask ?? 'ACC-####-????');
    setTplRegex(rule.regex ?? '[A-Z]{3}-[0-9]{6}');
    setTplStart(rule.start ?? 100000001);
    setTplFormat(rule.format ?? '%09d');
    setTplProvider(rule.provider ?? 'finance.luhnCard');
    setTplMin(rule.type === 'STRING' ? (rule.minLength ?? 4) : (rule.min ?? 1));
    setTplMax(rule.type === 'STRING' ? (rule.maxLength ?? 16) : (rule.max ?? 1000));
    setTplWildcard('');
    setDrawerOpen(true);
  }

  function handleSaveTemplate() {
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

    const nextTemplates = { ...templates };
    const nextPatterns = { ...patterns };
    let nextTables = config.tables;

    if (editingKey && editingKey !== key) {
      delete nextTemplates[editingKey];
      for (const [pat, tpl] of Object.entries(nextPatterns)) {
        if (tpl === editingKey) nextPatterns[pat] = key;
      }
      if (config.tables) {
        const updatedTables = { ...config.tables };
        for (const [tKey, tCfg] of Object.entries(updatedTables)) {
          if (!tCfg.columns) continue;
          let changed = false;
          const nextCols = { ...tCfg.columns };
          for (const [cName, cRule] of Object.entries(nextCols)) {
            if (cRule.template === editingKey) {
              nextCols[cName] = { ...cRule, template: key };
              changed = true;
            }
          }
          if (changed) updatedTables[tKey] = { ...tCfg, columns: nextCols };
        }
        nextTables = updatedTables;
      }
    }

    nextTemplates[key] = rule;
    if (tplWildcard.trim()) nextPatterns[tplWildcard.trim()] = key;

    onConfigChange({
      ...config,
      templates: nextTemplates,
      templateColumnPatterns: nextPatterns,
      tables: nextTables,
    });
    setEditingKey(null);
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
    onConfigChange({ ...config, templateColumnPatterns: { ...patterns, [pat]: templateKey } });
    setRowPatternInput('');
    setBindingRow(null);
  }

  function handleRemovePattern(pat: string) {
    const next = { ...patterns };
    delete next[pat];
    onConfigChange({ ...config, templateColumnPatterns: next });
  }

  const headerBadges = (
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
  );

  const headerActions = canEdit ? (
    <>
      <Button size="xs" color="indigo" leftSection={<Plus size={13} aria-hidden="true" />} onClick={openNewDrawer}>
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
  ) : null;

  return (
    <section aria-label="Reusable Column Templates">
      <Stack gap="sm">
        {compactHeader ? (
          <Group justify="space-between" align="center" wrap="wrap" gap="xs">
            <Group gap="xs" wrap="wrap">
              <Title order={5} fz="sm" fw={600}>
                Reusable Column Templates
              </Title>
              {headerBadges}
            </Group>
            <Group gap="xs" wrap="nowrap">
              {headerActions}
            </Group>
          </Group>
        ) : (
          <StudioPageHeader
            title="Reusable Column Templates"
            subtitle="Define shared column rules once and reuse them across tables or auto-bind by wildcard name pattern."
            icon={<Layers size={16} aria-hidden="true" />}
            badges={headerBadges}
            actions={headerActions}
          />
        )}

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
          {filteredEntries.length === 0 ? (
            <Paper px="sm" py="md" className="sdg-ledger-empty">
              <Stack gap={6} align="center">
                <Text size="xs" c="dimmed">
                  No templates match your search.
                </Text>
                <Button size="compact-xs" variant="default" onClick={() => setSearch('')}>
                  Clear search
                </Button>
              </Stack>
            </Paper>
          ) : (
            <Table striped highlightOnHover fz="xs">
              <Table.Thead>
                <Table.Tr>
                  <Table.Th scope="col">Template Name</Table.Th>
                  <Table.Th scope="col" w={120}>
                    Generator Type
                  </Table.Th>
                  <Table.Th scope="col">Configuration</Table.Th>
                  <Table.Th scope="col">Auto-Bind Wildcards</Table.Th>
                  <Table.Th scope="col" w={84} ta="right">
                    Actions
                  </Table.Th>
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
                              styles={{ root: { minHeight: 24, paddingInlineEnd: 2 } }}
                              style={{ textTransform: 'none', fontFamily: 'var(--mantine-font-family-monospace)' }}
                              rightSection={
                                canEdit ? (
                                  <ActionIcon
                                    size={24}
                                    variant="transparent"
                                    color="indigo"
                                    aria-label={`Remove wildcard pattern ${pat}`}
                                    onClick={() => handleRemovePattern(pat)}
                                  >
                                    <X size={11} aria-hidden="true" />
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
                          <Group gap={4} justify="flex-end" wrap="nowrap">
                            <ActionIcon
                              size="sm"
                              variant="subtle"
                              color="indigo"
                              aria-label={`Edit template ${name}`}
                              onClick={() => openEditDrawer(name, rule)}
                            >
                              <Pencil size={13} />
                            </ActionIcon>
                            <ActionIcon
                              className="sdg-danger-hover"
                              size="sm"
                              variant="subtle"
                              color="gray"
                              aria-label={`Delete template ${name}`}
                              onClick={() => handleDeleteTemplate(name)}
                            >
                              <Trash2 size={14} />
                            </ActionIcon>
                          </Group>
                        )}
                      </Table.Td>
                    </Table.Tr>
                  );
                })}
              </Table.Tbody>
            </Table>
          )}
        </StudioLedgerTable>
      </Stack>

      <ColumnTemplateDrawer
        opened={drawerOpen}
        editingKey={editingKey}
        tplName={tplName}
        tplType={tplType}
        tplMask={tplMask}
        tplRegex={tplRegex}
        tplStart={tplStart}
        tplFormat={tplFormat}
        tplProvider={tplProvider}
        tplMin={tplMin}
        tplMax={tplMax}
        tplWildcard={tplWildcard}
        onNameChange={setTplName}
        onTypeChange={setTplType}
        onMaskChange={setTplMask}
        onRegexChange={setTplRegex}
        onStartChange={setTplStart}
        onFormatChange={setTplFormat}
        onProviderChange={setTplProvider}
        onMinChange={setTplMin}
        onMaxChange={setTplMax}
        onWildcardChange={setTplWildcard}
        onClose={() => {
          setDrawerOpen(false);
          setEditingKey(null);
        }}
        onSave={handleSaveTemplate}
      />
    </section>
  );
}
