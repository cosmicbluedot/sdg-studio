import { Badge, Group, Stack, Tabs } from '@mantine/core';
import { CheckCircle2, Layers, ShieldCheck } from 'lucide-react';
import { useState } from 'react';
import type { ProjectConfig, SchemaResponse } from '../types';
import { countProjectBusinessRules } from '../utils/projectHelpers';
import { BusinessRulesOverview } from './BusinessRulesOverview';
import type { BusinessRuleSectionId } from './BusinessRulesPanel';
import { ColumnTemplatesSection } from './templates/ColumnTemplatesSection';
import { QualityGatesSection } from './templates/QualityGatesSection';

export type RulesAndGatesTab = 'rules' | 'templates' | 'gates';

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
  const [saving, setSaving] = useState(false);

  const businessRuleCount = countProjectBusinessRules(config);
  const templateCount = Object.keys(config.templates ?? {}).length;
  const gatesCount = (config.assertions?.length ?? 0) + (config.invariants?.length ?? 0);

  async function handleSave() {
    setSaving(true);
    try {
      await onSaveConfig(config);
    } finally {
      setSaving(false);
    }
  }

  return (
    <Stack gap="md">
      <Tabs
        keepMounted={false}
        value={activeTab}
        onChange={(v) => onTabChange((v === 'templates' || v === 'gates' ? v : 'rules') as RulesAndGatesTab)}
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
          <Tabs.Tab value="templates" leftSection={<Layers size={14} aria-hidden="true" />}>
            <Group gap={6} wrap="nowrap">
              <span>Column Templates</span>
              {templateCount > 0 && (
                <Badge size="xs" variant="light" color="gray">
                  {templateCount}
                </Badge>
              )}
            </Group>
          </Tabs.Tab>
          <Tabs.Tab value="gates" leftSection={<CheckCircle2 size={14} aria-hidden="true" />}>
            <Group gap={6} wrap="nowrap">
              <span>Quality Gates</span>
              {gatesCount > 0 && (
                <Badge size="xs" variant="light" color="gray">
                  {gatesCount}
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
          <fieldset disabled={!canEdit} style={{ border: 0, padding: 0, margin: 0, minWidth: 0 }}>
            <ColumnTemplatesSection
              config={config}
              isDirty={isDirty}
              canEdit={canEdit}
              hideInlineSaveActions={hideInlineSaveActions}
              saving={saving}
              onConfigChange={onConfigChange}
              onSave={handleSave}
              onRevertConfig={onRevertConfig}
            />
          </fieldset>
        </Tabs.Panel>

        <Tabs.Panel value="gates">
          <fieldset disabled={!canEdit} style={{ border: 0, padding: 0, margin: 0, minWidth: 0 }}>
            <QualityGatesSection
              schema={schema}
              config={config}
              canEdit={canEdit}
              onConfigChange={onConfigChange}
              onOpenBusinessRules={() => onTabChange('rules')}
            />
          </fieldset>
        </Tabs.Panel>
      </Tabs>
    </Stack>
  );
}
