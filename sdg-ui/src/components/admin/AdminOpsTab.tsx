import { Alert, Button, Group, Loader, SimpleGrid, Stack, Text } from '@mantine/core';
import { notifications } from '@mantine/notifications';
import { FileArchive, RefreshCw } from 'lucide-react';
import { useCallback, useEffect, useRef, useState } from 'react';
import { api } from '../../api';
import {
  type AuditVerificationResult,
  type ConcurrencyQuotaStatus,
  formatBytes,
  type KmsStatus,
  type RetentionGcReport,
  type RetentionStatus,
} from '../../types';
import { AuditChainCard, ConcurrencyQuotaCard, KmsStatusCard, RetentionGcCard } from './AdminOpsCards';

export interface AdminOpsTabProps {
  active: boolean;
  refreshKey: number;
}

export function AdminOpsTab({ active, refreshKey }: AdminOpsTabProps) {
  const [loading, setLoading] = useState(false);
  const [kms, setKms] = useState<KmsStatus | null>(null);
  const [retention, setRetention] = useState<RetentionStatus | null>(null);
  const [quotas, setQuotas] = useState<ConcurrencyQuotaStatus | null>(null);
  const [auditResult, setAuditResult] = useState<AuditVerificationResult | null>(null);
  const [gcReport, setGcReport] = useState<RetentionGcReport | null>(null);
  const [verifyingAudit, setVerifyingAudit] = useState(false);
  const [runningGcMode, setRunningGcMode] = useState<'dry' | 'live' | null>(null);
  const [loadError, setLoadError] = useState<string | null>(null);
  const reqSeqRef = useRef(0);

  const loadOpsData = useCallback(async () => {
    const seq = ++reqSeqRef.current;
    setLoading(true);
    setLoadError(null);
    try {
      const [kmsRes, retRes, quotaRes] = await Promise.all([
        api.getKmsStatus(),
        api.getRetentionStatus(),
        api.getAdminOpsQuotas(),
      ]);
      if (seq !== reqSeqRef.current) return;
      setKms(kmsRes);
      setRetention(retRes);
      setQuotas(quotaRes);
      if (retRes.lastReport) setGcReport((prev) => prev ?? retRes.lastReport ?? null);
    } catch (e) {
      if (seq === reqSeqRef.current) setLoadError(String(e));
    } finally {
      if (seq === reqSeqRef.current) setLoading(false);
    }
  }, []);

  useEffect(() => {
    if (!active || refreshKey < 0) return;
    void loadOpsData();
  }, [active, refreshKey, loadOpsData]);

  async function handleVerifyAudit() {
    setVerifyingAudit(true);
    try {
      const res = await api.verifyAuditChain();
      setAuditResult(res);
      notifications.show({
        title: res.valid ? 'Audit Chain Verified' : 'Audit Chain Mismatch',
        message: res.valid
          ? `Verified ${res.entriesChecked.toLocaleString()} hash-chained audit entries.`
          : (res.message ?? `Broken chain detected at seq ${res.firstBrokenSeqNo ?? 'unknown'}.`),
        color: res.valid ? 'teal' : 'red',
      });
    } catch (e) {
      notifications.show({ title: 'Audit verification failed', message: String(e), color: 'red' });
    } finally {
      setVerifyingAudit(false);
    }
  }

  async function handleRunGc(dryRun: boolean) {
    setRunningGcMode(dryRun ? 'dry' : 'live');
    try {
      const report = await api.runRetentionGc(dryRun);
      setGcReport(report);
      notifications.show({
        title: dryRun ? 'Retention GC Dry-Run Complete' : 'Retention GC Complete',
        message: `${dryRun ? 'Would prune' : 'Pruned'} ${report.runsPruned} run(s) (${report.filesDeleted} files, ${formatBytes(report.bytesReclaimed)}).`,
        color: 'teal',
      });
      if (!dryRun) void loadOpsData();
    } catch (e) {
      notifications.show({ title: 'Retention GC failed', message: String(e), color: 'red' });
    } finally {
      setRunningGcMode(null);
    }
  }

  return (
    <Stack gap="md">
      <Group justify="space-between" align="center" wrap="wrap">
        <div>
          <Text size="sm" fw={700}>
            Day-2 Platform Operations, KMS &amp; Governance
          </Text>
          <Text size="xs" c="dimmed">
            Inspect active KMS/keyring posture, verify the tamper-evident SIEM audit chain, run retention GC, and
            monitor concurrency quotas.
          </Text>
        </div>
        <Group gap="xs">
          <Button
            size="xs"
            variant="default"
            leftSection={<RefreshCw size={13} aria-hidden="true" />}
            loading={loading}
            onClick={() => void loadOpsData()}
          >
            Refresh Ops
          </Button>
          <Button
            component="a"
            href={api.downloadSupportBundleUrl()}
            size="xs"
            variant="light"
            color="indigo"
            leftSection={<FileArchive size={13} aria-hidden="true" />}
          >
            Download Support Bundle (.zip)
          </Button>
        </Group>
      </Group>

      {loadError && (
        <Alert color="red" variant="light" title="Failed to load Day-2 Ops telemetry">
          {loadError}
        </Alert>
      )}

      {loading && !kms && !retention && !quotas ? (
        <Group justify="center" py="xl">
          <Loader size="sm" />
        </Group>
      ) : (
        <SimpleGrid cols={{ base: 1, lg: 2 }} spacing="md">
          <KmsStatusCard kms={kms} />
          <ConcurrencyQuotaCard quotas={quotas} />
          <AuditChainCard
            auditResult={auditResult}
            verifying={verifyingAudit}
            onVerify={() => void handleVerifyAudit()}
          />
          <RetentionGcCard
            retention={retention}
            gcReport={gcReport}
            runningMode={runningGcMode}
            onRunGc={(dry) => void handleRunGc(dry)}
          />
        </SimpleGrid>
      )}
    </Stack>
  );
}

export default AdminOpsTab;
