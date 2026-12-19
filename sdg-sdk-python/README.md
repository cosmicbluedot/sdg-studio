# `sdg-studio-client`

Zero-dependency typed Python client for the SDG Studio Platform API v1 (Python 3.10+).

```python
import os
from sdg_client import SdgClient

client = SdgClient(os.environ.get("SDG_URL", "http://localhost:8080"), api_key=os.environ.get("SDG_API_KEY"))

with client.lease("ecommerce-postgres", "active-customer", holder="pytest-1", ttl_seconds=600) as checked_out:
    print(checked_out["tables"])
```
