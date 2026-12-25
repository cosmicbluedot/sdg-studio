import { Button, NumberInput, Select, Stack, Text, TextInput } from '@mantine/core';
import { Filter, Plus } from 'lucide-react';
import { useEffect, useState } from 'react';
import { StudioDrawer } from '../ui';

interface CopyMaskTableOverrideDrawerProps {
  opened: boolean;
  allTableNames: string[];
  initialTable?: string | null;
  initialWhere?: string;
  initialRowLimit?: number | '';
  onSave: (table: string, whereClause: string, rowLimit: number | null) => void;
  onClose: () => void;
}

export function CopyMaskTableOverrideDrawer({
  opened,
  allTableNames,
  initialTable = null,
  initialWhere = '',
  initialRowLimit = '',
  onSave,
  onClose,
}: CopyMaskTableOverrideDrawerProps) {
  const [table, setTable] = useState<string | null>(initialTable);
  const [whereClause, setWhereClause] = useState(initialWhere);
  const [rowLimit, setRowLimit] = useState<number | string>(initialRowLimit);

  useEffect(() => {
    if (opened) {
      setTable(initialTable);
      setWhereClause(initialWhere);
      setRowLimit(initialRowLimit);
    }
  }, [opened, initialTable, initialWhere, initialRowLimit]);

  const canSave = Boolean(table && (whereClause.trim().length > 0 || typeof rowLimit === 'number'));

  function handleSubmit() {
    if (!table) return;
    onSave(table, whereClause.trim(), typeof rowLimit === 'number' && rowLimit >= 0 ? rowLimit : null);
    onClose();
  }

  return (
    <StudioDrawer
      opened={opened}
      onClose={onClose}
      tier="narrow"
      title={initialTable ? 'Edit Table Filter & Cap' : 'Add Table Filter or Row Cap'}
      subtitle="Attach a read-only SQL WHERE filter or per-table row limit without cluttering unscoped tables."
      icon={<Filter size={16} aria-hidden="true" />}
      footer={
        <>
          <Button size="xs" variant="default" onClick={onClose}>
            Cancel
          </Button>
          <Button
            size="xs"
            color="indigo"
            leftSection={<Plus size={13} aria-hidden="true" />}
            disabled={!canSave}
            onClick={handleSubmit}
          >
            Save Override
          </Button>
        </>
      }
    >
      <Stack gap="sm">
        <Select
          size="xs"
          required
          searchable
          maxDropdownHeight={320}
          label="Table"
          placeholder="Search any table in source..."
          data={allTableNames}
          value={table}
          onChange={setTable}
          disabled={Boolean(initialTable)}
        />
        <TextInput
          size="xs"
          label="Read-Only SQL WHERE Filter (optional)"
          description="Sanitized against SQL injection before execution on Source DB"
          placeholder="e.g. STATUS = 'ACTIVE' AND CREATED_AT >= '2026-01-01'"
          ff="monospace"
          value={whereClause}
          onChange={(e) => setWhereClause(e.currentTarget.value)}
        />
        <NumberInput
          size="xs"
          label="Custom Row Limit (optional)"
          description="Overrides global Max Rows / Table for this table (0 = unlimited)"
          placeholder="Leave blank to use default"
          min={0}
          max={10000000}
          value={rowLimit}
          onChange={setRowLimit}
        />
        <Text size="11px" c="dimmed">
          Works seamlessly across schemas with thousands of tables — only tables with active overrides appear in your
          Connections &amp; Scope summary.
        </Text>
      </Stack>
    </StudioDrawer>
  );
}
