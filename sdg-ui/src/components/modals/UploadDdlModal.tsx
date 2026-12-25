import '@mantine/dropzone/styles.css';
import { Button, Group, Stack, Text, Textarea, TextInput } from '@mantine/core';
import { Dropzone } from '@mantine/dropzone';
import { Upload } from 'lucide-react';
import { StudioDrawer } from '../ui';

interface UploadDdlModalProps {
  opened: boolean;
  targetDs?: string;
  pasteName: string;
  pasteSql: string;
  onClose: () => void;
  onDropFiles: (files: File[]) => void;
  onPasteNameChange: (val: string) => void;
  onPasteSqlChange: (val: string) => void;
  onPasteSubmit: () => void;
}

/**
 * Lazy-loaded DDL upload & paste drawer so `@mantine/dropzone` (~65 kB) is deferred until opened.
 */
export function UploadDdlModal({
  opened,
  targetDs,
  pasteName,
  pasteSql,
  onClose,
  onDropFiles,
  onPasteNameChange,
  onPasteSqlChange,
  onPasteSubmit,
}: UploadDdlModalProps) {
  return (
    <StudioDrawer
      opened={opened}
      onClose={onClose}
      tier="narrow"
      title={`Upload or Paste SQL DDL${targetDs ? ` (${targetDs})` : ''}`}
      icon={<Upload size={16} aria-hidden="true" />}
      footer={
        <>
          <Button size="xs" variant="default" onClick={onClose}>
            Cancel
          </Button>
          <Button size="xs" color="indigo" onClick={onPasteSubmit} disabled={!pasteSql.trim()}>
            Parse &amp; Save DDL
          </Button>
        </>
      }
    >
      <Stack gap="md">
        <Dropzone onDrop={onDropFiles} accept={['text/plain', '.sql']}>
          <Group justify="center" gap="md" mih={90} style={{ pointerEvents: 'none' }}>
            <Upload size={26} />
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
          label="Or paste DDL as filename"
          value={pasteName}
          onChange={(e) => onPasteNameChange(e.currentTarget.value)}
        />
        <Textarea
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
