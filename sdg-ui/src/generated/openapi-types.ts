/* eslint-disable */
// AUTO-GENERATED from sdg-ui/openapi/platform-openapi.json by scripts/generate-openapi-types.mjs
// Do not edit by hand — run `npm run gen:api-types` after changing PlatformOpenApiBuilder.java.

export const OPENAPI_SPEC_VERSION = '3.1.0' as const;
export const OPENAPI_API_VERSION = '1.0.0' as const;
export const OPENAPI_SCHEMA_COUNT = 26 as const;

export interface CursorPage<T = Record<string, unknown>> {
  data: T[];
  hasMore: boolean;
  nextCursor: string | null;
  total: number;
}

/** RFC 9457 error payload (application/problem+json) */
export interface ProblemDetail {
  code?: string;
  detail?: string;
  fieldErrors?: {
    field?: string;
    message?: string;
  }[];
  requestId?: string;
  status?: number;
  title?: string;
  type?: string;
}

/** Enabled server-side named secret reference backends (zero secret values returned) */
export interface SecretProvidersResponse {
  allowedEnvPrefixes?: string[];
  awsSecretsEnabled?: boolean;
  envEnabled?: boolean;
  examples?: string[];
  fileEnabled?: boolean;
  filesBaseDir?: string;
  vaultEnabled?: boolean;
}

export interface ApiSchemas {
  CheckoutRequest: {
    format?: string;
    holder?: string;
    targetJdbc?: Record<string, unknown>;
    ttlSeconds?: number;
  };
  CheckoutResponse: {
    format: string;
    formattedText?: string | null;
    lease: ApiSchemas['LeaseView'];
    qualityPassed: boolean;
    replayedFromIdempotencyKey?: boolean;
    servedFromPool: boolean;
  };
  CloneProjectRequest: {
    targetName: string;
  };
  ComplianceAttestation: {
    attestationId: string;
    generatedAt?: string;
    integrityAlgorithm: string;
    integrityDigest: string;
    kind: string;
    projectName: string;
    zeroPiiGuaranteed?: boolean;
  };
  CopyMaskStartRequest: {
    fkMode?: string;
    formats?: string[];
    seed?: number;
    sourceDataSourceId?: string;
    sourceJdbcUrl: string;
    sourcePassword?: string;
    sourceUsername?: string;
    targetJdbcUrl?: string;
    targetPassword?: string;
    targetUsername?: string;
  };
  CreateProjectRequest: {
    defaultRows?: number;
    dialect?: string;
    name: string;
    seed?: number;
  };
  CreateScenarioRequest: {
    autoReplenish?: boolean;
    defaultTtlSeconds?: number;
    description?: string | null;
    displayName: string;
    includeChildren?: boolean;
    outputFormat?: string;
    poolTargetSize?: number;
    rowsPerTable?: number;
    slug?: string;
    subsetTables?: string[];
  };
  CreateWebhookRequest: {
    enabled?: boolean;
    events: string[];
    signingSecret?: string;
    targetUrl: string;
  };
  CursorPage: CursorPage;
  LeaseView: {
    expiresAt?: string | null;
    holder?: string | null;
    leaseId: string;
    projectName: string;
    scenarioId?: string;
    scenarioSlug: string;
    seed: number;
    status: string;
  };
  ProblemDetail: ProblemDetail;
  ProjectSummary: {
    dataSourceCount?: number;
    ddlFileCount?: number;
    dialect: string;
    myPermissions?: string[];
    myRole?: string;
    name: string;
    sample?: boolean;
    seed: number;
    tableCount: number;
    version?: number;
  };
  ReleaseLeaseRequest: {
    burn?: boolean;
    skipRollback?: boolean;
    targetJdbc?: Record<string, unknown>;
  };
  ReleaseResponse: {
    lease: ApiSchemas['LeaseView'];
    message: string;
    rolledBackRows: number;
  };
  RenameProjectRequest: {
    name: string;
  };
  RollbackRequest: {
    chunkSize?: number;
    jdbcUrl?: string;
    password?: string;
    username?: string;
  };
  RollbackResult: {
    deletedByTable?: Record<string, unknown>;
    runId: string;
    totalDeleted: number;
  };
  RunStatus: {
    currentTable?: string | null;
    error?: string | null;
    finishedAt?: string | null;
    formats?: string[];
    rowsEmitted: number;
    runId: string;
    startedAt: string;
    status: string;
    triggeredBy?: string;
    workspace: string;
  };
  SecretProvidersResponse: SecretProvidersResponse;
  StartRunRequest: {
    allowProdOverride?: boolean;
    bulkLoadMode?: string;
    formats?: string[];
    includeChildTables?: boolean;
    jdbcUrl?: string;
    loadMode?: string;
    password?: string;
    seedOverride?: number;
    subsetTables?: string[];
    username?: string;
  };
  VendRefillResponse: {
    added: number;
    counts?: Record<string, unknown>;
    scenarioSlug: string;
  };
  VendRequest: {
    format?: string;
    includeChildTables?: boolean;
    rowsPerTable?: number;
    seed?: number;
    subsetTables?: string[];
  };
  VendResponse: {
    durationMs?: number;
    format: string;
    formattedText?: string | null;
    qualityPassed: boolean;
    replayedFromIdempotencyKey?: boolean;
    rowCounts?: Record<string, unknown>;
    seed: number;
    truncated?: boolean;
    vendId: string;
    workspace: string;
  };
  VendScenarioSummary: {
    counts: {
      available?: number;
      checkedOut?: number;
      consumed?: number;
      expiredPendingRollback?: number;
    };
    scenario: Record<string, unknown>;
  };
  WebhookTestResult: {
    delivered: boolean;
    deliveryId: string;
    durationMs: number;
    error?: string | null;
    statusCode: number;
    webhookId: string;
  };
  WebhookView: {
    createdAt?: string;
    createdBy?: string;
    enabled: boolean;
    events: string[];
    projectName: string;
    signingSecret?: string;
    targetUrl: string;
    updatedAt?: string;
    webhookId: string;
  };
}

export type OpenApiSchema<K extends keyof ApiSchemas> = ApiSchemas[K];

export interface ApiPaths {
  '/api/v1/projects': {
    get: {
      queryParams?: { cursor?: string; limit?: number };
      responses: {
        200: ApiSchemas['CursorPage'];
      };
    };
    post: {
      requestBody: ApiSchemas['CreateProjectRequest'];
      responses: {
        201: ApiSchemas['ProjectSummary'];
        422: ApiSchemas['ProblemDetail'];
      };
    };
  };
  '/api/v1/projects/{project}': {
    delete: {
      pathParams: { project: string };
      responses: {
        204: undefined;
      };
    };
    get: {
      pathParams: { project: string };
      responses: {
        200: ApiSchemas['ProjectSummary'];
        404: ApiSchemas['ProblemDetail'];
      };
    };
    patch: {
      pathParams: { project: string };
      requestBody: ApiSchemas['RenameProjectRequest'];
      responses: {
        200: ApiSchemas['ProjectSummary'];
        422: ApiSchemas['ProblemDetail'];
      };
    };
  };
  '/api/v1/projects/{project}/clone': {
    post: {
      pathParams: { project: string };
      requestBody: ApiSchemas['CloneProjectRequest'];
      responses: {
        201: ApiSchemas['ProjectSummary'];
        422: ApiSchemas['ProblemDetail'];
      };
    };
  };
  '/api/v1/projects/{project}/config': {
    get: {
      pathParams: { project: string };
      responses: {
        200: Record<string, unknown>;
      };
    };
    put: {
      pathParams: { project: string };
      requestBody: Record<string, unknown>;
      responses: {
        200: Record<string, unknown>;
        409: ApiSchemas['ProblemDetail'];
      };
    };
  };
  '/api/v1/projects/{project}/copy-mask': {
    post: {
      pathParams: { project: string };
      requestBody: ApiSchemas['CopyMaskStartRequest'];
      responses: {
        202: ApiSchemas['RunStatus'];
      };
    };
  };
  '/api/v1/projects/{project}/leases': {
    get: {
      pathParams: { project: string };
      queryParams?: { cursor?: string; limit?: number };
      responses: {
        200: ApiSchemas['CursorPage'];
      };
    };
  };
  '/api/v1/projects/{project}/leases/{leaseId}/release': {
    post: {
      pathParams: { project: string; leaseId: string };
      requestBody: ApiSchemas['ReleaseLeaseRequest'];
      responses: {
        200: ApiSchemas['ReleaseResponse'];
      };
    };
  };
  '/api/v1/projects/{project}/leases/{leaseId}/renew': {
    post: {
      pathParams: { project: string; leaseId: string };
      requestBody: {
        ttlSeconds?: number;
      };
      responses: {
        200: ApiSchemas['LeaseView'];
      };
    };
  };
  '/api/v1/projects/{project}/profile/attestation': {
    post: {
      pathParams: { project: string };
      requestBody: Record<string, unknown>;
      responses: {
        200: ApiSchemas['ComplianceAttestation'];
      };
    };
  };
  '/api/v1/projects/{project}/revisions': {
    get: {
      pathParams: { project: string };
      queryParams?: { cursor?: string; limit?: number };
      responses: {
        200: ApiSchemas['CursorPage'];
      };
    };
  };
  '/api/v1/projects/{project}/revisions/{revNo}/restore': {
    post: {
      pathParams: { project: string; revNo: string };
      responses: {
        200: Record<string, unknown>;
      };
    };
  };
  '/api/v1/projects/{project}/runs': {
    get: {
      pathParams: { project: string };
      queryParams?: { cursor?: string; limit?: number };
      responses: {
        200: ApiSchemas['CursorPage'];
      };
    };
    post: {
      pathParams: { project: string };
      requestBody: ApiSchemas['StartRunRequest'];
      responses: {
        202: ApiSchemas['RunStatus'];
        409: ApiSchemas['ProblemDetail'];
        429: ApiSchemas['ProblemDetail'];
      };
    };
  };
  '/api/v1/projects/{project}/scenarios': {
    get: {
      pathParams: { project: string };
      responses: {
        200: ApiSchemas['VendScenarioSummary'][];
      };
    };
    post: {
      pathParams: { project: string };
      requestBody: ApiSchemas['CreateScenarioRequest'];
      responses: {
        201: ApiSchemas['VendScenarioSummary'];
        422: ApiSchemas['ProblemDetail'];
      };
    };
  };
  '/api/v1/projects/{project}/scenarios/{slug}': {
    delete: {
      pathParams: { project: string; slug: string };
      responses: {
        204: undefined;
      };
    };
    put: {
      pathParams: { project: string; slug: string };
      requestBody: ApiSchemas['CreateScenarioRequest'];
      responses: {
        200: ApiSchemas['VendScenarioSummary'];
      };
    };
  };
  '/api/v1/projects/{project}/scenarios/{slug}/checkout': {
    post: {
      pathParams: { project: string; slug: string };
      requestBody: ApiSchemas['CheckoutRequest'];
      responses: {
        200: ApiSchemas['CheckoutResponse'];
        409: ApiSchemas['ProblemDetail'];
      };
    };
  };
  '/api/v1/projects/{project}/scenarios/{slug}/refill': {
    post: {
      pathParams: { project: string; slug: string };
      requestBody: {
        count?: number;
      };
      responses: {
        200: ApiSchemas['VendRefillResponse'];
      };
    };
  };
  '/api/v1/projects/{project}/schema': {
    get: {
      pathParams: { project: string };
      responses: {
        200: Record<string, unknown>;
      };
    };
  };
  '/api/v1/projects/{project}/vend': {
    post: {
      pathParams: { project: string };
      requestBody: ApiSchemas['VendRequest'];
      responses: {
        200: ApiSchemas['VendResponse'];
      };
    };
  };
  '/api/v1/projects/{project}/webhooks': {
    get: {
      pathParams: { project: string };
      responses: {
        200: ApiSchemas['WebhookView'][];
      };
    };
    post: {
      pathParams: { project: string };
      requestBody: ApiSchemas['CreateWebhookRequest'];
      responses: {
        201: ApiSchemas['WebhookView'];
        422: ApiSchemas['ProblemDetail'];
      };
    };
  };
  '/api/v1/projects/{project}/webhooks/{webhookId}': {
    delete: {
      pathParams: { project: string; webhookId: string };
      responses: {
        204: undefined;
      };
    };
  };
  '/api/v1/projects/{project}/webhooks/{webhookId}/test': {
    post: {
      pathParams: { project: string; webhookId: string };
      responses: {
        200: ApiSchemas['WebhookTestResult'];
      };
    };
  };
  '/api/v1/runs': {
    get: {
      queryParams?: { cursor?: string; limit?: number };
      responses: {
        200: ApiSchemas['CursorPage'];
      };
    };
  };
  '/api/v1/runs/{runId}': {
    get: {
      pathParams: { runId: string };
      responses: {
        200: ApiSchemas['RunStatus'];
        404: ApiSchemas['ProblemDetail'];
      };
    };
  };
  '/api/v1/runs/{runId}/attestation': {
    get: {
      pathParams: { runId: string };
      responses: {
        200: ApiSchemas['ComplianceAttestation'];
      };
    };
  };
  '/api/v1/runs/{runId}/cancel': {
    post: {
      pathParams: { runId: string };
      responses: {
        200: ApiSchemas['RunStatus'];
      };
    };
  };
  '/api/v1/runs/{runId}/download-zip': {
    get: {
      pathParams: { runId: string };
      responses: {
        200: unknown;
      };
    };
  };
  '/api/v1/runs/{runId}/events': {
    get: {
      pathParams: { runId: string };
      responses: {
        200: unknown;
      };
    };
  };
  '/api/v1/runs/{runId}/rollback': {
    post: {
      pathParams: { runId: string };
      requestBody: ApiSchemas['RollbackRequest'];
      responses: {
        200: ApiSchemas['RollbackResult'];
      };
    };
  };
  '/api/v1/secrets/providers': {
    get: {
      responses: {
        200: ApiSchemas['SecretProvidersResponse'];
      };
    };
  };
}

export type ApiPath = keyof ApiPaths;
