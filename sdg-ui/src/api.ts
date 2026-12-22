export { ApiConflictError, buildApiPath } from './api/http';
export type { WebhookRecord, WebhookTestResult } from './api/vendingAndWebhooksApi';

import { projectsApi } from './api/projectsApi';
import { runsApi } from './api/runsApi';
import { securityApi } from './api/securityApi';
import { studioFeaturesApi } from './api/studioFeaturesApi';
import { vendingAndWebhooksApi } from './api/vendingAndWebhooksApi';

export const api = {
  ...securityApi,
  ...projectsApi,
  ...runsApi,
  ...studioFeaturesApi,
  ...vendingAndWebhooksApi,
};
