#!/usr/bin/python3
"""Restricted AI release receiver. Preserves tokens, models, runtime config and job data."""
import fcntl,hashlib,json,os,pathlib,pwd,re,subprocess,sys,tarfile,tempfile,time,urllib.request
BASE=pathlib.Path('/opt/sai42-ai');MAX_SOURCE=100*1024*1024

def manifest(m):
    if m.get('version')!=1 or m.get('project')!='s15-final/S15P31A509' or m.get('branch')!='backend' or m.get('component')!='ai' or m.get('protected') is not True:raise ValueError('Manifest scope rejected')
    for k,p in [('commit',r'[0-9a-f]{40}'),('pipeline',r'[0-9]{1,12}'),('job',r'[0-9]{1,12}'),('artifact_sha256',r'[0-9a-f]{64}')]:
        if not isinstance(m.get(k),str) or not re.fullmatch(p,m[k]):raise ValueError('Invalid manifest')
    return m

def incoming(stream,folder):
    with tarfile.open(fileobj=stream,mode='r|') as t:
        first=t.next()
        if first is None or first.name!='metadata.json' or not first.isfile() or first.size>4096:raise ValueError('Manifest required')
        m=manifest(json.load(t.extractfile(first)));second=t.next()
        if second is None or second.name!='source.tar' or not second.isfile() or not 0<second.size<=MAX_SOURCE:raise ValueError('Source required')
        digest=hashlib.sha256()
        with t.extractfile(second) as src,(folder/'source.tar').open('xb') as dst:
            while data:=src.read(1024*1024):digest.update(data);dst.write(data)
        if t.next() is not None or digest.hexdigest()!=m['artifact_sha256']:raise ValueError('Archive digest or members rejected')
        return m

def unpack(archive,folder):
    with tarfile.open(archive,'r:') as t:
        members=t.getmembers();seen=set()
        if len(members)>5000 or sum(m.size for m in members)>MAX_SOURCE:raise ValueError('Size limit')
        for m in members:
            p=pathlib.PurePosixPath(m.name);target=(folder/m.name).resolve()
            if not target.is_relative_to(folder.resolve()) or not (m.isfile() or m.isdir()) or target in seen:raise ValueError('Unsafe archive')
            if p.parts[0] not in ('ai-lab','infra','.gitlab','.gitlab-ci.yml'):raise ValueError('Unexpected source path')
            if any(v in ('.env','.git') for v in p.parts) or p.suffix in ('.pem','.key','.sqlite'):raise ValueError('Private artifact rejected')
            seen.add(target)
        t.extractall(folder,filter='data')
    for p in folder.rglob('*'):p.chmod(0o755 if p.is_dir() else 0o644)
    for name in ('ai-lab/requirements/ci.lock.txt','infra/ai/parser-project/uv.lock','ai-lab/notice_ai/integration_api/deployment.py'):
        if not (folder/name).is_file():raise ValueError('Incomplete release')

def switch(target):
    p=BASE/'current.next'
    if p.is_symlink():p.unlink()
    p.symlink_to(target);p.replace(BASE/'current')

def ready():
    for attempt in range(30):
        try:
            with urllib.request.urlopen('http://127.0.0.1:8768/health/ready',timeout=5) as q:
                if q.status==200 and json.load(q).get('status')=='UP':return True
        except Exception:pass
        time.sleep(1)
    return False

def main():
    lock=open(BASE/'deploy.lock','a');fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
    previous=(BASE/'current').resolve();release=None;changed=False;r={'success':False,'component':'ai'}
    try:
        with tempfile.TemporaryDirectory(prefix='.incoming-',dir=BASE) as d:
            folder=pathlib.Path(d);m=incoming(sys.stdin.buffer,folder)
            release=BASE/'releases'/('ci-'+m['commit'][:12]+'-'+m['pipeline']+'-'+m['job'])
            if release.exists():raise ValueError('Immutable release exists')
            release.mkdir(mode=0o755);unpack(folder/'source.tar',release)
        log=release/'deploy.log';log.touch(mode=0o600)
        env=dict(os.environ,UV_NO_PROGRESS='1',UV_LINK_MODE='copy',UV_CACHE_DIR=str(BASE/'uv-cache'),UV_SYSTEM_CERTS='true',HF_HUB_OFFLINE='1',TRANSFORMERS_OFFLINE='1',PYTHONDONTWRITEBYTECODE='1',OMP_NUM_THREADS='2',MKL_NUM_THREADS='2')
        uv=str(BASE/'tools/uv')
        def step(label,args,runenv=env):
            r['stage']=label;print('AI_DEPLOY_STEP '+label,flush=True)
            with log.open('a') as out:
                if subprocess.run(args,env=runenv,cwd=release/'ai-lab',stdout=out,stderr=subprocess.STDOUT,timeout=600).returncode:raise RuntimeError('Deployment step failed')
        for name,pin in [('api','ai-lab/requirements/ci.lock.txt'),('parser','infra/ai/parser-project/uv.lock')]:
            destination=release/('.venv-'+name)
            if (release/pin).read_bytes()==(previous/pin).read_bytes():destination.symlink_to((previous/('.venv-'+name)).resolve())
            elif name=='api':
                step('api-env',[uv,'venv','--python','/usr/bin/python3.12',str(destination)])
                step('api-dependencies',[uv,'pip','install','--python',str(destination/'bin/python'),'--require-hashes','--only-binary=:all:','-r',str(release/pin)])
            else:
                parser_env=dict(env,UV_PROJECT_ENVIRONMENT=str(destination))
                step('parser-dependencies',[uv,'sync','--project',str(release/'infra/ai/parser-project'),'--locked','--no-dev','--no-install-project','--no-build','--python','/usr/bin/python3.12'],parser_env)
        checks=pathlib.Path('/var/cache/sai42-ai')/('checks-'+m['pipeline']+'-'+m['job']);checks.mkdir(mode=0o700)
        user=pwd.getpwnam('sai42-ai');os.chown(checks,user.pw_uid,user.pw_gid)
        runenv=dict(env,PYTHONPATH=str(release/'ai-lab'))
        step('required-checks',['runuser','-u','sai42-ai','--',str(release/'.venv-api/bin/python'),'-B','ci/run_required.py','--strict-env','--out',str(checks/'required')],runenv)
        runenv['NOTICE_AI_PARSER_PYTHON']=str(release/'.venv-parser/bin/python')
        step('real-parser-smoke',['runuser','-u','sai42-ai','--',str(release/'.venv-api/bin/python'),'-B','-m','unittest','notice_ai.integration_api.tests.test_portable.PortableParsing','-v'],runenv)
        switch(str(release));changed=True
        step('restart',['systemctl','restart','sai42-ai'])
        if not ready():raise RuntimeError('Readiness failed')
        r.update(success=True,commit=m['commit'],pipeline=m['pipeline'],job=m['job'],release=str(release),previous=str(previous),readiness='UP',artifact_sha256=m['artifact_sha256'])
        state=BASE/'current.json.next';state.write_text(json.dumps(r,indent=2));state.replace(BASE/'current.json')
    except Exception as ex:
        r['errorType']=type(ex).__name__
        if changed:
            switch(str(previous));subprocess.run(['systemctl','restart','sai42-ai'],timeout=180,capture_output=True);r['previousRestored']=ready()
    finally:
        if release and release.exists():(release/'result.json').write_text(json.dumps(r,indent=2))
        lock.close()
    print('CD_RESULT '+json.dumps(r),flush=True);return 0 if r['success'] else 1

if __name__=='__main__':sys.exit(main())
