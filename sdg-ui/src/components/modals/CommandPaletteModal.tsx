import { Badge, Group, Kbd, Modal, ScrollArea, Stack, Text, TextInput, UnstyledButton } from '@mantine/core';
import { Columns3, FolderKanban, Search, Sparkles, Table2 } from 'lucide-react';
import { useEffect, useId, useMemo, useRef, useState } from 'react';
import { formatTableId, type TableDef, type WorkspaceSummary } from '../../types';

export interface PaletteAction {
  label: string;
  group: string;
  keywords?: string;
  run: () => void;
}

interface CommandPaletteModalProps {
  opened: boolean;
  query: string;
  activeWs: string | null;
  tables: TableDef[];
  workspaces: WorkspaceSummary[];
  actions: PaletteAction[];
  onQueryChange: (q: string) => void;
  onClose: () => void;
  onSelectTable: (fq: string) => void;
  onSelectColumn?: (fq: string, columnName: string) => void;
  onSwitchProject: (name: string) => void;
  onCompileRule?: (prompt: string) => void;
}

interface PaletteItem {
  id: string;
  section: 'rule' | 'tables' | 'columns' | 'actions' | 'projects';
  label: string;
  description?: string;
  badge?: string;
  score: number;
  run: () => void;
}

export function fuzzyScore(haystack: string, rawQuery: string): number {
  const q = rawQuery.trim().toLowerCase();
  if (!q) return 1;
  const h = haystack.toLowerCase();
  if (h === q) return 100;
  if (h.startsWith(q)) return 88;
  const subIdx = h.indexOf(q);
  if (subIdx !== -1) {
    const boundary = subIdx === 0 || /[\s._:/-]/.test(h[subIdx - 1]);
    return boundary ? 78 : 70;
  }
  const tokens = q.split(/\s+/).filter(Boolean);
  if (tokens.length > 1 && tokens.every((tok) => h.includes(tok))) {
    return 64;
  }
  // Subsequence fuzzy match (compact characters in order)
  const compactQ = q.replace(/\s+/g, '');
  let qi = 0;
  let firstMatch = -1;
  let consecutive = 0;
  let bestConsecutive = 0;
  for (let hi = 0; hi < h.length && qi < compactQ.length; hi++) {
    if (h[hi] === compactQ[qi]) {
      if (firstMatch === -1) firstMatch = hi;
      qi++;
      consecutive++;
      if (consecutive > bestConsecutive) bestConsecutive = consecutive;
    } else {
      consecutive = 0;
    }
  }
  if (qi < compactQ.length) return 0;
  const span = Math.max(1, h.length - firstMatch);
  const densityBonus = Math.min(18, Math.round((compactQ.length / span) * 18));
  return 32 + Math.min(12, bestConsecutive * 3) + densityBonus;
}

export function CommandPaletteModal({
  opened,
  query,
  activeWs,
  tables,
  workspaces,
  actions,
  onQueryChange,
  onClose,
  onSelectTable,
  onSelectColumn,
  onSwitchProject,
  onCompileRule,
}: CommandPaletteModalProps) {
  const listboxId = useId();
  const selectionKey = `${opened ? '1' : '0'}:${query}`;
  const [selection, setSelection] = useState<{ key: string; index: number }>({ key: selectionKey, index: 0 });
  const activeIndex = selection.key === selectionKey ? selection.index : 0;
  const setActiveIndex = (next: number | ((prev: number) => number)) => {
    setSelection((prev) => {
      const base = prev.key === selectionKey ? prev.index : 0;
      const index = typeof next === 'function' ? next(base) : next;
      return { key: selectionKey, index };
    });
  };
  const optionRefs = useRef<Array<HTMLButtonElement | null>>([]);

  const grouped = useMemo(() => {
    const q = query.trim();
    const isRuleCmd = /^\/rule(?:\s|$)/i.test(q);
    if (isRuleCmd) {
      const rulePrompt = q.replace(/^\/rule\s*/i, '').trim();
      const ruleItems: PaletteItem[] = rulePrompt
        ? [
            {
              id: 'rule-compile-exec',
              section: 'rule',
              label: `Compile rule: "${rulePrompt}"`,
              description: 'Preview Visual rule summary + YAML diff before applying to draft',
              badge: '/rule',
              score: 100,
              run: () => onCompileRule?.(rulePrompt),
            },
          ]
        : [
            {
              id: 'rule-compile-hint',
              section: 'rule',
              label: 'Type a rule description after /rule',
              description: 'Example: /rule orders.amount between 10 and 5000',
              badge: '/rule',
              score: 100,
              run: () => {},
            },
          ];
      return {
        sections: [{ key: 'rule' as const, heading: 'NL-to-YAML Rule Compiler', items: ruleItems }],
        flat: ruleItems,
      };
    }

    const tableItems: PaletteItem[] = tables
      .map((t) => {
        const fq = formatTableId(t.id);
        const searchText = `${t.id.name} ${t.id.schema ?? ''} ${t.id.dataSource ?? ''} ${fq}`;
        const score = Math.max(fuzzyScore(t.id.name, q), fuzzyScore(fq, q), fuzzyScore(searchText, q));
        return {
          id: `tbl-${fq}`,
          section: 'tables' as const,
          label: t.id.name,
          description: t.id.dataSource ? `${t.id.dataSource} · ${t.id.schema ?? ''}` : (t.id.schema ?? undefined),
          badge: `${t.columns.length} cols`,
          score,
          run: () => onSelectTable(fq),
        };
      })
      .filter((item) => item.score > 0)
      .sort((a, b) => b.score - a.score)
      .slice(0, q ? 10 : 8);

    // Index columns as table.column when user types a query
    const columnItems: PaletteItem[] = [];
    if (q.length > 0) {
      for (const t of tables) {
        const fq = formatTableId(t.id);
        for (const col of t.columns) {
          const qualified = `${t.id.name}.${col.name}`;
          const score = Math.max(fuzzyScore(qualified, q), fuzzyScore(col.name, q), fuzzyScore(`${fq}.${col.name}`, q));
          if (score > 0) {
            columnItems.push({
              id: `col-${fq}-${col.name}`,
              section: 'columns',
              label: qualified,
              description: `${col.rawSqlType}${t.id.schema ? ` · ${t.id.schema}` : ''}`,
              badge: 'Column',
              score,
              run: () => (onSelectColumn ? onSelectColumn(fq, col.name) : onSelectTable(fq)),
            });
          }
        }
      }
      columnItems.sort((a, b) => b.score - a.score);
    }
    const topColumns = columnItems.slice(0, 10);

    const actionItems: PaletteItem[] = actions
      .map((a, idx) => {
        const score = Math.max(fuzzyScore(a.label, q), fuzzyScore(`${a.group} ${a.label} ${a.keywords ?? ''}`, q));
        return {
          id: `act-${idx}-${a.label}`,
          section: 'actions' as const,
          label: a.label,
          badge: a.group,
          score,
          run: a.run,
        };
      })
      .filter((item) => item.score > 0)
      .sort((a, b) => (q ? b.score - a.score : 0));

    const projectItems: PaletteItem[] = workspaces
      .filter((w) => w.name !== activeWs)
      .map((w) => ({
        id: `proj-${w.name}`,
        section: 'projects' as const,
        label: w.name,
        badge: w.dialect,
        score: fuzzyScore(w.name, q),
        run: () => onSwitchProject(w.name),
      }))
      .filter((item) => item.score > 0)
      .sort((a, b) => b.score - a.score);

    const sections: Array<{ key: PaletteItem['section']; heading: string; items: PaletteItem[] }> = [];
    if (tableItems.length > 0)
      sections.push({ key: 'tables', heading: `Tables in ${activeWs ?? 'project'}`, items: tableItems });
    if (topColumns.length > 0) sections.push({ key: 'columns', heading: 'Columns', items: topColumns });
    if (actionItems.length > 0) sections.push({ key: 'actions', heading: 'Views & Actions', items: actionItems });
    if (projectItems.length > 0) sections.push({ key: 'projects', heading: 'Switch Project', items: projectItems });

    const flat = sections.flatMap((s) => s.items);
    return { sections, flat };
  }, [actions, activeWs, onCompileRule, onSelectColumn, onSelectTable, onSwitchProject, query, tables, workspaces]);

  const safeActiveIndex = grouped.flat.length === 0 ? -1 : Math.min(activeIndex, grouped.flat.length - 1);
  const activeOptionId = safeActiveIndex >= 0 ? `${listboxId}-opt-${safeActiveIndex}` : undefined;

  useEffect(() => {
    if (safeActiveIndex >= 0) {
      optionRefs.current[safeActiveIndex]?.scrollIntoView?.({ block: 'nearest' });
    }
  }, [safeActiveIndex]);

  function executeItem(item: PaletteItem) {
    onClose();
    item.run();
  }

  function handleKeyDown(e: React.KeyboardEvent<HTMLInputElement>) {
    const count = grouped.flat.length;
    if (e.key === 'ArrowDown') {
      e.preventDefault();
      if (count > 0) setActiveIndex((prev) => (prev + 1) % count);
    } else if (e.key === 'ArrowUp') {
      e.preventDefault();
      if (count > 0) setActiveIndex((prev) => (prev - 1 + count) % count);
    } else if (e.key === 'Home') {
      e.preventDefault();
      if (count > 0) setActiveIndex(0);
    } else if (e.key === 'End') {
      e.preventDefault();
      if (count > 0) setActiveIndex(count - 1);
    } else if (e.key === 'Enter' && safeActiveIndex >= 0) {
      e.preventDefault();
      executeItem(grouped.flat[safeActiveIndex]);
    }
  }

  let runningIndex = 0;

  return (
    <Modal
      opened={opened}
      onClose={onClose}
      withCloseButton={false}
      aria-label="Command palette"
      size="lg"
      padding="sm"
      radius="md"
    >
      <Stack gap="xs">
        <TextInput
          autoFocus
          role="combobox"
          aria-expanded="true"
          aria-controls={listboxId}
          aria-autocomplete="list"
          aria-activedescendant={activeOptionId}
          aria-label="Search tables, columns, views, or actions"
          placeholder="Search tables, table.column, views, or actions (or /rule …)…"
          leftSection={<Search size={15} aria-hidden="true" />}
          value={query}
          onChange={(e) => onQueryChange(e.currentTarget.value)}
          onKeyDown={handleKeyDown}
        />

        <ScrollArea.Autosize mah={380}>
          <div id={listboxId} role="listbox" aria-label="Command palette results">
            {grouped.flat.length === 0 ? (
              <Text size="xs" c="dimmed" ta="center" py="lg">
                No matching tables, columns, or actions for &ldquo;{query}&rdquo;.
              </Text>
            ) : (
              <Stack gap={2}>
                {grouped.sections.map((sec) => (
                  <Stack key={sec.key} gap={2} mb={4}>
                    <Text
                      size="10px"
                      fw={600}
                      c="dimmed"
                      tt="uppercase"
                      px="xs"
                      pt={4}
                      style={{ letterSpacing: '0.06em' }}
                    >
                      {sec.heading}
                    </Text>
                    {sec.items.map((item) => {
                      const idx = runningIndex++;
                      const isActive = idx === safeActiveIndex;
                      const optId = `${listboxId}-opt-${idx}`;
                      return (
                        <UnstyledButton
                          key={item.id}
                          id={optId}
                          ref={(el) => {
                            optionRefs.current[idx] = el;
                          }}
                          role="option"
                          aria-selected={isActive}
                          className={`sdg-cmd-option${isActive ? ' sdg-cmd-option--active' : ''}`}
                          onMouseEnter={() => setActiveIndex(idx)}
                          onClick={() => executeItem(item)}
                        >
                          <Group justify="space-between" wrap="nowrap" gap="xs" w="100%">
                            <Group gap="xs" wrap="nowrap" style={{ minWidth: 0 }}>
                              {item.section === 'rule' && <Sparkles size={14} opacity={0.85} aria-hidden="true" />}
                              {item.section === 'tables' && <Table2 size={14} opacity={0.7} aria-hidden="true" />}
                              {item.section === 'columns' && <Columns3 size={14} opacity={0.7} aria-hidden="true" />}
                              {item.section === 'projects' && (
                                <FolderKanban size={14} opacity={0.7} aria-hidden="true" />
                              )}
                              <div style={{ minWidth: 0 }}>
                                <Text size="xs" fw={isActive ? 600 : 500} truncate>
                                  {item.label}
                                </Text>
                                {item.description && (
                                  <Text size="11px" c="dimmed" truncate>
                                    {item.description}
                                  </Text>
                                )}
                              </div>
                            </Group>
                            {item.badge && (
                              <Badge
                                size="xs"
                                variant="light"
                                color={isActive ? 'indigo' : 'gray'}
                                style={{ flexShrink: 0 }}
                              >
                                {item.badge}
                              </Badge>
                            )}
                          </Group>
                        </UnstyledButton>
                      );
                    })}
                  </Stack>
                ))}
              </Stack>
            )}
          </div>
        </ScrollArea.Autosize>

        <Group justify="space-between" px="xs" pt={6} style={{ borderTop: '1px solid var(--sdg-border)' }}>
          <Group gap="sm">
            <Group gap={4}>
              <Kbd size="xs">↑</Kbd>
              <Kbd size="xs">↓</Kbd>
              <Text size="11px" c="dimmed">
                Navigate
              </Text>
            </Group>
            <Group gap={4}>
              <Kbd size="xs">↵</Kbd>
              <Text size="11px" c="dimmed">
                Open
              </Text>
            </Group>
          </Group>
          <Group gap={4}>
            <Kbd size="xs">Esc</Kbd>
            <Text size="11px" c="dimmed">
              Close
            </Text>
          </Group>
        </Group>
      </Stack>
    </Modal>
  );
}
