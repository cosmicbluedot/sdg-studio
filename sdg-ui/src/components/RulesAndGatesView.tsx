import { Badge, Group, Stack, Tabs } from '@mantine/core';
import { ShieldCheck, SlidersHorizontal } from 'lucide-react';
import type { ProjectConfig, SchemaResponse } from '../types';
import { countProjectBusinessRules } from '../utils/projectHelpers';
import { BusinessRulesOverview } from './BusinessRulesOverview';
import type { BusinessRuleSectionId } from './BusinessRulesPanel';
import { TemplatesView } from './TemplatesView';

export type RulesAndGatesTab = 'rules' | 'templates';

interface RulesAndGatesViewProps {
  workspace: string;
  schema: SchemaResponse;
  config: ProjectConfig;
  isDirty: boolean;
  canEdit?: boolean;
  hideInlineSaveActions?: boolean;
  activeTab: RulesAndGatesTab;
  onTabChange: (tab: RulesAndGatesTab) => void;
  onConfigChange: (updated: ProjectConfig) => void;
  onSaveConfig: (updated: ProjectConfig) => Promise<void>;
  onRevertConfig: () => void;
  onJumpToTable: (tableKey: string, focusSection?: BusinessRuleSectionId) => void;
}

export function RulesAndGatesView({
  workspace,
  schema,
  config,
  isDirty,
  canEdit = true,
  hideInlineSaveActions = false,
  activeTab,
  onTabChange,
  onConfigChange,
  onSaveConfig,
  onRevertConfig,
  onJumpToTable,
}: RulesAndGatesViewProps) {
  const businessRuleCount = countProjectBusinessRules(config);
  const templatesAndGatesCount =
    Object.keys(config.templates ?? {}).length + (config.assertions?.length ?? 0) + (config.invariants?.length ?? 0);

  return (
    <Stack gap="md">
      <Tabs
        keepMounted={false}
        value={activeTab}
        onChange={(v) => onTabChange((v === 'templates' ? 'templates' : 'rules') as RulesAndGatesTab)}
      >
        <Tabs.List mb="md" className="sdg-tabs-strip">
          <Tabs.Tab value="rules" leftSection={<ShieldCheck size={14} aria-hidden="true" />}>
            <Group gap={6} wrap="nowrap">
              <span>Cross-Table Rules</span>
              {businessRuleCount > 0 && (
                <Badge size="xs" variant="light" color="gray">
                  {businessRuleCount}
                </Badge>
              )}
            </Group>
          </Tabs.Tab>
          <Tabs.Tab value="templates" leftSection={<SlidersHorizontal size={14} aria-hidden="true" />}>
            <Group gap={6} wrap="nowrap">
              <span>Templates &amp; Quality Gates</span>
              {templatesAndGatesCount > 0 && (
                <Badge size="xs" variant="light" color="gray">
                  {templatesAndGatesCount}
                </Badge>
              )}
            </Group>
          </Tabs.Tab>
        </Tabs.List>

        <Tabs.Panel value="rules">
          <BusinessRulesOverview
            workspace={workspace}
            schema={schema}
            config={config}
            isDirty={isDirty}
            canEdit={canEdit}
            hideInlineSaveActions={hideInlineSaveActions}
            onConfigChange={onConfigChange}
            onSaveConfig={onSaveConfig}
            onRevertConfig={onRevertConfig}
            onJumpToTable={onJumpToTable}
          />
        </Tabs.Panel>

        <Tabs.Panel value="templates">
          <TemplatesView
            schema={schema}
            config={config}
            isDirty={isDirty}
            canEdit={canEdit}
            hideInlineSaveActions={hideInlineSaveActions}
            onConfigChange={onConfigChange}
            onSaveConfig={onSaveConfig}
            onRevertConfig={onRevertConfig}
            onOpenBusinessRules={() => onTabChange('rules')}
          />
        </Tabs.Panel>
      </Tabs>
    </Stack>
  );
}
