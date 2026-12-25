import { useState } from 'react';
import {
  Badge,
  Button,
  Divider,
  Group,
  NumberInput,
  Paper,
  Select,
  SimpleGrid,
  Stack,
  Text,
  TextInput,
  Title,
} from '@mantine/core';
import { notifications } from '@mantine/notifications';
import { Globe, RotateCcw, Save, Trash2 } from 'lucide-react';
import type { ProjectConfig } from '../../types';

const LOCALE_OPTIONS = [
  { value: 'en-US', label: 'English (US) · en-US' },
  { value: 'en-GB', label: 'English (UK) · en-GB' },
  { value: 'en-IN', label: 'English (India) · en-IN' },
  { value: 'de-DE', label: 'German (DE) · de-DE' },
  { value: 'fr-FR', label: 'French (FR) · fr-FR' },
  { value: 'es-MX', label: 'Spanish (MX) · es-MX' },
  { value: 'pt-BR', label: 'Portuguese (BR) · pt-BR' },
  { value: 'ja-JP', label: 'Japanese (JP) · ja-JP' },
];

interface ProjectGeneralTabProps {
  workspace: string;
  config: ProjectConfig;
  isDirty: boolean;
  canEdit: boolean;
  hideInlineSaveActions?: boolean;
  canManage: boolean;
  allowProjectDelete: boolean;
  onConfigChange: (updated: ProjectConfig) => void;
  onSaveConfig: (updated: ProjectConfig) => Promise<void>;
  onRevertConfig: () => void;
  onRequestDelete: () => void;
}

export function ProjectGeneralTab({
  workspace,
  config,
  isDirty,
  canEdit,
  hideInlineSaveActions = false,
  canManage,
  allowProjectDelete,
  onConfigChange,
  onSaveConfig,
  onRevertConfig,
  onRequestDelete,
}: ProjectGeneralTabProps) {
  const [savingDefaults, setSavingDefaults] = useState(false);

  async function handleSaveDefaults() {
    setSavingDefaults(true);
    try {
      await onSaveConfig(config);
      notifications.show({
        title: 'Project defaults saved',
        message: `Updated generation defaults for ${workspace}.`,
        color: 'teal',
      });
    } catch (e) {
      notifications.show({ title: 'Save failed', message: String(e), color: 'red' });
    } finally {
      setSavingDefaults(false);
    }
  }

  return (
    <Stack gap="lg">
      <fieldset disabled={!canEdit} style={{ border: 0, padding: 0, margin: 0, minWidth: 0 }}>
        <Stack gap="sm">
          <Group justify="space-between" wrap="wrap">
            <div>
              <Group gap="xs">
                <Globe size={16} color="var(--mantine-color-indigo-6)" />
                <Title order={5}>Project Generation Defaults &amp; Datafaker Locale</Title>
                {isDirty && (
                  <Badge size="xs" color="orange" variant="light">
                    Unsaved changes
                  </Badge>
                )}
              </Group>
              <Text size="xs" c="dimmed" mt={2}>
                Default locale, reference date, deterministic seed, row count, and edge-case injection rate applied
                across this project.
              </Text>
            </div>
            {canEdit && !hideInlineSaveActions && (
              <Group gap="xs">
                <Button
                  size="xs"
                  variant="default"
                  leftSection={<RotateCcw size={13} />}
                  disabled={!isDirty}
                  onClick={onRevertConfig}
                >
                  Revert
                </Button>
                <Button
                  size="xs"
                  leftSection={<Save size={13} />}
                  loading={savingDefaults}
                  disabled={!isDirty}
                  onClick={handleSaveDefaults}
                >
                  Save Defaults
                </Button>
              </Group>
            )}
          </Group>

          <SimpleGrid cols={{ base: 1, sm: 2, md: 3 }} spacing="sm">
            <Select
              size="xs"
              label="Datafaker Locale"
              data={LOCALE_OPTIONS}
              value={config.locale ?? 'en-US'}
              onChange={(v) => onConfigChange({ ...config, locale: v ?? 'en-US' })}
            />
            <TextInput
              size="xs"
              label="Reference Date (for TODAY)"
              placeholder="Live today (or YYYY-MM-DD)"
              value={config.referenceDate ?? ''}
              onChange={(e) => {
                const v = e.currentTarget.value.trim();
                onConfigChange({ ...config, referenceDate: v || undefined });
              }}
            />
            <NumberInput
              size="xs"
              label="Default Seed"
              value={config.seed}
              onChange={(v) => onConfigChange({ ...config, seed: Number(v) || 42 })}
            />
            <NumberInput
              size="xs"
              label="Default Rows / Table"
              min={1}
              value={config.defaultRows}
              onChange={(v) => onConfigChange({ ...config, defaultRows: Number(v) || 100 })}
            />
            <NumberInput
              size="xs"
              label="Edge-Case Injection (%)"
              min={0}
              max={50}
              suffix="%"
              value={Math.round((config.edgeCaseRate ?? 0) * 100)}
              onChange={(v) => onConfigChange({ ...config, edgeCaseRate: (Number(v) || 0) / 100 })}
            />
          </SimpleGrid>
        </Stack>
      </fieldset>

      {canManage && allowProjectDelete && (
        <>
          <Divider />
          <Paper withBorder p="sm" radius="md" style={{ borderColor: 'var(--mantine-color-red-4)' }}>
            <Group justify="space-between" align="center" wrap="wrap" gap="sm">
              <div>
                <Text size="sm" fw={700} c="red">
                  Danger Zone
                </Text>
                <Text size="xs" c="dimmed">
                  Permanently delete project <strong>{workspace}</strong>, its DDL/CSV files, revision history,
                  memberships, and run artifacts.
                </Text>
              </div>
              <Button
                size="xs"
                color="red"
                variant="light"
                leftSection={<Trash2 size={14} />}
                onClick={onRequestDelete}
              >
                Delete Project
              </Button>
            </Group>
          </Paper>
        </>
      )}
    </Stack>
  );
}
