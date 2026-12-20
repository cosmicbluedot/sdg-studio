from __future__ import annotations

import hashlib
import hmac
import json
import threading
import time
import unittest
from http.server import BaseHTTPRequestHandler, HTTPServer
from urllib.error import URLError

from sdg_client import SdgApiError, SdgClient, verify_webhook_signature


class _MockApiHandler(BaseHTTPRequestHandler):
    recorded: list[tuple[str, str, dict[str, str], str]] = []
    poll_states: list[str] = []

    def log_message(self, format: str, *args: object) -> None:  # noqa: A002
        return

    def _handle(self, method: str) -> None:
        length = int(self.headers.get("Content-Length", "0"))
        body = self.rfile.read(length).decode("utf-8") if length > 0 else ""
        self.recorded.append((method, self.path, dict(self.headers.items()), body))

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

        # Vending & leases
        if method == "POST" and self.path.endswith("/vend"):
            self._send_json(200, {"vendId": "vend-1", "format": "JSON", "qualityPassed": True})
            return

        if method == "POST" and self.path.endswith("/checkout"):
            self._send_json(200, {"lease": {"leaseId": "lease-7"}, "servedFromPool": True})
            return

        if method == "POST" and self.path.endswith("/release"):
            self._send_json(200, {"leaseId": "lease-7", "rolledBackRows": 3})
            return

        # Webhooks
        if method == "POST" and self.path.endswith("/webhooks"):
            parsed = json.loads(body) if body else {}
            self._send_json(201, {"webhookId": "wh-2", **parsed})
            return

        self._send_json(404, {"detail": "Not found"})

    def _send_json(self, status: int, payload: object) -> None:
        raw = json.dumps(payload).encode("utf-8")
        self._send_raw(status, "application/json", raw)

    def _send_raw(self, status: int, content_type: str, raw: bytes) -> None:
        try:
            self.send_response(status)
            self.send_header("Content-Type", content_type)
            self.send_header("Content-Length", str(len(raw)))
            self.end_headers()
            if raw:
                self.wfile.write(raw)
        except (BrokenPipeError, ConnectionResetError):
            pass

    def _send_empty(self, status: int) -> None:
        self.send_response(status)
        self.send_header("Content-Length", "0")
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
        created_min = client.create_project("billing")
        self.assertEqual(created_min["dialect"], "POSTGRESQL")
        client.create_project("analytics", dialect="MYSQL", seed=99, default_rows=500)
        renamed = client.rename_project("my project/1", "my-project-2")
        self.assertEqual(renamed["name"], "my-project-2")
        self.assertIsNone(client.delete_project("my-project-2"))

        calls = [(m, p, json.loads(b) if b else None) for m, p, _, b in _MockApiHandler.recorded]
        self.assertEqual(
            calls,
            [
                ("GET", "/api/v1/projects", None),
                ("GET", "/api/v1/projects?cursor=c1&limit=25", None),
                ("GET", "/api/v1/projects?limit=5", None),
                ("POST", "/api/v1/projects", {"name": "billing", "dialect": "POSTGRESQL"}),
                (
                    "POST",
                    "/api/v1/projects",
                    {"name": "analytics", "dialect": "MYSQL", "seed": 99, "defaultRows": 500},
                ),
                ("PATCH", "/api/v1/projects/my%20project%2F1", {"name": "my-project-2"}),
                ("DELETE", "/api/v1/projects/my-project-2", None),
            ],
        )

    def test_runs_lifecycle_polling_and_timeout(self) -> None:
        client = SdgClient(self._base_url(), api_key="pat-runs")
        started_default = client.start_run("my shop")
        self.assertEqual(started_default["runId"], "run-10")
        client.start_run("my shop", {"formats": ["SQL"]}, idempotency_key="run-idem-1")
        cancelled = client.cancel_run("run/10")
        self.assertEqual(cancelled["status"], "CANCELLING")
        self.assertIsNone(client.get_run("empty-body"))

        _MockApiHandler.poll_states = ["PENDING", "RUNNING", "CANCELLING", "COMPLETED"]
        final = client.wait_for_run("run-10", poll_seconds=0.005, timeout_seconds=5.0)
        self.assertEqual(final["status"], "COMPLETED")

        _MockApiHandler.poll_states = ["RUNNING", "RUNNING", "RUNNING", "RUNNING", "RUNNING"]
        with self.assertRaises(TimeoutError):
            client.wait_for_run("run-stuck", poll_seconds=0.01, timeout_seconds=0.015)

        start_headers = {k.lower(): v for k, v in _MockApiHandler.recorded[1][2].items()}
        self.assertEqual(start_headers.get("idempotency-key"), "run-idem-1")
        self.assertEqual(_MockApiHandler.recorded[0][1], "/api/v1/projects/my%20shop/runs")
        self.assertEqual(json.loads(_MockApiHandler.recorded[0][3]), {})
        self.assertEqual(_MockApiHandler.recorded[2][1], "/api/v1/runs/run%2F10/cancel")
        self.assertEqual(_MockApiHandler.recorded[2][3], "")

    def test_vending_checkout_release_and_lease_context_manager(self) -> None:
        client = SdgClient(self._base_url(), api_key="sdg_pat_py1")
        vended = client.vend("demo shop", {"rowsPerTable": 3, "format": "JSON"}, idempotency_key="vend-1")
        self.assertTrue(vended["qualityPassed"])
        client.vend("demo shop")

        # Full lease options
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

        # Direct checkout & release_lease with default payload=None
        direct_co = client.checkout("demo", "smoke")
        self.assertEqual(direct_co["lease"]["leaseId"], "lease-7")
        direct_rel = client.release_lease("demo", "lease-7")
        self.assertEqual(direct_rel["rolledBackRows"], 3)

        # Exception inside lease context manager must still release lease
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
                ("POST", "/api/v1/projects/demo/leases/lease-7/release"),
                ("POST", "/api/v1/projects/demo/scenarios/smoke/checkout"),
                ("POST", "/api/v1/projects/demo/leases/lease-7/release"),
            ],
        )
        checkout_headers = {k.lower(): v for k, v in _MockApiHandler.recorded[2][2].items()}
        self.assertEqual(checkout_headers.get("x-sdg-api-key"), "sdg_pat_py1")
        self.assertEqual(checkout_headers.get("idempotency-key"), "idem-py")
        self.assertEqual(
            json.loads(_MockApiHandler.recorded[2][3]),
            {
                "holder": "pytest-1",
                "ttlSeconds": 600,
                "targetJdbc": {"jdbcUrl": "jdbc:postgresql://localhost/test"},
            },
        )
        self.assertEqual(
            json.loads(_MockApiHandler.recorded[3][3]),
            {
                "burn": True,
                "skipRollback": False,
                "targetJdbc": {"jdbcUrl": "jdbc:postgresql://localhost/test"},
            },
        )
        self.assertEqual(json.loads(_MockApiHandler.recorded[4][3]), {})
        self.assertEqual(json.loads(_MockApiHandler.recorded[5][3]), {})

    def test_webhooks_crud(self) -> None:
        client = SdgClient(self._base_url(), bearer_token="jwt-wh")
        listed = client.list_webhooks("shop/1")
        self.assertEqual(len(listed), 1)
        created_no_secret = client.create_webhook("shop/1", "https://hooks.example.test/a", ["run.completed"])
        self.assertEqual(created_no_secret["webhookId"], "wh-2")
        client.create_webhook("shop/1", "https://hooks.example.test/b", ["run.failed"], signing_secret="whsec_123")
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
                ("DELETE", "/api/v1/projects/shop%2F1/webhooks/wh%2F2", None),
            ],
        )

    def test_error_mapping_rfc9457_non_json_and_network_timeouts(self) -> None:
        client = SdgClient(self._base_url())
        with self.assertRaises(SdgApiError) as ctx:
            client.create_project("bad name!")
        self.assertEqual(ctx.exception.status, 422)
        self.assertEqual(str(ctx.exception), "Invalid slug")
        self.assertEqual(ctx.exception.code, "validation_error")
        self.assertEqual(ctx.exception.request_id, "req-py-1")
        self.assertEqual(len(ctx.exception.field_errors), 1)

        with self.assertRaises(SdgApiError) as non_json:
            client.create_project("trigger-non-json")
        self.assertEqual(non_json.exception.status, 502)
        self.assertEqual(non_json.exception.code, "http_502")
        self.assertIn("502", str(non_json.exception))
        self.assertEqual(non_json.exception.problem, {})
        self.assertEqual(non_json.exception.field_errors, [])

        with self.assertRaises(SdgApiError) as minimal_json:
            client.create_project("trigger-minimal-json")
        self.assertEqual(minimal_json.exception.status, 500)
        self.assertEqual(minimal_json.exception.code, "http_500")
        self.assertIn("500", str(minimal_json.exception))

        # Socket timeout error
        fast_timeout_client = SdgClient(self._base_url(), timeout=0.05)
        with self.assertRaises((TimeoutError, URLError, OSError)):
            fast_timeout_client.get_run("slow-timeout")

        # Network connection refused error
        dead_client = SdgClient("http://127.0.0.1:1", timeout=0.5)
        with self.assertRaises(URLError):
            dead_client.get_secret_providers()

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
