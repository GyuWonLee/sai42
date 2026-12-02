"""Fingerprints. JCS (RFC 8785 for this contract's value ranges) is reused from notice_ai.envelope."""
import hashlib

from ..envelope import canonical_json


def jcs_sha256(obj):
    return hashlib.sha256(canonical_json(obj).encode("utf-8")).hexdigest()


def input_sha256(raw_request):
    """Hash of the received JSON without requestId, so a resend with a new requestId keeps the same input hash."""
    return jcs_sha256({k: v for k, v in raw_request.items() if k != "requestId"})


def seal(body, volatile=("requestId", "timing")):
    """resultContentSha256 over the body minus itself and per-call fields (requestId, timing)."""
    body["resultContentSha256"] = jcs_sha256({k: v for k, v in body.items()
                                               if k not in volatile and k != "resultContentSha256"})
    return body
