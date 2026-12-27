export type SubsetExecutionMode = 'AUTO' | 'TEMP_TABLE' | 'OUT_OF_CORE';

export interface RunApprovalMetadata {
  approvalRequired?: boolean;
  approvalReason?: string | null;
  requestedByUserId?: string | null;
  approvedBy?: string | null;
  approvedAt?: number | string | null;
  rejectionReason?: string | null;
  artifactsExpired?: boolean;
}

export interface ApprovalPending {
  runId: string;
  workspace: string;
  status: string;
  approvalReason?: string | null;
  requestedByUserId?: string | null;
  triggeredBy?: string | null;
  startedAt: string;
  formats?: string[];
}

export interface ApproveRunRequest {
  comment?: string;
}

export interface RejectRunRequest {
  reason?: string;
}

export interface AuditVerificationResult {
  valid: boolean;
  entriesChecked: number;
  checkpointsVerified?: number;
  latestSeqNo?: number | null;
  latestEntryHash?: string | null;
  firstBrokenSeqNo?: number | null;
  message?: string | null;
  verifiedAt?: string | null;
}

export interface RetentionGcReport {
  dryRun: boolean;
  runsEvaluated: number;
  runsPruned: number;
  filesDeleted: number;
  bytesReclaimed: number;
  prunedRunIds?: string[];
  executedAt?: string | null;
  notes?: string[];
}

export interface RetentionStatus {
  enabled: boolean;
  maxAgeDays: number;
  maxRunsPerProject: number;
  maxArtifactBytesPerProject: number;
  dryRun: boolean;
  cron: string;
  lastRunAt?: string | null;
  lastReport?: RetentionGcReport | null;
}

export interface ProjectQuotaUsage {
  project: string;
  activeRuns: number;
  limit: number;
}

export interface ConcurrencyQuotaStatus {
  project?: string | null;
  projectActiveRuns?: number;
  maxActiveRunsPerProject: number;
  clusterActiveRuns: number;
  maxClusterActiveRuns: number;
  projects?: ProjectQuotaUsage[];
}

export interface KmsStatus {
  provider: string;
  activeKeyId?: string | null;
  signingAlgorithm?: string | null;
  keyringEnabled?: boolean;
  activeSecretKid?: string | null;
  totalKeys?: number;
  retiredVerifyKeys?: number;
  dynamicCredentialsEnabled?: boolean;
  vaultAddr?: string | null;
  awsRegion?: string | null;
}

export interface CopyMaskResumeFields {
  executionMode?: SubsetExecutionMode;
  resume?: boolean;
  resumeRunId?: string;
  incrementalColumn?: string;
  since?: string;
  requireApproval?: boolean;
  approvalReason?: string;
  queryTimeoutSeconds?: number;
}
