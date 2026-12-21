from __future__ import annotations

import hashlib
import hmac
import json
import socket
import time
from contextlib import contextmanager
from datetime import datetime, timezone
from email.utils import parsedate_to_datetime
from typing import Any, Callable, Iterator
from urllib import error, parse, request


class SdgError(RuntimeError):
    """Base exception for all SDG Studio SDK errors."""


class SdgTimeoutError(SdgError, TimeoutError):
    """Raised when an HTTP request or run wait exceeds the configured timeout."""


class SdgApiError(SdgError):
    """Raised when the SDG Studio API returns a non-2xx RFC 9457 ProblemDetail response."""

    def __init__(
        self,
        status: int,
        message: str,
        problem: dict[str, Any] | None = None,
        *,
        retry_after: float | None = None,
    ) -> None:
        super().__init__(message)
        self.status = status
        self.problem = problem or {}
        self.code = str(self.problem.get("code", f"http_{status}"))
        self.request_id = self.problem.get("requestId")
        self.field_errors: list[dict[str, Any]] = list(self.problem.get("fieldErrors") or [])
        self.retry_after = retry_after


class SdgAuthenticationError(SdgApiError):
    """Raised on HTTP 401 Unauthorized or 403 Forbidden responses."""


class SdgNotFoundError(SdgApiError):
    """Raised on HTTP 404 Not Found responses."""


class SdgValidationError(SdgApiError):
    """Raised on HTTP 400 Bad Request or 422 Unprocessable Entity responses."""


class SdgRateLimitError(SdgApiError):
    """Raised on HTTP 429 Too Many Requests responses with parsed `retry_after` (seconds)."""


class SdgServerError(SdgApiError):
    """Raised on HTTP 5xx server error responses."""


_RETRYABLE_STATUSES = frozenset({429, 502, 503, 504})
_IDEMPOTENT_METHODS = frozenset({"GET", "HEAD", "OPTIONS", "PUT", "DELETE"})

SDK_ENDPOINT_CONTRACTS: tuple[tuple[str, str], ...] = (
    ("GET", "/api/v1/projects"),
    ("GET", "/api/v1/projects/{project}"),
    ("POST", "/api/v1/projects"),
    ("PATCH", "/api/v1/projects/{project}"),
    ("POST", "/api/v1/projects/{project}/clone"),
    ("DELETE", "/api/v1/projects/{project}"),
    ("POST", "/api/v1/projects/{project}/runs"),
    ("GET", "/api/v1/projects/{project}/runs"),
    ("GET", "/api/v1/runs/{runId}"),
    ("POST", "/api/v1/runs/{runId}/cancel"),
    ("POST", "/api/v1/runs/{runId}/rollback"),
    ("POST", "/api/v1/projects/{project}/vend"),
    ("POST", "/api/v1/projects/{project}/scenarios/{slug}/checkout"),
    ("POST", "/api/v1/projects/{project}/leases/{leaseId}/renew"),
    ("POST", "/api/v1/projects/{project}/leases/{leaseId}/release"),
    ("GET", "/api/v1/projects/{project}/leases"),
    ("GET", "/api/v1/projects/{project}/webhooks"),
    ("POST", "/api/v1/projects/{project}/webhooks"),
    ("DELETE", "/api/v1/projects/{project}/webhooks/{webhookId}"),
    ("POST", "/api/v1/projects/{project}/webhooks/{webhookId}/test"),
    ("GET", "/api/v1/secrets/providers"),
)


def parse_retry_after(header_value: str | None, *, now_epoch: float | None = None) -> float | None:
    """Parses an HTTP Retry-After header (delta-seconds or HTTP-date) into non-negative seconds."""
    if not header_value:
        return None
    trimmed = header_value.strip()
    if not trimmed:
        return None
    try:
        secs = float(trimmed)
        return secs if secs >= 0.0 else None
    except ValueError:
        pass
    try:
        dt = parsedate_to_datetime(trimmed)
        if dt.tzinfo is None:
            dt = dt.replace(tzinfo=timezone.utc)
        now_ts = time.time() if now_epoch is None else now_epoch
        return max(0.0, dt.timestamp() - now_ts)
    except (TypeError, ValueError, OverflowError):
        return None


def _build_api_error(
    status: int,
    message: str,
    problem: dict[str, Any] | None = None,
    retry_after: float | None = None,
) -> SdgApiError:
    if status in (401, 403):
        return SdgAuthenticationError(status, message, problem, retry_after=retry_after)
    if status == 404:
        return SdgNotFoundError(status, message, problem, retry_after=retry_after)
    if status in (400, 422):
        return SdgValidationError(status, message, problem, retry_after=retry_after)
    if status == 429:
        return SdgRateLimitError(status, message, problem, retry_after=retry_after)
    if 500 <= status <= 599:
        return SdgServerError(status, message, problem, retry_after=retry_after)
    return SdgApiError(status, message, problem, retry_after=retry_after)


class SdgClient:
    """Thin, zero-dependency HTTP client for SDG Studio's canonical `/api/v1/**` API."""

    def __init__(
        self,
        base_url: str,
        *,
        api_key: str | None = None,
        bearer_token: str | None = None,
        timeout: float = 30.0,
        max_retries: int = 2,
        retry_base_delay: float = 0.2,
        retry_max_delay: float = 5.0,
        sleep_fn: Callable[[float], None] | None = None,
    ) -> None:
        self.base_url = base_url.rstrip("/")
        self.api_key = api_key
        self.bearer_token = bearer_token
        self.timeout = timeout
        self.max_retries = max(0, max_retries)
        self.retry_base_delay = max(0.0, retry_base_delay)
        self.retry_max_delay = max(0.0, retry_max_delay)
        self._sleep = sleep_fn if sleep_fn is not None else time.sleep

    def _request(
        self,
        method: str,
        path: str,
        payload: dict[str, Any] | None = None,
        *,
        idempotency_key: str | None = None,
        timeout: float | None = None,
    ) -> Any:
        upper_method = method.upper()
        headers = {"Accept": "application/json, application/problem+json"}
        if self.api_key:
            headers["X-SDG-API-Key"] = self.api_key
        elif self.bearer_token:
            headers["Authorization"] = f"Bearer {self.bearer_token}"
        clean_idem = idempotency_key.strip() if idempotency_key else None
        if clean_idem:
            headers["Idempotency-Key"] = clean_idem

        data: bytes | None = None
        if payload is not None:
            headers["Content-Type"] = "application/json"
            data = json.dumps(payload).encode("utf-8")

        can_retry = upper_method in _IDEMPOTENT_METHODS or bool(clean_idem)
        effective_timeout = self.timeout if timeout is None else timeout

        attempt = 0
        while True:
            req = request.Request(f"{self.base_url}{path}", data=data, headers=headers, method=upper_method)
            try:
                with request.urlopen(req, timeout=effective_timeout) as resp:
                    if resp.status == 204:
                        return None
                    raw = resp.read()
                    return json.loads(raw.decode("utf-8")) if raw else None
            except error.HTTPError as exc:
                retry_after = parse_retry_after(exc.headers.get("Retry-After") if exc.headers else None)
                if can_retry and attempt < self.max_retries and exc.code in _RETRYABLE_STATUSES:
                    try:
                        exc.read()
                    except Exception:
                        pass
                    delay = (
                        min(self.retry_max_delay, max(0.0, retry_after))
                        if retry_after is not None
                        else min(self.retry_max_delay, self.retry_base_delay * (2**attempt))
                    )
                    if delay > 0:
                        self._sleep(delay)
                    attempt += 1
                    continue

                problem: dict[str, Any] | None = None
                try:
                    problem = json.loads(exc.read().decode("utf-8"))
                except Exception:
                    pass
                detail = (problem or {}).get("detail") or f"{exc.code} {exc.reason}"
                raise _build_api_error(exc.code, str(detail), problem, retry_after=retry_after) from exc
            except (TimeoutError, socket.timeout) as exc:
                raise SdgTimeoutError(
                    f"Request timed out after {effective_timeout}s: {upper_method} {path}"
                ) from exc
            except error.URLError as exc:
                if isinstance(exc.reason, (TimeoutError, socket.timeout)):
                    raise SdgTimeoutError(
                        f"Request timed out after {effective_timeout}s: {upper_method} {path}"
                    ) from exc
                raise

    # Projects
    def list_projects(self, *, cursor: str | None = None, limit: int | None = None) -> dict[str, Any]:
        qs = parse.urlencode({k: v for k, v in {"cursor": cursor, "limit": limit}.items() if v is not None})
        return self._request("GET", f"/api/v1/projects{f'?{qs}' if qs else ''}")

    def get_project(self, project: str) -> dict[str, Any]:
        return self._request("GET", f"/api/v1/projects/{parse.quote(project, safe='')}")

    def create_project(
        self,
        name: str,
        *,
        dialect: str = "POSTGRESQL",
        seed: int | None = None,
        default_rows: int | None = None,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        body: dict[str, Any] = {"name": name, "dialect": dialect}
        if seed is not None:
            body["seed"] = seed
        if default_rows is not None:
            body["defaultRows"] = default_rows
        return self._request("POST", "/api/v1/projects", body, idempotency_key=idempotency_key)

    def rename_project(self, project: str, new_name: str) -> dict[str, Any]:
        return self._request("PATCH", f"/api/v1/projects/{parse.quote(project, safe='')}", {"name": new_name})

    def clone_project(self, project: str, target_name: str) -> dict[str, Any]:
        return self._request(
            "POST",
            f"/api/v1/projects/{parse.quote(project, safe='')}/clone",
            {"targetName": target_name},
        )

    def delete_project(self, project: str) -> None:
        self._request("DELETE", f"/api/v1/projects/{parse.quote(project, safe='')}")

    # Runs
    def start_run(
        self, project: str, payload: dict[str, Any] | None = None, *, idempotency_key: str | None = None
    ) -> dict[str, Any]:
        return self._request(
            "POST",
            f"/api/v1/projects/{parse.quote(project, safe='')}/runs",
            payload or {},
            idempotency_key=idempotency_key,
        )

    def list_runs(
        self, project: str, *, cursor: str | None = None, limit: int | None = None
    ) -> dict[str, Any]:
        qs = parse.urlencode({k: v for k, v in {"cursor": cursor, "limit": limit}.items() if v is not None})
        return self._request(
            "GET",
            f"/api/v1/projects/{parse.quote(project, safe='')}/runs{f'?{qs}' if qs else ''}",
        )

    def get_run(self, run_id: str) -> dict[str, Any]:
        return self._request("GET", f"/api/v1/runs/{parse.quote(run_id, safe='')}")

    def cancel_run(self, run_id: str) -> dict[str, Any]:
        return self._request("POST", f"/api/v1/runs/{parse.quote(run_id, safe='')}/cancel")

    def rollback_run(self, run_id: str, payload: dict[str, Any]) -> dict[str, Any]:
        return self._request("POST", f"/api/v1/runs/{parse.quote(run_id, safe='')}/rollback", payload)

    def wait_for_run(self, run_id: str, *, poll_seconds: float = 0.5, timeout_seconds: float = 300.0) -> dict[str, Any]:
        deadline = time.monotonic() + timeout_seconds
        while True:
            run = self.get_run(run_id)
            if run.get("status") not in ("PENDING", "RUNNING", "CANCELLING"):
                return run
            if time.monotonic() > deadline:
                raise SdgTimeoutError(f"Timed out waiting for run {run_id}")
            self._sleep(poll_seconds)

    # Vending & TTL-leased pools
    def vend(
        self, project: str, payload: dict[str, Any] | None = None, *, idempotency_key: str | None = None
    ) -> dict[str, Any]:
        return self._request(
            "POST",
            f"/api/v1/projects/{parse.quote(project, safe='')}/vend",
            payload or {},
            idempotency_key=idempotency_key,
        )

    def checkout(
        self,
        project: str,
        scenario: str,
        payload: dict[str, Any] | None = None,
        *,
        idempotency_key: str | None = None,
    ) -> dict[str, Any]:
        return self._request(
            "POST",
            f"/api/v1/projects/{parse.quote(project, safe='')}/scenarios/{parse.quote(scenario, safe='')}/checkout",
            payload or {},
            idempotency_key=idempotency_key,
        )

    def renew_lease(self, project: str, lease_id: str, *, ttl_seconds: int | None = None) -> dict[str, Any]:
        body: dict[str, Any] = {"ttlSeconds": ttl_seconds} if ttl_seconds is not None else {}
        return self._request(
            "POST",
            f"/api/v1/projects/{parse.quote(project, safe='')}/leases/{parse.quote(lease_id, safe='')}/renew",
            body,
        )

    def release_lease(self, project: str, lease_id: str, payload: dict[str, Any] | None = None) -> dict[str, Any]:
        return self._request(
            "POST",
            f"/api/v1/projects/{parse.quote(project, safe='')}/leases/{parse.quote(lease_id, safe='')}/release",
            payload or {},
        )

    def list_leases(
        self,
        project: str,
        *,
        scenario: str | None = None,
        cursor: str | None = None,
        limit: int | None = None,
    ) -> dict[str, Any]:
        qs = parse.urlencode(
            {k: v for k, v in {"scenario": scenario, "cursor": cursor, "limit": limit}.items() if v is not None}
        )
        return self._request(
            "GET",
            f"/api/v1/projects/{parse.quote(project, safe='')}/leases{f'?{qs}' if qs else ''}",
        )

    @contextmanager
    def lease(
        self,
        project: str,
        scenario: str,
        *,
        holder: str | None = None,
        ttl_seconds: int | None = None,
        target_jdbc: dict[str, Any] | None = None,
        burn: bool | None = None,
        skip_rollback: bool | None = None,
        idempotency_key: str | None = None,
    ) -> Iterator[dict[str, Any]]:
        """Context manager that checks out an exclusive scenario lease and releases it on exit."""
        body: dict[str, Any] = {}
        if holder is not None:
            body["holder"] = holder
        if ttl_seconds is not None:
            body["ttlSeconds"] = ttl_seconds
        if target_jdbc is not None:
            body["targetJdbc"] = target_jdbc
        checked_out = self.checkout(project, scenario, body, idempotency_key=idempotency_key)
        lease_id = checked_out["lease"]["leaseId"]
        try:
            yield checked_out
        finally:
            rel: dict[str, Any] = {}
            if burn is not None:
                rel["burn"] = burn
            if skip_rollback is not None:
                rel["skipRollback"] = skip_rollback
            if target_jdbc is not None:
                rel["targetJdbc"] = target_jdbc
            self.release_lease(project, lease_id, rel)

    # Webhooks
    def list_webhooks(self, project: str) -> list[dict[str, Any]]:
        return self._request("GET", f"/api/v1/projects/{parse.quote(project, safe='')}/webhooks")

    def create_webhook(
        self, project: str, target_url: str, events: list[str], *, signing_secret: str | None = None
    ) -> dict[str, Any]:
        body: dict[str, Any] = {"targetUrl": target_url, "events": events}
        if signing_secret is not None:
            body["signingSecret"] = signing_secret
        return self._request("POST", f"/api/v1/projects/{parse.quote(project, safe='')}/webhooks", body)

    def delete_webhook(self, project: str, webhook_id: str) -> None:
        self._request(
            "DELETE", f"/api/v1/projects/{parse.quote(project, safe='')}/webhooks/{parse.quote(webhook_id, safe='')}"
        )

    def test_webhook(self, project: str, webhook_id: str) -> dict[str, Any]:
        return self._request(
            "POST", f"/api/v1/projects/{parse.quote(project, safe='')}/webhooks/{parse.quote(webhook_id, safe='')}/test"
        )

    # Security / Server-Side Secret Providers
    def get_secret_providers(self) -> dict[str, Any]:
        """Lists enabled server-side secret reference backends (zero secret values returned)."""
        return self._request("GET", "/api/v1/secrets/providers")


def verify_webhook_signature(
    signing_secret: str,
    timestamp_header: str,
    raw_body: str | bytes,
    signature_header: str,
) -> bool:
    """Verifies an outbound SDG Studio `X-SDG-Signature: sha256=<hex>` webhook header."""
    if not signing_secret or not timestamp_header or not signature_header.startswith("sha256="):
        return False
    provided = signature_header[len("sha256=") :].strip().lower()
    if len(provided) != 64:
        return False
    body_bytes = raw_body.encode("utf-8") if isinstance(raw_body, str) else raw_body
    payload = f"{timestamp_header}.".encode("utf-8") + body_bytes
    expected = hmac.new(signing_secret.encode("utf-8"), payload, hashlib.sha256).hexdigest()
    return hmac.compare_digest(expected, provided)
