import {
  Badge,
  Button,
  Checkbox,
  Code,
  Group,
  Modal,
  PasswordInput,
  ScrollArea,
  Stack,
  Text,
  TextInput,
} from '@mantine/core';
import type { VendCheckoutResponse, VendLeaseView } from '../../types';
import { formatOutputPreview, summarizeRowCounts } from './vendingHelpers';

interface VendCheckoutModalProps {
  checkoutResult: VendCheckoutResponse | null;
  onClose: () => void;
}

export function VendCheckoutModal({ checkoutResult, onClose }: VendCheckoutModalProps) {
  return (
    <Modal
      opened={checkoutResult != null}
      onClose={onClose}
      size="lg"
      title={checkoutResult ? `Checked Out · ${checkoutResult.lease.leaseId}` : 'Checked Out'}
    >
      {checkoutResult && (
        <Stack gap="xs">
          <Group gap={6} wrap="wrap">
            <Badge size="xs" color={checkoutResult.servedFromPool ? 'teal' : 'indigo'}>
              {checkoutResult.servedFromPool ? 'Served from pool' : 'Generated on demand'}
            </Badge>
            <Badge size="xs" variant="outline">
              seed {checkoutResult.lease.seed}
            </Badge>
            <Badge size="xs" variant="light">
              {summarizeRowCounts(checkoutResult.lease.rowCounts)}
            </Badge>
          </Group>
          <ScrollArea.Autosize mah={360} offsetScrollbars>
            <Code block fz="11px">
              {formatOutputPreview(
                checkoutResult.format,
                checkoutResult.tables,
                checkoutResult.formattedText,
                checkoutResult.formattedFiles
              )}
            </Code>
          </ScrollArea.Autosize>
        </Stack>
      )}
    </Modal>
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
    <Modal opened={releaseTarget != null} onClose={onClose} size="md" title="Release DB-Seeded Lease">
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
          <Group justify="flex-end" mt="xs">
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
          </Group>
        </Stack>
      )}
    </Modal>
  );
}
