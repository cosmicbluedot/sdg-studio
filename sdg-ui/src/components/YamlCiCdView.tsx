import {
  Badge,
  Button,
  Card,
  Code,
  CopyButton,
  Group,
  Stack,
  Tabs,
  Text,
  Textarea,
  Title,
} from '@mantine/core';
import { Check, Copy, Download, RotateCcw } from 'lucide-react';

interface YamlCiCdViewProps {
  workspace: string;
  seed: number;
  yamlText: string;
  isYamlDirty: boolean;
  canEdit?: boolean;
  onYamlChange: (val: string) => void;
  onRevertYaml: () => void;
  onSaveYaml: () => void;
}

export function YamlCiCdView({
  workspace,
  seed,
  yamlText,
  isYamlDirty,
  canEdit = true,
  onYamlChange,
  onRevertYaml,
  onSaveYaml,
}: YamlCiCdViewProps) {
  const cliSnippet = `# 1. Validate rules against schema in CI:\npodman run --rm -v ./workspaces:/app/workspaces sdg-cli validate \\\n  -p /app/workspaces/${workspace}/sdg-project.yaml\n\n# 2. Generate deterministic synthetic data:\npodman run --rm -v ./workspaces:/app/workspaces -v ./output:/app/output sdg-cli generate \\\n  -p /app/workspaces/${workspace}/sdg-project.yaml \\\n  -f SQL,CSV,PARQUET -o /app/output --seed ${seed}`;

  const ghaSnippet = `name: Seed Synthetic Test Data (${workspace})\non: [pull_request]\njobs:\n  seed-and-test:\n    runs-on: ubuntu-latest\n    steps:\n      - uses: actions/checkout@v4\n      - name: Validate SDG rules\n        run: |\n          docker run --rm -v "$PWD/workspaces:/app/workspaces" sdg-cli:local \\\n            validate -p /app/workspaces/${workspace}/sdg-project.yaml\n      - name: Generate deterministic SQL scripts\n        run: |\n          docker run --rm -v "$PWD/workspaces:/app/workspaces" -v "$PWD/output:/app/output" sdg-cli:local \\\n            generate -p /app/workspaces/${workspace}/sdg-project.yaml -f SQL -o /app/output --seed ${seed}`;

  const gitlabSnippet = `seed_test_data:\n  stage: test\n  image: sdg-cli:local\n  script:\n    - java -jar /app/sdg-cli.jar validate -p workspaces/${workspace}/sdg-project.yaml\n    - java -jar /app/sdg-cli.jar generate -p workspaces/${workspace}/sdg-project.yaml -f SQL -o output --seed ${seed}\n  artifacts:\n    paths:\n      - output/`;

  const springSnippet = `// Add dependency: dev.sdg:sdg-spring-boot-starter:0.1.0-SNAPSHOT\n@SpringBootTest\nclass ${workspace.replace(/[^a-zA-Z0-9]+/g, '_').replace(/^./, (c) => c.toUpperCase())}IntegrationTest {\n\n    @Test\n    @SdgSeed(\n        project = "classpath:sdg/${workspace}/sdg-project.yaml",\n        seed = ${seed}L,\n        rollbackAfter = true\n    )\n    void testsBusinessLogicWithDeterministicData() {\n        // Synthetic rows + parent aggregate rollups are already committed!\n        // Surgical PK-manifest rollback cleans them up automatically after this test.\n    }\n}`;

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

  return (
    <Stack gap="md">
      <Card withBorder shadow="xs" padding="md">
        <Group justify="space-between" align="flex-start" mb="sm" wrap="nowrap" gap="md">
          <div style={{ flex: 1, minWidth: 0 }}>
            <Group gap="xs">
              <Title order={5}>Project Specification (sdg-project.yaml)</Title>
              {isYamlDirty && (
                <Badge color="orange" variant="light" size="xs">
                  Unsaved changes
                </Badge>
              )}
            </Group>
            <Text size="xs" c="dimmed">
              Version-control this file in Git so your Web UI, CLI, Spring Boot tests, and CI/CD pipelines stay 100% in sync.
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
            {canEdit && (
              <>
                <Button size="xs" variant="default" leftSection={<RotateCcw size={13} />} disabled={!isYamlDirty} onClick={onRevertYaml}>
                  Revert
                </Button>
                <Button size="xs" disabled={!isYamlDirty} onClick={onSaveYaml}>
                  Save YAML
                </Button>
              </>
            )}
          </Group>
        </Group>
        <Textarea
          autosize
          minRows={16}
          maxRows={28}
          readOnly={!canEdit}
          className="sdg-code-editor"
          value={yamlText}
          onChange={(e) => canEdit && onYamlChange(e.currentTarget.value)}
        />
      </Card>

      <Card withBorder shadow="xs" padding="md">
        <Title order={5} mb="xs">
          Ready-to-Copy CLI, CI/CD &amp; Spring Boot 4 Snippets
        </Title>
        <Tabs defaultValue="cli">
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
      </Card>
    </Stack>
  );
}
