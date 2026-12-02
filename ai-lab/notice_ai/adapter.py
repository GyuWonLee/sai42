"""GMS Responses API call. One attempt, no automatic paid retry, key never written out."""
import json
import os
import time
import urllib.error
import urllib.request

from . import ENDPOINT


class CallFailed(Exception):
    def __init__(self, code, detail):
        super().__init__(code)
        self.code = code
        self.detail = detail


def call(request, timeout=600):
    key = os.environ.get("GMS_KEY")
    if not key:
        raise CallFailed("NO_API_KEY", "GMS_KEY is not set in this process")
    body = json.dumps(request, ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(ENDPOINT, data=body, method="POST",
                                 headers={"Authorization": "Bearer " + key, "Content-Type": "application/json"})
    start = time.monotonic()
    try:
        with urllib.request.urlopen(req, timeout=timeout) as res:
            response = json.loads(res.read().decode("utf-8"))
    except urllib.error.HTTPError as ex:
        text = ex.read().decode("utf-8", errors="replace").replace(key, "[REDACTED]")
        raise CallFailed(f"HTTP_{ex.code}", text[:2000])
    except (urllib.error.URLError, TimeoutError, OSError) as ex:
        raise CallFailed("NETWORK_ERROR", str(ex).replace(key, "[REDACTED]")[:500])
    return response, round(time.monotonic() - start, 3)
