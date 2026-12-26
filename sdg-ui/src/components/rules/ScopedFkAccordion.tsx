import { Badge, Button, Card, Code, Group, Select, SimpleGrid, Stack, Text, TextInput } from '@mantine/core';
import { Check, Link2, Plus } from 'lucide-react';
import { useMemo, useState } from 'react';
import {
  type BusinessInvariantConfig,
  type ForeignKeyDef,
  formatSqlTableName,
  formatTableId,
  type ScopedFkFallbackPolicy,
  type ScopedForeignKeyConfig,
  type TableConfig,
  type TableDef,
} from '../../types';
import { withStableKeys } from '../../utils/listKeys';
import { RuleFormHeader, RuleSectionFrame, type UndoDeleteNotifier, useEscapeToCancel } from './ruleAccordionShared';
import { ScopedFkRuleRow } from './ScopedFkRuleRow';

export interface ScopedFkAccordionProps {
  frameless?: boolean;
  tableKey: string;
  allTables: TableDef[];
  externalParentFks: ForeignKeyDef[];
  columnOptions: string[];
  scopedFks: ScopedForeignKeyConfig[];
  canEdit: boolean;
  autoVerify: boolean;
  onUpdateTableConfig: (patch: Partial<TableConfig>) => void;
  onAddInvariant?: (inv: BusinessInvariantConfig) => void;
  onShowUndoDelete: UndoDeleteNotifier;
}

export function ScopedFkAccordion({
  frameless,
  tableKey,
  allTables,
  externalParentFks,
  columnOptions,
  scopedFks,
  canEdit,
  autoVerify,
  onUpdateTableConfig,
  onAddInvariant,
  onShowUndoDelete,
}: ScopedFkAccordionProps) {
  const [editingSfkIdx, setEditingSfkIdx] = useState<number | null>(null);
  const [sfkName, setSfkName] = useState('');
  const [sfkFkCol, setSfkFkCol] = useState<string | null>(null);
  const [sfkMatchCol, setSfkMatchCol] = useState('');
  const [sfkLocalCol, setSfkLocalCol] = useState('');
  const [sfkFallback, setSfkFallback] = useState<ScopedFkFallbackPolicy>('NULL_IF_NULLABLE');

  useEscapeToCancel(editingSfkIdx != null, resetSfkForm);

  const scopedFkTargetCols = useMemo(() => {
    if (!sfkFkCol) return [];
    const matchedFk = externalParentFks.find((fk) => fk.sourceColumns[0] === sfkFkCol);
    if (!matchedFk) return [];
    const targetFq = formatTableId(matchedFk.targetTable);
    const targetDef = allTables.find((t) => formatTableId(t.id) === targetFq || formatSqlTableName(t.id) === targetFq);
    return targetDef?.columns.map((c) => c.name) ?? [];
  }, [sfkFkCol, externalParentFks, allTables]);

  function resetSfkForm() {
    setEditingSfkIdx(null);
    setSfkName('');
    setSfkFkCol(null);
    setSfkMatchCol('');
    setSfkLocalCol('');
    setSfkFallback('NULL_IF_NULLABLE');
  }

  function startEditSfk(idx: number) {
    const sfk = scopedFks[idx];
    setEditingSfkIdx(idx);
    setSfkName(sfk.name ?? '');
    setSfkFkCol(sfk.fkColumns[0] ?? null);
    setSfkMatchCol(sfk.matchColumn ?? '');
    setSfkLocalCol(sfk.localColumn ?? '');
    setSfkFallback(sfk.fallbackPolicy ?? 'NULL_IF_NULLABLE');
  }

  function saveScopedFk() {
    if (!canEdit || !sfkFkCol || !sfkMatchCol.trim() || !sfkLocalCol.trim()) return;
    const matchedFk = externalParentFks.find((fk) => fk.sourceColumns[0] === sfkFkCol);
    const fkCols = matchedFk ? matchedFk.sourceColumns : [sfkFkCol];
    const matchPath = sfkMatchCol.trim();
    const localPath = sfkLocalCol.trim();
    const name = sfkName.trim() || `${sfkFkCol} matches ${localPath}`;
    const next: ScopedForeignKeyConfig = {
      name,
      fkColumns: fkCols,
      matchColumn: matchPath,
      localColumn: localPath,
      fallbackPolicy: sfkFallback,
    };
    const updated =
      editingSfkIdx != null ? scopedFks.map((item, i) => (i === editingSfkIdx ? next : item)) : [...scopedFks, next];
    onUpdateTableConfig({ scopedForeignKeys: updated });
    if (editingSfkIdx == null && autoVerify && onAddInvariant) {
      onAddInvariant({
        name: `Verify: ${name}`,
        type: 'SCOPED_FK',
        table: tableKey,
        fkColumns: fkCols,
        matchColumn: matchPath,
        localColumn: localPath,
      });
    }
    resetSfkForm();
  }

  return (
    <RuleSectionFrame
      frameless={frameless}
      value="scoped-fk"
      icon={<Link2 size={16} />}
      ruleId="scoped-fk"
      badge={
        scopedFks.length > 0 ? (
          <Badge size="xs" color="gray">
            {scopedFks.length}
          </Badge>
        ) : undefined
      }
    >
      <Stack gap="xs">
        <Text size="xs" c="dimmed">
          Prevent cross-tenant data leaks in diamond or multi-hop joins: require a foreign key (e.g.{' '}
          <Code>bank_account_id</Code>) to only pick parent rows sharing the same owner key. Supports direct columns or
          dotted <em>m</em>-hop paths such as <Code>parent.account_id.tenant_id</Code> or{' '}
          <Code>fk.order_id.customer_id.org_id</Code>.
        </Text>
        {withStableKeys(scopedFks, (sfk) => `${sfk.name ?? ''}|${sfk.fkColumns.join(',')}|${sfk.localColumn}`).map(
          ({ item: sfk, key, index: i }) => (
            <ScopedFkRuleRow
              key={key}
              sfk={sfk}
              isEditing={editingSfkIdx === i}
              canEdit={canEdit}
              onEdit={() => startEditSfk(i)}
              onDelete={() => {
                const prev = scopedFks;
                onUpdateTableConfig({ scopedForeignKeys: scopedFks.filter((_, idx) => idx !== i) });
                if (editingSfkIdx === i) resetSfkForm();
                onShowUndoDelete(`Removed "${sfk.name || 'Scoped FK'}"`, { scopedForeignKeys: prev });
              }}
            />
          )
        )}
        {canEdit && (
          <Card withBorder p="xs" radius="sm">
            <Stack gap="xs">
              {editingSfkIdx != null && (
                <RuleFormHeader
                  title={`Editing Same-Owner FK #${editingSfkIdx + 1}`}
                  color="gray"
                  isEditing
                  onCancel={resetSfkForm}
                />
              )}
              <SimpleGrid cols={{ base: 1, sm: 5 }} spacing="xs">
                <TextInput
                  size="xs"
                  label="Rule Name"
                  placeholder="Same-org bank account"
                  value={sfkName}
                  onChange={(e) => setSfkName(e.currentTarget.value)}
                />
                <Select
                  size="xs"
                  label="Foreign Key Column to Restrict"
                  data={externalParentFks.map((fk) => ({
                    value: fk.sourceColumns[0],
                    label: `${fk.sourceColumns.join(', ')} → ${fk.targetTable.name}`,
                  }))}
                  value={sfkFkCol}
                  onChange={(v) => {
                    setSfkFkCol(v);
                    setSfkMatchCol('');
                  }}
                />
                <Stack gap={4}>
                  <Select
                    size="xs"
                    label="Owner Column on Target Table"
                    placeholder={sfkFkCol ? 'Pick parent column' : 'Pick FK first'}
                    data={scopedFkTargetCols}
                    value={scopedFkTargetCols.includes(sfkMatchCol) ? sfkMatchCol : null}
                    onChange={(v) => setSfkMatchCol(v ?? '')}
                    disabled={!sfkFkCol}
                  />
                  <TextInput
                    size="xs"
                    aria-label="Target dotted owner path"
                    placeholder="or dotted path: parent.branch.org_id"
                    ff="monospace"
                    value={sfkMatchCol}
                    onChange={(e) => setSfkMatchCol(e.currentTarget.value)}
                    disabled={!sfkFkCol}
                  />
                </Stack>
                <Stack gap={4}>
                  <Select
                    size="xs"
                    label="Matching Owner Column on This Table"
                    data={columnOptions}
                    value={columnOptions.includes(sfkLocalCol) ? sfkLocalCol : null}
                    onChange={(v) => setSfkLocalCol(v ?? '')}
                  />
                  <TextInput
                    size="xs"
                    aria-label="Local dotted owner path"
                    placeholder="or dotted path: fk.order_id.org_id"
                    ff="monospace"
                    value={sfkLocalCol}
                    onChange={(e) => setSfkLocalCol(e.currentTarget.value)}
                  />
                </Stack>
                <Select
                  size="xs"
                  label="If Owner Has No Matching Record"
                  data={[
                    { value: 'NULL_IF_NULLABLE', label: 'Leave NULL (if nullable)' },
                    { value: 'ANY_PARENT', label: 'Fallback to any parent' },
                    { value: 'ERROR', label: 'Fail run strictly' },
                  ]}
                  value={sfkFallback}
                  onChange={(v) => setSfkFallback((v as ScopedFkFallbackPolicy) || 'NULL_IF_NULLABLE')}
                />
              </SimpleGrid>
              <Group justify="flex-end">
                <Button
                  size="xs"
                  color={editingSfkIdx != null ? 'gray' : undefined}
                  leftSection={editingSfkIdx != null ? <Check size={13} /> : <Plus size={13} />}
                  disabled={!sfkFkCol || !sfkMatchCol.trim() || !sfkLocalCol.trim()}
                  onClick={saveScopedFk}
                >
                  {editingSfkIdx != null ? 'Update Same-Owner FK' : 'Add Same-Owner FK'}
                </Button>
              </Group>
            </Stack>
          </Card>
        )}
      </Stack>
    </RuleSectionFrame>
  );
}
