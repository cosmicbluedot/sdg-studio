import { Alert, Badge, Button, Code, Group, Paper, Progress, Stack, Text } from '@mantine/core';
import { Activity, CheckCircle2, Download, KeyRound, Play, ShieldCheck, Trash2, XCircle } from 'lucide-react';
import type { ReactNode } from 'react';
import { api } from '../../api';
import {
  type AuditVerificationResult,
  type ConcurrencyQuotaStatus,
  formatBytes,
  type KmsStatus,
  type RetentionGcReport,
  type RetentionStatus,
} from '../../types';

function OpsCard({
  title,
  icon,
  right,
  ariaLabel,
  children,
}: {
  title: string;
  icon: ReactNode;
  right?: ReactNode;
  ariaLabel: string;
  children: ReactNode;
}) {
  return (
    <Paper withBorder p="md" radius="md" component="section" aria-label={ariaLabel}>
      <Stack gap="xs">
        <Group justify="space-between" wrap="wrap">
          <Group gap={6}>
            {icon}
            <Text size="sm" fw={700}>
              {title}
            </Text>
          </Group>
          {right}
        </Group>
        {children}
      </Stack>
    </Paper>
  );
}

export function KmsStatusCard({ kms }: { kms: KmsStatus | null }) {
  return (
    <OpsCard
      title="KMS & Secret Keyring"
      ariaLabel="KMS and keyring status"
      icon={<KeyRound size={15} opacity={0.75} aria-hidden="true" />}
      right={
        <Badge size="xs" variant="light" color="indigo">
          {kms?.provider ?? 'unknown'}
        </Badge>
      }
    >
      <Group gap="xs" wrap="wrap">
        <Badge size="xs" variant="outline" color={kms?.keyringEnabled ? 'teal' : 'gray'}>
          {kms?.keyringEnabled ? 'Keyring Enabled' : 'Single Key / Disabled'}
        </Badge>
        {kms?.dynamicCredentialsEnabled && (
          <Badge size="xs" variant="light" color="teal">
            Dynamic DB Creds (RDS IAM / Vault)
          </Badge>
        )}
        {kms?.signingAlgorithm && (
          <Badge size="xs" variant="default">
            {kms.signingAlgorithm}
          </Badge>
        )}
      </Group>
      <Stack gap={4}>
        <Text size="xs">
          <strong>Active Signing Key ID:</strong> <Code fz="11px">{kms?.activeKeyId ?? '—'}</Code>
        </Text>
        <Text size="xs">
          <strong>Active Envelope kid:</strong> <Code fz="11px">{kms?.activeSecretKid ?? '—'}</Code>
        </Text>
        <Text size="xs" c="dimmed">
          Keys in ring: {kms?.totalKeys ?? 1} · Retired verify-only keys: {kms?.retiredVerifyKeys ?? 0}
          {kms?.awsRegion ? ` · AWS Region: ${kms.awsRegion}` : ''}
          {kms?.vaultAddr ? ` · Vault: ${kms.vaultAddr}` : ''}
        </Text>
      </Stack>
    </OpsCard>
  );
}

export function ConcurrencyQuotaCard({ quotas }: { quotas: ConcurrencyQuotaStatus | null }) {
  const clusterPct =
    quotas && quotas.maxClusterActiveRuns > 0
      ? Math.min(100, Math.round((quotas.clusterActiveRuns / quotas.maxClusterActiveRuns) * 100))
      : 0;

  return (
    <OpsCard
      title="Concurrency Quotas"
      ariaLabel="Concurrency quota gauges"
      icon={<Activity size={15} opacity={0.75} aria-hidden="true" />}
      right={
        <Badge size="xs" variant="light" color={clusterPct >= 90 ? 'red' : 'teal'}>
          Cluster {quotas?.clusterActiveRuns ?? 0} / {quotas?.maxClusterActiveRuns ?? 16}
        </Badge>
      }
    >
      <div>
        <Group justify="space-between" mb={4}>
          <Text size="xs" fw={600}>
            Cluster Active Runs
          </Text>
          <Text size="xs" c="dimmed" className="sdg-num">
            {quotas?.clusterActiveRuns ?? 0} / {quotas?.maxClusterActiveRuns ?? 16} ({clusterPct}%)
          </Text>
        </Group>
        <Progress
          value={clusterPct}
          size="sm"
          color={clusterPct >= 90 ? 'red' : clusterPct >= 70 ? 'orange' : 'indigo'}
          aria-label="Cluster concurrency quota"
        />
      </div>
      <Text size="xs" c="dimmed">
        Default per-project cap: {quotas?.maxActiveRunsPerProject ?? 4} active runs
      </Text>
      {(quotas?.projects ?? []).map((p) => {
        const pPct = p.limit > 0 ? Math.min(100, Math.round((p.activeRuns / p.limit) * 100)) : 0;
        return (
          <div key={p.project}>
            <Group justify="space-between" mb={2}>
              <Text size="xs" ff="monospace">
                {p.project}
              </Text>
              <Text size="xs" c="dimmed" className="sdg-num">
                {p.activeRuns} / {p.limit}
              </Text>
            </Group>
            <Progress
              value={pPct}
              size="xs"
              color={pPct >= 90 ? 'red' : 'teal'}
              aria-label={`Project ${p.project} concurrency quota`}
            />
          </div>
        );
      })}
    </OpsCard>
  );
}

export function AuditChainCard({
  auditResult,
  verifying,
  onVerify,
}: {
  auditResult: AuditVerificationResult | null;
  verifying: boolean;
  onVerify: () => void;
}) {
  return (
    <OpsCard
      title="Audit Hash-Chain & SIEM Export"
      ariaLabel="Audit hash-chain and SIEM export"
      icon={<ShieldCheck size={15} opacity={0.75} aria-hidden="true" />}
      right={
        <Button
          size="xs"
          color="indigo"
          variant="light"
          leftSection={<ShieldCheck size={13} aria-hidden="true" />}
          loading={verifying}
          onClick={onVerify}
        >
          Verify Audit Chain
        </Button>
      }
    >
      {auditResult && (
        <Alert
          color={auditResult.valid ? 'teal' : 'red'}
          variant="light"
          icon={
            auditResult.valid ? <CheckCircle2 size={15} aria-hidden="true" /> : <XCircle size={15} aria-hidden="true" />
          }
          title={auditResult.valid ? 'Hash-Chain Verified' : 'Chain Integrity Violation'}
        >
          <Text size="xs">
            Checked {auditResult.entriesChecked.toLocaleString()} entries
            {auditResult.latestSeqNo != null ? ` · Latest seq #${auditResult.latestSeqNo}` : ''}
            {auditResult.checkpointsVerified != null ? ` · ${auditResult.checkpointsVerified} checkpoints` : ''}
          </Text>
          {auditResult.latestEntryHash && (
            <Text size="11px" ff="monospace" c="dimmed" mt={2}>
              Head hash: {auditResult.latestEntryHash}
            </Text>
          )}
          {auditResult.message && (
            <Text size="xs" mt={2}>
              {auditResult.message}
            </Text>
          )}
        </Alert>
      )}
      <Group gap="xs" wrap="wrap">
        {(['ocsf', 'cef', 'json'] as const).map((fmt) => (
          <Button
            key={fmt}
            component="a"
            href={api.exportAuditLogsUrl(fmt)}
            size="xs"
            variant="default"
            leftSection={<Download size={12} aria-hidden="true" />}
          >
            Export {fmt.toUpperCase()}
          </Button>
        ))}
      </Group>
    </OpsCard>
  );
}

export function RetentionGcCard({
  retention,
  gcReport,
  runningMode,
  onRunGc,
}: {
  retention: RetentionStatus | null;
  gcReport: RetentionGcReport | null;
  runningMode: 'dry' | 'live' | null;
  onRunGc: (dryRun: boolean) => void;
}) {
  return (
    <OpsCard
      title="Artifact Retention GC"
      ariaLabel="Artifact retention garbage collection"
      icon={<Trash2 size={15} opacity={0.75} aria-hidden="true" />}
      right={
        <Badge size="xs" variant="light" color={retention?.enabled ? 'teal' : 'gray'}>
          {retention?.enabled ? 'Enabled' : 'Disabled'}
        </Badge>
      }
    >
      <Text size="xs" c="dimmed">
        Max age: {retention?.maxAgeDays ?? 30}d · Max runs/project: {retention?.maxRunsPerProject ?? 100} · Cron:{' '}
        <Code fz="11px">{retention?.cron ?? '0 0 3 * * *'}</Code>
      </Text>
      <Group gap="xs" wrap="wrap">
        <Button
          size="xs"
          variant="default"
          leftSection={<Play size={12} aria-hidden="true" />}
          loading={runningMode === 'dry'}
          disabled={runningMode !== null}
          onClick={() => onRunGc(true)}
        >
          Dry-Run GC
        </Button>
        <Button
          size="xs"
          color="orange"
          variant="light"
          leftSection={<Trash2 size={12} aria-hidden="true" />}
          loading={runningMode === 'live'}
          disabled={runningMode !== null}
          onClick={() => onRunGc(false)}
        >
          Run Retention GC
        </Button>
      </Group>
      {gcReport && (
        <Alert
          color={gcReport.dryRun ? 'indigo' : 'teal'}
          variant="light"
          title={gcReport.dryRun ? 'GC Dry-Run Result' : 'GC Execution Report'}
        >
          <Text size="xs" className="sdg-num">
            Evaluated {gcReport.runsEvaluated} run(s) · {gcReport.dryRun ? 'Would prune' : 'Pruned'}{' '}
            {gcReport.runsPruned} run(s) · {gcReport.filesDeleted} file(s) · {formatBytes(gcReport.bytesReclaimed)}
          </Text>
        </Alert>
      )}
    </OpsCard>
  );
}
