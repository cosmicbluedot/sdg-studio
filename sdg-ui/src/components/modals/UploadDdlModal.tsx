import '@mantine/dropzone/styles.css';
import { Button, Group, SegmentedControl, Stack, Text, Textarea, TextInput } from '@mantine/core';
import { Upload } from 'lucide-react';
import { Dropzone } from '@mantine/dropzone';
import { useState } from 'react';
import { StudioDrawer } from '../ui';

type ImportKind = 'AUTO' | 'SQL_DDL' | 'DBT_MANIFEST' | 'FLYWAY_SQL' | 'LIQUIBASE_CHANGELOG';

const IMPORT_FORMAT_OPTIONS: { value: ImportKind; label: string }[] = [
  { value: 'AUTO', label: 'Auto' },
  { value: 'SQL_DDL', label: 'SQL DDL' },
  { value: 'DBT_MANIFEST', label: 'dbt manifest' },
  { value: 'FLYWAY_SQL', label: 'Flyway SQL' },
  { value: 'LIQUIBASE_CHANGELOG', label: 'Liquibase' },
];

const DEFAULT_FILENAME_BY_KIND: Record<ImportKind, string> = {
  AUTO: 'schema.sql',
  SQL_DDL: 'schema.sql',
  DBT_MANIFEST: 'manifest.json',
  FLYWAY_SQL: 'V1__init.sql',
  LIQUIBASE_CHANGELOG: 'changelog.xml',
};

const PLACEHOLDER_BY_KIND: Record<ImportKind, string> = {
  AUTO: 'CREATE TABLE CORE.MEMBER ( ... );',
  SQL_DDL: 'CREATE TABLE CORE.MEMBER ( ID BIGINT PRIMARY KEY );',
  DBT_MANIFEST: '{ "nodes": { "model.analytics.orders": { "name": "orders", "columns": { ... } } } }',
  FLYWAY_SQL: '-- V1__create_orders.sql\nCREATE TABLE orders ( id BIGINT PRIMARY KEY );',
  LIQUIBASE_CHANGELOG:
    '<databaseChangeLog xmlns="http://www.liquibase.org/xml/ns/dbchangelog">\n  <include file="changelogs/01-users.sql"/>\n</databaseChangeLog>',
};

function hasUnsafeRelativePath(raw: string): boolean {
  const trimmed = raw.trim();
  if (!trimmed) return false;
  if (trimmed.startsWith('/') || trimmed.includes('\\') || /^[A-Za-z]:/.test(trimmed)) return true;
  return trimmed.split('/').some((seg) => seg === '..' || seg === '.');
}

interface UploadDdlModalProps {
  opened: boolean;
  targetDs?: string;
  pasteName: string;
  pasteSql: string;
  submitting?: boolean;
  onClose: () => void;
  onDropFiles: (files: File[], relativePath?: string) => void;
  onPasteNameChange: (val: string) => void;
  onPasteSqlChange: (val: string) => void;
  onPasteSubmit: (relativePath?: string) => void | Promise<void>;
}

/**
 * Lazy-loaded schema upload & paste drawer supporting SQL DDL, dbt manifest.json, Flyway SQL,
 * and Liquibase XML/YAML changelogs (`@mantine/dropzone` is deferred until opened).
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
  const [importKind, setImportKind] = useState<ImportKind>('AUTO');
  const [relativePath, setRelativePath] = useState('');

  const pathInvalid = hasUnsafeRelativePath(relativePath);
  const cleanRelativePath = relativePath.trim().replace(/^\/+|\/+$/g, '') || undefined;

  function handleKindChange(next: ImportKind) {
    setImportKind(next);
    const defaultNames = new Set(Object.values(DEFAULT_FILENAME_BY_KIND));
    if (!pasteName.trim() || defaultNames.has(pasteName.trim()) || pasteName.endsWith('.sql')) {
      onPasteNameChange(DEFAULT_FILENAME_BY_KIND[next]);
    }
  }

  async function handleSubmit() {
    if (pathInvalid) return;
    setLocalSubmitting(true);
    try {
      await onPasteSubmit(cleanRelativePath);
    } finally {
      setLocalSubmitting(false);
    }
  }

  function handleDrop(files: File[]) {
    if (pathInvalid) return;
    setLocalDropping(true);
    try {
      onDropFiles(files, cleanRelativePath);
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
      subtitle="Supports SQL DDL, dbt manifest.json, Flyway V*__*.sql, and Liquibase XML/YAML changelogs."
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
            disabled={!pasteSql.trim() || localDropping || pathInvalid}
            onClick={() => void handleSubmit()}
          >
            Parse &amp; Save DDL
          </Button>
        </>
      }
    >
      <Stack gap="md">
        <Stack gap={4}>
          <Text size="xs" fw={600}>
            Schema Import Format
          </Text>
          <SegmentedControl
            size="xs"
            aria-label="Schema Import Format"
            value={importKind}
            onChange={(v) => handleKindChange(v as ImportKind)}
            data={IMPORT_FORMAT_OPTIONS}
          />
        </Stack>

        <Dropzone
          onDrop={handleDrop}
          loading={localDropping}
          accept={{
            'text/plain': ['.sql'],
            'application/json': ['.json'],
            'application/xml': ['.xml'],
            'text/xml': ['.xml'],
            'application/x-yaml': ['.yaml', '.yml'],
            'text/yaml': ['.yaml', '.yml'],
          }}
        >
          <Group justify="center" gap="md" mih={90} style={{ pointerEvents: 'none' }}>
            <Upload size={26} aria-hidden="true" />
            <div>
              <Text size="sm" fw={600}>
                Drop SQL, dbt manifest.json, Flyway, or Liquibase files
              </Text>
              <Text size="xs" c="dimmed">
                Supports .sql, .json (dbt), .xml, .yaml, .yml across all built-in &amp; plugin dialects
              </Text>
            </div>
          </Group>
        </Dropzone>

        <TextInput
          size="xs"
          label="Relative asset path (optional, for Liquibase includes)"
          placeholder="changelogs/01-users.sql or changelogs"
          description="Preserves subdirectories under ddls/ for Liquibase <include> assets."
          error={pathInvalid ? 'Use a relative path without leading / or .. segments.' : undefined}
          value={relativePath}
          onChange={(e) => setRelativePath(e.currentTarget.value)}
        />

        <TextInput
          size="xs"
          label="Or paste DDL as filename"
          value={pasteName}
          onChange={(e) => onPasteNameChange(e.currentTarget.value)}
        />
        <Textarea
          size="xs"
          label="Schema Definition (SQL / JSON / XML / YAML)"
          minRows={8}
          ff="monospace"
          placeholder={PLACEHOLDER_BY_KIND[importKind]}
          value={pasteSql}
          onChange={(e) => onPasteSqlChange(e.currentTarget.value)}
        />
      </Stack>
    </StudioDrawer>
  );
}
