import { useEffect, useMemo, useState } from 'react';
import { Alert, Badge, Code, Select, Stack, Table, Tabs, Text } from '@mantine/core';
import { Database, Eye, Sparkles } from 'lucide-react';
import type { ViewAnalyzeResponse } from '../../types';
import { withStableKeys } from '../../utils/listKeys';
import { PreviewDataTable } from '../preview/PreviewDataTable';
import { predicateStatusBadge } from './viewSynthesisHelpers';

interface ViewSynthesisResultsPanelProps {
  result: ViewAnalyzeResponse;
}

export function ViewSynthesisResultsPanel({ result }: ViewSynthesisResultsPanelProps) {
  const [previewTab, setPreviewTab] = useState<string>('projected');
  const baseTableNames = useMemo(() => Object.keys(result.previewBaseTableRows ?? {}), [result]);
  const [selectedBaseTable, setSelectedBaseTable] = useState<string | null>(() => baseTableNames[0] ?? null);

  useEffect(() => {
    if (result.viewName) {
      setPreviewTab('projected');
    }
  }, [result]);

  useEffect(() => {
    if (baseTableNames.length === 0) {
      setSelectedBaseTable(null);
    } else if (!selectedBaseTable || !baseTableNames.includes(selectedBaseTable)) {
      setSelectedBaseTable(baseTableNames[0]);
    }
  }, [baseTableNames, selectedBaseTable]);

  const activeBaseRows = selectedBaseTable ? (result.previewBaseTableRows[selectedBaseTable] ?? []) : [];
  const activeBaseColumns = useMemo(() => {
    if (activeBaseRows.length === 0) return [];
    const colSet = new Set<string>();
    for (const row of activeBaseRows) {
      for (const k of Object.keys(row)) colSet.add(k);
    }
    return Array.from(colSet);
  }, [activeBaseRows]);

  return (
    <Stack gap="sm">
      {(result.predicates.length > 0 || result.joins.length > 0) && (
        <section
          // biome-ignore lint/a11y/noNoninteractiveTabindex: Keyboard-scrollable overflow predicate table (WCAG 2.1.1)
          tabIndex={0}
          aria-label="Compiled SQL view predicates and joins"
          style={{
            overflow: 'auto',
            maxHeight: 185,
            borderRadius: 6,
            border: '1px solid var(--mantine-color-default-border)',
          }}
        >
          <Table striped fz="xs" style={{ borderCollapse: 'separate', borderSpacing: 0 }}>
            <Table.Thead style={{ position: 'sticky', top: 0, zIndex: 1, background: 'var(--mantine-color-body)' }}>
              <Table.Tr>
                <Table.Th scope="col">SQL Clause</Table.Th>
                <Table.Th scope="col">Target</Table.Th>
                <Table.Th scope="col">Enforcement</Table.Th>
                <Table.Th scope="col">Compiled Rule</Table.Th>
              </Table.Tr>
            </Table.Thead>
            <Table.Tbody>
              {withStableKeys(result.joins, (j) => `${j.kind}:${j.rawCondition}`).map(({ item: j, key }) => (
                <Table.Tr key={`join-${key}`}>
                  <Table.Td ff="monospace">
                    {j.kind} JOIN · {j.rawCondition}
                  </Table.Td>
                  <Table.Td ff="monospace">
                    {j.leftTable ?? ''} ↔ {j.rightTable ?? ''}
                  </Table.Td>
                  <Table.Td>
                    <Badge size="xs" color="teal" variant="light">
                      ENFORCED
                    </Badge>
                  </Table.Td>
                  <Table.Td>
                    <Text size="xs">FK-coherent join cardinality</Text>
                  </Table.Td>
                </Table.Tr>
              ))}
              {withStableKeys(result.predicates, (p) => `${p.status}:${p.rawSql}`).map(({ item: p, key }) => {
                const badge = predicateStatusBadge(p.status);
                return (
                  <Table.Tr key={`pred-${key}`}>
                    <Table.Td ff="monospace">
                      <Code fz="11px">{p.rawSql}</Code>
                    </Table.Td>
                    <Table.Td ff="monospace" style={{ whiteSpace: 'nowrap' }}>
                      {[p.targetTable, p.targetColumn].filter(Boolean).join('.') || '—'}
                    </Table.Td>
                    <Table.Td style={{ whiteSpace: 'nowrap' }}>
                      <Badge size="xs" color={badge.color} variant="light">
                        {badge.label}
                      </Badge>
                    </Table.Td>
                    <Table.Td>
                      <Text size="xs">
                        {p.compiledRuleSummary || 'Surface-only clause — author custom rule manually if needed'}
                      </Text>
                    </Table.Td>
                  </Table.Tr>
                );
              })}
            </Table.Tbody>
          </Table>
        </section>
      )}

      <Tabs value={previewTab} onChange={(v) => setPreviewTab(v ?? 'projected')}>
        <Tabs.List mb="xs">
          <Tabs.Tab value="projected" leftSection={<Eye size={13} aria-hidden="true" />}>
            Projected View Output ({result.previewViewRows.length})
          </Tabs.Tab>
          <Tabs.Tab value="base" leftSection={<Database size={13} aria-hidden="true" />}>
            Base Tables Sample ({baseTableNames.length})
          </Tabs.Tab>
          <Tabs.Tab value="rules" leftSection={<Sparkles size={13} aria-hidden="true" />}>
            Compiled Rules Summary ({result.appliedRuleSummaries.length})
          </Tabs.Tab>
        </Tabs.List>

        <Tabs.Panel value="projected">
          <PreviewDataTable
            ariaLabel={`Projected view preview rows for ${result.viewName}`}
            columns={result.previewColumns}
            rows={result.previewViewRows}
            emptyMessage="No rows matched in projected view preview."
            maxCellLength={40}
          />
        </Tabs.Panel>

        <Tabs.Panel value="base">
          <Stack gap="xs">
            {baseTableNames.length > 0 && (
              <Select
                size="xs"
                w={280}
                aria-label="Select preview base table"
                data={baseTableNames.map((t) => ({
                  value: t,
                  label: `${t} (${(result.previewBaseTableRows[t] ?? []).length} rows)`,
                }))}
                value={selectedBaseTable}
                onChange={setSelectedBaseTable}
              />
            )}
            <PreviewDataTable
              ariaLabel={`Base table preview rows for ${selectedBaseTable ?? 'table'}`}
              columns={activeBaseColumns}
              rows={activeBaseRows}
              emptyMessage="No base table rows available."
              maxCellLength={40}
            />
          </Stack>
        </Tabs.Panel>

        <Tabs.Panel value="rules">
          <Stack gap="xs">
            {result.validationIssues.length > 0 && (
              <Alert color="orange" variant="light" py={6} title="Validation Notes">
                {withStableKeys(result.validationIssues, (i) => i).map(({ item: issue, key }) => (
                  <Text key={key} size="xs">
                    • {issue}
                  </Text>
                ))}
              </Alert>
            )}
            {result.appliedRuleSummaries.length === 0 ? (
              <Text size="xs" c="dimmed">
                No additional rules were synthesized from this SQL view.
              </Text>
            ) : (
              <ul style={{ margin: 0, paddingLeft: 18 }}>
                {withStableKeys(result.appliedRuleSummaries, (s) => s).map(({ item: summary, key }) => (
                  <li key={key}>
                    <Text size="xs">{summary}</Text>
                  </li>
                ))}
              </ul>
            )}
          </Stack>
        </Tabs.Panel>
      </Tabs>
    </Stack>
  );
}
