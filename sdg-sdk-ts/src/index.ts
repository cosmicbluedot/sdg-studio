/**
 * Zero-dependency typed TypeScript client for the SDG Studio Platform API v1.
 * Compatible with Node 18+, Deno, Bun, and modern browsers using the standard Fetch API.
 */

export {
  SdgApiError,
  SdgAuthenticationError,
  SdgError,
  SdgNotFoundError,
  SdgRateLimitError,
  SdgServerError,
  SdgTimeoutError,
  SdgValidationError,
  parseRetryAfterSeconds,
  type FieldError,
  type ProblemDetail,
} from './errors.js';

export {
  SDK_ENDPOINT_CONTRACTS,
  type CheckoutResponse,
  type CursorPage,
  type EndpointContract,
  type LeaseView,
  type ProjectSummary,
  type RequestOptions,
  type RunStatus,
  type SdgClientOptions,
  type SecretProvidersResponse,
  type VendResponse,
  type WebhookView,
} from './types.js';

export { verifyWebhookSignature } from './webhook.js';
export { SdgClient } from './client.js';
