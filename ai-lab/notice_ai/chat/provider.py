"""Explicitly enabled Responses adapter; no retry, no fallback, no body logging."""
import json
import urllib.request
import urllib.error
import urllib.parse
from .engine import MODEL
from ..transmission_security import protect_json, wire_bytes, SecurityError

class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        raise urllib.error.HTTPError(req.full_url,code,"REDIRECT_BLOCKED",headers,None)

def send_once(request,timeout):
    return urllib.request.build_opener(NoRedirect()).open(request,timeout=timeout)


class ProviderFailure(ValueError):
    """Fixed diagnostic category only; never keep response bodies or exception chains."""
    CATEGORIES = frozenset({"PROVIDER_INPUT_RESTRICTED", "PROVIDER_RESULT_LIMIT",
        "PROVIDER_INCOMPLETE_OR_MODEL_MISMATCH", "PROVIDER_RESPONSE_JSON_INVALID",
        "PROVIDER_OUTPUT_JSON_INVALID", "PROVIDER_OUTPUT_SHAPE_INVALID",
        "PROVIDER_HTTP_4XX", "PROVIDER_HTTP_5XX", "PROVIDER_OUTCOME_UNKNOWN"})

    def __init__(self, category):
        self.category = category if category in self.CATEGORIES else "PROVIDER_OUTCOME_UNKNOWN"
        # Preserve the existing exception contract; the category is internal diagnostics only.
        super().__init__(self.category if self.category in {"PROVIDER_INPUT_RESTRICTED",
            "PROVIDER_RESULT_LIMIT", "PROVIDER_INCOMPLETE_OR_MODEL_MISMATCH"} else "PROVIDER_OUTCOME_UNKNOWN")


class GmsProvider:
    def __init__(self, endpoint, key, enabled=False):
        if not enabled:
            raise RuntimeError("PAID_PROVIDER_DISABLED")
        uri=urllib.parse.urlsplit(endpoint)
        if uri.scheme!="https" or uri.hostname!="gms.ssafy.io" or uri.username or uri.password or uri.query or uri.fragment:
            raise ValueError("GMS_ENDPOINT_REQUIRED")
        self.endpoint, self.key = endpoint, key

    def complete(self, *, model, instructions, input, max_output_tokens):
        self.last_usage = None
        if model != MODEL or type(max_output_tokens) is not int or not 1 <= max_output_tokens <= 2400:
            raise ValueError("MODEL_OR_OUTPUT_LIMIT")
        # A generic exception from HTTP/JSON can contain input, endpoint or raw
        # response. Raise a code outside the handler, without retaining its chain.
        failure = None
        try:
            return self._complete(instructions, input, max_output_tokens)
        except ProviderFailure as exc:
            failure = exc.category
        except SecurityError:
            failure = "PROVIDER_INPUT_RESTRICTED"
        except urllib.error.HTTPError as exc:
            # Status family is diagnostic only: never infer usage or retry safety from it.
            failure = "PROVIDER_HTTP_4XX" if 400 <= exc.code < 500 else (
                "PROVIDER_HTTP_5XX" if 500 <= exc.code < 600 else "PROVIDER_OUTCOME_UNKNOWN")
        except Exception as exc:
            allowed = {"PROVIDER_RESULT_LIMIT", "PROVIDER_INCOMPLETE_OR_MODEL_MISMATCH"}
            failure = str(exc) if type(exc) is ValueError and str(exc) in allowed else "PROVIDER_OUTCOME_UNKNOWN"
        raise ProviderFailure(failure)

    def _complete(self, instructions, input, max_output_tokens):
        if not isinstance(instructions, str) or not isinstance(input, str):
            raise SecurityError("SECURITY_TYPE")
        # Engine normally supplies JSON. Protect structured labels and numbers
        # even when this adapter is invoked directly by a different local caller.
        try:
            parsed = json.loads(input)
        except (ValueError, RecursionError):
            parsed = None
        if parsed is not None:
            input = wire_bytes(protect_json(parsed)).decode("utf-8")
        # The provider's json_object guard checks input text, not only instructions.
        input = "출력 형식: JSON\n" + input
        body = protect_json({"model":MODEL,"instructions":instructions,"input":input,
                             "max_output_tokens":max_output_tokens,"reasoning":{"effort":"low"},
                             "text":{"format":{"type":"json_object"}},
                             "stream":False,"store":False})
        data = wire_bytes(body)
        if len(data) > 32000:
            raise SecurityError("SECURITY_LIMIT")
        request = urllib.request.Request(self.endpoint, method="POST", headers={
            "Authorization": "Bearer " + self.key, "Content-Type": "application/json"},
            data=data)
        # urllib makes one attempt. Timeout/network errors must become UNKNOWN in caller journal.
        with send_once(request, timeout=45) as response:
            raw = response.read(128001)
        if len(raw)>128000:
            raise ValueError("PROVIDER_RESULT_LIMIT")
        try:
            body=json.loads(raw)
        except (ValueError, UnicodeError):
            raise ProviderFailure("PROVIDER_RESPONSE_JSON_INVALID") from None
        if not isinstance(body, dict):
            raise ValueError("PROVIDER_INCOMPLETE_OR_MODEL_MISMATCH")
        usage = body.get("usage", {})
        if isinstance(usage, dict) and all(type(usage.get(k)) is int and usage[k] >= 0 for k in ("input_tokens", "output_tokens")):
            self.last_usage = {"inputTokens": usage["input_tokens"], "outputTokens": usage["output_tokens"]}
        if body.get("status") != "completed" or not str(body.get("model", "")).startswith(MODEL):
            raise ValueError("PROVIDER_INCOMPLETE_OR_MODEL_MISMATCH")
        text="".join(part.get("text","") for item in body.get("output",[])
                     if item.get("type")=="message" for part in item.get("content",[])
                     if part.get("type")=="output_text")
        try:
            result=json.loads(text)
        except (ValueError, UnicodeError):
            raise ProviderFailure("PROVIDER_OUTPUT_JSON_INVALID") from None
        if not isinstance(result,dict):
            raise ProviderFailure("PROVIDER_OUTPUT_SHAPE_INVALID")
        return result
