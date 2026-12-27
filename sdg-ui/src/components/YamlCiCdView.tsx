import {
  Badge,
  Button,
  Center,
  Code,
  CopyButton,
  Grid,
  Group,
  Loader,
  Paper,
  ScrollArea,
  Stack,
  Tabs,
  Text,
  Title,
  UnstyledButton,
} from '@mantine/core';
import { notifications } from '@mantine/notifications';
import {
  Check,
  Copy,
  Database,
  Download,
  ExternalLink,
  FileCode2,
  History,
  RotateCcw,
  Terminal,
  Webhook,
} from 'lucide-react';
import { lazy, Suspense, useCallback, useEffect, useState } from 'react';
import { api } from '../api';
import type { ProjectRevision } from '../types';
import { StudioConfirmModal, StudioPageHeader } from './ui';

const WebhooksTab = lazy(() => import('./WebhooksTab').then((m) => ({ default: m.WebhooksTab })));
const YamlCodeEditor = lazy(() => import('./YamlCodeEditor').then((m) => ({ default: m.YamlCodeEditor })));

export type YamlViewTab = 'yaml' | 'cicd' | 'webhooks' | 'history';

interface YamlCiCdViewProps {
  workspace: string;
  seed: number;
  yamlText: string;
  isYamlDirty: boolean;
  canEdit?: boolean;
  hideInlineSaveActions?: boolean;
  currentVersion: number | null;
  storageMode: string;
  storageEngine: string;
  initialTab?: YamlViewTab;
  onYamlChange: (val: string) => void;
  onRevertYaml: () => void;
  onSaveYaml: () => void;
  onRestored: (newVersion: number | null) => Promise<void>;
}

export function YamlCiCdView({
  workspace,
  seed,
  yamlText,
  isYamlDirty,
  canEdit = true,
  hideInlineSaveActions = false,
  currentVersion,
  storageMode,
  storageEngine,
  initialTab = 'yaml',
  onYamlChange,
  onRevertYaml,
  onSaveYaml,
  onRestored,
}: YamlCiCdViewProps) {
  const [activeTab, setActiveTab] = useState<string>(initialTab);
  const [revisions, setRevisions] = useState<ProjectRevision[]>([]);
  const [loadingRevs, setLoadingRevs] = useState(false);
  const [selectedRevNo, setSelectedRevNo] = useState<number | null>(null);
  const [selectedYaml, setSelectedYaml] = useState<string | null>(null);
  const [loadingRevYaml, setLoadingRevYaml] = useState(false);
  const [restoring, setRestoring] = useState(false);
  const [restoreConfirmRevNo, setRestoreConfirmRevNo] = useState<number | null>(null);

  useEffect(() => {
    setActiveTab(initialTab);
  }, [initialTab]);

  const loadRevisionYaml = useCallback(async (ws: string, revNo: number) => {
    setSelectedRevNo(revNo);
    setLoadingRevYaml(true);
    try {
      const full = await api.getRevision(ws, revNo);
      setSelectedYaml(full.configYaml ?? '');
    } catch (e) {
      setSelectedYaml(`# Could not load YAML for v${revNo}: ${String(e)}`);
    } finally {
      setLoadingRevYaml(false);
    }
  }, []);

  useEffect(() => {
    if (activeTab !== 'history' || currentVersion === undefined) return;
    setLoadingRevs(true);
    api
      .listRevisions(workspace)
      .then((revs) => {
        setRevisions(revs);
        if (revs.length > 0) {
          void loadRevisionYaml(workspace, revs[0].revNo);
        } else {
          setSelectedRevNo(null);
          setSelectedYaml(null);
        }
      })
      .catch((e) => notifications.show({ title: 'Could not load version history', message: String(e), color: 'red' }))
      .finally(() => setLoadingRevs(false));
  }, [activeTab, workspace, currentVersion, loadRevisionYaml]);

  async function handleRestore(revNo: number) {
    setRestoring(true);
    try {
      const { version } = await api.restoreRevision(workspace, revNo);
      notifications.show({
        title: `Restored revision v${revNo}`,
        message: `Created new version v${version ?? (currentVersion ?? 0) + 1} non-destructively.`,
        color: 'teal',
      });
      await onRestored(version);
      setRestoreConfirmRevNo(null);
      setActiveTab('yaml');
    } catch (e) {
      notifications.show({ title: 'Restore failed', message: String(e), color: 'red' });
    } finally {
      setRestoring(false);
    }
  }

  const cliSnippet = `# 1. Validate rules against schema in CI:\npodman run --rm -v ./workspaces:/app/workspaces sdg-cli validate \\\n  -p /app/workspaces/${workspace}/sdg-project.yaml\n\n# 2. Generate deterministic synthetic data:\npodman run --rm -v ./workspaces:/app/workspaces -v ./output:/app/output sdg-cli generate \\\n  -p /app/workspaces/${workspace}/sdg-project.yaml \\\n  -f SQL,CSV,PARQUET -o /app/output --seed ${seed}\n\n# 3. Air-gapped zero-PII profiling (run inside prod VPC, import profile.json in Studio):\njava -jar sdg-cli.jar profile \\\n  --jdbc-url "jdbc:postgresql://prod-replica:5432/app" --user readonly --password "$DB_PASS" \\\n  --epsilon 2.0 --k-anonymity 5 --out-profile ${workspace}-profile.json\n\n# 4. Schema drift CI gate (fails with exit code 2 on breaking column/constraint changes):\njava -jar sdg-cli.jar diff \\\n  --baseline schema-v1.sql --current schema-v2.sql \\\n  -p workspaces/${workspace}/sdg-project.yaml --fail-on-breaking`;

  const ghaSnippet = `name: Seed Synthetic Test Data (${workspace})\non: [pull_request]\njobs:\n  seed-and-test:\n    runs-on: ubuntu-latest\n    steps:\n      - uses: actions/checkout@v4\n      - name: Validate SDG rules\n        run: |\n          docker run --rm -v "$PWD/workspaces:/app/workspaces" sdg-cli:local \\\n            validate -p /app/workspaces/${workspace}/sdg-project.yaml\n      - name: Generate deterministic SQL scripts\n        run: |\n          docker run --rm -v "$PWD/workspaces:/app/workspaces" -v "$PWD/output:/app/output" sdg-cli:local \\\n            generate -p /app/workspaces/${workspace}/sdg-project.yaml -f SQL -o /app/output --seed ${seed}`;

  const gitlabSnippet = `seed_test_data:\n  stage: test\n  image: sdg-cli:local\n  script:\n    - java -jar /app/sdg-cli.jar validate -p workspaces/${workspace}/sdg-project.yaml\n    - java -jar /app/sdg-cli.jar generate -p workspaces/${workspace}/sdg-project.yaml -f SQL -o output --seed ${seed}\n  artifacts:\n    paths:\n      - output/`;

  const springSnippet = `// Add dependency: dev.sdg:sdg-spring-boot-starter:0.10.0\n@SpringBootTest\nclass ${workspace.replace(/[^a-zA-Z0-9]+/g, '_').replace(/^./, (c) => c.toUpperCase())}IntegrationTest {\n\n    @Test\n    @SdgSeed(\n        project = "classpath:sdg/${workspace}/sdg-project.yaml",\n        seed = ${seed}L,\n        rollbackAfter = true\n    )\n    void testsBusinessLogicWithDeterministicData() {\n        // Synthetic rows + parent aggregate rollups are already committed!\n        // Surgical PK-manifest rollback cleans them up automatically after this test.\n    }\n}`;

  const renderSnippet = (val: string) => (
    <Stack gap="xs">
      <Group justify="flex-end">
        <CopyButton value={val}>
          {({ copied, copy }) => (
            <Button
              size="compact-xs"
              variant="light"
              color={copied ? 'teal' : 'indigo'}
              leftSection={copied ? <Check size={12} /> : <Copy size={12} />}
              onClick={copy}
            >
              {copied ? 'Copied' : 'Copy Snippet'}
            </Button>
          )}
        </CopyButton>
      </Group>
      <Code block className="sdg-code-editor">
        {val}
      </Code>
    </Stack>
  );

  const selectedRev = revisions.find((r) => r.revNo === selectedRevNo) ?? null;

  return (
    <Stack gap="md">
      <StudioPageHeader
        title="Integrate"
        workspace={workspace}
        subtitle="Declarative YAML configuration, CI/CD pipelines, webhooks, and version history."
        badges={
          <Badge
            size="xs"
            variant="light"
            color={storageMode === 'database' ? 'teal' : 'gray'}
            leftSection={<Database size={10} aria-hidden="true" />}
          >
            Meta Store: {storageEngine}
          </Badge>
        }
        actions={
          <Button
            component="a"
            href="/api/v1/docs"
            target="_blank"
            rel="noopener noreferrer"
            size="xs"
            variant="default"
            rightSection={<ExternalLink size={12} aria-hidden="true" />}
          >
            OpenAPI 3.1
          </Button>
        }
      />

      <Tabs value={activeTab} onChange={(v) => setActiveTab(v ?? 'yaml')}>
        <Tabs.List className="sdg-tabs-strip" mb="md">
          <Tabs.Tab value="yaml" leftSection={<FileCode2 size={14} aria-hidden="true" />}>
            sdg-project.yaml
          </Tabs.Tab>
          <Tabs.Tab value="history" leftSection={<History size={14} aria-hidden="true" />}>
            Version History {currentVersion != null ? `(v${currentVersion})` : ''}
          </Tabs.Tab>
          <Tabs.Tab value="cicd" leftSection={<Terminal size={14} aria-hidden="true" />}>
            CI/CD &amp; Spring Boot
          </Tabs.Tab>
          <Tabs.Tab value="webhooks" leftSection={<Webhook size={14} aria-hidden="true" />}>
            Webhooks
          </Tabs.Tab>
        </Tabs.List>

        {/* Tab 1: Specification YAML */}
        <Tabs.Panel value="yaml">
          <Stack gap="sm">
            <Group justify="space-between" align="flex-start" wrap="wrap" gap="md">
              <div style={{ flex: 1, minWidth: 220 }}>
                <Title order={5}>Project Specification (sdg-project.yaml)</Title>
                <Text size="xs" c="dimmed">
                  Version-control this file in Git so your Web UI, CLI, Spring Boot tests, and CI/CD pipelines stay 100%
                  in sync.
                </Text>
              </div>
              <Group gap="xs" wrap="nowrap" style={{ flexShrink: 0 }}>
                <CopyButton value={yamlText}>
                  {({ copied, copy }) => (
                    <Button
                      size="xs"
                      variant="subtle"
                      color={copied ? 'teal' : 'gray'}
                      leftSection={copied ? <Check size={13} /> : <Copy size={13} />}
                      onClick={copy}
                    >
                      {copied ? 'Copied' : 'Copy YAML'}
                    </Button>
                  )}
                </CopyButton>
                <Button
                  size="xs"
                  variant="subtle"
                  leftSection={<Download size={13} />}
                  onClick={() => {
                    const blob = new Blob([yamlText], { type: 'text/yaml;charset=utf-8' });
                    const url = URL.createObjectURL(blob);
                    const a = document.createElement('a');
                    a.href = url;
                    a.download = `${workspace}-sdg-project.yaml`;
                    a.click();
                    URL.revokeObjectURL(url);
                  }}
                >
                  Download
                </Button>
                {canEdit && !hideInlineSaveActions && (
                  <>
                    <Button
                      size="xs"
                      variant="default"
                      leftSection={<RotateCcw size={13} />}
                      disabled={!isYamlDirty}
                      onClick={onRevertYaml}
                    >
                      Revert
                    </Button>
                    <Button size="xs" disabled={!isYamlDirty} onClick={onSaveYaml}>
                      Save YAML
                    </Button>
                  </>
                )}
              </Group>
            </Group>
            <Suspense
              fallback={
                <Center mih={360}>
                  <Loader size="sm" color="indigo" />
                </Center>
              }
            >
              <YamlCodeEditor
                value={yamlText}
                readOnly={!canEdit}
                onChange={(val) => canEdit && onYamlChange(val)}
                onSave={() => {
                  if (canEdit && isYamlDirty) onSaveYaml();
                }}
              />
            </Suspense>
          </Stack>
        </Tabs.Panel>

        {/* Tab 2: Config Version History & Non-Destructive Restore */}
        <Tabs.Panel value="history">
          <Stack gap="sm">
            <Text size="xs" c="dimmed">
              Every saved change to <strong>sdg-project.yaml</strong> creates an immutable snapshot. Inspect any version
              or restore it non-destructively. Security &amp; access audit events live in{' '}
              <strong>Settings → Audit Log</strong>.
            </Text>
            {loadingRevs ? (
              <Group justify="center" py="xl">
                <Loader size="sm" />
              </Group>
            ) : revisions.length === 0 ? (
              <Text size="sm" c="dimmed" ta="center" py="xl">
                No saved revisions recorded yet. Save any project rule or YAML change to create a snapshot.
              </Text>
            ) : (
              <Grid gutter="md">
                <Grid.Col span={{ base: 12, md: 4 }}>
                  <ScrollArea h={440} offsetScrollbars>
                    <Stack gap={6}>
                      {revisions.map((rev) => {
                        const isCurrent = currentVersion != null && rev.revNo === currentVersion;
                        const isSelected = rev.revNo === selectedRevNo;
                        return (
                          <UnstyledButton
                            key={rev.revisionId}
                            onClick={() => loadRevisionYaml(workspace, rev.revNo)}
                            style={{ width: '100%' }}
                          >
                            <Paper
                              withBorder
                              p="xs"
                              radius="md"
                              style={{
                                borderColor: isSelected ? 'var(--mantine-color-indigo-5)' : undefined,
                                background: isSelected ? 'var(--mantine-color-indigo-light)' : undefined,
                              }}
                            >
                              <Group justify="space-between" wrap="nowrap" gap={6} mb={2}>
                                <Group gap={6} wrap="nowrap">
                                  <Badge
                                    size="xs"
                                    variant={isCurrent ? 'filled' : 'light'}
                                    color={isCurrent ? 'indigo' : 'gray'}
                                  >
                                    v{rev.revNo}
                                  </Badge>
                                  {isCurrent && (
                                    <Badge size="xs" variant="dot" color="teal">
                                      Current
                                    </Badge>
                                  )}
                                </Group>
                                <Text size="10px" ff="monospace" c="dimmed">
                                  {rev.contentHash.slice(0, 8)}
                                </Text>
                              </Group>
                              <Text size="xs" fw={500} lineClamp={1}>
                                {rev.changeSummary || 'Updated configuration'}
                              </Text>
                              <Group justify="space-between" mt={4}>
                                <Text size="10px" c="dimmed">
                                  {rev.createdBy || 'local-user'}
                                </Text>
                                <Text size="10px" c="dimmed">
                                  {new Date(rev.createdAt).toLocaleString()}
                                </Text>
                              </Group>
                            </Paper>
                          </UnstyledButton>
                        );
                      })}
                    </Stack>
                  </ScrollArea>
                </Grid.Col>

                <Grid.Col span={{ base: 12, md: 8 }}>
                  <Paper withBorder p="sm" radius="md" h={440} style={{ display: 'flex', flexDirection: 'column' }}>
                    <Group justify="space-between" mb="xs" wrap="nowrap">
                      <Group gap="xs" wrap="nowrap">
                        <Text size="xs" fw={700}>
                          {selectedRev ? `sdg-project.yaml — v${selectedRev.revNo}` : 'Select a revision'}
                        </Text>
                        {selectedRev && (
                          <Text size="10px" ff="monospace" c="dimmed">
                            sha256:{selectedRev.contentHash.slice(0, 12)}
                          </Text>
                        )}
                      </Group>
                      {canEdit && selectedRev && selectedRev.revNo !== currentVersion && (
                        <Button
                          size="compact-xs"
                          variant="default"
                          leftSection={<RotateCcw size={12} />}
                          loading={restoring}
                          onClick={() => setRestoreConfirmRevNo(selectedRev.revNo)}
                        >
                          Restore v{selectedRev.revNo}
                        </Button>
                      )}
                    </Group>
                    {loadingRevYaml ? (
                      <Group justify="center" py="xl" style={{ flex: 1 }}>
                        <Loader size="xs" />
                      </Group>
                    ) : (
                      <ScrollArea style={{ flex: 1 }} offsetScrollbars>
                        <Code block style={{ fontSize: 11, whiteSpace: 'pre' }}>
                          {selectedYaml ?? ''}
                        </Code>
                      </ScrollArea>
                    )}
                  </Paper>
                </Grid.Col>
              </Grid>
            )}
          </Stack>
        </Tabs.Panel>

        {/* Tab 3: CI/CD & Spring Boot Snippets */}
        <Tabs.Panel value="cicd">
          <Stack gap="sm">
            <Text size="xs" c="dimmed">
              Copy-paste ready commands for running deterministic validation and generation in local CLI, CI pipelines,
              and Spring Boot 4 tests.
            </Text>
            <Tabs defaultValue="cli" variant="pills">
              <Tabs.List mb="sm">
                <Tabs.Tab value="cli">CLI / Podman</Tabs.Tab>
                <Tabs.Tab value="gha">GitHub Actions</Tabs.Tab>
                <Tabs.Tab value="gitlab">GitLab CI</Tabs.Tab>
                <Tabs.Tab value="spring">Spring Boot 4 (@SdgSeed)</Tabs.Tab>
              </Tabs.List>
              <Tabs.Panel value="cli">{renderSnippet(cliSnippet)}</Tabs.Panel>
              <Tabs.Panel value="gha">{renderSnippet(ghaSnippet)}</Tabs.Panel>
              <Tabs.Panel value="gitlab">{renderSnippet(gitlabSnippet)}</Tabs.Panel>
              <Tabs.Panel value="spring">{renderSnippet(springSnippet)}</Tabs.Panel>
            </Tabs>
          </Stack>
        </Tabs.Panel>

        {/* Tab 4: Outbound Signed Webhooks */}
        <Tabs.Panel value="webhooks">
          {activeTab === 'webhooks' && (
            <Suspense
              fallback={
                <Center mih={180}>
                  <Loader size="sm" color="indigo" />
                </Center>
              }
            >
              <WebhooksTab workspace={workspace} canEdit={canEdit} />
            </Suspense>
          )}
        </Tabs.Panel>
      </Tabs>

      <StudioConfirmModal
        opened={restoreConfirmRevNo !== null}
        onClose={() => setRestoreConfirmRevNo(null)}
        onConfirm={() => {
          if (restoreConfirmRevNo !== null) return handleRestore(restoreConfirmRevNo);
        }}
        title={`Restore revision v${restoreConfirmRevNo ?? ''}?`}
        description={
          <Text size="xs" c="dimmed">
            This non-destructively creates a new latest version of <strong>{workspace}</strong> from snapshot{' '}
            <strong>v{restoreConfirmRevNo}</strong>. Your existing history remains intact.
          </Text>
        }
        confirmLabel={`Restore v${restoreConfirmRevNo ?? ''}`}
        confirmColor="indigo"
        loading={restoring}
      />
    </Stack>
  );
}
