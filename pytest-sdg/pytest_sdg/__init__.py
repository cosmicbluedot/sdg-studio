"""Dual-mode pytest plugin and schema-aware assertions for SDG Studio."""

from .assertions import assert_sdg_slice
from .vending import SdgSlice, vend_local_slice, vend_slice

__all__ = [
    "SdgSlice",
    "assert_sdg_slice",
    "vend_local_slice",
    "vend_slice",
]
