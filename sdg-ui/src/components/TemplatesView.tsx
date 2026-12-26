import { Divider, Stack } from '@mantine/core';
import { useState } from 'react';
import type { ProjectConfig, SchemaResponse } from '../types';
import { ColumnTemplatesSection } from './templates/ColumnTemplatesSection';
import { DomainPacksSection } from './templates/DomainPacksSection';
import { QualityGatesSection } from './templates/QualityGatesSection';

interface TemplatesViewProps {
  schema: SchemaResponse;
  config: ProjectConfig;
  isDirty: boolean;
  canEdit?: boolean;
  hideInlineSaveActions?: boolean;
  onConfigChange: (updated: ProjectConfig) => void;
  onSaveConfig: (updated: ProjectConfig) => Promise<void>;
  onRevertConfig: () => void;
  onOpenBusinessRules?: () => void;
  onRefreshProject?: () => Promise<void>;
}

export function TemplatesView({
  schema,
  config,
  isDirty,
  canEdit = true,
  hideInlineSaveActions = false,
  onConfigChange,
  onSaveConfig,
  onRevertConfig,
  onOpenBusinessRules,
  onRefreshProject,
}: TemplatesViewProps) {
  const [saving, setSaving] = useState(false);

  async function handleSave() {
    setSaving(true);
    try {
      await onSaveConfig(config);
    } finally {
      setSaving(false);
    }
  }

  return (
    <Stack gap="lg">
      <DomainPacksSection
        workspace={config.name || schema.workspace}
        canEdit={canEdit}
        onConfigChange={onConfigChange}
        onRefreshProject={onRefreshProject}
      />

      <Divider />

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

      <Divider />

      <QualityGatesSection
        schema={schema}
        config={config}
        canEdit={canEdit}
        onConfigChange={onConfigChange}
        onOpenBusinessRules={onOpenBusinessRules}
      />
    </Stack>
  );
}
