"""Reserved-cost check before any paid call. Over budget means blocked, never truncated."""
import os
import sys

from . import INPUT_RATE, OUTPUT_RATE

INPUT_RESERVE_TOKENS = 1024
PASS = "PASS"
BLOCKED = "BLOCKED"


class Estimator:
    """o200k_base when tiktoken is importable; otherwise one token per character.

    Target-model tokenizer identity is not confirmed. Actual usage is settled afterwards.
    """

    def __init__(self):
        extra = os.environ.get("NOTICE_AI_TIKTOKEN_PATH")
        if extra and extra not in sys.path:
            sys.path.append(extra)
        cache = os.environ.get("NOTICE_AI_TIKTOKEN_CACHE")
        if cache:
            os.environ.setdefault("TIKTOKEN_CACHE_DIR", cache)
        try:
            import tiktoken
            self._enc = tiktoken.get_encoding("o200k_base")
            self.name = "o200k_base (target model tokenizer identity not confirmed)"
        except Exception:
            self._enc = None
            self.name = "char-count upper bound (tiktoken unavailable)"

    def count(self, text):
        return len(self._enc.encode(text)) if self._enc else len(text)


def credits(usage):
    return round(usage.get("input_tokens", 0) * INPUT_RATE + usage.get("output_tokens", 0) * OUTPUT_RATE, 4)


def preflight(request, estimator, budget, spent_in_run):
    estimate = estimator.count(request["instructions"]) + estimator.count(request["input"])
    reserved_input = estimate + INPUT_RESERVE_TOKENS
    reserved = round(reserved_input * INPUT_RATE + request["max_output_tokens"] * OUTPUT_RATE, 4)
    cumulative = round(spent_in_run + reserved, 4)
    return {
        "tokenizer": estimator.name,
        "inputTokenEstimate": estimate,
        "inputReserveTokens": INPUT_RESERVE_TOKENS,
        "maxOutputTokens": request["max_output_tokens"],
        "reservedCredits": reserved,
        "spentInRunCredits": spent_in_run,
        "cumulativeReservedCredits": cumulative,
        "budgetCredits": budget,
        "status": PASS if cumulative <= budget else BLOCKED,
        "modelInputCharacters": len(request["input"]),
    }
