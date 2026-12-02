"""Private filesystem transport for the operator's existing SSH connection; no listener or secrets."""
import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import re
import time
import uuid

MAX_BYTES = 50 * 1024 * 1024


def atomic(path, value):
    tmp = path.with_name(path.name + '.' + uuid.uuid4().hex + '.tmp')
    tmp.write_text(json.dumps(value), encoding='utf-8')
    os.replace(tmp, path)


def job_path(root, name):
    if not isinstance(name, str) or not re.fullmatch(r'req-[0-9a-f]{32}', name):
        raise ValueError('JOB_ID_INVALID')
    path = root / name
    if path.is_symlink() or path.resolve().parent != root.resolve():
        raise ValueError('JOB_PATH_INVALID')
    return path


def dispatch(root, request, now=None):
    now = time.time() if now is None else now
    worker = str(uuid.UUID(request['workerId']))
    op = request['op']
    if op in ('poll','heartbeat'):
        previous = root / 'worker.json'
        if previous.exists():
            state = json.loads(previous.read_text())
            if state['workerId'] != worker and now - state['at'] < 30:
                return {'status': 'BUSY'}
        atomic(previous, dict(workerId=worker, at=now, state='READY', sdkVersion='203.0.113.10'))
        if op == 'heartbeat':return {'status':'READY'}
        for item in sorted(root.glob('req-*/request.json')):
            work = job_path(root, item.parent.name)
            if (work/'cancelled.json').exists():
                continue
            payload = json.loads(item.read_text())
            if payload['deadline'] <= now:
                continue
            try:
                item.rename(work/'claimed.json')
            except FileNotFoundError:
                continue
            token = uuid.uuid4().hex
            atomic(work/'lease.json', dict(workerId=worker, token=token))
            source = work/'input.hwp'
            if source.is_symlink() or source.stat().st_size > MAX_BYTES:
                raise ValueError('INPUT_INVALID')
            data = source.read_bytes()
            if hashlib.sha256(data).hexdigest() != payload['inputSha256']:
                raise ValueError('INPUT_HASH_MISMATCH')
            return dict(status='JOB', jobId=work.name, claimToken=token, deadline=payload['deadline'],
                        inputSha256=payload['inputSha256'], inputBase64=base64.b64encode(data).decode())
        return {'status': 'IDLE'}
    if op != 'complete':
        raise ValueError('OP_INVALID')
    work = job_path(root, request['jobId'])
    lease = json.loads((work/'lease.json').read_text())
    claimed = json.loads((work/'claimed.json').read_text())
    if (work/'cancelled.json').exists() or now >= claimed['deadline']:
        return {'status': 'EXPIRED'}
    if lease != dict(workerId=worker, token=request['claimToken']):
        raise ValueError('CLAIM_MISMATCH')
    if (work/'done.json').exists():
        return {'status': 'ALREADY_COMPLETED'}
    rc = request['returncode']
    if type(rc) is not int or rc not in (0,10,11,12,13,14,20,30,124):
        raise ValueError('RETURN_CODE_INVALID')
    events = request['events']
    if not isinstance(events,list) or len(events)>30:
        raise ValueError('EVENTS_INVALID')
    safe = [{k:v for k,v in e.items() if k in ('stage','code','result','version','type')} for e in events]
    if rc == 0:
        if not any(e.get('stage')=='initialized' and e.get('result')==1 for e in safe) or not {'opened','saved','finalized'} <= {e.get('stage') for e in safe}:
            raise ValueError('SDK_LIFECYCLE_INCOMPLETE')
        encoded = request.get('outputBase64','')
        if len(encoded)>MAX_BYTES*4//3+4:
            raise ValueError('OUTPUT_TOO_LARGE')
        output = base64.b64decode(encoded, validate=True)
        if not output or len(output)>MAX_BYTES or hashlib.sha256(output).hexdigest()!=request.get('outputSha256'):
            raise ValueError('OUTPUT_HASH_MISMATCH')
        target = work/'converted.hwpx.tmp'
        target.write_bytes(output)
        os.replace(target,work/'converted.hwpx')
        if request.get('previewBase64'):
            encoded=request['previewBase64']
            if len(encoded)>MAX_BYTES*4//3+4:raise ValueError('PREVIEW_TOO_LARGE')
            preview=base64.b64decode(encoded,validate=True)
            if not preview.startswith(b'%PDF-') or len(preview)>MAX_BYTES or hashlib.sha256(preview).hexdigest()!=request.get('previewSha256'):
                raise ValueError('PREVIEW_HASH_MISMATCH')
            tmp=work/'native-preview.pdf.tmp';tmp.write_bytes(preview);os.replace(tmp,work/'native-preview.pdf')
    (work/'sdk-events.jsonl').write_text(''.join(json.dumps(e)+'\n' for e in safe),encoding='utf-8')
    atomic(work/'done.json',dict(returncode=rc))
    return {'status':'COMPLETED'}


if __name__ == '__main__':
    ap=argparse.ArgumentParser();ap.add_argument('--root',required=True);args=ap.parse_args()
    root=Path(args.root)
    if not root.is_absolute() or not root.is_dir() or root.is_symlink():
        raise SystemExit('QUEUE_ROOT_INVALID')
    try:
        raw=__import__('sys').stdin.buffer.read(MAX_BYTES*3+4096)
        print(json.dumps(dispatch(root,json.loads(raw))))
    except Exception:
        print(json.dumps({'status':'ERROR','code':'SDK_QUEUE_PROTOCOL_REJECTED'}))
        raise SystemExit(2)
