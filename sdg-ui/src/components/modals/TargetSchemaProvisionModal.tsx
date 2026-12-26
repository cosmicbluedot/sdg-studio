import {
  Alert,
  Badge,
  Button,
  Checkbox,
  Code,
  Group,
  Loader,
  SegmentedControl,
  Stack,
  Text,
  TextInput,
  Tooltip,
} from '@mantine/core';
import { AlertTriangle, CheckCircle2, Database, RefreshCw, ShieldAlert } from 'lucide-react';
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { api } from '../../api';
import {
  type DialectType,
  formatDialectLabel,
  type ProvisionMode,
  type ProvisionPlan,
  type ProvisionResult,
} from '../../types';
import { withStableKeys } from '../../utils/listKeys';
import { StudioConfirmModal, StudioDrawer } from '../ui';
import { TargetSchemaPlanView } from './TargetSchemaPlanView';

export interface TargetSchemaProvisionModalProps {
  opened: boolean;
  onClose: () => void;
  workspace: string;
  jdbcUrl: string;
  username?: string;
  password?: string;
  passwordRef?: string;
  dialect?: DialectType | string;
  dataSourceId?: string;
  subsetTables?: string[];
  includeChildTables?: boolean;
  allowProtectedHost?: boolean;
  canEdit: boolean;
  onProvisioned?: () => void;
}

function buildSqlScript(plan: ProvisionPlan | null): string {
  if (!plan) return '';
  const all = [
    ...plan.schemaStatements,
    ...plan.dropStatements,
    ...plan.createTableStatements,
    ...plan.foreignKeyStatements,
  ];
  return all.length === 0 ? '' : `${all.join(';\n')};`;
}

export function TargetSchemaProvisionModal({
  opened,
  onClose,
  workspace,
  jdbcUrl,
  username,
  password,
  passwordRef,
  dialect,
  dataSourceId,
  subsetTables,
  includeChildTables,
  allowProtectedHost = false,
  canEdit,
  onProvisioned,
}: TargetSchemaProvisionModalProps) {
  const [mode, setMode] = useState<ProvisionMode>('CREATE_MISSING');
  const [deferForeignKeys, setDeferForeignKeys] = useState(true);
  const [includeCheckConstraints, setIncludeCheckConstraints] = useState(true);
  const [applyForeignKeysNow, setApplyForeignKeysNow] = useState(true);
  const [allowProtected, setAllowProtected] = useState(allowProtectedHost);

  const [plan, setPlan] = useState<ProvisionPlan | null>(null);
  const [result, setResult] = useState<ProvisionResult | null>(null);
  const [planning, setPlanning] = useState(false);
  const [applying, setApplying] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [sqlExpanded, setSqlExpanded] = useState(true);
  const [confirmChecked, setConfirmChecked] = useState(false);
  const [confirmTokenInput, setConfirmTokenInput] = useState('');
  const [destructiveModalOpen, setDestructiveModalOpen] = useState(false);

  const abortRef = useRef<AbortController | null>(null);
  const subsetKey = subsetTables?.join('\x1f') ?? '';
  const resolvedSubset = useMemo(() => (subsetKey ? subsetKey.split('\x1f') : undefined), [subsetKey]);

  useEffect(() => {
    if (opened) {
      setAllowProtected(allowProtectedHost);
    }
  }, [allowProtectedHost, opened]);

  useEffect(() => {
    if (!opened) {
      abortRef.current?.abort();
      setConfirmChecked(false);
      setConfirmTokenInput('');
      setDestructiveModalOpen(false);
      setError(null);
      setResult(null);
      setMode('CREATE_MISSING');
    }
  }, [opened]);

  useEffect(() => {
    if (mode === 'CREATE_MISSING' || jdbcUrl.length >= 0) {
      setConfirmChecked(false);
      setConfirmTokenInput('');
    }
  }, [mode, jdbcUrl]);

  const runPlan = useCallback(
    async (overrideMode?: ProvisionMode) => {
      if (!workspace || !jdbcUrl.trim()) return;
      abortRef.current?.abort();
      const ctrl = new AbortController();
      abortRef.current = ctrl;
      setPlanning(true);
      setError(null);
      try {
        const res = await api.planTargetSchema(
          workspace,
          {
            jdbcUrl: jdbcUrl.trim(),
            username: username ?? '',
            password: passwordRef ? undefined : (password ?? ''),
            passwordRef: passwordRef || undefined,
            dialect: dialect || undefined,
            dataSourceId: dataSourceId || undefined,
            subsetTables: resolvedSubset,
            includeChildTables,
            mode: overrideMode ?? mode,
            deferForeignKeys,
            includeCheckConstraints,
            allowProtectedHost: allowProtected,
          },
          ctrl.signal
        );
        setPlan(res);
      } catch (e) {
        if ((e as Error)?.name !== 'AbortError') {
          setError(e instanceof Error ? e.message : String(e));
        }
      } finally {
        if (abortRef.current === ctrl) {
          setPlanning(false);
        }
      }
    },
    [
      workspace,
      jdbcUrl,
      username,
      password,
      passwordRef,
      dialect,
      dataSourceId,
      resolvedSubset,
      includeChildTables,
      mode,
      deferForeignKeys,
      includeCheckConstraints,
      allowProtected,
    ]
  );

  useEffect(() => {
    if (opened && jdbcUrl.trim()) {
      void runPlan();
    }
    return () => {
      abortRef.current?.abort();
    };
  }, [opened, jdbcUrl, runPlan]);

  const sqlScript = useMemo(() => buildSqlScript(plan), [plan]);
  const hasPendingChanges = sqlScript.length > 0;
  const isDestructive = mode === 'CLEAN_RECREATE';
  const expectedToken = plan?.targetDatabaseToken ?? '';
  const destructiveConfirmed =
    !isDestructive ||
    (canEdit && confirmChecked && expectedToken.length > 0 && confirmTokenInput.trim() === expectedToken);

  async function handleApply() {
    if (!workspace || !jdbcUrl.trim() || !hasPendingChanges || !destructiveConfirmed) return;
    setApplying(true);
    setError(null);
    setResult(null);
    try {
      const applyRes = await api.applyTargetSchema(workspace, {
        jdbcUrl: jdbcUrl.trim(),
        username: username ?? '',
        password: passwordRef ? undefined : (password ?? ''),
        passwordRef: passwordRef || undefined,
        dialect: dialect || undefined,
        dataSourceId: dataSourceId || undefined,
        subsetTables: resolvedSubset,
        includeChildTables,
        mode,
        deferForeignKeys,
        includeCheckConstraints,
        allowProtectedHost: allowProtected,
        confirmDestructiveRecreate: isDestructive,
        confirmTargetToken: isDestructive ? confirmTokenInput.trim() : undefined,
        applyForeignKeysNow,
      });
      setResult(applyRes);
      setConfirmChecked(false);
      setConfirmTokenInput('');
      setDestructiveModalOpen(false);
      if (isDestructive) setMode('CREATE_MISSING');
      await runPlan('CREATE_MISSING');
      onProvisioned?.();
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
    } finally {
      setApplying(false);
    }
  }

  return (
    <StudioDrawer
      opened={opened}
      onClose={onClose}
      tier="wide"
      title="Target Schema DDL Provisioning"
      icon={<Database size={17} color="var(--mantine-color-indigo-6)" aria-hidden="true" />}
      badge={
        plan ? (
          <Group gap={6} wrap="nowrap">
            <Badge size="xs" variant="light" color="indigo">
              {formatDialectLabel(plan.dialect as DialectType)}
            </Badge>
            {plan.targetDatabaseToken && (
              <Badge size="xs" variant="outline" color="gray" ff="monospace">
                Target: {plan.targetDatabaseToken}
              </Badge>
            )}
          </Group>
        ) : null
      }
      footer={
        <>
          <Button size="xs" variant="default" onClick={onClose}>
            Close
          </Button>
          <Button
            size="xs"
            color={isDestructive ? 'red' : 'indigo'}
            loading={applying}
            disabled={!plan || !hasPendingChanges || planning || !destructiveConfirmed}
            leftSection={<Database size={13} aria-hidden="true" />}
            onClick={() => {
              if (isDestructive) {
                setDestructiveModalOpen(true);
              } else {
                void handleApply();
              }
            }}
          >
            {isDestructive ? 'Drop & Recreate Schema' : 'Create Missing Tables'}
          </Button>
        </>
      }
    >
      <Stack gap="sm">
        <Group justify="space-between" wrap="wrap" gap="xs">
          <Tooltip label="Requires EDITOR or PROJECT_ADMIN role for destructive Clean Recreate" disabled={canEdit}>
            <div>
              <SegmentedControl
                size="xs"
                aria-label="Provisioning mode"
                value={mode}
                onChange={(v) => {
                  const next = v as ProvisionMode;
                  if (next === 'CLEAN_RECREATE' && !canEdit) return;
                  setMode(next);
                }}
                data={[
                  { value: 'CREATE_MISSING', label: 'Create Missing (Safe)' },
                  { value: 'CLEAN_RECREATE', label: 'Clean Recreate (Drop + Create)', disabled: !canEdit },
                ]}
              />
            </div>
          </Tooltip>

          <Button
            size="xs"
            variant="default"
            loading={planning}
            disabled={!jdbcUrl.trim()}
            leftSection={<RefreshCw size={13} aria-hidden="true" />}
            onClick={() => void runPlan()}
          >
            Re-Inspect Target
          </Button>
        </Group>

        <Group gap="md" wrap="wrap">
          <Checkbox
            size="xs"
            label="Defer Foreign Keys"
            checked={deferForeignKeys}
            onChange={(e) => setDeferForeignKeys(e.currentTarget.checked)}
          />
          <Checkbox
            size="xs"
            label="Include CHECK Constraints"
            checked={includeCheckConstraints}
            onChange={(e) => setIncludeCheckConstraints(e.currentTarget.checked)}
          />
          <Checkbox
            size="xs"
            label="Apply Foreign Keys Immediately"
            checked={applyForeignKeysNow}
            onChange={(e) => setApplyForeignKeysNow(e.currentTarget.checked)}
          />
          <Checkbox
            size="xs"
            label="Allow protected production host patterns"
            checked={allowProtected}
            onChange={(e) => setAllowProtected(e.currentTarget.checked)}
          />
        </Group>

        {isDestructive && (
          <Alert
            color="red"
            variant="light"
            icon={<ShieldAlert size={16} aria-hidden="true" />}
            title="Destructive Schema Rebuild (Clean Recreate)"
          >
            <Text size="xs">
              This drops and recreates <b>only the scoped tables below</b> in reverse FK dependency order before
              creating fresh tables. All existing rows in those scoped tables will be permanently deleted.
            </Text>
          </Alert>
        )}

        <div aria-live="polite" aria-atomic="false">
          {error && (
            <Alert
              color="red"
              variant="light"
              py={6}
              mb="xs"
              role="alert"
              icon={<AlertTriangle size={15} aria-hidden="true" />}
            >
              <Text size="xs">{error}</Text>
            </Alert>
          )}
          {result && (
            <Alert
              color="teal"
              variant="light"
              py={8}
              mb="xs"
              icon={<CheckCircle2 size={16} aria-hidden="true" />}
              title={`Target schema provisioned in ${result.durationMs} ms`}
            >
              <Text size="xs">
                {result.schemasCreated} schema(s) created · {result.tablesDropped} dropped · {result.tablesCreated}{' '}
                table(s) created · {result.foreignKeysAdded} foreign key(s) added · {result.tablesSkippedExisting}{' '}
                existing skipped.
              </Text>
              {result.warnings.length > 0 && (
                <Stack gap={2} mt={4}>
                  {withStableKeys(result.warnings, (w) => w).map(({ item: w, key }) => (
                    <Text key={key} size="xs" c="orange">
                      • {w}
                    </Text>
                  ))}
                </Stack>
              )}
            </Alert>
          )}
        </div>

        {!jdbcUrl.trim() ? (
          <Alert color="orange" variant="light" py={8}>
            <Text size="xs">Enter a Target JDBC URL first to inspect and provision target tables.</Text>
          </Alert>
        ) : planning && !plan ? (
          <Group justify="center" py="xl">
            <Loader size="sm" color="indigo" />
            <Text size="xs" c="dimmed">
              Inspecting target database metadata (read-only)...
            </Text>
          </Group>
        ) : plan ? (
          <Stack gap="sm">
            <TargetSchemaPlanView
              plan={plan}
              sqlScript={sqlScript}
              sqlExpanded={sqlExpanded}
              onToggleSql={() => setSqlExpanded((v) => !v)}
            />

            {isDestructive && (
              <Stack gap="xs" p="sm" style={{ borderRadius: 6, border: '1px solid var(--mantine-color-red-6)' }}>
                <Checkbox
                  size="xs"
                  color="red"
                  label="I understand scoped tables will be dropped and recreated"
                  checked={confirmChecked}
                  onChange={(e) => setConfirmChecked(e.currentTarget.checked)}
                />
                <TextInput
                  size="xs"
                  label={
                    <span>
                      Type target database token <Code fz="11px">{expectedToken}</Code> to confirm
                    </span>
                  }
                  placeholder={expectedToken}
                  value={confirmTokenInput}
                  onChange={(e) => setConfirmTokenInput(e.currentTarget.value)}
                />
              </Stack>
            )}
          </Stack>
        ) : null}
      </Stack>

      <StudioConfirmModal
        opened={destructiveModalOpen}
        onClose={() => setDestructiveModalOpen(false)}
        onConfirm={handleApply}
        title="Confirm Destructive Drop & Recreate"
        description={
          <Text size="xs" c="dimmed">
            This will permanently <strong>DROP</strong> and recreate the scoped tables on{' '}
            <Code fz="11px">{expectedToken}</Code> ({plan?.dropStatements.length ?? 0} drop statement(s)). All existing
            rows in those tables will be lost.
          </Text>
        }
        confirmLabel="Confirm Drop & Recreate"
        confirmColor="red"
        loading={applying}
      />
    </StudioDrawer>
  );
}
