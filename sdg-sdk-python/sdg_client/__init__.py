"""Zero-dependency typed Python client for the SDG Studio Platform API v1."""

from .client import SdgApiError, SdgClient, verify_webhook_signature

__all__ = ["SdgApiError", "SdgClient", "verify_webhook_signature"]
