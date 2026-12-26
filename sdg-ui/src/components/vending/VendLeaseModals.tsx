import { Badge, Button, Checkbox, Code, CopyButton, Group, PasswordInput, Stack, Text, TextInput } from '@mantine/core';
import { Check, Copy } from 'lucide-react';
import { useRef } from 'react';
import type { VendCheckoutResponse, VendLeaseView } from '../../types';
import { StudioDrawer } from '../ui';
import { formatOutputPreview, summarizeRowCounts } from './vendingHelpers';

interface VendCheckoutModalProps {
  checkoutResult: VendCheckoutResponse | null;
  onClose: () => void;
}

export function VendCheckoutModal({ checkoutResult, onClose }: VendCheckoutModalProps) {
  const lastRef = useRef<VendCheckoutResponse | null>(null);
  if (checkoutResult) lastRef.current = checkoutResult;
  const shown = checkoutResult ?? lastRef.current;
  const payloadText = shown
    ? formatOutputPreview(shown.format, shown.tables, shown.formattedText, shown.formattedFiles)
    : '';

  return (
    <StudioDrawer
      opened={checkoutResult != null}
      onClose={onClose}
      tier="medium"
      fillHeight
      title={shown ? `Checked Out · ${shown.lease.leaseId}` : 'Checked Out'}
      headerActions={
        shown ? (
          <CopyButton value={payloadText}>
            {({ copied, copy }) => (
              <Button
                size="compact-xs"
                variant="light"
                color={copied ? 'teal' : 'indigo'}
                leftSection={copied ? <Check size={12} aria-hidden="true" /> : <Copy size={12} aria-hidden="true" />}
                onClick={copy}
              >
                {copied ? 'Copied' : `Copy ${shown.format}`}
              </Button>
            )}
          </CopyButton>
        ) : null
      }
      footer={
        <Button size="xs" color="indigo" onClick={onClose}>
          Done
        </Button>
      }
    >
      {shown && (
        <Stack gap="xs" style={{ flex: 1, minHeight: 0 }}>
          <Group gap={6} wrap="wrap">
            <Badge size="xs" color={shown.servedFromPool ? 'teal' : 'indigo'}>
              {shown.servedFromPool ? 'Served from pool' : 'Generated on demand'}
            </Badge>
            <Badge size="xs" variant="outline">
              seed {shown.lease.seed}
            </Badge>
            <Badge size="xs" variant="light">
              {summarizeRowCounts(shown.lease.rowCounts)}
            </Badge>
          </Group>
          <Code block fz="11px" style={{ flex: 1, minHeight: 0, overflow: 'auto' }}>
            {payloadText}
          </Code>
        </Stack>
      )}
    </StudioDrawer>
  );
}

interface VendReleaseModalProps {
  releaseTarget: VendLeaseView | null;
  jdbcUrl: string;
  username: string;
  password: string;
  skipRollback: boolean;
  releasing: boolean;
  onJdbcUrlChange: (v: string) => void;
  onUsernameChange: (v: string) => void;
  onPasswordChange: (v: string) => void;
  onSkipRollbackChange: (v: boolean) => void;
  onExecuteRelease: (leaseId: string) => void;
  onClose: () => void;
}

export function VendReleaseModal({
  releaseTarget,
  jdbcUrl,
  username,
  password,
  skipRollback,
  releasing,
  onJdbcUrlChange,
  onUsernameChange,
  onPasswordChange,
  onSkipRollbackChange,
  onExecuteRelease,
  onClose,
}: VendReleaseModalProps) {
  return (
    <StudioDrawer
      opened={releaseTarget != null}
      onClose={onClose}
      tier="narrow"
      title="Release DB-Seeded Lease"
      footer={
        releaseTarget ? (
          <>
            <Button size="xs" variant="default" onClick={onClose}>
              Cancel
            </Button>
            <Button
              size="xs"
              color="orange"
              loading={releasing}
              onClick={() => onExecuteRelease(releaseTarget.leaseId)}
            >
              {skipRollback ? 'Mark Consumed' : jdbcUrl.trim() ? 'Rollback & Release' : 'Flag Pending Rollback'}
            </Button>
          </>
        ) : null
      }
    >
      {releaseTarget && (
        <Stack gap="xs">
          <Text size="xs" c="dimmed">
            This lease seeded rows under manifest <Code fz="11px">{releaseTarget.manifestRunId}</Code>. Because SDG
            Studio never stores DB passwords, supply the target DB credentials once to run surgical rollback — or mark
            it consumed and roll back later from <strong>Generate &amp; Runs</strong>.
          </Text>
          <Checkbox
            size="xs"
            label="Skip DB rollback (just mark lease CONSUMED)"
            checked={skipRollback}
            onChange={(e) => onSkipRollbackChange(e.currentTarget.checked)}
          />
          {!skipRollback && (
            <>
              <TextInput
                size="xs"
                label="Target JDBC URL"
                value={jdbcUrl}
                onChange={(e) => onJdbcUrlChange(e.currentTarget.value)}
              />
              <Group grow>
                <TextInput
                  size="xs"
                  label="Username"
                  value={username}
                  onChange={(e) => onUsernameChange(e.currentTarget.value)}
                />
                <PasswordInput
                  size="xs"
                  label="Password"
                  value={password}
                  onChange={(e) => onPasswordChange(e.currentTarget.value)}
                />
              </Group>
            </>
          )}
        </Stack>
      )}
    </StudioDrawer>
  );
}
