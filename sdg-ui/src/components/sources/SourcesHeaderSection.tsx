import { Badge, Button, Menu, Text } from '@mantine/core';
import { Activity, ChevronDown, Database, Plus, ShieldAlert, SlidersHorizontal, Sparkles, Wand2 } from 'lucide-react';
import type { ResolvedProjectScope, TableDef } from '../../types';
import { StudioPageHeader } from '../ui';

interface SourcesHeaderSectionProps {
  workspace?: string;
  tables: TableDef[];
  tablesWithRulesCount: number;
  projectScope: ResolvedProjectScope;
  canEdit: boolean;
  onOpenSmartRules?: () => void;
  onOpenZeroPiiProfiler?: () => void;
  onOpenAutoPii?: () => void;
  onOpenViewSynthesis?: () => void;
  onOpenScopeModal?: () => void;
  onOpenAddDataSource: () => void;
}

export function SourcesHeaderSection({
  workspace,
  tables,
  tablesWithRulesCount,
  projectScope,
  canEdit,
  onOpenSmartRules,
  onOpenZeroPiiProfiler,
  onOpenAutoPii,
  onOpenViewSynthesis,
  onOpenScopeModal,
  onOpenAddDataSource,
}: SourcesHeaderSectionProps) {
  const showSmartRules = Boolean(canEdit && onOpenSmartRules && tables.length > 0);
  const showZeroPii = Boolean(canEdit && onOpenZeroPiiProfiler);
  const showAutoPii = Boolean(onOpenAutoPii && tables.length > 0);
  const showViewSynthesis = Boolean(onOpenViewSynthesis && tables.length > 0);
  const showBulkScope = Boolean(canEdit && onOpenScopeModal && tables.length > 1);
  const hasAccelerateItems = showSmartRules || showZeroPii || showAutoPii || showViewSynthesis || showBulkScope;

  return (
    <StudioPageHeader
      title="Data Sources & Tables"
      subtitle="Connect databases, inspect schema tables, configure column or business rules, and link cross-DB keys."
      workspace={workspace}
      icon={<Database size={16} aria-hidden="true" />}
      badges={
        <>
          <Badge size="sm" variant="light" color="gray">
            {tables.length.toLocaleString()} table{tables.length === 1 ? '' : 's'}
          </Badge>
          {projectScope.hasScope && (
            <Badge size="sm" variant="light" color="indigo">
              {projectScope.coreIds.size.toLocaleString()} in scope
              {projectScope.fkDepIds.size > 0 ? ` (+${projectScope.fkDepIds.size} FK)` : ''}
            </Badge>
          )}
          {tablesWithRulesCount > 0 && (
            <Badge size="sm" variant="light" color="teal">
              {tablesWithRulesCount.toLocaleString()} with rules
            </Badge>
          )}
        </>
      }
      actions={
        <>
          {hasAccelerateItems && (
            <Menu position="bottom-end" shadow="md" width={290}>
              <Menu.Target>
                <Button
                  size="xs"
                  variant="default"
                  leftSection={<Sparkles size={13} color="var(--mantine-color-indigo-6)" aria-hidden="true" />}
                  rightSection={<ChevronDown size={12} opacity={0.65} aria-hidden="true" />}
                  aria-label="Accelerate"
                >
                  Accelerate
                </Button>
              </Menu.Target>
              <Menu.Dropdown>
                <Menu.Label>Schema &amp; Rule Accelerators</Menu.Label>
                {showSmartRules && (
                  <Menu.Item
                    leftSection={<Sparkles size={14} color="var(--mantine-color-indigo-6)" aria-hidden="true" />}
                    onClick={onOpenSmartRules}
                  >
                    <Text size="xs" fw={500}>
                      Auto-Configure Rules
                    </Text>
                    <Text size="11px" c="dimmed">
                      Infer realistic generators &amp; cross-table rules
                    </Text>
                  </Menu.Item>
                )}
                {showZeroPii && (
                  <Menu.Item leftSection={<Activity size={14} aria-hidden="true" />} onClick={onOpenZeroPiiProfiler}>
                    <Text size="xs" fw={500}>
                      Zero-PII Profile
                    </Text>
                    <Text size="11px" c="dimmed">
                      Learn distributions from DB, CSV, or profile.json
                    </Text>
                  </Menu.Item>
                )}
                {showAutoPii && (
                  <Menu.Item leftSection={<ShieldAlert size={14} aria-hidden="true" />} onClick={onOpenAutoPii}>
                    <Text size="xs" fw={500}>
                      Auto-PII Scan
                    </Text>
                    <Text size="11px" c="dimmed">
                      Detect sensitive columns &amp; bind safe rules
                    </Text>
                  </Menu.Item>
                )}
                {showViewSynthesis && (
                  <Menu.Item leftSection={<Wand2 size={14} aria-hidden="true" />} onClick={onOpenViewSynthesis}>
                    <Text size="xs" fw={500}>
                      From SQL View
                    </Text>
                    <Text size="11px" c="dimmed">
                      Compile CREATE VIEW or SELECT into rules
                    </Text>
                  </Menu.Item>
                )}
                {showBulkScope && (
                  <>
                    {(showSmartRules || showZeroPii || showAutoPii || showViewSynthesis) && <Menu.Divider />}
                    <Menu.Item
                      leftSection={<SlidersHorizontal size={14} aria-hidden="true" />}
                      rightSection={
                        projectScope.hasScope ? (
                          <Badge size="xs" variant="light" color="indigo">
                            {projectScope.coreIds.size}/{tables.length}
                          </Badge>
                        ) : null
                      }
                      onClick={onOpenScopeModal}
                    >
                      <Text size="xs" fw={500}>
                        Bulk Scope
                      </Text>
                      <Text size="11px" c="dimmed">
                        Dual-pane catalog, wildcards &amp; bulk paste
                      </Text>
                    </Menu.Item>
                  </>
                )}
              </Menu.Dropdown>
            </Menu>
          )}

          {canEdit && (
            <Button
              size="xs"
              variant="filled"
              color="indigo"
              leftSection={<Plus size={14} aria-hidden="true" />}
              onClick={onOpenAddDataSource}
            >
              Add Data Source
            </Button>
          )}
        </>
      }
    />
  );
}
