"""API 9.8 error body. Messages and details never carry source text, signed URLs or keys."""
from .. import PIPELINE_VERSION


class ApiError(Exception):
    def __init__(self, status, code, message, stage=None, retryable=False, details=None):
        super().__init__(code)
        self.status, self.code, self.message = status, code, message
        self.stage, self.retryable, self.details = stage, retryable, details or {}

    def body(self):
        return {"code": self.code, "message": self.message, "stage": self.stage, "retryable": self.retryable,
                "details": self.details}


def response_body(err, request_id):
    return {"success": False, "error": err.body(), "meta": {"requestId": request_id, "pipelineVersion": PIPELINE_VERSION}}


def job_error(code, message, stage, retryable, details=None):
    """Error recorded on a job (status response), not an HTTP failure."""
    return ApiError(200, code, message, stage, retryable, details).body()
