import { Alert, Badge, Box, Button, Code, Group, Paper, ScrollArea, Stack, Text } from '@mantine/core';
import { AlertTriangle, CheckCircle2, GitCompareArrows, Sparkles } from 'lucide-react';
import { useMemo } from 'react';
import type { CompileRuleResponse } from '../../types';
import { collapseDiffContext, computeLineDiff } from '../../utils/lineDiff';
import { withStableKeys } from '../../utils/listKeys';
import { StudioDrawer } from '../ui';

export interface RuleCompileDiffModalProps {
  opened: boolean;
  prompt: string;
  beforeYaml: string;
  loading: boolean;
  error: string | null;
  result: CompileRuleResponse | null;
  canEdit: boolean;
  onClose: () => void;
  onApplyToDraft: (result: CompileRuleResponse) => void;
}

export function RuleCompileDiffModal({
  opened,
  prompt,
  beforeYaml,
  loading,
  error,
  result,
  canEdit,
  onClose,
  onApplyToDraft,
}: RuleCompileDiffModalProps) {
  const diff = useMemo(() => {
    if (!result) return null;
    const after = result.candidateYaml?.trim() ? result.candidateYaml : result.patchYaml;
    const before = result.candidateYaml?.trim() ? beforeYaml : '';
    const raw = computeLineDiff(before, after);
    if (raw.added === 0 && raw.removed === 0 && result.patchYaml?.trim()) {
      const patchDiff = computeLineDiff('', result.patchYaml);
      return { ...patchDiff, collapsed: collapseDiffContext(patchDiff.lines, 3) };
    }
    return { ...raw, collapsed: collapseDiffContext(raw.lines, 3) };
  }, [beforeYaml, result]);

  const errorIssues = (result?.issues ?? []).filter((i) => i.severity === 'ERROR');
  const warnIssues = (result?.issues ?? []).filter((i) => i.severity === 'WARNING');

  return (
    <StudioDrawer
      opened={opened}
      onClose={onClose}
      tier="wide"
      fillHeight
      title="Compile Rule (/rule) · Visual & YAML Diff"
      icon={<Sparkles size={16} color="var(--mantine-color-indigo-6)" aria-hidden="true" />}
      badge={
        result ? (
          <Group gap={4} wrap="nowrap">
            <Badge size="xs" color={result.matched ? 'teal' : 'orange'} variant="light">
              {result.matched ? result.ruleKind : 'No Match'}
            </Badge>
            {diff && (diff.added > 0 || diff.removed > 0) && (
              <>
                <Badge size="xs" color="teal" variant="outline">
                  +{diff.added}
                </Badge>
                <Badge size="xs" color="red" variant="outline">
                  -{diff.removed}
                </Badge>
              </>
            )}
          </Group>
        ) : null
      }
      footer={
        <>
          <Button size="xs" variant="default" onClick={onClose}>
            Cancel
          </Button>
          <Button
            size="xs"
            color="indigo"
            leftSection={<CheckCircle2 size={13} aria-hidden="true" />}
            disabled={!canEdit || loading || !result?.matched}
            onClick={() => result && onApplyToDraft(result)}
          >
            Apply to Draft
          </Button>
        </>
      }
    >
      <Stack gap="sm" style={{ flex: 1, minHeight: 0 }}>
        <Paper withBorder p="xs" radius="md" style={{ background: 'var(--sdg-surface-subtle)' }}>
          <Text size="10px" fw={700} tt="uppercase" c="dimmed">
            Natural Language Prompt
          </Text>
          <Text size="xs" fw={600} ff="monospace" mt={2}>
            /rule {prompt}
          </Text>
        </Paper>

        {loading && (
          <Text size="xs" c="dimmed" aria-live="polite">
            Compiling rule against project schema and validator...
          </Text>
        )}

        {error && (
          <Alert color="red" icon={<AlertTriangle size={15} />} role="alert">
            {error}
          </Alert>
        )}

        {result && (
          <>
            <Paper withBorder p="sm" radius="md">
              <Stack gap="xs">
                <Group justify="space-between" wrap="wrap" gap="xs">
                  <Group gap={6}>
                    <GitCompareArrows size={14} color="var(--mantine-color-indigo-6)" aria-hidden="true" />
                    <Text size="xs" fw={700}>
                      Visual Rule Summary
                    </Text>
                  </Group>
                  <Group gap={6} wrap="wrap">
                    <Badge size="xs" variant="light" color={result.matched ? 'teal' : 'orange'}>
                      {result.matched ? 'Matched' : 'Unmatched'} · {Math.round(result.confidence * 100)}% confidence
                    </Badge>
                    {result.targetTable && (
                      <Badge size="xs" variant="outline" color="indigo" ff="monospace">
                        {result.targetTable}
                      </Badge>
                    )}
                    {result.targetColumns.map((c) => (
                      <Badge key={c} size="xs" variant="outline" color="gray" ff="monospace">
                        {c}
                      </Badge>
                    ))}
                  </Group>
                </Group>

                <Text size="xs">{result.summary}</Text>

                {result.warnings.length > 0 && (
                  <Alert color="orange" icon={<AlertTriangle size={14} />} title="Compiler Warnings">
                    <Text size="xs">{result.warnings.join(' · ')}</Text>
                  </Alert>
                )}

                {(errorIssues.length > 0 || warnIssues.length > 0) && (
                  <Alert
                    color={errorIssues.length > 0 ? 'red' : 'orange'}
                    icon={<AlertTriangle size={14} />}
                    title={`Schema Validation: ${errorIssues.length} error(s), ${warnIssues.length} warning(s)`}
                  >
                    <Text size="xs">
                      {result.issues
                        .slice(0, 3)
                        .map((i) => i.message)
                        .join(' · ')}
                    </Text>
                  </Alert>
                )}

                {result.patchYaml && (
                  <Box>
                    <Text size="10px" fw={700} tt="uppercase" c="dimmed" mb={4}>
                      YAML Rule Patch
                    </Text>
                    <Code block fz="11px">
                      {result.patchYaml}
                    </Code>
                  </Box>
                )}
              </Stack>
            </Paper>

            {diff && (diff.added > 0 || diff.removed > 0) && (
              <ScrollArea style={{ flex: 1, minHeight: 0 }} type="auto" offsetScrollbars>
                <Box
                  ff="monospace"
                  fz="11.5px"
                  aria-label="YAML diff preview"
                  style={{
                    border: '1px solid var(--sdg-border)',
                    borderRadius: 8,
                    overflow: 'hidden',
                    lineHeight: 1.55,
                  }}
                >
                  {withStableKeys(diff.collapsed, (item) =>
                    item.type === 'hunk'
                      ? `hunk:${item.skipped}`
                      : `${item.type}:${item.oldLine ?? ''}:${item.newLine ?? ''}:${item.text}`
                  ).map(({ item, key }) => {
                    if (item.type === 'hunk') {
                      return (
                        <Box
                          key={key}
                          px="sm"
                          py={2}
                          c="dimmed"
                          style={{
                            background: 'var(--sdg-surface-subtle)',
                            borderTop: '1px solid var(--sdg-border)',
                            borderBottom: '1px solid var(--sdg-border)',
                            fontSize: '10.5px',
                          }}
                        >
                          ··· {item.skipped} unchanged line{item.skipped === 1 ? '' : 's'} ···
                        </Box>
                      );
                    }
                    const bg =
                      item.type === 'add'
                        ? 'var(--mantine-color-teal-light)'
                        : item.type === 'remove'
                          ? 'var(--mantine-color-red-light)'
                          : 'transparent';
                    const prefix = item.type === 'add' ? '+' : item.type === 'remove' ? '−' : ' ';
                    return (
                      <Box key={key} px="xs" style={{ display: 'flex', gap: 10, background: bg, whiteSpace: 'pre' }}>
                        <Text
                          span
                          w={32}
                          ta="right"
                          c="dimmed"
                          fz="10.5px"
                          style={{ userSelect: 'none', flexShrink: 0 }}
                        >
                          {item.oldLine ?? ''}
                        </Text>
                        <Text
                          span
                          w={32}
                          ta="right"
                          c="dimmed"
                          fz="10.5px"
                          style={{ userSelect: 'none', flexShrink: 0 }}
                        >
                          {item.newLine ?? ''}
                        </Text>
                        <Text
                          span
                          w={12}
                          fw={700}
                          c={item.type === 'add' ? 'teal' : item.type === 'remove' ? 'red' : 'dimmed'}
                          style={{ userSelect: 'none', flexShrink: 0 }}
                        >
                          {prefix}
                        </Text>
                        <Text span fz="11.5px">
                          {item.text || ' '}
                        </Text>
                      </Box>
                    );
                  })}
                </Box>
              </ScrollArea>
            )}
          </>
        )}
      </Stack>
    </StudioDrawer>
  );
}
