"""Serve only the SDK PDF named by a live, verified parse result."""
import hashlib
from pathlib import Path
from fastapi.responses import Response
from ..api.errors import ApiError
from .sdk_queue_store import job_path, MAX_BYTES


def native_preview(envelope, root):
    doc=envelope.get('parsedDocument',{})
    preview=doc.get('extensions',{}).get('parseApi',{}).get('conversion',{}).get('preview')
    if not isinstance(preview,dict) or preview.get('renderBasis')!='SDK_NATIVE':
        raise ApiError(409,'HWP_PREVIEW_NOT_AVAILABLE','SDK 원본 미리보기가 없습니다.',None,False,{})
    try:
        path=job_path(Path(root),preview['artifactId'])/'native-preview.pdf'
        if path.is_symlink() or not path.is_file() or not 0<path.stat().st_size<=MAX_BYTES:raise ValueError()
        data=path.read_bytes()
        if not data.startswith(b'%PDF-') or len(data)!=preview['bytes'] or hashlib.sha256(data).hexdigest()!=preview['sha256']:raise ValueError()
    except (OSError,ValueError,KeyError,TypeError):
        raise ApiError(409,'HWP_PREVIEW_INTEGRITY_FAILED','SDK 미리보기 무결성을 확인하지 못했습니다.',None,False,{}) from None
    return Response(data,media_type='application/pdf',headers={'Cache-Control':'private, no-store',
                    'X-Source-Sha256':doc['fileSha256'],'X-PDF-Sha256':preview['sha256']})
