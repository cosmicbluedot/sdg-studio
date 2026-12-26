import {
  Alert,
  Badge,
  Box,
  Button,
  Divider,
  Group,
  SegmentedControl,
  Stack,
  Switch,
  Text,
  Textarea,
  TextInput,
  Tooltip,
} from '@mantine/core';
import { notifications } from '@mantine/notifications';
import { ClipboardPaste, GitBranch, Network, Search, Sparkles, Table2, X } from 'lucide-react';
import { useMemo, useState } from 'react';
import { api } from '../api';
import { useVirtualRows } from '../hooks/useVirtualRows';
import type { DialectType } from '../types';
import { TableScopeRow } from './tableScope/TableScopeRow';
import { matchesWildcardOrSubstr, matchPastedTableNames } from './tableScope/tableScopeMatching';

interface TableScopePickerProps {
  discoveredTables: string[];
  selectedTables: string[];
  onChange: (tables: string[]) => void;
  onDiscoverTables: () => Promise<void>;
  discovering: boolean;
  jdbcUrl: string;
  username: string;
  password: string;
  dialect?: DialectType;
  schemas: string[];
}

export function TableScopePicker({
  discoveredTables,
  selectedTables,
  onChange,
  onDiscoverTables,
  discovering,
  jdbcUrl,
  username,
  password,
  dialect,
  schemas,
}: TableScopePickerProps) {
  const [tab, setTab] = useState<'browse' | 'paste'>('browse');
  const [search, setSearch] = useState('');
  const [selectedOnly, setSelectedOnly] = useState(false);
  const [pasteText, setPasteText] = useState('');

  // Dependency auto-expansion tracking
  const [resolving, setResolving] = useState(false);
  const [parentSet, setParentSet] = useState<Set<string>>(() => new Set());
  const [childSet, setChildSet] = useState<Set<string>>(() => new Set());
  const [reasons, setReasons] = useState<Record<string, string>>({});

  // Combined table pool (discovered catalog + any pre-selected/resolved tables)
  const allTables = useMemo(() => {
    const map = new Map<string, string>();
    for (const t of discoveredTables) map.set(t.toUpperCase(), t);
    for (const t of selectedTables) {
      if (!map.has(t.toUpperCase())) map.set(t.toUpperCase(), t);
    }
    return Array.from(map.values()).sort((a, b) => a.localeCompare(b));
  }, [discoveredTables, selectedTables]);

  const selectedUpper = useMemo(() => new Set(selectedTables.map((t) => t.toUpperCase())), [selectedTables]);

  const filteredTables = useMemo(() => {
    return allTables.filter((t) => {
      if (selectedOnly && !selectedUpper.has(t.toUpperCase())) return false;
      return matchesWildcardOrSubstr(t, search);
    });
  }, [allTables, search, selectedOnly, selectedUpper]);

  const { containerRef, virtualItems, topSpacerHeight, bottomSpacerHeight, isVirtualized, onScroll } = useVirtualRows<
    string,
    HTMLElement
  >({
    items: filteredTables,
    itemHeight: 30,
    containerHeight: 220,
    overscan: 6,
    threshold: 40,
  });

  // Bulk paste matcher: matches both SCHEMA.TABLE and bare TABLE names case-insensitively
  const pastePreview = useMemo(() => matchPastedTableNames(pasteText, allTables), [pasteText, allTables]);

  function toggleTable(tableName: string) {
    const u = tableName.toUpperCase();
    if (selectedUpper.has(u)) {
      onChange(selectedTables.filter((t) => t.toUpperCase() !== u));
    } else {
      onChange([...selectedTables, tableName]);
    }
  }

  function selectAllMatching() {
    const merged = new Map<string, string>();
    for (const t of selectedTables) merged.set(t.toUpperCase(), t);
    for (const t of filteredTables) merged.set(t.toUpperCase(), t);
    onChange(Array.from(merged.values()));
  }

  function deselectAllMatching() {
    const drop = new Set(filteredTables.map((t) => t.toUpperCase()));
    onChange(selectedTables.filter((t) => !drop.has(t.toUpperCase())));
  }

  function clearAll() {
    onChange([]);
    setParentSet(new Set());
    setChildSet(new Set());
    setReasons({});
  }

  function applyPasted(mode: 'merge' | 'replace') {
    if (pastePreview.matched.length === 0) return;
    if (mode === 'replace') {
      onChange(pastePreview.matched);
      setParentSet(new Set());
      setChildSet(new Set());
      setReasons({});
    } else {
      const merged = new Map<string, string>();
      for (const t of selectedTables) merged.set(t.toUpperCase(), t);
      for (const t of pastePreview.matched) merged.set(t.toUpperCase(), t);
      onChange(Array.from(merged.values()));
    }
    setPasteText('');
    setTab('browse');
    setSelectedOnly(true);
    notifications.show({
      title: 'Tables selected',
      message: `${mode === 'replace' ? 'Selected' : 'Added'} ${pastePreview.matched.length} table(s). Click "Auto-Add Dependencies" below to pull in any required parent FKs.`,
      color: 'indigo',
    });
  }

  async function handleResolveDeps(includeChildren: boolean, childDepth: number) {
    if (selectedTables.length === 0 || !jdbcUrl.trim()) return;
    setResolving(true);
    try {
      const res = await api.resolveTableDependencies({
        jdbcUrl,
        username,
        password,
        dialect,
        schemas,
        selectedTables,
        includeParents: true,
        includeChildren,
        childDepth,
      });
      if (res.error) {
        notifications.show({ title: 'Dependency resolution failed', message: res.error, color: 'red' });
        return;
      }
      const nextParents = new Set(res.addedParents.map((t) => t.toUpperCase()));
      const nextChildren = new Set(res.addedChildren.map((t) => t.toUpperCase()));
      setParentSet(nextParents);
      setChildSet(nextChildren);
      setReasons(res.reasons ?? {});
      onChange(res.allTables);
      setSelectedOnly(true);

      const parts: string[] = [];
      if (res.addedParents.length > 0) parts.push(`+${res.addedParents.length} required parent(s)`);
      if (res.addedChildren.length > 0) parts.push(`+${res.addedChildren.length} child table(s)`);
      notifications.show({
        title: parts.length > 0 ? 'Dependencies added' : 'All dependencies already included',
        message:
          parts.length > 0
            ? `Expanded scope: ${parts.join(', ')} (${res.allTables.length} total tables).`
            : `All ${res.allTables.length} selected tables already have their FK dependencies satisfied.`,
        color: 'teal',
      });
    } catch (e) {
      notifications.show({ title: 'Could not resolve dependencies', message: String(e), color: 'red' });
    } finally {
      setResolving(false);
    }
  }

  const parentCount = selectedTables.filter((t) => parentSet.has(t.toUpperCase())).length;
  const childCount = selectedTables.filter((t) => childSet.has(t.toUpperCase())).length;

  return (
    <Stack
      gap={8}
      p="sm"
      style={{ border: '1px solid var(--sdg-border)', borderRadius: 10, background: 'var(--sdg-surface-subtle)' }}
    >
      <Group justify="space-between" wrap="wrap" gap="xs">
        <Group gap={6}>
          <Table2 size={15} color="var(--mantine-color-indigo-6)" />
          <Text size="sm" fw={600}>
            Table Scope Picker
          </Text>
          {discoveredTables.length > 0 && (
            <Badge size="xs" variant="light" color="gray">
              {discoveredTables.length.toLocaleString()} in schema
            </Badge>
          )}
          {selectedTables.length > 0 ? (
            <Badge size="xs" variant="filled" color="indigo">
              {selectedTables.length} selected
            </Badge>
          ) : (
            <Badge size="xs" variant="outline" color="gray">
              All tables (unfiltered)
            </Badge>
          )}
          {parentCount > 0 && (
            <Badge size="xs" variant="light" color="teal">
              +{parentCount} parent{parentCount === 1 ? '' : 's'}
            </Badge>
          )}
          {childCount > 0 && (
            <Badge size="xs" variant="light" color="gray">
              +{childCount} child{childCount === 1 ? '' : 'ren'}
            </Badge>
          )}
        </Group>

        <Group gap={6}>
          <Button
            size="compact-xs"
            variant="light"
            leftSection={<Search size={12} />}
            loading={discovering}
            disabled={!jdbcUrl.trim()}
            onClick={onDiscoverTables}
          >
            {discoveredTables.length > 0 ? 'Refresh Catalog' : 'Discover Tables'}
          </Button>
          {selectedTables.length > 0 && (
            <Button size="compact-xs" variant="subtle" color="gray" leftSection={<X size={12} />} onClick={clearAll}>
              Clear
            </Button>
          )}
        </Group>
      </Group>

      <Text size="xs" c="dimmed">
        Working with a 1,000+ table schema? Filter with wildcards (e.g. <code>ORD_*</code>), bulk-paste your 30 table
        names, then auto-pull required FK parents &amp; optional child tables.
      </Text>

      <SegmentedControl
        size="xs"
        value={tab}
        onChange={(v) => setTab(v as 'browse' | 'paste')}
        data={[
          { label: `Browse & Filter (${allTables.length.toLocaleString()})`, value: 'browse' },
          { label: 'Bulk Paste Table List', value: 'paste' },
        ]}
      />

      {tab === 'browse' ? (
        <Stack gap={6}>
          <Group gap="xs" wrap="wrap">
            <TextInput
              size="xs"
              style={{ flex: 1, minWidth: 200 }}
              placeholder="Search or wildcard (e.g. CORP.EMP*, *_ORDER*, Claim)..."
              leftSection={<Search size={13} />}
              value={search}
              onChange={(e) => setSearch(e.currentTarget.value)}
            />
            <Switch
              size="xs"
              label="Selected only"
              checked={selectedOnly}
              onChange={(e) => setSelectedOnly(e.currentTarget.checked)}
            />
            {filteredTables.length > 0 && (
              <Group gap={4}>
                <Button size="compact-xs" variant="default" onClick={selectAllMatching}>
                  Select matching ({filteredTables.length})
                </Button>
                <Button size="compact-xs" variant="subtle" color="gray" onClick={deselectAllMatching}>
                  Deselect
                </Button>
              </Group>
            )}
          </Group>

          {allTables.length === 0 ? (
            <Box py="md" ta="center">
              <Text size="xs" c="dimmed">
                Click <b>Discover Tables</b> to load the catalog, switch to <b>Bulk Paste Table List</b> to paste table
                names directly, or leave empty to introspect all tables in the selected schema(s).
              </Text>
            </Box>
          ) : filteredTables.length === 0 ? (
            <Box py="sm" ta="center">
              <Text size="xs" c="dimmed">
                No tables match your filter.
              </Text>
            </Box>
          ) : (
            <section
              ref={containerRef}
              onScroll={onScroll}
              // biome-ignore lint/a11y/noNoninteractiveTabindex: Keyboard-scrollable virtualized table list (WCAG 2.1.1)
              tabIndex={0}
              aria-label="Discoverable tables"
              style={{
                height: 220,
                overflow: 'auto',
                padding: 4,
                border: '1px solid var(--sdg-border)',
                borderRadius: 8,
                background: 'var(--sdg-surface-bg)',
              }}
            >
              {isVirtualized && topSpacerHeight > 0 && <div aria-hidden="true" style={{ height: topSpacerHeight }} />}
              <Stack gap={0}>
                {virtualItems.map(({ item: tbl }) => {
                  const upper = tbl.toUpperCase();
                  const reason = reasons[tbl] ?? Object.entries(reasons).find(([k]) => k.toUpperCase() === upper)?.[1];
                  return (
                    <TableScopeRow
                      key={tbl}
                      tableName={tbl}
                      checked={selectedUpper.has(upper)}
                      isParent={parentSet.has(upper)}
                      isChild={childSet.has(upper)}
                      reason={reason}
                      onToggle={toggleTable}
                    />
                  );
                })}
              </Stack>
              {isVirtualized && bottomSpacerHeight > 0 && (
                <div aria-hidden="true" style={{ height: bottomSpacerHeight }} />
              )}
            </section>
          )}
        </Stack>
      ) : (
        <Stack gap={6}>
          <Textarea
            size="xs"
            minRows={5}
            maxRows={8}
            ff="monospace"
            placeholder={
              'Paste table names separated by newlines or commas, e.g.:\nCORP.EMPLOYEES\nCORP.PROJECTS\nPROJECT_EXPENSES'
            }
            value={pasteText}
            onChange={(e) => setPasteText(e.currentTarget.value)}
          />
          {(pastePreview.matched.length > 0 || pastePreview.unmatched.length > 0) && (
            <Group gap="xs" wrap="wrap">
              <Badge size="xs" color="teal" variant="light">
                Matched {pastePreview.matched.length} table{pastePreview.matched.length === 1 ? '' : 's'}
              </Badge>
              {pastePreview.unmatched.length > 0 && (
                <Badge size="xs" color="red" variant="light">
                  {pastePreview.unmatched.length} not found in catalog: {pastePreview.unmatched.slice(0, 4).join(', ')}
                  {pastePreview.unmatched.length > 4 ? '...' : ''}
                </Badge>
              )}
            </Group>
          )}
          <Group justify="flex-end" gap="xs">
            <Button
              size="compact-xs"
              variant="default"
              leftSection={<ClipboardPaste size={12} />}
              disabled={pastePreview.matched.length === 0}
              onClick={() => applyPasted('merge')}
            >
              Add Matched ({pastePreview.matched.length})
            </Button>
            <Button
              size="compact-xs"
              color="indigo"
              leftSection={<ClipboardPaste size={12} />}
              disabled={pastePreview.matched.length === 0}
              onClick={() => applyPasted('replace')}
            >
              Replace Selection ({pastePreview.matched.length})
            </Button>
          </Group>
        </Stack>
      )}

      <Divider />

      {/* Live FK Dependency Auto-Expansion Bar */}
      <Stack gap={4}>
        <Group justify="space-between" wrap="wrap" gap="xs">
          <Group gap={5}>
            <Network size={14} color="var(--mantine-color-teal-6)" />
            <Text size="xs" fw={600}>
              Auto-Include FK Dependencies
            </Text>
          </Group>
          <Group gap={6} wrap="wrap">
            <Tooltip label="Walks live DB foreign keys upward to pull in every parent table required by your selected tables">
              <Button
                size="compact-xs"
                variant="default"
                loading={resolving}
                disabled={selectedTables.length === 0 || !jdbcUrl.trim()}
                leftSection={<Sparkles size={12} />}
                onClick={() => handleResolveDeps(false, 0)}
              >
                + Required Parents
              </Button>
            </Tooltip>
            <Tooltip label="Includes required parents PLUS 1 level of direct child tables referencing your selected tables">
              <Button
                size="compact-xs"
                variant="light"
                color="gray"
                loading={resolving}
                disabled={selectedTables.length === 0 || !jdbcUrl.trim()}
                leftSection={<GitBranch size={12} />}
                onClick={() => handleResolveDeps(true, 1)}
              >
                + Parents &amp; Direct Children
              </Button>
            </Tooltip>
            <Tooltip label="Includes required parents PLUS the full downstream child tree of your selected tables">
              <Button
                size="compact-xs"
                variant="subtle"
                color="gray"
                loading={resolving}
                disabled={selectedTables.length === 0 || !jdbcUrl.trim()}
                onClick={() => handleResolveDeps(true, 5)}
              >
                + Full Child Tree
              </Button>
            </Tooltip>
          </Group>
        </Group>
        {(parentCount > 0 || childCount > 0) && (
          <Alert color="teal" variant="light" py={6} px="xs">
            <Text size="xs">
              Scope includes <b>{selectedTables.length}</b> tables ({selectedTables.length - parentCount - childCount}{' '}
              chosen + <b>{parentCount}</b> required parent{parentCount === 1 ? '' : 's'} + <b>{childCount}</b> child
              table
              {childCount === 1 ? '' : 's'}). You can uncheck any optional table above before introspecting.
            </Text>
          </Alert>
        )}
      </Stack>
    </Stack>
  );
}
