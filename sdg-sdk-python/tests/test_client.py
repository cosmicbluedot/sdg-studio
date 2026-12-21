from __future__ import annotations

import hashlib
import hmac
import json
import re
import threading
import time
import unittest
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
from urllib.error import URLError

from sdg_client import (
    SDK_ENDPOINT_CONTRACTS,
    SdgApiError,
    SdgAuthenticationError,
    SdgClient,
    SdgError,
    SdgNotFoundError,
    SdgRateLimitError,
    SdgServerError,
    SdgTimeoutError,
    SdgValidationError,
    parse_retry_after,
    verify_webhook_signature,
)


class _MockApiHandler(BaseHTTPRequestHandler):
    recorded: list[tuple[str, str, dict[str, str], str]] = []
    poll_states: list[str] = []
    scripted_responses: list[tuple[int, dict[str, str], object]] = []

    def log_message(self, format: str, *args: object) -> None:  # noqa: A002
        return

    def _handle(self, method: str) -> None:
        length = int(self.headers.get("Content-Length", "0"))
        body = self.rfile.read(length).decode("utf-8") if length > 0 else ""
        self.recorded.append((method, self.path, dict(self.headers.items()), body))

        if self.scripted_responses:
            status, extra_headers, payload = self.scripted_responses.pop(0)
            if payload is None:
                self._send_empty(status, extra_headers)
            elif isinstance(payload, bytes):
                self._send_raw(status, "text/html", payload, extra_headers)
            else:
                self._send_json(status, payload, extra_headers)
            return

        # Slow endpoint for timeout test
        if self.path == "/api/v1/runs/slow-timeout":
            time.sleep(0.25)
            self._send_json(200, {"runId": "slow-timeout", "status": "COMPLETED"})
            return

        # Secret providers
        if method == "GET" and self.path == "/api/v1/secrets/providers":
            self._send_json(200, {"envEnabled": True, "fileEnabled": True, "examples": ["env:SDG_DB_PASS"]})
            return

        # Projects
        if method == "GET" and self.path.startswith("/api/v1/projects"):
            if self.path.endswith("/webhooks"):
                self._send_json(
                    200,
                    [{"webhookId": "wh-1", "targetUrl": "https://hooks.example.test", "events": ["run.completed"]}],
                )
                return
            if self.path.endswith("/runs") or "/runs?" in self.path:
                self._send_json(200, {"data": [{"runId": "run-10", "status": "COMPLETED"}], "nextCursor": None, "hasMore": False, "total": 1})
                return
            if self.path.endswith("/leases") or "/leases?" in self.path:
                self._send_json(200, {"data": [{"leaseId": "lease-7", "status": "CHECKED_OUT"}], "nextCursor": None, "hasMore": False, "total": 1})
                return
            if self.path.startswith("/api/v1/projects/") and "?" not in self.path:
                proj = self.path.split("/api/v1/projects/", 1)[1]
                self._send_json(200, {"name": proj, "dialect": "POSTGRESQL", "version": 1})
                return
            self._send_json(
                200,
                {
                    "data": [{"name": "demo", "dialect": "POSTGRESQL", "version": 1}],
                    "nextCursor": "cur-next",
                    "hasMore": True,
                    "total": 2,
                },
            )
            return

        if method == "POST" and self.path == "/api/v1/projects":
            parsed = json.loads(body) if body else {}
            if parsed.get("name") == "bad name!":
                self._send_json(
                    422,
                    {
                        "title": "Validation Failed",
                        "status": 422,
                        "detail": "Invalid slug",
                        "code": "validation_error",
                        "requestId": "req-py-1",
                        "fieldErrors": [{"field": "name", "message": "bad slug"}],
                    },
                )
                return
            if parsed.get("name") == "trigger-non-json":
                self._send_raw(502, "text/html", b"<html>502 Bad Gateway</html>")
                return
            if parsed.get("name") == "trigger-minimal-json":
                self._send_json(500, {"title": "Internal Error"})
                return
            self._send_json(201, {"name": parsed.get("name"), "dialect": parsed.get("dialect", "POSTGRESQL")})
            return

        if method == "POST" and self.path.endswith("/clone"):
            parsed = json.loads(body) if body else {}
            self._send_json(201, {"name": parsed.get("targetName"), "dialect": "POSTGRESQL"})
            return

        if method == "PATCH" and self.path.startswith("/api/v1/projects/"):
            parsed = json.loads(body) if body else {}
            self._send_json(200, {"name": parsed.get("name"), "dialect": "POSTGRESQL"})
            return

        if method == "DELETE" and self.path.startswith("/api/v1/projects/"):
            self._send_empty(204)
            return

        # Runs
        if method == "POST" and self.path.endswith("/runs"):
            self._send_json(202, {"runId": "run-10", "status": "PENDING", "rowsEmitted": 0})
            return

        if method == "GET" and self.path == "/api/v1/runs/empty-body":
            self._send_raw(200, "application/json", b"")
            return

        if method == "GET" and self.path.startswith("/api/v1/runs/"):
            run_id = self.path.split("/api/v1/runs/", 1)[1]
            status = self.poll_states.pop(0) if self.poll_states else "COMPLETED"
            self._send_json(200, {"runId": run_id, "status": status, "rowsEmitted": 50})
            return

        if method == "POST" and self.path.endswith("/cancel"):
            self._send_json(200, {"runId": "run-10", "status": "CANCELLING"})
            return

        if method == "POST" and self.path.endswith("/rollback"):
            self._send_json(200, {"runId": "run-10", "totalDeleted": 12})
            return

        # Vending & leases
        if method == "POST" and self.path.endswith("/vend"):
            self._send_json(200, {"vendId": "vend-1", "format": "JSON", "qualityPassed": True})
            return

        if method == "POST" and self.path.endswith("/checkout"):
            self._send_json(200, {"lease": {"leaseId": "lease-7"}, "servedFromPool": True})
            return

        if method == "POST" and self.path.endswith("/renew"):
            self._send_json(200, {"leaseId": "lease-7", "status": "CHECKED_OUT"})
            return

        if method == "POST" and self.path.endswith("/release"):
            self._send_json(200, {"leaseId": "lease-7", "rolledBackRows": 3})
            return

        # Webhooks
        if method == "POST" and self.path.endswith("/webhooks"):
            parsed = json.loads(body) if body else {}
            self._send_json(201, {"webhookId": "wh-2", **parsed})
            return

        if method == "POST" and self.path.endswith("/test"):
            self._send_json(200, {"delivered": True, "statusCode": 200})
            return

        self._send_json(404, {"detail": "Not found"})

    def _send_json(self, status: int, payload: object, extra_headers: dict[str, str] | None = None) -> None:
        raw = json.dumps(payload).encode("utf-8")
        self._send_raw(status, "application/json", raw, extra_headers)

    def _send_raw(
        self, status: int, content_type: str, raw: bytes, extra_headers: dict[str, str] | None = None
    ) -> None:
        try:
            self.send_response(status)
            self.send_header("Content-Type", content_type)
            self.send_header("Content-Length", str(len(raw)))
            for k, v in (extra_headers or {}).items():
                self.send_header(k, v)
            self.end_headers()
            if raw:
                self.wfile.write(raw)
        except (BrokenPipeError, ConnectionResetError):
            pass

    def _send_empty(self, status: int, extra_headers: dict[str, str] | None = None) -> None:
        self.send_response(status)
        self.send_header("Content-Length", "0")
        for k, v in (extra_headers or {}).items():
            self.send_header(k, v)
        self.end_headers()

    def do_GET(self) -> None:  # noqa: N802
        self._handle("GET")

    def do_POST(self) -> None:  # noqa: N802
        self._handle("POST")

    def do_PATCH(self) -> None:  # noqa: N802
        self._handle("PATCH")

    def do_DELETE(self) -> None:  # noqa: N802
        self._handle("DELETE")


class SdgClientTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.server = HTTPServer(("127.0.0.1", 0), _MockApiHandler)
        cls.port = cls.server.server_port
        cls.thread = threading.Thread(target=cls.server.serve_forever, daemon=True)
        cls.thread.start()

    @classmethod
    def tearDownClass(cls) -> None:
        cls.server.shutdown()
        cls.server.server_close()

    def setUp(self) -> None:
        _MockApiHandler.recorded.clear()
        _MockApiHandler.poll_states.clear()
        _MockApiHandler.scripted_responses.clear()

    def _base_url(self) -> str:
        return f"http://127.0.0.1:{self.port}"

    def test_auth_header_modes_and_base_url_normalization(self) -> None:
        api_key_client = SdgClient(f"{self._base_url()}///", api_key="sdg_pat_py1", bearer_token="ignored-jwt")
        api_key_client.get_secret_providers()

        bearer_client = SdgClient(self._base_url(), bearer_token="jwt-xyz")
        bearer_client.get_secret_providers()

        anon_client = SdgClient(self._base_url())
        anon_client.get_secret_providers()

        h0 = {k.lower(): v for k, v in _MockApiHandler.recorded[0][2].items()}
        h1 = {k.lower(): v for k, v in _MockApiHandler.recorded[1][2].items()}
        h2 = {k.lower(): v for k, v in _MockApiHandler.recorded[2][2].items()}

        self.assertEqual(h0.get("x-sdg-api-key"), "sdg_pat_py1")
        self.assertIsNone(h0.get("authorization"))
        self.assertEqual(h0.get("accept"), "application/json, application/problem+json")

        self.assertIsNone(h1.get("x-sdg-api-key"))
        self.assertEqual(h1.get("authorization"), "Bearer jwt-xyz")

        self.assertIsNone(h2.get("x-sdg-api-key"))
        self.assertIsNone(h2.get("authorization"))

    def test_projects_crud_and_cursor_pagination(self) -> None:
        client = SdgClient(self._base_url(), api_key="pat-1")
        p1 = client.list_projects()
        self.assertEqual(p1["nextCursor"], "cur-next")
        client.list_projects(cursor="c1", limit=25)
        client.list_projects(limit=5)
        fetched = client.get_project("billing")
        self.assertEqual(fetched["name"], "billing")
        created_min = client.create_project("billing")
        self.assertEqual(created_min["dialect"], "POSTGRESQL")
        client.create_project("analytics", dialect="MYSQL", seed=99, default_rows=500)
        renamed = client.rename_project("my project/1", "my-project-2")
        self.assertEqual(renamed["name"], "my-project-2")
        cloned = client.clone_project("my-project-2", "my-project-copy")
        self.assertEqual(cloned["name"], "my-project-copy")
        self.assertIsNone(client.delete_project("my-project-copy"))

        calls = [(m, p, json.loads(b) if b else None) for m, p, _, b in _MockApiHandler.recorded]
        self.assertEqual(
            calls,
            [
                ("GET", "/api/v1/projects", None),
                ("GET", "/api/v1/projects?cursor=c1&limit=25", None),
                ("GET", "/api/v1/projects?limit=5", None),
                ("GET", "/api/v1/projects/billing", None),
                ("POST", "/api/v1/projects", {"name": "billing", "dialect": "POSTGRESQL"}),
                (
                    "POST",
                    "/api/v1/projects",
                    {"name": "analytics", "dialect": "MYSQL", "seed": 99, "defaultRows": 500},
                ),
                ("PATCH", "/api/v1/projects/my%20project%2F1", {"name": "my-project-2"}),
                ("POST", "/api/v1/projects/my-project-2/clone", {"targetName": "my-project-copy"}),
                ("DELETE", "/api/v1/projects/my-project-copy", None),
            ],
        )

    def test_runs_lifecycle_polling_and_timeout(self) -> None:
        client = SdgClient(self._base_url(), api_key="pat-runs")
        started_default = client.start_run("my shop")
        self.assertEqual(started_default["runId"], "run-10")
        client.start_run("my shop", {"formats": ["SQL"]}, idempotency_key="run-idem-1")
        listed_runs = client.list_runs("my shop", limit=10)
        self.assertEqual(listed_runs["total"], 1)
        cancelled = client.cancel_run("run/10")
        self.assertEqual(cancelled["status"], "CANCELLING")
        rb = client.rollback_run("run/10", {"jdbcUrl": "jdbc:postgresql://localhost/test"})
        self.assertEqual(rb["totalDeleted"], 12)
        self.assertIsNone(client.get_run("empty-body"))

        _MockApiHandler.poll_states = ["PENDING", "RUNNING", "CANCELLING", "COMPLETED"]
        final = client.wait_for_run("run-10", poll_seconds=0.005, timeout_seconds=5.0)
        self.assertEqual(final["status"], "COMPLETED")

        _MockApiHandler.poll_states = ["RUNNING", "RUNNING", "RUNNING", "RUNNING", "RUNNING"]
        with self.assertRaises(SdgTimeoutError) as timeout_ctx:
            client.wait_for_run("run-stuck", poll_seconds=0.01, timeout_seconds=0.015)
        self.assertIsInstance(timeout_ctx.exception, TimeoutError)
        self.assertIsInstance(timeout_ctx.exception, SdgError)

        start_headers = {k.lower(): v for k, v in _MockApiHandler.recorded[1][2].items()}
        self.assertEqual(start_headers.get("idempotency-key"), "run-idem-1")
        self.assertEqual(_MockApiHandler.recorded[0][1], "/api/v1/projects/my%20shop/runs")
        self.assertEqual(json.loads(_MockApiHandler.recorded[0][3]), {})
        self.assertEqual(_MockApiHandler.recorded[3][1], "/api/v1/runs/run%2F10/cancel")
        self.assertEqual(_MockApiHandler.recorded[3][3], "")

    def test_vending_checkout_release_and_lease_context_manager(self) -> None:
        client = SdgClient(self._base_url(), api_key="sdg_pat_py1")
        vended = client.vend("demo shop", {"rowsPerTable": 3, "format": "JSON"}, idempotency_key="vend-1")
        self.assertTrue(vended["qualityPassed"])
        client.vend("demo shop")

        with client.lease(
            "demo",
            "vip/smoke",
            holder="pytest-1",
            ttl_seconds=600,
            target_jdbc={"jdbcUrl": "jdbc:postgresql://localhost/test"},
            burn=True,
            skip_rollback=False,
            idempotency_key="idem-py",
        ) as checkout:
            self.assertEqual(checkout["lease"]["leaseId"], "lease-7")

        direct_co = client.checkout("demo", "smoke")
        self.assertEqual(direct_co["lease"]["leaseId"], "lease-7")
        renewed = client.renew_lease("demo", "lease-7", ttl_seconds=300)
        self.assertEqual(renewed["status"], "CHECKED_OUT")
        leases = client.list_leases("demo", scenario="smoke", limit=10)
        self.assertEqual(leases["total"], 1)
        direct_rel = client.release_lease("demo", "lease-7")
        self.assertEqual(direct_rel["rolledBackRows"], 3)

        with self.assertRaises(ValueError):
            with client.lease("demo", "smoke"):
                raise ValueError("test failure inside lease")

        paths = [(m, p) for m, p, _, _ in _MockApiHandler.recorded]
        self.assertEqual(
            paths,
            [
                ("POST", "/api/v1/projects/demo%20shop/vend"),
                ("POST", "/api/v1/projects/demo%20shop/vend"),
                ("POST", "/api/v1/projects/demo/scenarios/vip%2Fsmoke/checkout"),
                ("POST", "/api/v1/projects/demo/leases/lease-7/release"),
                ("POST", "/api/v1/projects/demo/scenarios/smoke/checkout"),
                ("POST", "/api/v1/projects/demo/leases/lease-7/renew"),
                ("GET", "/api/v1/projects/demo/leases?scenario=smoke&limit=10"),
                ("POST", "/api/v1/projects/demo/leases/lease-7/release"),
                ("POST", "/api/v1/projects/demo/scenarios/smoke/checkout"),
                ("POST", "/api/v1/projects/demo/leases/lease-7/release"),
            ],
        )

    def test_webhooks_crud(self) -> None:
        client = SdgClient(self._base_url(), bearer_token="jwt-wh")
        listed = client.list_webhooks("shop/1")
        self.assertEqual(len(listed), 1)
        created_no_secret = client.create_webhook("shop/1", "https://hooks.example.test/a", ["run.completed"])
        self.assertEqual(created_no_secret["webhookId"], "wh-2")
        client.create_webhook("shop/1", "https://hooks.example.test/b", ["run.failed"], signing_secret="whsec_123")
        tested = client.test_webhook("shop/1", "wh/2")
        self.assertTrue(tested["delivered"])
        self.assertIsNone(client.delete_webhook("shop/1", "wh/2"))

        calls = [(m, p, json.loads(b) if b else None) for m, p, _, b in _MockApiHandler.recorded]
        self.assertEqual(
            calls,
            [
                ("GET", "/api/v1/projects/shop%2F1/webhooks", None),
                (
                    "POST",
                    "/api/v1/projects/shop%2F1/webhooks",
                    {"targetUrl": "https://hooks.example.test/a", "events": ["run.completed"]},
                ),
                (
                    "POST",
                    "/api/v1/projects/shop%2F1/webhooks",
                    {
                        "targetUrl": "https://hooks.example.test/b",
                        "events": ["run.failed"],
                        "signingSecret": "whsec_123",
                    },
                ),
                ("POST", "/api/v1/projects/shop%2F1/webhooks/wh%2F2/test", None),
                ("DELETE", "/api/v1/projects/shop%2F1/webhooks/wh%2F2", None),
            ],
        )

    def test_typed_error_hierarchy_non_json_and_network_timeouts(self) -> None:
        client = SdgClient(self._base_url(), max_retries=0)

        # 422 -> SdgValidationError
        with self.assertRaises(SdgValidationError) as ctx:
            client.create_project("bad name!")
        self.assertIsInstance(ctx.exception, SdgApiError)
        self.assertIsInstance(ctx.exception, SdgError)
        self.assertEqual(ctx.exception.status, 422)
        self.assertEqual(str(ctx.exception), "Invalid slug")
        self.assertEqual(ctx.exception.code, "validation_error")
        self.assertEqual(ctx.exception.request_id, "req-py-1")
        self.assertEqual(len(ctx.exception.field_errors), 1)

        # 401, 403 -> SdgAuthenticationError; 404 -> SdgNotFoundError; 400 -> SdgValidationError; 429 -> SdgRateLimitError
        status_matrix: list[tuple[int, type[SdgApiError], dict[str, str]]] = [
            (401, SdgAuthenticationError, {}),
            (403, SdgAuthenticationError, {}),
            (404, SdgNotFoundError, {}),
            (400, SdgValidationError, {}),
            (429, SdgRateLimitError, {"Retry-After": "9"}),
            (503, SdgServerError, {}),
            (409, SdgApiError, {}),
        ]
        for code, exc_cls, hdrs in status_matrix:
            _MockApiHandler.scripted_responses = [(code, hdrs, {"detail": f"err-{code}", "code": f"c_{code}"})]
            with self.assertRaises(exc_cls) as err_ctx:
                client.get_secret_providers()
            self.assertEqual(err_ctx.exception.status, code)
            if code == 429:
                self.assertEqual(err_ctx.exception.retry_after, 9.0)

        # Non-JSON 502 -> SdgServerError
        with self.assertRaises(SdgServerError) as non_json:
            client.create_project("trigger-non-json")
        self.assertEqual(non_json.exception.status, 502)
        self.assertEqual(non_json.exception.code, "http_502")
        self.assertIn("502", str(non_json.exception))
        self.assertEqual(non_json.exception.problem, {})
        self.assertEqual(non_json.exception.field_errors, [])

        # Minimal JSON 500 -> SdgServerError
        with self.assertRaises(SdgServerError) as minimal_json:
            client.create_project("trigger-minimal-json")
        self.assertEqual(minimal_json.exception.status, 500)
        self.assertEqual(minimal_json.exception.code, "http_500")
        self.assertIn("500", str(minimal_json.exception))

        # Socket timeout error -> SdgTimeoutError (which is also a TimeoutError)
        fast_timeout_client = SdgClient(self._base_url(), timeout=0.05)
        with self.assertRaises(SdgTimeoutError) as sock_to:
            fast_timeout_client.get_run("slow-timeout")
        self.assertIsInstance(sock_to.exception, TimeoutError)
        self.assertIsInstance(sock_to.exception, SdgError)

        # Network connection refused error
        dead_client = SdgClient("http://127.0.0.1:1", timeout=0.5)
        with self.assertRaises(URLError):
            dead_client.get_secret_providers()

    def test_exponential_backoff_retries_and_idempotency_safety(self) -> None:
        sleeps: list[float] = []
        client = SdgClient(
            self._base_url(),
            max_retries=3,
            retry_base_delay=0.1,
            retry_max_delay=5.0,
            sleep_fn=sleeps.append,
        )

        # Idempotent GET retries on 429 (honoring Retry-After), 502, 503 then succeeds
        _MockApiHandler.scripted_responses = [
            (429, {"Retry-After": "1.25"}, {"detail": "slow down"}),
            (502, {}, b"Bad Gateway"),
            (503, {}, {"detail": "restarting"}),
            (200, {}, {"envEnabled": True}),
        ]
        res = client.get_secret_providers()
        self.assertTrue(res["envEnabled"])
        self.assertEqual(len(_MockApiHandler.recorded), 4)
        self.assertEqual(sleeps, [1.25, 0.2, 0.4])

        # Non-idempotent POST WITHOUT Idempotency-Key MUST NOT retry on 503
        _MockApiHandler.recorded.clear()
        sleeps.clear()
        _MockApiHandler.scripted_responses = [
            (503, {}, {"detail": "unavailable"}),
            (202, {}, {"runId": "should-not-be-reached"}),
        ]
        with self.assertRaises(SdgServerError) as no_retry:
            client.start_run("demo", {"formats": ["SQL"]})
        self.assertEqual(no_retry.exception.status, 503)
        self.assertEqual(len(_MockApiHandler.recorded), 1)
        self.assertEqual(sleeps, [])

        # POST WITH Idempotency-Key IS safely retried on 504 -> succeeds on attempt 3
        _MockApiHandler.recorded.clear()
        _MockApiHandler.scripted_responses = [
            (504, {}, {"detail": "gateway timeout"}),
            (429, {"Retry-After": "0.5"}, {"detail": "rate limit"}),
            (202, {}, {"runId": "run-idem-ok", "status": "PENDING"}),
        ]
        started = client.start_run("demo", {"formats": ["SQL"]}, idempotency_key="idem-retry-1")
        self.assertEqual(started["runId"], "run-idem-ok")
        self.assertEqual(len(_MockApiHandler.recorded), 3)
        self.assertEqual(sleeps, [0.1, 0.5])

        # Retry-After parsing helper covers delta seconds and HTTP-date
        now_ts = datetime(2026, 1, 1, 12, 0, 0, tzinfo=timezone.utc).timestamp()
        self.assertEqual(parse_retry_after("4", now_epoch=now_ts), 4.0)
        self.assertEqual(parse_retry_after("Thu, 01 Jan 2026 12:00:06 GMT", now_epoch=now_ts), 6.0)
        self.assertEqual(parse_retry_after("Thu, 01 Jan 2026 11:59:00 GMT", now_epoch=now_ts), 0.0)
        self.assertIsNone(parse_retry_after("invalid-header", now_epoch=now_ts))
        self.assertIsNone(parse_retry_after(None, now_epoch=now_ts))

    def test_openapi_endpoint_parity_contract(self) -> None:
        openapi_path = Path(__file__).resolve().parents[2] / "sdg-ui" / "openapi" / "platform-openapi.json"
        spec = json.loads(openapi_path.read_text(encoding="utf-8"))
        paths: dict[str, dict[str, object]] = spec["paths"]

        # 1. Verify every declared endpoint template exists in OpenAPI with the exact method
        for method, template in SDK_ENDPOINT_CONTRACTS:
            self.assertIn(template, paths, f"Missing OpenAPI path template: {template}")
            self.assertIn(
                method.lower(),
                paths[template],
                f"Missing HTTP method {method} on OpenAPI path {template}",
            )

        # 2. Exercise every SDK endpoint against the mock server and verify each recorded request matches OpenAPI
        client = SdgClient(self._base_url(), max_retries=0)
        client.list_projects()
        client.get_project("demo")
        client.create_project("demo")
        client.rename_project("demo", "demo2")
        client.clone_project("demo", "demo-copy")
        client.delete_project("demo-copy")
        client.start_run("demo")
        client.list_runs("demo")
        client.get_run("run-1")
        client.cancel_run("run-1")
        client.rollback_run("run-1", {})
        client.vend("demo")
        client.checkout("demo", "vip")
        client.renew_lease("demo", "lease-1", ttl_seconds=60)
        client.release_lease("demo", "lease-1")
        client.list_leases("demo")
        client.list_webhooks("demo")
        client.create_webhook("demo", "https://hooks.example.test", ["run.completed"])
        client.delete_webhook("demo", "wh-1")
        client.test_webhook("demo", "wh-1")
        client.get_secret_providers()

        self.assertEqual(len(_MockApiHandler.recorded), len(SDK_ENDPOINT_CONTRACTS))
        compiled = [
            (
                re.compile("^" + re.sub(r"\{[^}]+\}", "[^/]+", tpl) + "$"),
                {m.upper() for m in ops.keys()},
            )
            for tpl, ops in paths.items()
        ]
        for method, raw_path, _, _ in _MockApiHandler.recorded:
            pathname = raw_path.split("?", 1)[0]
            matched = any(rx.match(pathname) and method.upper() in methods for rx, methods in compiled)
            self.assertTrue(matched, f"SDK emitted unmapped OpenAPI endpoint: {method} {pathname}")

    def test_webhook_hmac_verification(self) -> None:
        secret = "whsec_py_secret"
        ts = "1760000123"
        body = '{"event":"run.completed"}'
        digest = hmac.new(secret.encode(), f"{ts}.{body}".encode(), hashlib.sha256).hexdigest()
        sig = f"sha256={digest}"

        self.assertTrue(verify_webhook_signature(secret, ts, body, sig))
        self.assertTrue(verify_webhook_signature(secret, ts, body.encode("utf-8"), sig))
        self.assertTrue(verify_webhook_signature(secret, ts, body, f"sha256=  {digest.upper()}  "))

        self.assertFalse(verify_webhook_signature(secret, ts, body + "x", sig))
        self.assertFalse(verify_webhook_signature("other", ts, body, sig))
        self.assertFalse(verify_webhook_signature(secret, "1700000000", body, sig))
        self.assertFalse(verify_webhook_signature("", ts, body, sig))
        self.assertFalse(verify_webhook_signature(secret, "", body, sig))
        self.assertFalse(verify_webhook_signature(secret, ts, body, ""))
        self.assertFalse(verify_webhook_signature(secret, ts, body, digest))
        self.assertFalse(verify_webhook_signature(secret, ts, body, "sha1=" + digest))
        self.assertFalse(verify_webhook_signature(secret, ts, body, "sha256=short"))
        self.assertFalse(verify_webhook_signature(secret, ts, body, "sha256=" + "0" * 64))


if __name__ == "__main__":
    unittest.main()
