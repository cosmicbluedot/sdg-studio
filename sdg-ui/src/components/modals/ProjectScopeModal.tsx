import {
  Alert,
  Badge,
  Button,
  Group,
  Pagination,
  Paper,
  ScrollArea,
  SegmentedControl,
  Select,
  SimpleGrid,
  Stack,
  Switch,
  Text,
  Textarea,
  TextInput,
} from '@mantine/core';
import { Check, ClipboardPaste, Plus, Search, SlidersHorizontal, Trash2, X } from 'lucide-react';
import { useEffect, useMemo, useState } from 'react';
import { formatTableId, resolveProjectScope, type TableDef } from '../../types';
import { extractDistinctSchemas, matchesTablePattern, parseBulkTablePaste } from '../sources/tableScopeMatch';
import { StudioDrawer } from '../ui';

const CATALOG_PAGE_SIZE = 50;
const MAX_BULK_ADD = 500;

export interface ProjectScopeModalProps {
  opened: boolean;
  tables: TableDef[];
  scopeDraft: string[];
  saving: boolean;
  onClose: () => void;
  onChange: (vals: string[]) => void;
  onSave: () => void;
}

export function ProjectScopeModal({
  opened,
  tables,
  scopeDraft,
  saving,
  onClose,
  onChange,
  onSave,
}: ProjectScopeModalProps) {
  const [mode, setMode] = useState<'browse' | 'paste'>('browse');
  const [catalogSearch, setCatalogSearch] = useState('');
  const [schemaFilter, setSchemaFilter] = useState('ALL');
  const [dsFilter, setDsFilter] = useState('ALL');
  const [unscopedOnly, setUnscopedOnly] = useState(false);
  const [catalogPage, setCatalogPage] = useState(1);
  const [selectedSearch, setSelectedSearch] = useState('');
  const [pasteText, setPasteText] = useState('');

  useEffect(() => {
    if (!opened) return;
    setMode('browse');
    setCatalogSearch('');
    setSchemaFilter('ALL');
    setDsFilter('ALL');
    setUnscopedOnly(false);
    setCatalogPage(1);
    setSelectedSearch('');
    setPasteText('');
  }, [opened]);

  const schemas = useMemo(() => extractDistinctSchemas(tables), [tables]);
  const dataSources = useMemo(() => {
    const set = new Set<string>();
    for (const t of tables) {
      if (t.id.dataSource) set.add(t.id.dataSource);
    }
    return Array.from(set).sort((a, b) => a.localeCompare(b));
  }, [tables]);

  const preview = useMemo(() => resolveProjectScope(tables, scopeDraft), [tables, scopeDraft]);
  const coreSet = useMemo(() => (preview.hasScope ? preview.coreIds : new Set<string>()), [preview]);

  const filteredCatalog = useMemo(() => {
    return tables.filter((t) => {
      const fq = formatTableId(t.id);
      if (unscopedOnly && coreSet.has(fq)) return false;
      if (dataSources.length > 1 && dsFilter !== 'ALL' && t.id.dataSource !== dsFilter) return false;
      const schemaKey = t.id.schema?.trim() || '(default)';
      if (schemaFilter !== 'ALL' && schemaKey !== schemaFilter) return false;
      return matchesTablePattern(fq, catalogSearch) || matchesTablePattern(t.id.name, catalogSearch);
    });
  }, [tables, unscopedOnly, coreSet, dataSources.length, dsFilter, schemaFilter, catalogSearch]);

  const totalCatalogPages = Math.max(1, Math.ceil(filteredCatalog.length / CATALOG_PAGE_SIZE));
  const clampedCatalogPage = Math.min(Math.max(1, catalogPage), totalCatalogPages);
  const catalogPageItems = useMemo(() => {
    const start = (clampedCatalogPage - 1) * CATALOG_PAGE_SIZE;
    return filteredCatalog.slice(start, start + CATALOG_PAGE_SIZE);
  }, [filteredCatalog, clampedCatalogPage]);

  const selectedCoreSorted = useMemo(() => {
    return Array.from(coreSet)
      .filter((id) => matchesTablePattern(id, selectedSearch))
      .sort((a, b) => a.localeCompare(b));
  }, [coreSet, selectedSearch]);

  const autoFkSorted = useMemo(() => {
    return Array.from(preview.fkDepIds)
      .filter((id) => matchesTablePattern(id, selectedSearch))
      .sort((a, b) => a.localeCompare(b));
  }, [preview.fkDepIds, selectedSearch]);

  const pastePreview = useMemo(() => parseBulkTablePaste(pasteText, tables), [pasteText, tables]);

  function toggleOne(fq: string) {
    const next = new Set(coreSet);
    if (next.has(fq)) next.delete(fq);
    else next.add(fq);
    onChange(Array.from(next).sort((a, b) => a.localeCompare(b)));
  }

  function addMatchingBatch() {
    const next = new Set(coreSet);
    for (const t of filteredCatalog.slice(0, MAX_BULK_ADD)) {
      next.add(formatTableId(t.id));
    }
    onChange(Array.from(next).sort((a, b) => a.localeCompare(b)));
  }

  function applyPaste(kind: 'merge' | 'replace') {
    if (pastePreview.matched.length === 0) return;
    if (kind === 'replace') {
      onChange([...pastePreview.matched].sort((a, b) => a.localeCompare(b)));
    } else {
      const merged = new Set(coreSet);
      for (const m of pastePreview.matched) merged.add(m);
      onChange(Array.from(merged).sort((a, b) => a.localeCompare(b)));
    }
    setPasteText('');
    setMode('browse');
  }

  const hiddenCount = preview.hasScope ? Math.max(0, tables.length - preview.corePlusFkIds.size) : 0;

  return (
    <StudioDrawer
      opened={opened}
      onClose={onClose}
      tier="wide"
      fillHeight
      title="Manage Project Table Scope"
      icon={<SlidersHorizontal size={16} color="var(--mantine-color-indigo-6)" aria-hidden="true" />}
      badge={
        <Badge size="xs" variant="light" color="gray">
          {tables.length.toLocaleString()} catalog tables
        </Badge>
      }
      footer={
        <Group justify="space-between" w="100%" wrap="wrap" gap="xs">
          <Button variant="subtle" size="xs" color="gray" onClick={() => onChange([])}>
            Clear Scope (Show All)
          </Button>
          <Group gap="xs">
            <Button variant="default" size="xs" onClick={onClose}>
              Cancel
            </Button>
            <Button color="indigo" size="xs" loading={saving} onClick={onSave}>
              Save Project Scope
            </Button>
          </Group>
        </Group>
      }
    >
      <Stack gap="sm" style={{ flex: 1, minHeight: 0 }}>
        <Alert color="indigo" variant="light" py={8}>
          <Text size="xs">
            Pick the core tables your project uses (built for 1,000–3,000+ table catalogs with wildcards and bulk
            paste). <b>Schema</b>, <b>Graph</b>, <b>Runs</b>, and <b>Migrate</b> default to your scoped tables and
            automatically pull in required FK parents.
          </Text>
        </Alert>

        <Group justify="space-between" align="center" wrap="wrap" gap="xs">
          <SegmentedControl
            size="xs"
            aria-label="Scope selection mode"
            value={mode}
            onChange={(v) => setMode(v as 'browse' | 'paste')}
            data={[
              { value: 'browse', label: `Dual-Pane Catalog (${tables.length.toLocaleString()})` },
              { value: 'paste', label: 'Bulk Paste Table List' },
            ]}
          />

          <Group gap="xs" wrap="wrap" aria-live="polite">
            {preview.hasScope ? (
              <>
                <Badge size="sm" color="indigo" variant="filled">
                  {preview.coreIds.size.toLocaleString()} Core Project Tables
                </Badge>
                {preview.fkDepIds.size > 0 && (
                  <Badge size="sm" color="teal" variant="light">
                    +{preview.fkDepIds.size} Auto-Resolved FK Parent{preview.fkDepIds.size === 1 ? '' : 's'}
                  </Badge>
                )}
                <Badge size="sm" color="gray" variant="light">
                  {hiddenCount.toLocaleString()} Hidden by Default
                </Badge>
              </>
            ) : (
              <Badge size="sm" color="gray" variant="outline">
                Unscoped — All {tables.length.toLocaleString()} tables active
              </Badge>
            )}
          </Group>
        </Group>

        {mode === 'browse' ? (
          <SimpleGrid cols={{ base: 1, md: 2 }} spacing="sm" style={{ flex: 1, minHeight: 0 }}>
            {/* Left Pane: Paginated Catalog Browser */}
            <Paper
              withBorder
              p="xs"
              radius="md"
              style={{
                background: 'var(--sdg-surface-subtle)',
                display: 'flex',
                flexDirection: 'column',
                minHeight: 0,
              }}
            >
              <Stack gap={8} style={{ flex: 1, minHeight: 0 }}>
                <Group justify="space-between" wrap="wrap" gap="xs">
                  <Text size="xs" fw={700}>
                    Available Catalog ({filteredCatalog.length.toLocaleString()} matching)
                  </Text>
                  {filteredCatalog.length > 0 && (
                    <Button
                      size="compact-xs"
                      variant="light"
                      color="indigo"
                      leftSection={<Plus size={11} aria-hidden="true" />}
                      onClick={addMatchingBatch}
                    >
                      Add {Math.min(filteredCatalog.length, MAX_BULK_ADD)} matching
                    </Button>
                  )}
                </Group>

                <Group gap="xs" wrap="wrap">
                  <TextInput
                    size="xs"
                    style={{ flex: 1, minWidth: 160 }}
                    aria-label="Filter catalog tables by name or wildcard"
                    placeholder="Filter or wildcard (e.g. BILLING.*, *_ORDER*)..."
                    leftSection={<Search size={12} aria-hidden="true" />}
                    value={catalogSearch}
                    onChange={(e) => {
                      setCatalogSearch(e.currentTarget.value);
                      setCatalogPage(1);
                    }}
                  />
                  {schemas.length > 1 && (
                    <Select
                      size="xs"
                      w={140}
                      aria-label="Catalog schema filter"
                      value={schemaFilter}
                      onChange={(v) => {
                        setSchemaFilter(v ?? 'ALL');
                        setCatalogPage(1);
                      }}
                      data={[
                        { value: 'ALL', label: `All (${schemas.length})` },
                        ...schemas.map((s) => ({ value: s.schema, label: `${s.schema} (${s.count})` })),
                      ]}
                    />
                  )}
                  {dataSources.length > 1 && (
                    <Select
                      size="xs"
                      w={125}
                      aria-label="Catalog data source filter"
                      value={dsFilter}
                      onChange={(v) => {
                        setDsFilter(v ?? 'ALL');
                        setCatalogPage(1);
                      }}
                      data={[{ value: 'ALL', label: 'All DBs' }, ...dataSources.map((d) => ({ value: d, label: d }))]}
                    />
                  )}
                </Group>

                <Switch
                  size="xs"
                  label="Show tables not yet in scope only"
                  checked={unscopedOnly}
                  onChange={(e) => {
                    setUnscopedOnly(e.currentTarget.checked);
                    setCatalogPage(1);
                  }}
                />

                <ScrollArea
                  offsetScrollbars
                  type="auto"
                  style={{
                    flex: 1,
                    minHeight: 180,
                    border: '1px solid var(--sdg-border)',
                    borderRadius: 8,
                    background: 'var(--sdg-surface-bg)',
                  }}
                >
                  <Stack gap={0} p={4}>
                    {catalogPageItems.length === 0 ? (
                      <Text size="xs" c="dimmed" ta="center" py="lg">
                        No catalog tables match your filter.
                      </Text>
                    ) : (
                      catalogPageItems.map((t) => {
                        const fq = formatTableId(t.id);
                        const inCore = coreSet.has(fq);
                        return (
                          <Group
                            key={fq}
                            justify="space-between"
                            wrap="nowrap"
                            px={8}
                            py={4}
                            style={{
                              borderRadius: 6,
                              background: inCore ? 'var(--mantine-color-indigo-light)' : undefined,
                            }}
                          >
                            <Text size="xs" ff="monospace" fw={inCore ? 600 : 400} truncate style={{ minWidth: 0 }}>
                              {fq}
                            </Text>
                            <Button
                              size="compact-xs"
                              variant={inCore ? 'filled' : 'subtle'}
                              color={inCore ? 'indigo' : 'gray'}
                              aria-label={inCore ? `Remove ${fq} from scope` : `Add ${fq} to scope`}
                              leftSection={
                                inCore ? <Check size={11} aria-hidden="true" /> : <Plus size={11} aria-hidden="true" />
                              }
                              onClick={() => toggleOne(fq)}
                              style={{ flexShrink: 0 }}
                            >
                              {inCore ? 'Scoped' : 'Add'}
                            </Button>
                          </Group>
                        );
                      })
                    )}
                  </Stack>
                </ScrollArea>

                {totalCatalogPages > 1 && (
                  <Group justify="space-between" align="center" wrap="wrap" gap="xs">
                    <Text size="11px" c="dimmed">
                      Page {clampedCatalogPage} of {totalCatalogPages}
                    </Text>
                    <Pagination
                      size="xs"
                      value={clampedCatalogPage}
                      total={totalCatalogPages}
                      siblings={1}
                      boundaries={1}
                      getControlProps={(control) => ({
                        'aria-label':
                          control === 'previous'
                            ? 'Previous catalog page'
                            : control === 'next'
                              ? 'Next catalog page'
                              : control === 'first'
                                ? 'First catalog page'
                                : 'Last catalog page',
                      })}
                      onChange={setCatalogPage}
                    />
                  </Group>
                )}
              </Stack>
            </Paper>

            {/* Right Pane: Selected Scope + Auto-Resolved FK Parents */}
            <Paper
              withBorder
              p="xs"
              radius="md"
              style={{
                background: 'var(--sdg-surface-subtle)',
                display: 'flex',
                flexDirection: 'column',
                minHeight: 0,
              }}
            >
              <Stack gap={8} style={{ flex: 1, minHeight: 0 }}>
                <Group justify="space-between" wrap="wrap" gap="xs">
                  <Text size="xs" fw={700}>
                    Selected Project Scope ({coreSet.size.toLocaleString()} core
                    {preview.fkDepIds.size > 0 ? ` + ${preview.fkDepIds.size} FK` : ''})
                  </Text>
                  {coreSet.size > 0 && (
                    <Button
                      size="compact-xs"
                      variant="subtle"
                      color="red"
                      leftSection={<Trash2 size={11} aria-hidden="true" />}
                      onClick={() => onChange([])}
                    >
                      Remove all
                    </Button>
                  )}
                </Group>

                <TextInput
                  size="xs"
                  aria-label="Filter selected scope tables"
                  placeholder="Search selected tables..."
                  leftSection={<Search size={12} aria-hidden="true" />}
                  value={selectedSearch}
                  onChange={(e) => setSelectedSearch(e.currentTarget.value)}
                />

                <ScrollArea
                  offsetScrollbars
                  type="auto"
                  style={{
                    flex: 1,
                    minHeight: 180,
                    border: '1px solid var(--sdg-border)',
                    borderRadius: 8,
                    background: 'var(--sdg-surface-bg)',
                  }}
                >
                  <Stack gap={0} p={4}>
                    {selectedCoreSorted.length === 0 && autoFkSorted.length === 0 ? (
                      <Text size="xs" c="dimmed" ta="center" py="lg" px="sm">
                        {coreSet.size === 0
                          ? 'No tables selected yet — leave empty to keep all tables active, or add tables from the catalog.'
                          : 'No selected tables match your search.'}
                      </Text>
                    ) : (
                      <>
                        {selectedCoreSorted.map((fq) => (
                          <Group key={fq} justify="space-between" wrap="nowrap" px={8} py={4}>
                            <Text size="xs" ff="monospace" fw={600} truncate style={{ minWidth: 0 }}>
                              {fq}
                            </Text>
                            <Button
                              size="compact-xs"
                              variant="subtle"
                              color="gray"
                              aria-label={`Remove ${fq} from project scope`}
                              leftSection={<X size={11} aria-hidden="true" />}
                              onClick={() => toggleOne(fq)}
                              style={{ flexShrink: 0 }}
                            >
                              Remove
                            </Button>
                          </Group>
                        ))}
                        {autoFkSorted.map((fq) => (
                          <Group
                            key={`fk-${fq}`}
                            justify="space-between"
                            wrap="nowrap"
                            px={8}
                            py={4}
                            style={{ background: 'var(--sdg-surface-subtle)', borderRadius: 6 }}
                          >
                            <Text size="xs" ff="monospace" c="dimmed" truncate style={{ minWidth: 0 }}>
                              {fq}
                            </Text>
                            <Badge size="xs" color="teal" variant="light" style={{ flexShrink: 0 }}>
                              Auto FK Parent
                            </Badge>
                          </Group>
                        ))}
                      </>
                    )}
                  </Stack>
                </ScrollArea>
              </Stack>
            </Paper>
          </SimpleGrid>
        ) : (
          <Stack gap="xs">
            <Text size="xs" c="dimmed">
              Paste table names separated by newlines, commas, or spaces (matches <code>SCHEMA.TABLE</code>,{' '}
              <code>ds::SCHEMA.TABLE</code>, or bare <code>TABLE</code> names).
            </Text>
            <Textarea
              aria-label="Bulk paste table names"
              minRows={6}
              maxRows={10}
              autosize
              placeholder={'BILLING.INVOICES\nBILLING.PAYMENTS\nCORE.CUSTOMERS'}
              value={pasteText}
              onChange={(e) => setPasteText(e.currentTarget.value)}
              styles={{ input: { fontFamily: 'var(--mantine-font-family-monospace)', fontSize: 12 } }}
            />
            <div aria-live="polite">
              {(pastePreview.matched.length > 0 || pastePreview.unmatched.length > 0) && (
                <Group gap="xs" wrap="wrap">
                  <Badge size="xs" color="teal" variant="light">
                    Matched {pastePreview.matched.length.toLocaleString()} table
                    {pastePreview.matched.length === 1 ? '' : 's'}
                  </Badge>
                  {pastePreview.unmatched.length > 0 && (
                    <Badge size="xs" color="red" variant="light">
                      {pastePreview.unmatched.length} not found in catalog:{' '}
                      {pastePreview.unmatched.slice(0, 4).join(', ')}
                      {pastePreview.unmatched.length > 4 ? '…' : ''}
                    </Badge>
                  )}
                </Group>
              )}
            </div>
            <Group justify="flex-end" gap="xs">
              <Button
                size="xs"
                variant="default"
                leftSection={<ClipboardPaste size={13} aria-hidden="true" />}
                disabled={pastePreview.matched.length === 0}
                onClick={() => applyPaste('merge')}
              >
                Merge Matched ({pastePreview.matched.length})
              </Button>
              <Button
                size="xs"
                color="indigo"
                leftSection={<ClipboardPaste size={13} aria-hidden="true" />}
                disabled={pastePreview.matched.length === 0}
                onClick={() => applyPaste('replace')}
              >
                Replace Scope ({pastePreview.matched.length})
              </Button>
            </Group>
          </Stack>
        )}
      </Stack>
    </StudioDrawer>
  );
}
