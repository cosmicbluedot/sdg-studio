from __future__ import annotations

import hashlib
import hmac
import json
import time
from contextlib import contextmanager
from typing import Any, Iterator
from urllib import error, parse, request


class SdgApiError(RuntimeError):
    """Raised when the SDG Studio API returns a non-2xx RFC 9457 ProblemDetail response."""

    def __init__(self, status: int, message: str, problem: dict[str, Any] | None = None) -> None:
        super().__init__(message)
        self.status = status
        self.problem = problem or {}
        self.code = str(self.problem.get("code", f"http_{status}"))
        self.request_id = self.problem.get("requestId")
        self.field_errors: list[dict[str, Any]] = list(self.problem.get("fieldErrors") or [])


class SdgClient:
    """Thin, zero-dependency HTTP client for SDG Studio's canonical `/api/v1/**` API."""

    def __init__(
        self,
        base_url: str,
        *,
        api_key: str | None = None,
        bearer_token: str | None = None,
        timeout: float = 30.0,
    ) -> None:
        self.base_url = base_url.rstrip("/")
        self.api_key = api_key
        self.bearer_token = bearer_token
        self.timeout = timeout

    def _request(
        self,
        method: str,
        path: str,
        payload: dict[str, Any] | None = None,
        *,
        idempotency_key: str | None = None,
    ) -> Any:
        headers = {"Accept": "application/json, application/problem+json"}
        if self.api_key:
            headers["X-SDG-API-Key"] = self.api_key
        elif self.bearer_token:
            headers["Authorization"] = f"Bearer {self.bearer_token}"
        if idempotency_key:
            headers["Idempotency-Key"] = idempotency_key

        data: bytes | None = None
        if payload is not None:
            headers["Content-Type"] = "application/json"
            data = json.dumps(payload).encode("utf-8")

        req = request.Request(f"{self.base_url}{path}", data=data, headers=headers, method=method)
        try:
            with request.urlopen(req, timeout=self.timeout) as resp:
                if resp.status == 204:
                    return None
                raw = resp.read()
                return json.loads(raw.decode("utf-8")) if raw else None
        except error.HTTPError as exc:
            problem: dict[str, Any] | None = None
            try:
                problem = json.loads(exc.read().decode("utf-8"))
            except Exception:
                pass
            detail = (problem or {}).get("detail") or f"{exc.code} {exc.reason}"
            raise SdgApiError(exc.code, str(detail), problem) from exc

    # Projects
    def list_projects(self, *, cursor: str | None = None, limit: int | None = None) -> dict[str, Any]:
        qs = parse.urlencode({k: v for k, v in {"cursor": cursor, "limit": limit}.items() if v is not None})
        return self._request("GET", f"/api/v1/projects{f'?{qs}' if qs else ''}")

    def create_project(
        self, name: str, *, dialect: str = "POSTGRESQL", seed: int | None = None, default_rows: int | None = None
    ) -> dict[str, Any]:
        body: dict[str, Any] = {"name": name, "dialect": dialect}
        if seed is not None:
            body["seed"] = seed
        if default_rows is not None:
            body["defaultRows"] = default_rows
        return self._request("POST", "/api/v1/projects", body)

    def rename_project(self, project: str, new_name: str) -> dict[str, Any]:
        return self._request("PATCH", f"/api/v1/projects/{parse.quote(project, safe='')}", {"name": new_name})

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

    def get_run(self, run_id: str) -> dict[str, Any]:
        return self._request("GET", f"/api/v1/runs/{parse.quote(run_id, safe='')}")

    def cancel_run(self, run_id: str) -> dict[str, Any]:
        return self._request("POST", f"/api/v1/runs/{parse.quote(run_id, safe='')}/cancel")

    def wait_for_run(self, run_id: str, *, poll_seconds: float = 0.5, timeout_seconds: float = 300.0) -> dict[str, Any]:
        deadline = time.monotonic() + timeout_seconds
        while True:
            run = self.get_run(run_id)
            if run.get("status") not in ("PENDING", "RUNNING", "CANCELLING"):
                return run
            if time.monotonic() > deadline:
                raise TimeoutError(f"Timed out waiting for run {run_id}")
            time.sleep(poll_seconds)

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

    def release_lease(self, project: str, lease_id: str, payload: dict[str, Any] | None = None) -> dict[str, Any]:
        return self._request(
            "POST",
            f"/api/v1/projects/{parse.quote(project, safe='')}/leases/{parse.quote(lease_id, safe='')}/release",
            payload or {},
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
