import { Badge, Button, FileButton, Group, Modal, Stack, Text } from '@mantine/core';
import { Upload } from 'lucide-react';
import { CanGlobal } from '../../auth/AuthzContext';
import type { DriversResponse } from '../../types';

interface DriversModalProps {
  opened: boolean;
  driversInfo: DriversResponse | null;
  uploading: boolean;
  onClose: () => void;
  onUploadJar: (file: File | null) => void;
}

export function DriversModal({ opened, driversInfo, uploading, onClose, onUploadJar }: DriversModalProps) {
  return (
    <Modal opened={opened} onClose={onClose} title="JDBC Drivers Manager" size="lg">
      <Stack gap="md">
        <Text size="xs" c="dimmed">
          PostgreSQL and MySQL drivers are bundled out-of-the-box. Upload proprietary enterprise JDBC driver JARs (e.g.
          DB2 <code>db2jcc4.jar</code>, SQL Server <code>mssql-jdbc.jar</code>, Oracle <code>ojdbc11.jar</code>) to
          hot-register them without restarting SDG.
        </Text>

        {driversInfo && (
          <Stack gap="xs">
            {driversInfo.dialects.map((d) => (
              <Group
                key={d.dialect}
                justify="space-between"
                px="sm"
                py={8}
                style={{ border: '1px solid var(--sdg-border)', borderRadius: 8 }}
              >
                <div>
                  <Group gap="xs">
                    <Text size="sm" fw={600}>
                      {d.displayName}
                    </Text>
                    <Badge size="xs" color={d.available ? 'teal' : 'gray'} variant={d.available ? 'filled' : 'light'}>
                      {d.available ? 'Loaded' : 'Not installed'}
                    </Badge>
                  </Group>
                  <Text size="xs" c="dimmed" ff="monospace">
                    {d.available ? d.driverClass : d.sampleJarHint}
                  </Text>
                </div>
              </Group>
            ))}

            {driversInfo.uploadedJars.length > 0 && (
              <Group gap={6} wrap="wrap" mt={4}>
                <Text size="xs" fw={600} c="dimmed">
                  Uploaded JARs:
                </Text>
                {driversInfo.uploadedJars.map((j) => (
                  <Badge key={j} size="xs" variant="outline" color="indigo">
                    {j}
                  </Badge>
                ))}
              </Group>
            )}
          </Stack>
        )}

        <Group justify="space-between" mt="xs">
          <CanGlobal
            do="DRIVER_UPLOAD"
            fallback={
              <Text size="xs" c="dimmed">
                Uploading server-wide JDBC drivers requires the <code>DRIVER_UPLOAD</code> capability.
              </Text>
            }
          >
            <FileButton accept=".jar" onChange={onUploadJar}>
              {(props) => (
                <Button {...props} size="xs" variant="light" loading={uploading} leftSection={<Upload size={14} />}>
                  Upload JDBC Driver (.jar)
                </Button>
              )}
            </FileButton>
          </CanGlobal>
          <Button size="xs" variant="default" onClick={onClose}>
            Close
          </Button>
        </Group>
      </Stack>
    </Modal>
  );
}
