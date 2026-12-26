import { Alert, Badge, Button, Divider, Group, Loader, ScrollArea, Stack, Text } from '@mantine/core';
import { AlertTriangle, CheckCircle2, Wrench } from 'lucide-react';
import { useEffect, useRef, useState } from 'react';
import { api } from '../../api';
import {
  formatTableId,
  type ImpactedRule,
  type ProjectConfig,
  type SchemaDiff,
  type ValidationIssue,
} from '../../types';
import { withStableKeys } from '../../utils/listKeys';
import { RuleExamplePopover } from '../RuleExamplePopover';
import { StudioDrawer } from '../ui';

interface SchemaDriftModalProps {
  workspace?: string | null;
  config?: ProjectConfig | null;
  canEdit?: boolean;
  driftDiff: SchemaDiff | null;
  onApplyHealed?: (nextConfig: ProjectConfig, issues: ValidationIssue[], actions: string[]) => void;
  onClose: () => void;
}

export function SchemaDriftModal({
  workspace,
  config,
  canEdit = false,
  driftDiff,
  onApplyHealed,
  onClose,
}: SchemaDriftModalProps) {
  const [impacted, setImpacted] = useState<ImpactedRule[]>([]);
  const [loadingImpact, setLoadingImpact] = useState(false);
  const [impactError, setImpactError] = useState<string | null>(null);
  const [healing, setHealing] = useState(false);
  const [healedActions, setHealedActions] = useState<string[] | null>(null);
  const configRef = useRef<ProjectConfig | null | undefined>(config);
  configRef.current = config;

  useEffect(() => {
    setHealedActions(null);
    setImpactError(null);
    if (!driftDiff || !driftDiff.hasChanges || !workspace) {
      setImpacted([]);
      return;
    }
    const ctrl = new AbortController();
    setLoadingImpact(true);
    api
      .analyzeDriftImpact(workspace, driftDiff, configRef.current ?? null, ctrl.signal)
      .then((rows) => setImpacted(rows))
      .catch((e) => {
        if ((e as Error)?.name !== 'AbortError') setImpactError(String(e));
      })
      .finally(() => setLoadingImpact(false));
    return () => ctrl.abort();
  }, [driftDiff, workspace]);

  async function handleAutoHeal() {
    if (!workspace || !config) return;
    setHealing(true);
    setImpactError(null);
    try {
      const res = await api.autoHealDrift(workspace, config);
      setHealedActions(res.actionsTaken);
      onApplyHealed?.(res.healedConfig, res.remainingIssues, res.actionsTaken);
    } catch (e) {
      setImpactError(String(e));
    } finally {
      setHealing(false);
    }
  }

  const constraintChanges = driftDiff?.constraintChanges ?? [];
  const showAutoHeal =
    Boolean(canEdit && workspace && config && onApplyHealed) &&
    Boolean(driftDiff?.hasBreakingChanges || impacted.length > 0) &&
    healedActions === null;

  return (
    <StudioDrawer
      opened={driftDiff != null}
      onClose={onClose}
      tier="medium"
      title={
        <Group gap="xs">
          <Text fw={700} size="sm">
            Schema Drift Detected
          </Text>
          <RuleExamplePopover ruleId="schema-drift" size="sm" />
        </Group>
      }
      footer={
        <Group justify="space-between" w="100%" wrap="wrap" gap="xs">
          <div>
            {showAutoHeal && (
              <Button
                size="xs"
                variant="default"
                loading={healing}
                leftSection={<Wrench size={14} />}
                onClick={handleAutoHeal}
              >
                Auto-Heal Draft Rules
              </Button>
            )}
          </div>
          <Button size="xs" color="indigo" onClick={onClose}>
            Acknowledge
          </Button>
        </Group>
      }
    >
      {driftDiff && (
        <Stack gap="sm">
          {driftDiff.hasBreakingChanges && (
            <Alert color="red" icon={<AlertTriangle size={15} />} title="Breaking Schema Drift">
              Existing rules on preserved columns were kept intact. Review breaking column/constraint changes and
              impacted rules below.
            </Alert>
          )}

          {healedActions !== null && (
            <Alert
              color="teal"
              icon={<CheckCircle2 size={15} />}
              title={
                healedActions.length > 0
                  ? `Auto-healed ${healedActions.length} draft item(s)`
                  : 'No orphaned rules needed healing'
              }
            >
              {healedActions.length > 0 ? (
                <Stack gap={2}>
                  {withStableKeys(healedActions, (a) => a).map(({ item: a, key }) => (
                    <Text key={key} size="xs">
                      • {a}
                    </Text>
                  ))}
                  <Text size="xs" fw={600} mt={4}>
                    Updated your unsaved draft only — click Save to persist changes.
                  </Text>
                </Stack>
              ) : (
                <Text size="xs">All remaining configured rules match the updated schema.</Text>
              )}
            </Alert>
          )}

          {driftDiff.addedTables.length > 0 && (
            <Text size="sm">
              <b>Added tables:</b> {driftDiff.addedTables.map(formatTableId).join(', ')}
            </Text>
          )}
          {driftDiff.removedTables.length > 0 && (
            <Text size="sm" c="red">
              <b>Removed tables:</b> {driftDiff.removedTables.map(formatTableId).join(', ')}
            </Text>
          )}

          <ScrollArea.Autosize mah={220} offsetScrollbars>
            <Stack gap={6}>
              {withStableKeys(
                driftDiff.columnChanges,
                (cc) => `col|${formatTableId(cc.tableId)}|${cc.columnName}|${cc.kind}|${cc.details}`
              ).map(({ item: cc, key }) => (
                <Group key={key} gap="xs" wrap="nowrap">
                  <Badge color={cc.breaking ? 'red' : 'indigo'} size="xs" style={{ flexShrink: 0 }}>
                    {cc.kind}
                  </Badge>
                  <Text size="xs" ff="monospace">
                    {formatTableId(cc.tableId)}.{cc.columnName}: {cc.details}
                  </Text>
                </Group>
              ))}
              {withStableKeys(
                constraintChanges,
                (cc) => `con|${formatTableId(cc.tableId)}|${cc.name}|${cc.kind}|${cc.details}`
              ).map(({ item: cc, key }) => (
                <Group key={key} gap="xs" wrap="nowrap">
                  <Badge color={cc.breaking ? 'orange' : 'gray'} variant="light" size="xs" style={{ flexShrink: 0 }}>
                    {cc.kind}
                  </Badge>
                  <Text size="xs" ff="monospace">
                    {formatTableId(cc.tableId)} ({cc.name}): {cc.details}
                  </Text>
                </Group>
              ))}
            </Stack>
          </ScrollArea.Autosize>

          {(loadingImpact || impacted.length > 0 || impactError) && (
            <>
              <Divider label={`Impacted Project Rules (${impacted.length})`} labelPosition="left" />
              {loadingImpact && (
                <Group gap="xs">
                  <Loader size="xs" />
                  <Text size="xs" c="dimmed">
                    Checking configured rules against schema changes...
                  </Text>
                </Group>
              )}
              {impactError && (
                <Alert color="orange" fz="xs" role="alert">
                  Could not analyze rule impact: {impactError}
                </Alert>
              )}
              {!loadingImpact && impacted.length > 0 && (
                <ScrollArea.Autosize mah={160} offsetScrollbars>
                  <Stack gap={4}>
                    {withStableKeys(
                      impacted,
                      (imp) => `${imp.ruleKind}|${imp.table}|${imp.column ?? ''}|${imp.reason}`
                    ).map(({ item: imp, key }) => (
                      <Group key={key} gap="xs" wrap="nowrap" align="flex-start">
                        <Badge
                          size="xs"
                          color={imp.severity === 'ERROR' ? 'red' : 'orange'}
                          variant="light"
                          style={{ flexShrink: 0 }}
                        >
                          {imp.ruleKind}
                        </Badge>
                        <Text size="xs">
                          <Text span ff="monospace" fw={600}>
                            {imp.table}
                            {imp.column ? `.${imp.column}` : ''}
                          </Text>
                          {': '}
                          {imp.reason}
                        </Text>
                      </Group>
                    ))}
                  </Stack>
                </ScrollArea.Autosize>
              )}
            </>
          )}
        </Stack>
      )}
    </StudioDrawer>
  );
}
