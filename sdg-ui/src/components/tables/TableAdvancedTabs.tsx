import { Button, Menu, Tabs } from '@mantine/core';
import { Calculator, ChevronDown, FileSpreadsheet, FlaskConical, History, Plus, Users } from 'lucide-react';
import { type ReactNode, useState } from 'react';
import type { TableConfig, TableDef } from '../../types';
import { LookupsTab } from './TableLookupsPanel';
import { PresetsTab } from './TablePresetsPanel';
import { RollupsTab } from './TableRollupsPanel';
import { Scd2Tab } from './TableScd2Panel';
import { ScenariosTab } from './TableScenariosPanel';
import type { BaseTabProps } from './tableAdvancedShared';

export { LookupsTab, PresetsTab, RollupsTab, Scd2Tab, ScenariosTab };

export type TableCapabilityKey = 'groups' | 'lookups' | 'scd2' | 'rollups' | 'scenarios';

interface CapabilityMeta {
  key: TableCapabilityKey;
  menuLabel: string;
  icon: ReactNode;
  isConfigured: (cfg: TableConfig) => boolean;
  tabLabel: (cfg: TableConfig) => string;
}

const CAPABILITIES: readonly CapabilityMeta[] = [
  {
    key: 'groups',
    menuLabel: 'Presets',
    icon: <Users size={14} aria-hidden="true" />,
    isConfigured: (cfg) => (cfg.correlatedGroups ?? []).length > 0,
    tabLabel: (cfg) => `Presets (${(cfg.correlatedGroups ?? []).length})`,
  },
  {
    key: 'lookups',
    menuLabel: 'Lookups',
    icon: <FileSpreadsheet size={14} aria-hidden="true" />,
    isConfigured: (cfg) => (cfg.lookupGroups ?? []).length > 0,
    tabLabel: (cfg) => `Lookups (${(cfg.lookupGroups ?? []).length})`,
  },
  {
    key: 'scd2',
    menuLabel: 'SCD Type 2',
    icon: <History size={14} aria-hidden="true" />,
    isConfigured: (cfg) => cfg.scd2 != null,
    tabLabel: (cfg) => `SCD Type 2${cfg.scd2 ? ' · On' : ''}`,
  },
  {
    key: 'rollups',
    menuLabel: 'Rollups',
    icon: <Calculator size={14} aria-hidden="true" />,
    isConfigured: (cfg) => (cfg.rollups ?? []).length > 0,
    tabLabel: (cfg) => `Rollups (${(cfg.rollups ?? []).length})`,
  },
  {
    key: 'scenarios',
    menuLabel: 'Scenarios',
    icon: <FlaskConical size={14} aria-hidden="true" />,
    isConfigured: (cfg) => (cfg.scenarios ?? []).length > 0,
    tabLabel: (cfg) => `Scenarios (${(cfg.scenarios ?? []).length})`,
  },
];

export interface TableAdvancedTabTriggersProps {
  tableCfg: TableConfig;
  activeTab?: string;
  revealedTabs?: ReadonlySet<TableCapabilityKey>;
  onRevealAndSelectTab?: (tab: TableCapabilityKey) => void;
}

export function TableAdvancedTabTriggers({
  tableCfg,
  activeTab,
  revealedTabs,
  onRevealAndSelectTab,
}: TableAdvancedTabTriggersProps) {
  const [internalRevealed, setInternalRevealed] = useState<Set<TableCapabilityKey>>(() => new Set());

  const isVisible = (cap: CapabilityMeta) =>
    cap.isConfigured(tableCfg) ||
    activeTab === cap.key ||
    Boolean(revealedTabs?.has(cap.key)) ||
    internalRevealed.has(cap.key);

  const visibleCaps = CAPABILITIES.filter(isVisible);
  const hiddenCaps = CAPABILITIES.filter((cap) => !isVisible(cap));

  const handleReveal = (key: TableCapabilityKey) => {
    setInternalRevealed((prev) => {
      if (prev.has(key)) return prev;
      const next = new Set(prev);
      next.add(key);
      return next;
    });
    onRevealAndSelectTab?.(key);
  };

  return (
    <>
      {visibleCaps.map((cap) => (
        <Tabs.Tab key={cap.key} value={cap.key} leftSection={cap.icon}>
          {cap.tabLabel(tableCfg)}
        </Tabs.Tab>
      ))}
      {hiddenCaps.length > 0 && (
        <Menu position="bottom-start">
          <Menu.Target>
            <Button
              size="compact-xs"
              variant="subtle"
              color="gray"
              mih={28}
              leftSection={<Plus size={12} aria-hidden="true" />}
              rightSection={<ChevronDown size={12} aria-hidden="true" />}
              style={{ flexShrink: 0, alignSelf: 'center', marginInlineStart: 4 }}
            >
              Capability
            </Button>
          </Menu.Target>
          <Menu.Dropdown>
            <Menu.Label>Add table capability</Menu.Label>
            {hiddenCaps.map((cap) => (
              <Menu.Item key={cap.key} leftSection={cap.icon} onClick={() => handleReveal(cap.key)}>
                {cap.menuLabel}
              </Menu.Item>
            ))}
          </Menu.Dropdown>
        </Menu>
      )}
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
