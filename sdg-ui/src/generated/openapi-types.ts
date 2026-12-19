/* eslint-disable */
// AUTO-GENERATED from sdg-ui/openapi/platform-openapi.json by scripts/generate-openapi-types.mjs
// Do not edit by hand — run `npm run gen:api-types` after changing PlatformOpenApiBuilder.java.

export const OPENAPI_SPEC_VERSION = '3.1.0' as const;
export const OPENAPI_API_VERSION = '1.0.0' as const;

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
  CursorPage: CursorPage;
  ProblemDetail: ProblemDetail;
  SecretProvidersResponse: SecretProvidersResponse;
}

export interface ApiPaths {
  '/api/v1/projects': {
    get: {
      queryParams?: { cursor?: string; limit?: number };
      responses: {
        200: unknown;
      };
    };
    post: {
      responses: {
        201: unknown;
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
        200: unknown;
        404: ApiSchemas['ProblemDetail'];
      };
    };
    patch: {
      pathParams: { project: string };
      responses: {
        200: unknown;
        422: ApiSchemas['ProblemDetail'];
      };
    };
  };
  '/api/v1/projects/{project}/clone': {
    post: {
      pathParams: { project: string };
      responses: {
        201: unknown;
        422: ApiSchemas['ProblemDetail'];
      };
    };
  };
  '/api/v1/projects/{project}/config': {
    get: {
      pathParams: { project: string };
      responses: {
        200: unknown;
      };
    };
    put: {
      pathParams: { project: string };
      responses: {
        200: unknown;
        409: ApiSchemas['ProblemDetail'];
      };
    };
  };
  '/api/v1/projects/{project}/copy-mask': {
    post: {
      pathParams: { project: string };
      responses: {
        202: unknown;
      };
    };
  };
  '/api/v1/projects/{project}/leases': {
    get: {
      pathParams: { project: string };
      queryParams?: { cursor?: string; limit?: number };
      responses: {
        200: unknown;
      };
    };
  };
  '/api/v1/projects/{project}/leases/{leaseId}/release': {
    post: {
      pathParams: { project: string; leaseId: string };
      responses: {
        200: unknown;
      };
    };
  };
  '/api/v1/projects/{project}/leases/{leaseId}/renew': {
    post: {
      pathParams: { project: string; leaseId: string };
      responses: {
        200: unknown;
      };
    };
  };
  '/api/v1/projects/{project}/profile/attestation': {
    post: {
      pathParams: { project: string };
      responses: {
        200: unknown;
      };
    };
  };
  '/api/v1/projects/{project}/revisions': {
    get: {
      pathParams: { project: string };
      queryParams?: { cursor?: string; limit?: number };
      responses: {
        200: unknown;
      };
    };
  };
  '/api/v1/projects/{project}/revisions/{revNo}/restore': {
    post: {
      pathParams: { project: string; revNo: string };
      responses: {
        200: unknown;
      };
    };
  };
  '/api/v1/projects/{project}/runs': {
    get: {
      pathParams: { project: string };
      queryParams?: { cursor?: string; limit?: number };
      responses: {
        200: unknown;
      };
    };
    post: {
      pathParams: { project: string };
      responses: {
        202: unknown;
        409: ApiSchemas['ProblemDetail'];
        429: ApiSchemas['ProblemDetail'];
      };
    };
  };
  '/api/v1/projects/{project}/scenarios': {
    get: {
      pathParams: { project: string };
      responses: {
        200: unknown;
      };
    };
    post: {
      pathParams: { project: string };
      responses: {
        201: unknown;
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
      responses: {
        200: unknown;
      };
    };
  };
  '/api/v1/projects/{project}/scenarios/{slug}/checkout': {
    post: {
      pathParams: { project: string; slug: string };
      responses: {
        200: unknown;
        409: ApiSchemas['ProblemDetail'];
      };
    };
  };
  '/api/v1/projects/{project}/scenarios/{slug}/refill': {
    post: {
      pathParams: { project: string; slug: string };
      responses: {
        200: unknown;
      };
    };
  };
  '/api/v1/projects/{project}/schema': {
    get: {
      pathParams: { project: string };
      responses: {
        200: unknown;
      };
    };
  };
  '/api/v1/projects/{project}/vend': {
    post: {
      pathParams: { project: string };
      responses: {
        200: unknown;
      };
    };
  };
  '/api/v1/projects/{project}/webhooks': {
    get: {
      pathParams: { project: string };
      responses: {
        200: unknown;
      };
    };
    post: {
      pathParams: { project: string };
      responses: {
        201: unknown;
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
        200: unknown;
      };
    };
  };
  '/api/v1/runs': {
    get: {
      queryParams?: { cursor?: string; limit?: number };
      responses: {
        200: unknown;
      };
    };
  };
  '/api/v1/runs/{runId}': {
    get: {
      pathParams: { runId: string };
      responses: {
        200: unknown;
        404: ApiSchemas['ProblemDetail'];
      };
    };
  };
  '/api/v1/runs/{runId}/attestation': {
    get: {
      pathParams: { runId: string };
      responses: {
        200: unknown;
      };
    };
  };
  '/api/v1/runs/{runId}/cancel': {
    post: {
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
      responses: {
        200: unknown;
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
