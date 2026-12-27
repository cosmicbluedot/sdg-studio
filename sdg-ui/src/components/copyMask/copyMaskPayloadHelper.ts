import type { CopyMaskResumeFields, SubsetConfig, SubsetExecutionMode } from '../../types';

export const DEFAULT_COPY_MASK_RESUME_OPTIONS: CopyMaskResumeFields = {
  executionMode: 'AUTO',
  resume: false,
  resumeRunId: '',
  incrementalColumn: '',
  since: '',
  requireApproval: false,
  approvalReason: '',
};

export function normalizeExecutionMode(mode?: string | null): SubsetExecutionMode {
  if (mode === 'TEMP_TABLE' || mode === 'OUT_OF_CORE') return mode;
  return 'AUTO';
}

export function applyCopyMaskResumeOptions<T extends { subset?: SubsetConfig | null }>(
  payload: T,
  options?: CopyMaskResumeFields | null
): T & CopyMaskResumeFields {
  if (!options) return payload;
  const executionMode = normalizeExecutionMode(options.executionMode);
  const resume = Boolean(options.resume);
  const resumeRunId = resume ? options.resumeRunId?.trim() || undefined : undefined;
  const incrementalColumn = options.incrementalColumn?.trim() || undefined;
  const since = incrementalColumn ? options.since?.trim() || undefined : undefined;
  const requireApproval = Boolean(options.requireApproval);
  const approvalReason = requireApproval ? options.approvalReason?.trim() || undefined : undefined;
  const queryTimeoutSeconds =
    typeof options.queryTimeoutSeconds === 'number' && Number.isFinite(options.queryTimeoutSeconds)
      ? Math.max(0, Math.floor(options.queryTimeoutSeconds))
      : undefined;

  return {
    ...payload,
    executionMode,
    ...(payload.subset ? { subset: { ...payload.subset, executionMode } } : {}),
    ...(resume ? { resume: true } : {}),
    ...(resumeRunId ? { resumeRunId } : {}),
    ...(incrementalColumn ? { incrementalColumn } : {}),
    ...(since ? { since } : {}),
    ...(requireApproval ? { requireApproval: true } : {}),
    ...(approvalReason ? { approvalReason } : {}),
    ...(queryTimeoutSeconds !== undefined ? { queryTimeoutSeconds } : {}),
  };
}

export function buildResumeCliFlags(options?: CopyMaskResumeFields | null): string[] {
  if (!options) return [];
  const flags: string[] = [];
  const mode = normalizeExecutionMode(options.executionMode);
  if (mode !== 'AUTO') {
    flags.push(`  --execution-mode ${mode} \\`);
  }
  if (options.resume) {
    flags.push('  --resume \\');
    if (options.resumeRunId?.trim()) {
      flags.push(`  --resume-run-id "${options.resumeRunId.trim()}" \\`);
    }
  }
  if (options.incrementalColumn?.trim()) {
    flags.push(`  --incremental-column "${options.incrementalColumn.trim()}" \\`);
    if (options.since?.trim()) {
      flags.push(`  --since "${options.since.trim()}" \\`);
    }
  }
  return flags;
}
