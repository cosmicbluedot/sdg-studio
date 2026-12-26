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
import { useEffect, useState } from 'react';
import type { ProjectConfig } from '../../types';
import { HolidayCalendarSection } from './HolidayCalendarSection';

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
  const [seedInput, setSeedInput] = useState<string | number>(config.seed);
  const [rowsInput, setRowsInput] = useState<string | number>(config.defaultRows);
  const [edgeInput, setEdgeInput] = useState<string | number>(Math.round((config.edgeCaseRate ?? 0) * 100));

  useEffect(() => {
    setSeedInput(config.seed);
  }, [config.seed]);

  useEffect(() => {
    setRowsInput(config.defaultRows);
  }, [config.defaultRows]);

  useEffect(() => {
    setEdgeInput(Math.round((config.edgeCaseRate ?? 0) * 100));
  }, [config.edgeCaseRate]);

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
                {isDirty && !hideInlineSaveActions && (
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
              allowDecimal={false}
              value={seedInput}
              onChange={(v) => {
                setSeedInput(v);
                if (typeof v === 'number' && Number.isFinite(v)) {
                  onConfigChange({ ...config, seed: v });
                }
              }}
              onBlur={() => {
                if (seedInput === '' || typeof seedInput !== 'number' || !Number.isFinite(seedInput)) {
                  setSeedInput(config.seed);
                }
              }}
            />
            <NumberInput
              size="xs"
              label="Default Rows / Table"
              min={1}
              allowDecimal={false}
              value={rowsInput}
              onChange={(v) => {
                setRowsInput(v);
                if (typeof v === 'number' && Number.isFinite(v) && v >= 1) {
                  onConfigChange({ ...config, defaultRows: Math.trunc(v) });
                }
              }}
              onBlur={() => {
                if (rowsInput === '' || typeof rowsInput !== 'number' || !Number.isFinite(rowsInput) || rowsInput < 1) {
                  setRowsInput(config.defaultRows);
                }
              }}
            />
            <NumberInput
              size="xs"
              label="Edge-Case Injection (%)"
              min={0}
              max={50}
              suffix="%"
              value={edgeInput}
              onChange={(v) => {
                setEdgeInput(v);
                if (typeof v === 'number' && Number.isFinite(v)) {
                  const clamped = Math.min(50, Math.max(0, v));
                  onConfigChange({ ...config, edgeCaseRate: clamped / 100 });
                }
              }}
              onBlur={() => {
                if (edgeInput === '' || typeof edgeInput !== 'number' || !Number.isFinite(edgeInput)) {
                  setEdgeInput(Math.round((config.edgeCaseRate ?? 0) * 100));
                }
              }}
            />
          </SimpleGrid>

          <Divider my="xs" />

          <HolidayCalendarSection
            value={config.holidayCalendar}
            disabled={!canEdit}
            onChange={(holidayCalendar) => onConfigChange({ ...config, holidayCalendar })}
          />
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
