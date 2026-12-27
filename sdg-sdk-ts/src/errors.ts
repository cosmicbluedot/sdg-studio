/**
 * Typed error hierarchy and Retry-After parser for the SDG Studio SDK.
 */

export interface FieldError {
  field: string;
  message: string;
  rejectedValue?: unknown;
}

export interface ProblemDetail {
  type?: string;
  title?: string;
  status?: number;
  detail?: string;
  code?: string;
  requestId?: string;
  fieldErrors?: FieldError[];
  currentVersion?: number;
  expectedVersion?: number;
}

/** Base class for all SDG Studio SDK errors. */
export class SdgError extends Error {
  constructor(message: string, options?: ErrorOptions) {
    super(message, options);
    this.name = new.target.name;
    Object.setPrototypeOf(this, new.target.prototype);
  }
}

/** Raised when an HTTP request or run polling exceeds the configured timeout. */
export class SdgTimeoutError extends SdgError {
  readonly timeoutMs?: number;

  constructor(message: string, timeoutMs?: number, options?: ErrorOptions) {
    super(message, options);
    this.timeoutMs = timeoutMs;
  }
}

/** Raised when the SDG Studio API returns a non-2xx RFC 9457 ProblemDetail response. */
export class SdgApiError extends SdgError {
  readonly status: number;
  readonly code: string;
  readonly requestId?: string;
  readonly fieldErrors: FieldError[];
  readonly problem?: ProblemDetail;
  readonly retryAfter?: number;

  constructor(status: number, message: string, problem?: ProblemDetail, retryAfter?: number) {
    super(message);
    this.status = status;
    this.code = problem?.code ?? `http_${status}`;
    this.requestId = problem?.requestId;
    this.fieldErrors = problem?.fieldErrors ?? [];
    this.problem = problem;
    this.retryAfter = retryAfter;
  }
}

/** Raised on HTTP 401 Unauthorized or 403 Forbidden responses. */
export class SdgAuthenticationError extends SdgApiError {}

/** Raised on HTTP 404 Not Found responses. */
export class SdgNotFoundError extends SdgApiError {}

/** Raised on HTTP 400 Bad Request or 422 Unprocessable Entity responses. */
export class SdgValidationError extends SdgApiError {}

/** Raised on HTTP 429 Too Many Requests responses with optional parsed Retry-After (seconds). */
export class SdgRateLimitError extends SdgApiError {
  constructor(status: number, message: string, problem?: ProblemDetail, retryAfter?: number) {
    super(status, message, problem, retryAfter);
  }
}

/** Raised on HTTP 5xx server error responses. */
export class SdgServerError extends SdgApiError {}

export function buildApiError(
  status: number,
  message: string,
  problem?: ProblemDetail,
  retryAfter?: number
): SdgApiError {
  if (status === 401 || status === 403) {
    return new SdgAuthenticationError(status, message, problem, retryAfter);
  }
  if (status === 404) {
    return new SdgNotFoundError(status, message, problem, retryAfter);
  }
  if (status === 400 || status === 422) {
    return new SdgValidationError(status, message, problem, retryAfter);
  }
  if (status === 429) {
    return new SdgRateLimitError(status, message, problem, retryAfter);
  }
  if (status >= 500 && status <= 599) {
    return new SdgServerError(status, message, problem, retryAfter);
  }
  return new SdgApiError(status, message, problem, retryAfter);
}

/** Parses a standard HTTP Retry-After header (delta-seconds or HTTP-date) into non-negative seconds. */
export function parseRetryAfterSeconds(headerValue: string | null | undefined, nowMs = Date.now()): number | undefined {
  if (!headerValue) return undefined;
  const trimmed = headerValue.trim();
  if (!trimmed) return undefined;
  if (/^\d+(?:\.\d+)?$/.test(trimmed)) {
    const secs = Number(trimmed);
    return Number.isFinite(secs) && secs >= 0 ? secs : undefined;
  }
  const parsedDate = Date.parse(trimmed);
  if (!Number.isNaN(parsedDate)) {
    return Math.max(0, (parsedDate - nowMs) / 1000);
  }
  return undefined;
}
