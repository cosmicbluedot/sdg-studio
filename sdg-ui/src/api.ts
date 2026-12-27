export { ApiConflictError, buildApiPath } from './api/http';
export type { ParquetColumnSchema, ParquetPreviewResponse } from './api/runsApi';
export type {
  CompileRuleRequest,
  CompileRuleResponse,
  MicroPreviewRequest,
  MicroPreviewResult,
  PlanShardsRequest,
  PreviewViolation,
  ShardAllocation,
  ShardMode,
  ShardPhase,
  ShardPlanResponse,
} from './api/studioFeaturesApi';
export type { WebhookRecord, WebhookTestResult } from './api/vendingAndWebhooksApi';

import { packsApi } from './api/packsApi';
import { projectsApi } from './api/projectsApi';
import { runsApi } from './api/runsApi';
import { securityApi } from './api/securityApi';
import { studioFeaturesApi } from './api/studioFeaturesApi';
import { vendingAndWebhooksApi } from './api/vendingAndWebhooksApi';

export const api = {
  ...securityApi,
  ...projectsApi,
  ...packsApi,
  ...runsApi,
  ...studioFeaturesApi,
  ...vendingAndWebhooksApi,
};
