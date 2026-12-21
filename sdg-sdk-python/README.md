# `sdg-studio-client`

Zero-dependency typed Python client for the **SDG Studio Platform API v1** (Python 3.10+), verified against `sdg-ui/openapi/platform-openapi.json` (21 canonical endpoint contracts).

## Quick Start

```python
import os
from sdg_client import (
    SdgClient,
    SdgRateLimitError,
    SdgValidationError,
    verify_webhook_signature,
)

client = SdgClient(
    os.environ.get("SDG_URL", "http://localhost:8080"),
    api_key=os.environ.get("SDG_API_KEY"),
    timeout=30.0,            # Per-request timeout in seconds (default: 30.0)
    max_retries=2,           # Automatic retries on 429/502/503/504 for safe/idempotent requests
    retry_base_delay=0.2,    # Exponential backoff base when Retry-After is absent
    retry_max_delay=5.0,     # Backoff ceiling
)

with client.lease("ecommerce-postgres", "active-customer", holder="pytest-1", ttl_seconds=600) as checked_out:
    print(checked_out["tables"])
```

## Typed Exception Hierarchy & Automatic Retries

- **`SdgError`** (base `RuntimeError`)
  - **`SdgTimeoutError`** (inherits `SdgError, TimeoutError`) — HTTP request or `wait_for_run` timeout exceeded
  - **`SdgApiError`** — non-2xx RFC 9457 `ProblemDetail` (`status`, `code`, `request_id`, `field_errors`, `problem`, `retry_after`)
    - **`SdgAuthenticationError`** (`401`, `403`)
    - **`SdgNotFoundError`** (`404`)
    - **`SdgValidationError`** (`400`, `422`)
    - **`SdgRateLimitError`** (`429`, parses HTTP `Retry-After` delta-seconds or HTTP-date)
    - **`SdgServerError`** (`5xx`)
- Safe methods (`GET`, `HEAD`, `OPTIONS`, `PUT`, `DELETE`) and `POST` requests carrying an `idempotency_key` automatically retry transient `429/502/503/504` responses, honoring `Retry-After`.

## Running SDK Tests Locally

```bash
python3 -m py_compile sdg-sdk-python/sdg_client/__init__.py sdg-sdk-python/sdg_client/client.py
PYTHONPATH=sdg-sdk-python python3 -m unittest discover -s sdg-sdk-python/tests -v
```
