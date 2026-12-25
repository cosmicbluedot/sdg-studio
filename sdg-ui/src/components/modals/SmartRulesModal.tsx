import { Alert, Badge, Button, Card, Group, ScrollArea, Stack, Text } from '@mantine/core';
import { Sparkles } from 'lucide-react';
import type { RuleSuggestion } from '../../types';
import { withStableKeys } from '../../utils/listKeys';
import { StudioDrawer } from '../ui';

interface SmartRulesModalProps {
  opened: boolean;
  loading: boolean;
  applying: boolean;
  suggestions: RuleSuggestion[];
  onClose: () => void;
  onApply: () => void;
}

export function SmartRulesModal({ opened, loading, applying, suggestions, onClose, onApply }: SmartRulesModalProps) {
  return (
    <StudioDrawer
      opened={opened}
      onClose={onClose}
      tier="medium"
      title="Auto-Configure Smart Rules"
      icon={<Sparkles size={16} color="var(--mantine-color-indigo-6)" aria-hidden="true" />}
      footer={
        <>
          <Button size="xs" variant="default" onClick={onClose}>
            Cancel
          </Button>
          {suggestions.length > 0 && (
            <Button size="xs" color="indigo" loading={applying} leftSection={<Sparkles size={14} />} onClick={onApply}>
              Apply {suggestions.length} Smart Rule{suggestions.length === 1 ? '' : 's'}
            </Button>
          )}
        </>
      }
    >
      <Stack gap="sm">
        <Text size="sm" c="dimmed">
          SDG analyzed your tables, column names, CHECK/ENUM constraints, and foreign keys. Existing rules you already
          configured will never be overwritten.
        </Text>
        {loading ? (
          <Text size="sm" c="dimmed">
            Analyzing schema...
          </Text>
        ) : suggestions.length === 0 ? (
          <Alert color="teal" title="Already well configured">
            No additional smart rule suggestions found — your tables already have rules for all detected patterns.
          </Alert>
        ) : (
          <ScrollArea.Autosize mah={520}>
            <Stack gap={6}>
              {withStableKeys(suggestions, (s) => `${s.category}|${s.table}|${s.target}|${s.summary}`).map(
                ({ item: s, key }) => (
                  <Card key={key} withBorder padding="xs" radius="sm">
                    <Group justify="space-between" wrap="nowrap" gap="xs">
                      <Stack gap={2} style={{ minWidth: 0 }}>
                        <Group gap={6}>
                          <Badge size="xs" color="teal" variant="light">
                            {s.category}
                          </Badge>
                          <Text size="xs" fw={700} ff="monospace" truncate>
                            {s.table} · {s.target}
                          </Text>
                        </Group>
                        <Text size="xs" c="dimmed">
                          {s.summary}
                        </Text>
                      </Stack>
                    </Group>
                  </Card>
                )
              )}
            </Stack>
          </ScrollArea.Autosize>
        )}
      </Stack>
    </StudioDrawer>
  );
}
