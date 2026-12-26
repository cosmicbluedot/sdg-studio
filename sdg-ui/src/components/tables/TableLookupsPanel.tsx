import { ActionIcon, Badge, Button, FileButton, Group, Select, Stack, Text, TextInput } from '@mantine/core';
import { notifications } from '@mantine/notifications';
import { Plus, Upload, X } from 'lucide-react';
import { useState } from 'react';
import { api } from '../../api';
import { withStableKeys } from '../../utils/listKeys';
import { type BaseTabProps, RuleListRow } from './tableAdvancedShared';

interface LookupsTabProps extends BaseTabProps {
  workspace: string;
}

export function LookupsTab({ workspace, tableCfg, allColNames, canEdit, onUpdateTableConfig }: LookupsTabProps) {
  const [lookupFile, setLookupFile] = useState('');
  const [lookupHeaders, setLookupHeaders] = useState<string[]>([]);
  const [lookupMapping, setLookupMapping] = useState<Record<string, string>>({});
  const [lookupWeightCol, setLookupWeightCol] = useState<string | null>(null);
  const [lookupMapTableCol, setLookupMapTableCol] = useState<string | null>(null);
  const [lookupMapCsvCol, setLookupMapCsvCol] = useState<string | null>(null);

  const lookupGroups = tableCfg.lookupGroups ?? [];

  async function handleUploadLookupCsv(file: File | null) {
    if (!file) return;
    try {
      const res = await api.uploadSeedFile(workspace, file);
      setLookupFile(res.seedFile);
      const cleanHeaders = Array.from(new Set((res.headers ?? []).map((h) => h.trim()).filter(Boolean)));
      setLookupHeaders(cleanHeaders);
      setLookupMapping({});
      setLookupWeightCol(null);
      setLookupMapTableCol(null);
      setLookupMapCsvCol(null);
      notifications.show({
        title: 'Lookup CSV uploaded',
        message: `${res.seedFile} (${cleanHeaders.length} CSV headers detected — map them to DB columns below)`,
        color: 'teal',
      });
    } catch (e) {
      notifications.show({ title: 'Upload failed', message: String(e), color: 'red' });
    }
  }

  return (
    <Stack gap="sm">
      <Text size="xs" c="dimmed">
        Upload any reference CSV (e.g. <code>offices.csv</code>, <code>plans.csv</code>, or <code>gl_codes.csv</code>)
        to correlate your own columns. CSV headers <strong>do not</strong> need to match your DB column names — pick
        each DB column and the CSV header it should read from below.
      </Text>
      {withStableKeys(lookupGroups, (lg) => `${lg.csvFile}|${JSON.stringify(lg.columnMapping ?? {})}`).map(
        ({ item: lg, key, index: idx }) => (
          <RuleListRow
            key={key}
            canEdit={canEdit}
            removeLabel="Remove lookup CSV group"
            onRemove={() => onUpdateTableConfig({ lookupGroups: lookupGroups.filter((_, i) => i !== idx) })}
          >
            <Group gap="xs" wrap="wrap">
              <Badge size="xs" color="gray" variant="filled">
                {lg.csvFile}
              </Badge>
              <Text size="xs" ff="monospace">
                {Object.entries(lg.columnMapping ?? {})
                  .map(([tcCol, csvHdr]) => `${tcCol} ← ${csvHdr}`)
                  .join(' · ')}
              </Text>
              {lg.weightColumn && (
                <Badge size="xs" color="gray" variant="outline">
                  weight: {lg.weightColumn}
                </Badge>
              )}
            </Group>
          </RuleListRow>
        )
      )}

      {!canEdit ? (
        lookupGroups.length === 0 && (
          <Text size="xs" c="dimmed" fs="italic">
            No custom lookup CSVs configured on this table.
          </Text>
        )
      ) : (
        <>
          <Group align="flex-end" gap="xs" wrap="wrap">
            <TextInput
              size="xs"
              label="Lookup CSV File"
              placeholder="offices.csv"
              w={180}
              value={lookupFile}
              onChange={(e) => setLookupFile(e.currentTarget.value)}
            />
            <FileButton accept=".csv,text/csv" onChange={handleUploadLookupCsv}>
              {(props) => (
                <Button {...props} size="xs" variant="light" leftSection={<Upload size={13} />}>
                  Upload Lookup CSV
                </Button>
              )}
            </FileButton>
            {lookupHeaders.length > 0 && (
              <Select
                size="xs"
                label="Weight Column (opt)"
                w={160}
                clearable
                data={lookupHeaders}
                value={lookupWeightCol}
                onChange={setLookupWeightCol}
              />
            )}
          </Group>

          {lookupFile && (
            <Stack gap={6} p="xs" style={{ border: '1px solid var(--sdg-border)', borderRadius: 8 }}>
              <Group align="flex-end" gap="xs" wrap="wrap">
                <Select
                  size="xs"
                  label="DB Table Column"
                  placeholder="Pick DB column"
                  w={170}
                  data={allColNames}
                  value={lookupMapTableCol}
                  onChange={setLookupMapTableCol}
                />
                {lookupHeaders.length > 0 ? (
                  <Select
                    size="xs"
                    label="CSV Header (from file)"
                    placeholder="Pick CSV header"
                    w={170}
                    data={lookupHeaders}
                    value={lookupMapCsvCol}
                    onChange={setLookupMapCsvCol}
                  />
                ) : (
                  <TextInput
                    size="xs"
                    label="CSV Header (from file)"
                    w={170}
                    placeholder="e.g. OfficeCity"
                    value={lookupMapCsvCol ?? ''}
                    onChange={(e) => setLookupMapCsvCol(e.currentTarget.value)}
                  />
                )}
                <Button
                  size="xs"
                  variant="default"
                  disabled={!lookupMapTableCol || !lookupMapCsvCol}
                  onClick={() => {
                    if (!lookupMapTableCol || !lookupMapCsvCol) return;
                    setLookupMapping((prev) => ({ ...prev, [lookupMapTableCol]: lookupMapCsvCol }));
                    setLookupMapTableCol(null);
                    setLookupMapCsvCol(null);
                  }}
                >
                  Map Column
                </Button>
                <Button
                  size="xs"
                  color="indigo"
                  leftSection={<Plus size={13} />}
                  disabled={Object.keys(lookupMapping).length === 0}
                  onClick={() => {
                    onUpdateTableConfig({
                      lookupGroups: [
                        ...lookupGroups,
                        {
                          csvFile: lookupFile.trim(),
                          columnMapping: lookupMapping,
                          weightColumn: lookupWeightCol || undefined,
                        },
                      ],
                    });
                    setLookupMapping({});
                    setLookupWeightCol(null);
                  }}
                >
                  Save Lookup Group
                </Button>
              </Group>
              {Object.keys(lookupMapping).length > 0 && (
                <Group gap={6} wrap="wrap">
                  {Object.entries(lookupMapping).map(([k, v]) => (
                    <Badge
                      key={k}
                      size="xs"
                      color="gray"
                      variant="light"
                      styles={{ root: { minHeight: 24, paddingInlineEnd: 2 } }}
                      rightSection={
                        <ActionIcon
                          size={24}
                          variant="transparent"
                          color="gray"
                          aria-label={`Remove ${k} mapping`}
                          onClick={() =>
                            setLookupMapping((prev) => {
                              const next = { ...prev };
                              delete next[k];
                              return next;
                            })
                          }
                        >
                          <X size={11} aria-hidden="true" />
                        </ActionIcon>
                      }
                    >
                      {k} ← {v}
                    </Badge>
                  ))}
                </Group>
              )}
            </Stack>
          )}
        </>
      )}
    </Stack>
  );
}
