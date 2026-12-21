"""Zero-dependency typed Python client for the SDG Studio Platform API v1."""

from .client import (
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

__all__ = [
    "SDK_ENDPOINT_CONTRACTS",
    "SdgApiError",
    "SdgAuthenticationError",
    "SdgClient",
    "SdgError",
    "SdgNotFoundError",
    "SdgRateLimitError",
    "SdgServerError",
    "SdgTimeoutError",
    "SdgValidationError",
    "parse_retry_after",
    "verify_webhook_signature",
]
