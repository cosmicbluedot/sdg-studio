import { Button, Group, Stack, TextInput } from '@mantine/core';
import { previewDynamicDate } from './datePreview';

export interface DateBoundInputProps {
  label: string;
  placeholder: string;
  value: string;
  rawValue: string | undefined;
  presets: { label: string; value: string }[];
  onChange: (next: string) => void;
}

export function DateBoundInput({ label, placeholder, value, rawValue, presets, onChange }: DateBoundInputProps) {
  const prev = previewDynamicDate(value, true);
  return (
    <Stack gap={4}>
      <TextInput
        label={label}
        placeholder={placeholder}
        ff="monospace"
        value={value}
        error={prev && !prev.valid ? prev.text : undefined}
        description={prev?.valid ? `Resolves to → ${prev.text}` : undefined}
        onChange={(e) => onChange(e.currentTarget.value)}
      />
      <Group gap={4} wrap="wrap">
        {presets.map((p) => {
          const active = rawValue === p.value;
          return (
            <Button
              key={p.value}
              size="compact-xs"
              mih={24}
              variant={active ? 'filled' : 'light'}
              color={active ? 'indigo' : 'gray'}
              onClick={() => onChange(p.value)}
            >
              {p.label}
            </Button>
          );
        })}
      </Group>
    </Stack>
  );
}
