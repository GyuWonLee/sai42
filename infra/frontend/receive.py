#!/usr/bin/python3
"""크기를 제한한 정적 빌드만 수신하며 셸·코드 실행이나 Nginx 설정 변경은 하지 않는다."""
import fcntl,hashlib,json,os,pathlib,re,shutil,sys,tarfile,tempfile,time,urllib.request
BASE=pathlib.Path('/var/www/sai42-frontend')
MAX_ARTIFACT=100*1024*1024

def manifest(m):
    if m.get('version')!=1 or m.get('project')!='s15-final/S15P31A509' or m.get('branch')!='frontend' or m.get('protected') is not True:
        raise ValueError('Manifest scope rejected')
    for k,p in [('commit',r'[0-9a-f]{40}'),('pipeline',r'[0-9]{1,12}'),('job',r'[0-9]{1,12}'),('artifact_sha256',r'[0-9a-f]{64}')]:
        if not isinstance(m.get(k),str) or not re.fullmatch(p,m[k]):raise ValueError('Invalid manifest')
    return m

def incoming(stream,folder):
    with tarfile.open(fileobj=stream,mode='r|') as t:
        first=t.next()
        if first is None or first.name!='metadata.json' or not first.isfile() or first.size>4096:raise ValueError('Manifest required')
        m=manifest(json.load(t.extractfile(first)))
        second=t.next()
        if second is None or second.name!='site.tar.gz' or not second.isfile() or not 0<second.size<=MAX_ARTIFACT:raise ValueError('Static artifact required')
        digest=hashlib.sha256()
        with t.extractfile(second) as src,(folder/'site.tar.gz').open('xb') as dst:
            while data:=src.read(1024*1024):digest.update(data);dst.write(data)
        if t.next() is not None:raise ValueError('Extra members rejected')
        if digest.hexdigest()!=m['artifact_sha256']:raise ValueError('Digest mismatch')
        return m

def unpack(archive,folder):
    with tarfile.open(archive,'r:gz') as t:
        members=t.getmembers();names=set()
        if len(members)>5000 or sum(m.size for m in members)>250*1024*1024:raise ValueError('Expanded size limit')
        for m in members:
            target=(folder/m.name).resolve()
            if not target.is_relative_to(folder.resolve()) or not (m.isfile() or m.isdir()) or target in names:raise ValueError('Unsafe archive')
            names.add(target)
        t.extractall(folder,filter='data')
    if not (folder/'index.html').is_file() or not (folder/'assets').is_dir():raise ValueError('Incomplete static build')
    for p in folder.rglob('*'):p.chmod(0o755 if p.is_dir() else 0o644)

def switch(target):
    temp=BASE/'current.next'
    if temp.is_symlink():temp.unlink()
    temp.symlink_to(target);temp.replace(BASE/'current')

def health():
    for path,kind in [('/','html'),('/login','html'),('/actuator/health/readiness','health')]:
        with urllib.request.urlopen('https://sai42.kr'+path,timeout=15) as q:
            data=q.read()
            if q.status!=200:raise ValueError('HTTP check failed')
            if kind=='html' and (q.headers.get_content_type()!='text/html' or b'<div id="root"' not in data):raise ValueError('HTML check failed')
            if kind=='health' and json.loads(data).get('status')!='UP':raise ValueError('Backend check failed')

def main():
    lock=open('/opt/sai42/state/deploy.lock','a');fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
    previous=None;changed=False;result={'success':False,'component':'frontend'}
    try:
        with tempfile.TemporaryDirectory(prefix='.incoming-',dir=BASE) as temporary:
            folder=pathlib.Path(temporary);m=incoming(sys.stdin.buffer,folder)
            release=BASE/'releases'/('ci-'+m['commit'][:12]+'-'+m['pipeline']+'-'+m['job'])
            if release.exists():raise ValueError('Immutable release exists')
            release.mkdir(mode=0o755);unpack(folder/'site.tar.gz',release)
        shared=BASE/'shared'/'assets';shared.mkdir(parents=True,exist_ok=True)
        for src in (release/'assets').iterdir():
            if not src.is_file():raise ValueError('Asset directory rejected')
            dst=shared/src.name
            if dst.exists():
                if hashlib.sha256(src.read_bytes()).digest()!=hashlib.sha256(dst.read_bytes()).digest():raise ValueError('Asset collision')
            else:shutil.copyfile(src,dst);dst.chmod(0o644)
        previous=os.readlink(BASE/'current');switch(str(release));changed=True;health()
        result.update(success=True,release=str(release),previous=previous,commit=m['commit'],pipeline=m['pipeline'],job=m['job'],artifact_sha256=m['artifact_sha256'],at=time.time())
        state=BASE/'current.json.next';state.write_text(json.dumps(result,indent=2));state.replace(BASE/'current.json')
        (release/'metadata.json').write_text(json.dumps(m,indent=2))
    except Exception as ex:
        result['errorType']=type(ex).__name__
        if changed and previous:
            switch(previous)
            try:health();result['previousRestored']=True
            except Exception:result['previousRestored']=False
    finally:lock.close()
    print('CD_RESULT '+json.dumps(result),flush=True)
    return 0 if result['success'] else 1

if __name__=='__main__':sys.exit(main())
