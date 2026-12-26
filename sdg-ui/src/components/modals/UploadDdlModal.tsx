import '@mantine/dropzone/styles.css';
import { Button, Group, Stack, Text, Textarea, TextInput } from '@mantine/core';
import { Dropzone } from '@mantine/dropzone';
import { Upload } from 'lucide-react';
import { useState } from 'react';
import { StudioDrawer } from '../ui';

interface UploadDdlModalProps {
  opened: boolean;
  targetDs?: string;
  pasteName: string;
  pasteSql: string;
  submitting?: boolean;
  onClose: () => void;
  onDropFiles: (files: File[]) => void;
  onPasteNameChange: (val: string) => void;
  onPasteSqlChange: (val: string) => void;
  onPasteSubmit: () => void | Promise<void>;
}

/**
 * Lazy-loaded DDL upload & paste drawer so `@mantine/dropzone` (~65 kB) is deferred until opened.
 */
export function UploadDdlModal({
  opened,
  targetDs,
  pasteName,
  pasteSql,
  submitting = false,
  onClose,
  onDropFiles,
  onPasteNameChange,
  onPasteSqlChange,
  onPasteSubmit,
}: UploadDdlModalProps) {
  const [localSubmitting, setLocalSubmitting] = useState(false);
  const [localDropping, setLocalDropping] = useState(false);

  async function handleSubmit() {
    setLocalSubmitting(true);
    try {
      await onPasteSubmit();
    } finally {
      setLocalSubmitting(false);
    }
  }

  function handleDrop(files: File[]) {
    setLocalDropping(true);
    try {
      onDropFiles(files);
    } finally {
      setLocalDropping(false);
    }
  }

  const busy = submitting || localSubmitting;

  return (
    <StudioDrawer
      opened={opened}
      onClose={onClose}
      tier="narrow"
      title={`Upload or Paste SQL DDL${targetDs ? ` (${targetDs})` : ''}`}
      icon={<Upload size={16} aria-hidden="true" />}
      footer={
        <>
          <Button size="xs" variant="default" onClick={onClose} disabled={busy || localDropping}>
            Cancel
          </Button>
          <Button
            size="xs"
            color="indigo"
            loading={busy}
            disabled={!pasteSql.trim() || localDropping}
            onClick={() => void handleSubmit()}
          >
            Parse &amp; Save DDL
          </Button>
        </>
      }
    >
      <Stack gap="md">
        <Dropzone onDrop={handleDrop} loading={localDropping} accept={['text/plain', '.sql']}>
          <Group justify="center" gap="md" mih={90} style={{ pointerEvents: 'none' }}>
            <Upload size={26} aria-hidden="true" />
            <div>
              <Text size="sm" fw={600}>
                Drop DBeaver / SQL DDL files here or click to browse
              </Text>
              <Text size="xs" c="dimmed">
                Supports DB2 z/OS, DB2 LUW, SQL Server, PostgreSQL, MySQL, and Oracle DDLs
              </Text>
            </div>
          </Group>
        </Dropzone>

        <TextInput
          size="xs"
          label="Or paste DDL as filename"
          value={pasteName}
          onChange={(e) => onPasteNameChange(e.currentTarget.value)}
        />
        <Textarea
          size="xs"
          label="SQL DDL Statements"
          minRows={8}
          ff="monospace"
          placeholder="CREATE TABLE CORE.MEMBER ( ... );"
          value={pasteSql}
          onChange={(e) => onPasteSqlChange(e.currentTarget.value)}
        />
      </Stack>
    </StudioDrawer>
  );
}
