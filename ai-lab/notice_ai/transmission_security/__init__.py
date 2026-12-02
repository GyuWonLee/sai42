"""Deterministic outbound views. Never log or serialize private maps.

Offsets are Unicode code points, half open. Detection is deliberately bounded,
not a claim that arbitrary personal information has been removed.
"""
from .core import (POLICY_VERSION, SecurityError, mask_text, protect_json,
                   build_view, restore_quote, safe_quote, wire_bytes)

__all__ = ["POLICY_VERSION", "SecurityError", "mask_text", "protect_json",
           "build_view", "restore_quote", "safe_quote", "wire_bytes"]
