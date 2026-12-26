import { Badge, Button, FileButton, Group, Loader, Stack, Text, Title } from '@mantine/core';
import { notifications } from '@mantine/notifications';
import { Upload } from 'lucide-react';
import { useEffect, useState } from 'react';
import { api } from '../../api';
import { CanGlobal } from '../../auth/AuthzContext';
import type { DriversResponse } from '../../types';

interface ProjectDriversTabProps {
  active: boolean;
}

export function ProjectDriversTab({ active }: ProjectDriversTabProps) {
  const [driversInfo, setDriversInfo] = useState<DriversResponse | null>(null);
  const [loadingDrivers, setLoadingDrivers] = useState(false);
  const [uploadingDriver, setUploadingDriver] = useState(false);

  useEffect(() => {
    if (!active || driversInfo) return;
    setLoadingDrivers(true);
    api
      .listDrivers()
      .then(setDriversInfo)
      .catch((e) => notifications.show({ title: 'Could not load drivers', message: String(e), color: 'red' }))
      .finally(() => setLoadingDrivers(false));
  }, [active, driversInfo]);

  async function handleUploadDriverJar(file: File | null) {
    if (!file) return;
    setUploadingDriver(true);
    try {
      const info = await api.uploadDriverJar(file);
      setDriversInfo(info);
      notifications.show({
        title: 'JDBC Driver Loaded',
        message: `${file.name} uploaded and registered live!`,
        color: 'teal',
      });
    } catch (e) {
      notifications.show({ title: 'Driver upload failed', message: String(e), color: 'red' });
    } finally {
      setUploadingDriver(false);
    }
  }

  return (
    <Stack gap="md">
      <Group justify="space-between" align="flex-start" wrap="wrap" gap="sm">
        <div style={{ flex: 1, minWidth: 240 }}>
          <Title order={5}>JDBC Drivers Manager</Title>
          <Text size="xs" c="dimmed" mt={2}>
            PostgreSQL and MySQL drivers are bundled out-of-the-box. Upload proprietary enterprise JDBC driver JARs
            (e.g. DB2 <code>db2jcc4.jar</code>, SQL Server <code>mssql-jdbc.jar</code>, Oracle <code>ojdbc11.jar</code>)
            to hot-register them without restarting SDG.
          </Text>
        </div>
        <CanGlobal
          do="DRIVER_UPLOAD"
          fallback={
            <Text size="xs" c="dimmed">
              Uploading server-wide JDBC drivers requires <code>DRIVER_UPLOAD</code>.
            </Text>
          }
        >
          <FileButton accept=".jar" onChange={handleUploadDriverJar}>
            {(props) => (
              <Button {...props} size="xs" variant="light" loading={uploadingDriver} leftSection={<Upload size={14} />}>
                Upload JDBC Driver (.jar)
              </Button>
            )}
          </FileButton>
        </CanGlobal>
      </Group>

      {loadingDrivers ? (
        <Group justify="center" py="lg">
          <Loader size="sm" />
        </Group>
      ) : driversInfo ? (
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
                  {d.bulkLoaderCapability && (
                    <Badge size="xs" color="indigo" variant="light">
                      {d.bulkLoaderCapability}
                    </Badge>
                  )}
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
      ) : null}
    </Stack>
  );
}
