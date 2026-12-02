"""Signed-URL download adapter. Same rules as ``notice_ai.api.download.fetch`` (expiry before any request, size
cap while streaming, sha256 compare, no URL in messages) with a separate FILE_TOO_LARGE code, which the shared
function folds into DOWNLOAD_FAILED. The shared module is not changed.
"""
import hashlib
import socket
import urllib.error
import urllib.request
from datetime import datetime, timezone

OK = "OK"
SIGNED_URL_EXPIRED = "SIGNED_URL_EXPIRED"
DOWNLOAD_FAILED = "DOWNLOAD_FAILED"
FILE_TOO_LARGE = "FILE_TOO_LARGE"
HASH_MISMATCH = "HASH_MISMATCH"


def fetch(url, expires_at, expected_sha256, dest, max_bytes, timeout, now=None):
    """Returns (status, sha256|None, size, message|None). Never raises for network/file problems."""
    now = now or datetime.now(timezone.utc)
    if expires_at.tzinfo is None:
        expires_at = expires_at.replace(tzinfo=timezone.utc)
    if now >= expires_at:
        return SIGNED_URL_EXPIRED, None, 0, "다운로드 전에 URL 만료 시각이 지났습니다."
    digest, size = hashlib.sha256(), 0
    try:
        with urllib.request.urlopen(url, timeout=timeout) as res, open(dest, "wb") as out:
            while True:
                chunk = res.read(1 << 16)
                if not chunk:
                    break
                size += len(chunk)
                if size > max_bytes:
                    return FILE_TOO_LARGE, None, size, f"파일 크기 상한({max_bytes} bytes) 초과"
                digest.update(chunk)
                out.write(chunk)
    except urllib.error.HTTPError as ex:
        return DOWNLOAD_FAILED, None, size, f"HTTP {ex.code}"
    except (urllib.error.URLError, socket.timeout, TimeoutError, OSError) as ex:
        return DOWNLOAD_FAILED, None, size, type(ex).__name__
    sha = digest.hexdigest()
    if sha != expected_sha256:
        return HASH_MISMATCH, sha, size, "받은 파일의 sha256이 요청 값과 다릅니다."
    return OK, sha, size, None
