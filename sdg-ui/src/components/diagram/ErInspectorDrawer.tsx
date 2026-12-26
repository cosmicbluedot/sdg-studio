import {
  Badge,
  Button,
  Divider,
  Group,
  MultiSelect,
  ScrollArea,
  Stack,
  Table,
  Text,
  TextInput,
  UnstyledButton,
} from '@mantine/core';
import { ArrowLeftRight, ArrowRight, GitBranch, Link2, ShieldCheck, SlidersHorizontal } from 'lucide-react';
import { lazy, Suspense } from 'react';
import {
  type ForeignKeyDef,
  formatSqlTableName,
  formatTableId,
  type ProjectConfig,
  type SchemaResponse,
  type TableDef,
} from '../../types';
import { formatSqlType } from '../../utils/sqlTypeFormat';
import type { BusinessRuleSectionId } from '../BusinessRulesPanel';
import { dataSourceColor } from '../sources/sourceHelpers';
import { StudioDrawer } from '../ui';
import type { EdgeMeta } from './erLayoutAndExport';

const WorkspaceTableRulesDrawer = lazy(() =>
  import('../rules/WorkspaceTableRulesDrawer').then((m) => ({ default: m.WorkspaceTableRulesDrawer }))
);

export interface LinkDraft {
  parentId: string;
  childId: string;
}

export interface ErDiagramModalsProps {
  workspace: string;
  schema: SchemaResponse;
  config: ProjectConfig;
  isDirty: boolean;
  canEdit: boolean;
  visibleTableIdSet: Set<string>;
  inspectTable: TableDef | null;
  inspectTableId: string | null;
  inspectIncoming: IncomingRelationship[];
  inspectEdgeMeta: EdgeMeta | null;
  rulesDrawerTableKey: string | null;
  dsIndexMap: Map<string, number>;
  tableById: Map<string, TableDef>;
  linkMapping: {
    linkDraft: LinkDraft | null;
    linkName: string;
    linkParentCols: string[];
    linkChildCols: string[];
    linkSaving: boolean;
    setLinkDraft: (d: LinkDraft | null) => void;
    handleSwapLinkDirection: () => void;
    setLinkName: (v: string) => void;
    setLinkParentCols: (c: string[]) => void;
    setLinkChildCols: (c: string[]) => void;
    handleSaveDraggedLink: () => Promise<void>;
  };
  onCloseInspectTable: () => void;
  onCloseInspectEdge: () => void;
  onOpenRulesDrawer: (fq: string) => void;
  onCloseRulesDrawer: () => void;
  onSelectRulesDrawerTable: (fq: string) => void;
  onIsolateCone: (fq: string, hops: 1 | 2) => void;
  onSelectTable: (tableKey: string, focusSection?: BusinessRuleSectionId, focusColumn?: string) => void;
  onConfigChange?: (updated: ProjectConfig) => void;
  onSaveConfig?: (updated: ProjectConfig) => Promise<void>;
}

export interface IncomingRelationship {
  child: string;
  fk: ForeignKeyDef;
}

export interface ErTableInspectorDrawerProps {
  inspectTable: TableDef | null;
  inspectTableId: string | null;
  inspectIncoming: IncomingRelationship[];
  dsIndexMap: Map<string, number>;
  canEdit: boolean;
  onClose: () => void;
  onSelectTable: (tableKey: string, focusSection?: BusinessRuleSectionId, focusColumn?: string) => void;
  onOpenRulesDrawer?: (tableKey: string) => void;
  onIsolateCone?: (tableKey: string, hops: 1 | 2) => void;
}

export function ErTableInspectorDrawer({
  inspectTable,
  inspectTableId,
  inspectIncoming,
  dsIndexMap,
  canEdit,
  onClose,
  onSelectTable,
  onOpenRulesDrawer,
  onIsolateCone,
}: ErTableInspectorDrawerProps) {
  return (
    <StudioDrawer
      opened={inspectTable != null}
      onClose={onClose}
      tier="narrow"
      withOverlay={false}
      title={inspectTable ? formatSqlTableName(inspectTable.id) : 'Table Inspector'}
      badge={
        inspectTable?.id.dataSource ? (
          <Badge size="xs" color={dataSourceColor(dsIndexMap.get(inspectTable.id.dataSource) ?? 0)}>
            {inspectTable.id.dataSource}
          </Badge>
        ) : undefined
      }
    >
      {inspectTable && inspectTableId && (
        <Stack gap="md">
          <Stack gap="xs">
            <Button
              fullWidth
              leftSection={<SlidersHorizontal size={15} />}
              rightSection={<ArrowRight size={15} />}
              onClick={() => {
                const target = inspectTableId;
                onClose();
                onSelectTable(target);
              }}
            >
              Edit Table &amp; Column Rules
            </Button>
            {onOpenRulesDrawer && (
              <Button
                fullWidth
                variant="light"
                color="indigo"
                leftSection={<ShieldCheck size={14} />}
                onClick={() => {
                  const target = inspectTableId;
                  onClose();
                  onOpenRulesDrawer(target);
                }}
              >
                Edit Business Rules
              </Button>
            )}
            {onIsolateCone && (
              <Group gap="xs" grow>
                <Button size="xs" variant="default" onClick={() => onIsolateCone(inspectTableId, 1)}>
                  Lineage Cone ±1
                </Button>
                <Button size="xs" variant="default" onClick={() => onIsolateCone(inspectTableId, 2)}>
                  Lineage Cone ±2
                </Button>
              </Group>
            )}
          </Stack>

          <Divider label={`Columns (${inspectTable.columns.length})`} labelPosition="left" />
          <ScrollArea.Autosize mah={360}>
            <Table fz="xs" striped withTableBorder highlightOnHover>
              <Table.Thead>
                <Table.Tr>
                  <Table.Th>Column</Table.Th>
                  <Table.Th>Type</Table.Th>
                  <Table.Th>Flags</Table.Th>
                </Table.Tr>
              </Table.Thead>
              <Table.Tbody>
                {inspectTable.columns.map((c) => {
                  const isPk = inspectTable.primaryKeyColumns.some((p) => p.toUpperCase() === c.name.toUpperCase());
                  const isFk = inspectTable.foreignKeys.some((fk) =>
                    fk.sourceColumns.some((sc) => sc.toUpperCase() === c.name.toUpperCase())
                  );
                  const clickable = canEdit && !c.systemManaged && !isFk;
                  return (
                    <Table.Tr key={c.name}>
                      <Table.Td fw={600}>
                        {clickable ? (
                          <UnstyledButton
                            type="button"
                            onClick={() => {
                              const target = inspectTableId;
                              onClose();
                              onSelectTable(target, undefined, c.name);
                            }}
                            style={{
                              fontWeight: 600,
                              fontSize: 'inherit',
                              width: '100%',
                              textAlign: 'left',
                              minHeight: 24,
                            }}
                          >
                            {c.name}
                          </UnstyledButton>
                        ) : (
                          c.name
                        )}
                      </Table.Td>
                      <Table.Td ff="monospace">{formatSqlType(c)}</Table.Td>
                      <Table.Td>
                        <Group gap={4}>
                          {isPk && (
                            <Badge size="xs" color="orange" variant="light">
                              PK
                            </Badge>
                          )}
                          {isFk && (
                            <Badge size="xs" color="indigo" variant="light">
                              FK
                            </Badge>
                          )}
                          {!c.nullable && (
                            <Badge size="xs" color="gray" variant="outline">
                              NOT NULL
                            </Badge>
                          )}
                        </Group>
                      </Table.Td>
                    </Table.Tr>
                  );
                })}
              </Table.Tbody>
            </Table>
          </ScrollArea.Autosize>

          {(inspectTable.foreignKeys.length > 0 || inspectIncoming.length > 0) && (
            <>
              <Divider label="Relationships" labelPosition="left" />
              <Stack gap={6}>
                {inspectTable.foreignKeys.map((fk) => (
                  <Group key={fk.name} gap="xs" wrap="nowrap">
                    <Badge size="xs" color={fk.logical ? 'teal' : 'indigo'} variant="light">
                      {fk.logical ? 'Mapped Parent' : 'Parent FK'}
                    </Badge>
                    <Text size="xs" ff="monospace" truncate>
                      {fk.sourceColumns.join(', ')} → {formatTableId(fk.targetTable)} ({fk.targetColumns.join(', ')})
                    </Text>
                  </Group>
                ))}
                {inspectIncoming.map(({ child, fk }) => (
                  <Group key={`${child}:${fk.name}`} gap="xs" wrap="nowrap">
                    <Badge size="xs" color="gray" variant="light">
                      Child
                    </Badge>
                    <Text size="xs" ff="monospace" truncate>
                      {child} ({fk.sourceColumns.join(', ')})
                    </Text>
                  </Group>
                ))}
              </Stack>
            </>
          )}
        </Stack>
      )}
    </StudioDrawer>
  );
}

export interface ErRelationshipInspectorDrawerProps {
  inspectEdgeMeta: EdgeMeta | null;
  onClose: () => void;
  onSelectTable: (tableKey: string, focusSection?: BusinessRuleSectionId, focusColumn?: string) => void;
}

export function ErRelationshipInspectorDrawer({
  inspectEdgeMeta,
  onClose,
  onSelectTable,
}: ErRelationshipInspectorDrawerProps) {
  return (
    <StudioDrawer
      opened={inspectEdgeMeta != null}
      onClose={onClose}
      tier="narrow"
      icon={<GitBranch size={15} color="var(--mantine-color-indigo-6)" aria-hidden="true" />}
      title="Relationship Inspector"
    >
      {inspectEdgeMeta && (
        <Stack gap="md">
          <Group gap="xs">
            <Badge size="sm" variant="light" color={inspectEdgeMeta.crossSource ? 'teal' : 'indigo'}>
              {inspectEdgeMeta.crossSource
                ? 'Logical / Cross-DB Mapping'
                : inspectEdgeMeta.isSelf
                  ? 'Self-Referencing Tree'
                  : 'Physical SQL Foreign Key'}
            </Badge>
            <Badge size="sm" variant="default" color="gray" ff="monospace">
              {inspectEdgeMeta.cardinalityLabel}
            </Badge>
          </Group>

          <Stack gap={6} p="sm" style={{ border: '1px solid var(--sdg-border)', borderRadius: 8 }}>
            <Text size="11px" fw={600} c="dimmed" tt="uppercase">
              Parent (Source of Truth)
            </Text>
            <Text size="xs" ff="monospace" fw={600}>
              {inspectEdgeMeta.parentTable} ({inspectEdgeMeta.parentCols.join(', ')})
            </Text>
            <Divider my={4} />
            <Text size="11px" fw={600} c="dimmed" tt="uppercase">
              Child (Receives Matching Keys)
            </Text>
            <Text size="xs" ff="monospace" fw={600}>
              {inspectEdgeMeta.childTable} ({inspectEdgeMeta.childCols.join(', ')})
            </Text>
            <Divider my={4} />
            <Group justify="space-between">
              <Text size="xs" c="dimmed">
                Parent sampling skew
              </Text>
              <Badge size="xs" variant="light" color="gray">
                {inspectEdgeMeta.skewLabel}
              </Badge>
            </Group>
            <Group justify="space-between">
              <Text size="xs" c="dimmed">
                Constraint name
              </Text>
              <Text size="11px" ff="monospace" c="dimmed">
                {inspectEdgeMeta.fkName}
              </Text>
            </Group>
          </Stack>

          <Stack gap="xs">
            <Button
              fullWidth
              leftSection={<SlidersHorizontal size={14} />}
              rightSection={<ArrowRight size={14} />}
              onClick={() => {
                const target = inspectEdgeMeta.childTable;
                const section: BusinessRuleSectionId = inspectEdgeMeta.isSelf ? 'hierarchy' : 'cardinality';
                onClose();
                onSelectTable(target, section);
              }}
            >
              {inspectEdgeMeta.isSelf ? 'Configure Tree Depth Limit' : 'Tune Child Row Count & Skew'}
            </Button>
            {!inspectEdgeMeta.isSelf && (
              <Button
                fullWidth
                variant="default"
                leftSection={<ShieldCheck size={14} />}
                onClick={() => {
                  const target = inspectEdgeMeta.childTable;
                  onClose();
                  onSelectTable(target, 'scoped-fk');
                }}
              >
                Configure Same-Owner Tenant Scope
              </Button>
            )}
          </Stack>
        </Stack>
      )}
    </StudioDrawer>
  );
}

export interface ErLinkMappingModalProps {
  linkDraft: LinkDraft | null;
  linkName: string;
  linkParentCols: string[];
  linkChildCols: string[];
  linkSaving: boolean;
  tableById: Map<string, TableDef>;
  onClose: () => void;
  onSwapDirection: () => void;
  onLinkNameChange: (value: string) => void;
  onLinkParentColsChange: (cols: string[]) => void;
  onLinkChildColsChange: (cols: string[]) => void;
  onSave: () => void;
}

export function ErLinkMappingModal({
  linkDraft,
  linkName,
  linkParentCols,
  linkChildCols,
  linkSaving,
  tableById,
  onClose,
  onSwapDirection,
  onLinkNameChange,
  onLinkParentColsChange,
  onLinkChildColsChange,
  onSave,
}: ErLinkMappingModalProps) {
  return (
    <StudioDrawer
      opened={linkDraft != null}
      onClose={onClose}
      tier="narrow"
      title="Link Tables (Cross-DB / Logical Foreign Key)"
      icon={<Link2 size={16} aria-hidden="true" />}
      footer={
        <>
          <Button size="xs" variant="default" onClick={onClose}>
            Cancel
          </Button>
          <Button
            size="xs"
            color="indigo"
            loading={linkSaving}
            disabled={linkChildCols.length === 0 || linkChildCols.length !== linkParentCols.length}
            onClick={onSave}
          >
            Save Relationship
          </Button>
        </>
      }
    >
      {linkDraft && (
        <Stack gap="sm">
          <Group justify="space-between" align="center" wrap="nowrap" gap="xs">
            <Text size="xs" c="dimmed" style={{ minWidth: 0 }}>
              <b>Parent (source of truth):</b> <code>{linkDraft.parentId}</code>
              <br />
              <b>Child (receives matching values):</b> <code>{linkDraft.childId}</code>
            </Text>
            <Button
              size="compact-xs"
              variant="light"
              color="indigo"
              leftSection={<ArrowLeftRight size={13} />}
              onClick={onSwapDirection}
              style={{ flexShrink: 0 }}
            >
              Swap Parent ↔ Child
            </Button>
          </Group>
          <TextInput label="Mapping Name" value={linkName} onChange={(e) => onLinkNameChange(e.currentTarget.value)} />
          <MultiSelect
            label={`Parent Column(s) — ${linkDraft.parentId}`}
            placeholder="Pick parent column(s)"
            searchable
            data={(tableById.get(linkDraft.parentId)?.columns ?? []).map((c) => ({
              value: c.name,
              label: `${c.name} (${formatSqlType(c, { lowercase: true })})`,
            }))}
            value={linkParentCols}
            onChange={onLinkParentColsChange}
          />
          <MultiSelect
            label={`Child Column(s) — ${linkDraft.childId}`}
            placeholder="Pick child column(s)"
            searchable
            data={(tableById.get(linkDraft.childId)?.columns ?? []).map((c) => ({
              value: c.name,
              label: `${c.name} (${formatSqlType(c, { lowercase: true })})`,
            }))}
            value={linkChildCols}
            onChange={onLinkChildColsChange}
          />
          {linkChildCols.length > 0 && linkParentCols.length > 0 && linkChildCols.length !== linkParentCols.length && (
            <Text size="xs" c="red">
              Select the same number of Parent and Child columns ({linkParentCols.length} vs {linkChildCols.length}).
            </Text>
          )}
        </Stack>
      )}
    </StudioDrawer>
  );
}

export function ErDiagramOverlays(props: ErDiagramModalsProps) {
  return (
    <>
      <ErTableInspectorDrawer
        inspectTable={props.inspectTable}
        inspectTableId={props.inspectTableId}
        inspectIncoming={props.inspectIncoming}
        dsIndexMap={props.dsIndexMap}
        canEdit={props.canEdit}
        onClose={props.onCloseInspectTable}
        onSelectTable={props.onSelectTable}
        onOpenRulesDrawer={props.onConfigChange ? props.onOpenRulesDrawer : undefined}
        onIsolateCone={props.onIsolateCone}
      />
      <ErRelationshipInspectorDrawer
        inspectEdgeMeta={props.inspectEdgeMeta}
        onClose={props.onCloseInspectEdge}
        onSelectTable={props.onSelectTable}
      />
      <ErLinkMappingModal
        linkDraft={props.linkMapping.linkDraft}
        linkName={props.linkMapping.linkName}
        linkParentCols={props.linkMapping.linkParentCols}
        linkChildCols={props.linkMapping.linkChildCols}
        linkSaving={props.linkMapping.linkSaving}
        tableById={props.tableById}
        onClose={() => props.linkMapping.setLinkDraft(null)}
        onSwapDirection={props.linkMapping.handleSwapLinkDirection}
        onLinkNameChange={props.linkMapping.setLinkName}
        onLinkParentColsChange={props.linkMapping.setLinkParentCols}
        onLinkChildColsChange={props.linkMapping.setLinkChildCols}
        onSave={props.linkMapping.handleSaveDraggedLink}
      />
      {props.rulesDrawerTableKey && props.onConfigChange && (
        <Suspense fallback={null}>
          <WorkspaceTableRulesDrawer
            opened
            workspace={props.workspace}
            tables={props.schema.tables.filter((t) => props.visibleTableIdSet.has(formatTableId(t.id)))}
            allTables={props.schema.tables}
            activeTableKey={props.rulesDrawerTableKey}
            config={props.config}
            isDirty={props.isDirty}
            canEdit={props.canEdit}
            onSelectActiveTable={props.onSelectRulesDrawerTable}
            onConfigChange={props.onConfigChange}
            onSaveConfig={props.onSaveConfig}
            onOpenFullTable={(fq, sec) => {
              props.onCloseRulesDrawer();
              props.onSelectTable(fq, sec ?? undefined);
            }}
            onClose={props.onCloseRulesDrawer}
          />
        </Suspense>
      )}
    </>
  );
}
