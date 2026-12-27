import { MantineProvider } from '@mantine/core';
import { fireEvent, render, screen } from '@testing-library/react';
import { useState } from 'react';
import { describe, expect, it, vi } from 'vitest';
import { CopyMaskResumeOptions } from '../components/copyMask/CopyMaskResumeOptions';
import { CopyMaskStep1Connections } from '../components/copyMask/CopyMaskStep1Connections';
import { DEFAULT_COPY_MASK_RESUME_OPTIONS } from '../components/copyMask/copyMaskPayloadHelper';
import type { CopyMaskResumeFields, MaskingConfig, ProjectConfig } from '../types';

const SAMPLE_CONFIG: ProjectConfig = {
  name: 'orders-mask',
  dialect: 'POSTGRESQL',
  seed: 42,
  defaultRows: 100,
  edgeCaseRate: 0.05,
  chunkCommitSize: 2000,
  ddlFiles: [],
  tables: {},
};

const SAMPLE_MASKING: MaskingConfig = {
  fkMode: 'FK_COHERENT',
  defaultMaxRowsPerTable: 5000,
  batchCommitSize: 2000,
  parallelism: 4,
  tables: {},
};

describe('CopyMaskResumeOptions UI', () => {
  it('edits executionMode, resume toggle + runId, incremental watermark + since, and approval gate', () => {
    const onChange = vi.fn();
    function Harness() {
      const [opts, setOpts] = useState<CopyMaskResumeFields>(DEFAULT_COPY_MASK_RESUME_OPTIONS);
      return (
        <MantineProvider env="test">
          <CopyMaskResumeOptions
            value={opts}
            onChange={(next) => {
              setOpts(next);
              onChange(next);
            }}
          />
        </MantineProvider>
      );
    }

    render(<Harness />);

    expect(screen.getByLabelText('Resume Run ID')).toBeDisabled();
    expect(screen.getByLabelText('Since')).toBeDisabled();

    fireEvent.click(screen.getByRole('textbox', { name: 'Execution Mode' }));
    fireEvent.click(screen.getByRole('option', { name: /OUT_OF_CORE/i }));

    fireEvent.click(screen.getByLabelText('Resume from Failed Run'));
    const resumeIdInput = screen.getByLabelText('Resume Run ID');
    expect(resumeIdInput).toBeEnabled();
    fireEvent.change(resumeIdInput, { target: { value: 'mask-failed-42' } });

    fireEvent.change(screen.getByLabelText('Incremental Watermark Column'), { target: { value: 'updated_at' } });
    const sinceInput = screen.getByLabelText('Since');
    expect(sinceInput).toBeEnabled();
    fireEvent.change(sinceInput, { target: { value: 'AUTO' } });

    fireEvent.click(screen.getByLabelText('Require Approval Gate'));
    fireEvent.change(screen.getByLabelText('Approval Reason'), { target: { value: 'Nightly staging refresh' } });

    const latest = onChange.mock.calls.at(-1)?.[0] as CopyMaskResumeFields;
    expect(latest).toMatchObject({
      executionMode: 'OUT_OF_CORE',
      resume: true,
      resumeRunId: 'mask-failed-42',
      incrementalColumn: 'updated_at',
      since: 'AUTO',
      requireApproval: true,
      approvalReason: 'Nightly staging refresh',
    });
  });

  it('mounts inside CopyMaskStep1Connections before launch', () => {
    render(
      <MantineProvider env="test">
        <CopyMaskStep1Connections
          workspace="orders-mask"
          effectiveSources={[{ id: 'pg', name: 'Source PG', dialect: 'POSTGRESQL', ddlFiles: [] }]}
          scopedTablesForSource={[]}
          config={SAMPLE_CONFIG}
          masking={SAMPLE_MASKING}
          creds={{
            sourceDsId: 'pg',
            sourceUrl: 'jdbc:postgresql://src:5432/db',
            sourceUser: 'u',
            sourcePass: '',
            targetUrl: 'jdbc:postgresql://dst:5432/db',
            targetUser: 'u',
            targetPass: '',
            targetLoadMode: 'APPEND',
          }}
          formats={['JDBC']}
          maskSecret=""
          allowProdOverride={false}
          allowSameDatabase={false}
          bulkLoadMode="AUTO"
          allowLocalInfile={false}
          generateBulkScripts={false}
          resumeOptions={DEFAULT_COPY_MASK_RESUME_OPTIONS}
          testingSource={false}
          testingTarget={false}
          sourceTestMsg={null}
          targetTestMsg={null}
          projectScope={{ hasScope: false, coreIds: new Set(), fkDepIds: new Set() }}
          tableScopeChoice="all"
          unlimitedRows={false}
          activeConnectionDrawer={null}
          onOpenConnectionDrawer={vi.fn()}
          onUpdateCreds={vi.fn()}
          onUpdateMasking={vi.fn()}
          onFormatsChange={vi.fn()}
          onMaskSecretChange={vi.fn()}
          onAllowProdOverrideChange={vi.fn()}
          onAllowSameDatabaseChange={vi.fn()}
          onBulkLoadModeChange={vi.fn()}
          onAllowLocalInfileChange={vi.fn()}
          onGenerateBulkScriptsChange={vi.fn()}
          onResumeOptionsChange={vi.fn()}
          onTableScopeChoiceChange={vi.fn()}
          onTestConnection={vi.fn()}
        />
      </MantineProvider>
    );

    expect(screen.getByText(/Subsetting Engine, Resume & Delta Watermark/i)).toBeVisible();
    expect(screen.getByRole('textbox', { name: 'Execution Mode' })).toBeVisible();
    expect(screen.getByLabelText('Resume from Failed Run')).toBeVisible();
  });
});
