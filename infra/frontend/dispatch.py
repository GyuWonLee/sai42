#!/usr/bin/python3
"""백엔드·프론트엔드 매니페스트만 분기하며 백엔드 수신기는 그대로 유지한다."""
import json,subprocess,sys,tarfile,tempfile

def dispatch(source, targets):
    # subprocess에는 Python 버퍼의 논리 커서가 아닌 원시 파일 디스크립터가 전달된다.
    with tempfile.TemporaryFile(buffering=0) as stream:
        total=0
        while data:=source.read(1024*1024):
            total+=len(data)
            if total>210*1024*1024:raise ValueError('Archive too large')
            stream.write(data)
        stream.seek(0)
        with tarfile.open(fileobj=stream,mode='r:') as t:
            member=t.next()
            if member is None or member.name!='metadata.json' or not member.isfile() or member.size>4096:raise ValueError('Manifest required')
            meta=json.load(t.extractfile(member))
            branch='ai' if meta.get('branch')=='backend' and meta.get('component')=='ai' else meta.get('branch')
        if branch not in targets:raise ValueError('Unsupported deployment scope')
        stream.seek(0)
        return subprocess.run([targets[branch]],stdin=stream,timeout=900).returncode

def main():
    return dispatch(sys.stdin.buffer,{
        'backend':'/usr/local/libexec/sai42-cd-receive.backend-v1',
        'frontend':'/usr/local/libexec/sai42-frontend-receive',
        'ai':'/usr/local/libexec/sai42-ai-forward'})

if __name__=='__main__':sys.exit(main())
