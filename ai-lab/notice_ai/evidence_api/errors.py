"""Error body in the API 9.8 shape. Messages and details carry IDs and codes only, never source text or tokens."""
from . import EVIDENCE_API_VERSION


class ApiError(Exception):
    def __init__(self, status, code, message, stage=None, retryable=False, details=None):
        super().__init__(code)
        self.status, self.code, self.message = status, code, message
        self.stage, self.retryable, self.details = stage, retryable, details or {}

    def body(self):
        return {"code": self.code, "message": self.message, "stage": self.stage, "retryable": self.retryable,
                "details": self.details}


def response_body(err, request_id, api_version=EVIDENCE_API_VERSION):
    """meta.apiVersion names the app that served the call (a standalone app passes its own version)."""
    return {"success": False, "error": err.body(),
            "meta": {"requestId": request_id, "apiVersion": api_version}}


def reject(code, message, stage, **details):
    """422 for a request that is well-formed JSON but cannot be processed as sent. Never retryable as is."""
    return ApiError(422, code, message, stage, False, details)


def ids(values, limit=10):
    """At most `limit` identifiers for an error detail, plus the total count."""
    values = list(values)
    return {"ids": values[:limit], "count": len(values)}
