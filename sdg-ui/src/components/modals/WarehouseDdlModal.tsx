import {
  Alert,
  Badge,
  Button,
  Code,
  CopyButton,
  Group,
  SegmentedControl,
  Select,
  SimpleGrid,
  Stack,
  Switch,
  Text,
  TextInput,
} from '@mantine/core';
import { AlertTriangle, Check, Copy, Database, Download, Sparkles } from 'lucide-react';
import { useState } from 'react';
import { api } from '../../api';
import { useOptionalAppMetadata } from '../../hooks/useProjectQueries';
import type { DataSourceConfig, WarehouseDdlResponse, WarehouseTarget } from '../../types';
import { StudioDrawer } from '../ui';

const DEFAULT_TARGETS: { value: WarehouseTarget; label: string }[] = [
  { value: 'SNOWFLAKE', label: 'Snowflake' },
  { value: 'BIGQUERY', label: 'BigQuery' },
  { value: 'DATABRICKS', label: 'Databricks' },
  { value: 'REDSHIFT', label: 'Redshift' },
];

export interface WarehouseDdlModalProps {
  opened: boolean;
  onClose: () => void;
  workspace: string;
  dataSources: DataSourceConfig[];
  subsetTables?: string[];
  includeChildTables?: boolean;
}

export function WarehouseDdlModal({
  opened,
  onClose,
  workspace,
  dataSources,
  subsetTables,
  includeChildTables,
}: WarehouseDdlModalProps) {
  const metadata = useOptionalAppMetadata();
  const targetOptions = (metadata?.warehouseTargets?.length ? metadata.warehouseTargets : null)
    ? metadata!.warehouseTargets!.map((t) => DEFAULT_TARGETS.find((d) => d.value === t) ?? { value: t, label: t })
    : DEFAULT_TARGETS;

  const [target, setTarget] = useState<WarehouseTarget>('SNOWFLAKE');
  const [catalog, setCatalog] = useState('');
  const [schema, setSchema] = useState('');
  const [stage, setStage] = useState('@SDG_STAGE');
  const [uriPrefix, setUriPrefix] = useState('');
  const [iamRole, setIamRole] = useState('');
  const [copyIntoForDatabricks, setCopyIntoForDatabricks] = useState(false);
  const [dataSourceId, setDataSourceId] = useState<string | null>(dataSources.length > 1 ? dataSources[0].id : null);

  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const [result, setResult] = useState<WarehouseDdlResponse | null>(null);

  async function handleGenerate() {
    setLoading(true);
    setError(null);
    try {
      const res = await api.generateWarehouseDdl(workspace, {
        target,
        catalog: catalog.trim() || null,
        schema: schema.trim() || null,
        stage: target === 'SNOWFLAKE' ? stage.trim() || null : null,
        uriPrefix: target !== 'SNOWFLAKE' ? uriPrefix.trim() || null : null,
        iamRole: target === 'REDSHIFT' ? iamRole.trim() || null : null,
        copyIntoForDatabricks: target === 'DATABRICKS' ? copyIntoForDatabricks : null,
        dataSourceId: dataSources.length > 1 ? dataSourceId : null,
        subsetTables: subsetTables?.length ? subsetTables : null,
        includeChildTables: subsetTables?.length ? includeChildTables : null,
      });
      setResult(res);
    } catch (e) {
      setError(e instanceof Error ? e.message : String(e));
    } finally {
      setLoading(false);
    }
  }

  function handleDownload() {
    if (!result) return;
    const blob = new Blob([result.sqlScript], { type: 'text/sql;charset=utf-8' });
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = result.fileName || `${workspace}-${result.target.toLowerCase()}.sql`;
    a.click();
    URL.revokeObjectURL(url);
  }

  return (
    <StudioDrawer
      opened={opened}
      onClose={onClose}
      tier="wide"
      title="Warehouse DDL & Load Script Generator"
      subtitle="Generate deterministic CREATE TABLE and COPY INTO / LOAD DATA / Delta LOCATION scripts."
      icon={<Database size={16} color="var(--mantine-color-indigo-6)" aria-hidden="true" />}
      badge={
        result ? (
          <Badge size="xs" color="teal" variant="light">
            {result.tableCount} table{result.tableCount === 1 ? '' : 's'} · {result.fileName}
          </Badge>
        ) : undefined
      }
      footer={
        <Group justify="space-between" w="100%" wrap="wrap" gap="xs">
          <Group gap="xs">
            {result && (
              <>
                <CopyButton value={result.sqlScript}>
                  {({ copied, copy }) => (
                    <Button
                      size="xs"
                      variant="light"
                      color={copied ? 'teal' : 'indigo'}
                      leftSection={
                        copied ? <Check size={13} aria-hidden="true" /> : <Copy size={13} aria-hidden="true" />
                      }
                      onClick={copy}
                    >
                      {copied ? 'Copied SQL' : 'Copy SQL'}
                    </Button>
                  )}
                </CopyButton>
                <Button
                  size="xs"
                  variant="default"
                  leftSection={<Download size={13} aria-hidden="true" />}
                  onClick={handleDownload}
                >
                  Download {result.fileName}
                </Button>
              </>
            )}
          </Group>
          <Group gap="xs">
            <Button size="xs" variant="default" onClick={onClose}>
              Close
            </Button>
            <Button
              size="xs"
              color="indigo"
              loading={loading}
              leftSection={<Sparkles size={13} aria-hidden="true" />}
              onClick={() => void handleGenerate()}
            >
              Generate Warehouse DDL
            </Button>
          </Group>
        </Group>
      }
    >
      <Stack gap="md">
        <Stack gap={4}>
          <Text size="xs" fw={600}>
            Target Cloud Warehouse
          </Text>
          <SegmentedControl
            size="xs"
            aria-label="Target Cloud Warehouse"
            value={target}
            onChange={(v) => {
              setTarget(v as WarehouseTarget);
              setResult(null);
            }}
            data={targetOptions}
          />
        </Stack>

        <SimpleGrid cols={{ base: 1, sm: 2 }} spacing="sm">
          <TextInput
            size="xs"
            label="Catalog (optional)"
            placeholder={target === 'DATABRICKS' ? 'main' : 'ANALYTICS'}
            value={catalog}
            onChange={(e) => setCatalog(e.currentTarget.value)}
          />
          <TextInput
            size="xs"
            label={target === 'BIGQUERY' ? 'Dataset / Schema (optional)' : 'Schema (optional)'}
            placeholder={target === 'BIGQUERY' ? 'sdg_dataset' : 'PUBLIC'}
            value={schema}
            onChange={(e) => setSchema(e.currentTarget.value)}
          />
          {target === 'SNOWFLAKE' ? (
            <TextInput
              size="xs"
              label="Snowflake Stage"
              placeholder="@SDG_STAGE"
              value={stage}
              onChange={(e) => setStage(e.currentTarget.value)}
            />
          ) : (
            <TextInput
              size="xs"
              label="Object URI Prefix"
              placeholder={target === 'BIGQUERY' ? 'gs://sdg-bucket/export/' : 's3://sdg-bucket/delta/'}
              value={uriPrefix}
              onChange={(e) => setUriPrefix(e.currentTarget.value)}
            />
          )}
          {target === 'REDSHIFT' && (
            <TextInput
              size="xs"
              label="IAM Role ARN"
              placeholder="arn:aws:iam::123456789012:role/RedshiftLoadRole"
              value={iamRole}
              onChange={(e) => setIamRole(e.currentTarget.value)}
            />
          )}
          {dataSources.length > 1 && (
            <Select
              size="xs"
              label="Data Source Scope"
              clearable
              placeholder="All data sources"
              data={dataSources.map((ds) => ({ value: ds.id, label: `${ds.name} (${ds.dialect})` }))}
              value={dataSourceId}
              onChange={setDataSourceId}
            />
          )}
        </SimpleGrid>

        {target === 'DATABRICKS' && (
          <Switch
            size="xs"
            label="Emit COPY INTO ... FILEFORMAT = PARQUET instead of USING DELTA LOCATION"
            checked={copyIntoForDatabricks}
            onChange={(e) => setCopyIntoForDatabricks(e.currentTarget.checked)}
          />
        )}

        {error && (
          <Alert color="red" variant="light" role="alert" icon={<AlertTriangle size={15} aria-hidden="true" />}>
            <Text size="xs">{error}</Text>
          </Alert>
        )}

        {result ? (
          <Stack gap="xs">
            <Group justify="space-between" wrap="wrap">
              <Text size="xs" fw={700} tt="uppercase" c="dimmed">
                Generated {result.target} Script
              </Text>
              <Badge size="xs" color="indigo" variant="light">
                {result.tableCount} table statement{result.tableCount === 1 ? '' : 's'}
              </Badge>
            </Group>
            {/* biome-ignore lint/a11y/noNoninteractiveTabindex: Keyboard-scrollable overflow code region (WCAG 2.1.1) */}
            <Code
              block
              tabIndex={0}
              role="region"
              aria-label="Generated Warehouse DDL SQL"
              data-testid="warehouse-ddl-sql-output"
              style={{ maxHeight: 380, overflow: 'auto', whiteSpace: 'pre' }}
            >
              {result.sqlScript}
            </Code>
          </Stack>
        ) : (
          <Text size="xs" c="dimmed">
            Choose your target warehouse and click <b>Generate Warehouse DDL</b> to preview and download the load
            script.
          </Text>
        )}
      </Stack>
    </StudioDrawer>
  );
}
