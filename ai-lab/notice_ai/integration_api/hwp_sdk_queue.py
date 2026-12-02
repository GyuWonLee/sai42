"""HWP SDK conversion offload; original identity/validation/derived-coordinate policy is shared."""
import json
from pathlib import Path
import time
import threading
from .hwp_sdk import HwpSdkStep, SdkFailure, sha256
from .sdk_queue_store import atomic


class QueuedHwpSdkStep(HwpSdkStep):
    def __init__(self, parser, root, timeout=120):
        super().__init__(parser, dict(MODE='LOCAL_OPT_IN',WORK_ROOT=str(root),TIMEOUT=str(timeout),
                                     BIN='',PYTHON='',LICENSE=''))
        self.queue_root=Path(root)
        self.local=threading.local()

    def __call__(self,*args,**kwargs):
        self.local.work=None
        doc=super().__call__(*args,**kwargs)
        work=self.local.work
        conversion=doc.get('extensions',{}).get('parseApi',{}).get('conversion')
        if work is not None and conversion and conversion.get('converted'):
            path=work/'native-preview.pdf'
            if path.is_file() and not path.is_symlink():
                try:
                    import pymupdf
                    with pymupdf.open(path) as pdf:
                        if not 1<=len(pdf)<=500 or pdf.is_encrypted:raise ValueError()
                        conversion['preview']=dict(artifactId=work.name,sha256=sha256(path),pages=len(pdf),
                                                   bytes=path.stat().st_size,renderBasis='SDK_NATIVE',searchableText=False)
                except Exception:pass
        return doc

    def readiness(self):
        try:
            worker=json.loads((self.queue_root/'worker.json').read_text())
            ready=worker['state']=='READY' and worker['sdkVersion']=='203.0.113.10' and 0<=time.time()-worker['at']<30
        except (OSError,ValueError,KeyError,TypeError):
            ready=False
        if self.closed:ready=False
        return dict(state='READY' if ready else 'UNAVAILABLE',reason=None if ready else 'SDK_REMOTE_WORKER_UNAVAILABLE',
                    scope='OPERATOR_SSH_WORKER',adapterVersion='hwp-sdk-ssh-queue-1')

    def _run_child(self, args, work, checkpoint, deadline):
        self.local.work=work
        # Never execute paths or commands supplied by a request or by the remote worker.
        atomic(work/'request.json',dict(inputSha256=sha256(work/'input.hwp'),
                                       deadline=time.time()+max(0,deadline-time.monotonic())))
        finished=False
        try:
            while time.monotonic()<deadline:
                checkpoint('PARSING',{'step':'HWP_SDK_REMOTE_WAIT'})
                if self.closed:raise SdkFailure('SDK_CLOSED')
                if (work/'done.json').exists():
                    result=json.loads((work/'done.json').read_text())
                    finished=True
                    return result['returncode']
                time.sleep(.1)
            raise SdkFailure('SDK_TIMEOUT')
        finally:
            if not finished:atomic(work/'cancelled.json',dict(cancelled=True))
