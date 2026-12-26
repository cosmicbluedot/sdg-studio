import { Alert, Badge, Button, Group, Stack, Text, Tooltip } from '@mantine/core';
import { AlertTriangle, RefreshCw, ShieldAlert, Wrench } from 'lucide-react';
import { useState } from 'react';
import type { ValidationIssue, ValidationQuickFix } from '../types';
import { withStableKeys } from '../utils/listKeys';

interface ValidationIssuesBannerProps {
  issues: ValidationIssue[];
  canEdit?: boolean;
  compact?: boolean;
  onApplyFix?: (fix: ValidationQuickFix) => Promise<void> | void;
  onJumpToIssue?: (table: string, column?: string | null) => void;
  onReloadDdls?: () => void;
}

/**
 * Displays structured {@link ValidationIssue} diagnostics grouped cleanly into blocking
 * ERRORs and advisory WARNINGs (with precedence explanations and 1-click user-approved fixes).
 */
export function ValidationIssuesBanner({
  issues,
  canEdit = true,
  compact = false,
  onApplyFix,
  onJumpToIssue,
  onReloadDdls,
}: ValidationIssuesBannerProps) {
  const [fixingKey, setFixingKey] = useState<string | null>(null);

  if (!issues || issues.length === 0) return null;

  const errors = issues.filter((i) => i.severity === 'ERROR');
  const warnings = issues.filter((i) => i.severity === 'WARNING');

  async function handleFix(key: string, fix: ValidationQuickFix) {
    if (!onApplyFix) return;
    setFixingKey(key);
    try {
      await onApplyFix(fix);
    } finally {
      setFixingKey(null);
    }
  }

  return (
    <Stack gap="xs" aria-live="polite">
      {errors.length > 0 && (
        <Alert
          color="red"
          variant="light"
          py={compact ? 8 : undefined}
          icon={<ShieldAlert size={16} />}
          title={
            <Group justify="space-between" gap="xs">
              <Text size={compact ? 'xs' : 'sm'} fw={700}>
                {errors.length} Blocking Configuration {errors.length === 1 ? 'Conflict' : 'Conflicts'}
              </Text>
              {onReloadDdls && (
                <Button
                  size="compact-xs"
                  variant="white"
                  color="red"
                  leftSection={<RefreshCw size={12} />}
                  onClick={onReloadDdls}
                >
                  Reload from DDLs
                </Button>
              )}
            </Group>
          }
        >
          <Stack gap={6}>
            {withStableKeys(
              errors,
              (iss) => `err-${iss.code}-${iss.table ?? ''}-${iss.column ?? ''}-${iss.message}`
            ).map(({ item: iss, key }) => (
              <Group key={key} justify="space-between" align="flex-start" wrap="nowrap" gap="xs">
                <Stack gap={2} style={{ minWidth: 0 }}>
                  <Text component="div" size="xs">
                    <Badge size="xs" color="red" variant="filled" mr={6}>
                      ERROR
                    </Badge>
                    {iss.table && onJumpToIssue && (
                      <Button
                        size="compact-xs"
                        variant="subtle"
                        color="red"
                        ff="monospace"
                        px={4}
                        mr={4}
                        onClick={() => onJumpToIssue(iss.table!, iss.column)}
                      >
                        {iss.table}
                        {iss.column ? `.${iss.column}` : ''}
                      </Button>
                    )}
                    {iss.message}
                  </Text>
                </Stack>
                {canEdit && iss.quickFix && onApplyFix && (
                  <Tooltip label={iss.quickFix.description} multiline maw={260}>
                    <Button
                      size="compact-xs"
                      variant="light"
                      color="red"
                      leftSection={<Wrench size={11} />}
                      loading={fixingKey === key}
                      style={{ flexShrink: 0 }}
                      onClick={() => handleFix(key, iss.quickFix!)}
                    >
                      {iss.quickFix.label}
                    </Button>
                  </Tooltip>
                )}
              </Group>
            ))}
          </Stack>
        </Alert>
      )}

      {warnings.length > 0 && (
        <Alert
          color="orange"
          variant="light"
          py={compact ? 8 : undefined}
          icon={<AlertTriangle size={16} />}
          title={
            <Text size={compact ? 'xs' : 'sm'} fw={700}>
              {warnings.length} Rule Precedence {warnings.length === 1 ? 'Warning' : 'Warnings'} (Will Still Run)
            </Text>
          }
        >
          <Stack gap={6}>
            {withStableKeys(
              warnings,
              (iss) => `warn-${iss.code}-${iss.table ?? ''}-${iss.column ?? ''}-${iss.message}`
            ).map(({ item: iss, key }) => (
              <Group key={key} justify="space-between" align="flex-start" wrap="nowrap" gap="xs">
                <Stack gap={2} style={{ minWidth: 0 }}>
                  <Text component="div" size="xs">
                    <Badge size="xs" color="orange" variant="filled" mr={6}>
                      WARN
                    </Badge>
                    {iss.table && onJumpToIssue && (
                      <Button
                        size="compact-xs"
                        variant="subtle"
                        color="orange"
                        ff="monospace"
                        px={4}
                        mr={4}
                        onClick={() => onJumpToIssue(iss.table!, iss.column)}
                      >
                        {iss.table}
                        {iss.column ? `.${iss.column}` : ''}
                      </Button>
                    )}
                    {iss.message}
                  </Text>
                  {iss.precedenceNote && (
                    <Text size="11px" c="dimmed" pl={4}>
                      {iss.precedenceNote}
                    </Text>
                  )}
                </Stack>
                {canEdit && iss.quickFix && onApplyFix && (
                  <Tooltip label={iss.quickFix.description} multiline maw={260}>
                    <Button
                      size="compact-xs"
                      variant="light"
                      color="orange"
                      leftSection={<Wrench size={11} />}
                      loading={fixingKey === key}
                      style={{ flexShrink: 0 }}
                      onClick={() => handleFix(key, iss.quickFix!)}
                    >
                      {iss.quickFix.label}
                    </Button>
                  </Tooltip>
                )}
              </Group>
            ))}
          </Stack>
        </Alert>
      )}
    </Stack>
  );
}
