import { Tabs } from '@mantine/core';
import { Calculator, FileSpreadsheet, FlaskConical, History, Users } from 'lucide-react';
import type { TableConfig, TableDef } from '../../types';
import { LookupsTab } from './TableLookupsPanel';
import { PresetsTab } from './TablePresetsPanel';
import { RollupsTab } from './TableRollupsPanel';
import { ScenariosTab } from './TableScenariosPanel';
import { Scd2Tab } from './TableScd2Panel';
import type { BaseTabProps } from './tableAdvancedShared';

export { LookupsTab, PresetsTab, RollupsTab, ScenariosTab, Scd2Tab };

export function TableAdvancedTabTriggers({ tableCfg }: { tableCfg: TableConfig }) {
  return (
    <>
      <Tabs.Tab value="groups" leftSection={<Users size={14} />}>
        Presets ({(tableCfg.correlatedGroups ?? []).length})
      </Tabs.Tab>
      <Tabs.Tab value="lookups" leftSection={<FileSpreadsheet size={14} />}>
        Lookups ({(tableCfg.lookupGroups ?? []).length})
      </Tabs.Tab>
      <Tabs.Tab value="scd2" leftSection={<History size={14} />}>
        SCD Type 2{tableCfg.scd2 ? ' · On' : ''}
      </Tabs.Tab>
      <Tabs.Tab value="rollups" leftSection={<Calculator size={14} />}>
        Rollups ({(tableCfg.rollups ?? []).length})
      </Tabs.Tab>
      <Tabs.Tab value="scenarios" leftSection={<FlaskConical size={14} />}>
        Scenarios ({(tableCfg.scenarios ?? []).length})
      </Tabs.Tab>
    </>
  );
}

interface TableAdvancedTabPanelsProps extends BaseTabProps {
  workspace: string;
  table: TableDef;
  tableKey: string;
  childTables: TableDef[];
  onSwitchToLookups: () => void;
}

export function TableAdvancedTabPanels({
  workspace,
  table,
  tableKey,
  tableCfg,
  allColNames,
  childTables,
  canEdit,
  onUpdateTableConfig,
  onSwitchToLookups,
}: TableAdvancedTabPanelsProps) {
  const shared = { tableCfg, allColNames, canEdit, onUpdateTableConfig };
  return (
    <>
      <Tabs.Panel value="groups">
        <PresetsTab {...shared} onSwitchToLookups={onSwitchToLookups} />
      </Tabs.Panel>
      <Tabs.Panel value="lookups">
        <LookupsTab {...shared} workspace={workspace} />
      </Tabs.Panel>
      <Tabs.Panel value="scd2">
        <Scd2Tab {...shared} table={table} />
      </Tabs.Panel>
      <Tabs.Panel value="rollups">
        <RollupsTab {...shared} table={table} tableKey={tableKey} childTables={childTables} />
      </Tabs.Panel>
      <Tabs.Panel value="scenarios">
        <ScenariosTab {...shared} tableKey={tableKey} />
      </Tabs.Panel>
    </>
  );
}
