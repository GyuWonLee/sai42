#!/usr/bin/python3
"""제한된 SSH 수신기: 매니페스트와 크기를 제한한 JAR 하나만 받고 셸 입력은 받지 않는다."""
try:
    import fcntl
except ImportError:
    fcntl=None
import hashlib
import json
import os
import pathlib
import re
import shutil
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
import zipfile
import tarfile

RELEASES=pathlib.Path('/opt/sai42/releases')
OPS=pathlib.Path('/opt/sai42/shared/config/cd-v1')
STATE=pathlib.Path('/opt/sai42/state/current.json')
LEGACY_STATE=pathlib.Path('/opt/sai42/state/runtime067.json')
MAX_JAR=200*1024*1024

def manifest(value):
    if value.get('version')!=1 or value.get('project')!='s15-final/S15P31A509' or value.get('branch')!='backend' or value.get('protected') is not True:
        raise ValueError('Manifest scope rejected')
    for name,pattern in [('commit',r'[0-9a-f]{40}'),('jar_sha256',r'[0-9a-f]{64}'),('pipeline',r'[0-9]{1,12}'),('job',r'[0-9]{1,12}')]:
        if not isinstance(value.get(name),str) or not re.fullmatch(pattern,value[name]):raise ValueError('Invalid manifest identifier')
    return value

def incoming(stream,folder):
    with tarfile.open(fileobj=stream,mode='r|') as archive:
        first=archive.next()
        if first is None or first.name!='metadata.json' or not first.isfile() or first.size>4096:raise ValueError('Expected bounded manifest')
        meta=manifest(json.load(archive.extractfile(first)))
        second=archive.next()
        if second is None or second.name!='app.jar' or not second.isfile() or not 0<second.size<=MAX_JAR:raise ValueError('Expected bounded JAR')
        digest=hashlib.sha256()
        with archive.extractfile(second) as source,(folder/'app.jar').open('xb') as target:
            while data:=source.read(1024*1024):
                digest.update(data);target.write(data)
        if archive.next() is not None:raise ValueError('Additional archive members rejected')
        if digest.hexdigest()!=meta['jar_sha256']:raise ValueError('Artifact digest mismatch')
        return meta

def migrations(jar,folder):
    folder.mkdir()
    with zipfile.ZipFile(jar) as archive:
        if 'BOOT-INF/classes/application.yml' not in archive.namelist():raise ValueError('Expected Spring Boot JAR')
        count=0
        for item in archive.infolist():
            prefix='BOOT-INF/classes/db/migration/'
            if not item.filename.startswith(prefix) or item.is_dir():continue
            name=item.filename[len(prefix):]
            if not re.fullmatch(r'V[0-9_]+__[A-Za-z0-9_]+\.sql',name) or item.file_size>2*1024*1024:raise ValueError('Migration entry rejected')
            count+=1
            if count>1000:raise ValueError('Too many migrations')
            (folder/name).write_bytes(archive.read(item))
        if count==0:raise ValueError('No versioned migrations')
    return count

def ready():
    try:
        with urllib.request.urlopen('http://127.0.0.1:8080/actuator/health/readiness',timeout=3) as response:
            return response.status==200 and json.load(response).get('status')=='UP'
    except (OSError,ValueError):return False

def wait_ready():
    for _ in range(60):
        if ready():return True
        time.sleep(2)
    return False

def compose(path):
    resolved=path.resolve()
    if resolved.parent!=RELEASES.resolve():raise ValueError('Invalid release path')
    return ['docker','compose','--project-name','sai42-prod','--env-file',str(resolved/'ops/.env'),'-f',str(resolved/'ops/compose.yaml')]

def main():
    if fcntl is None:raise RuntimeError('Linux deployment host required')
    result={'success':False}
    release=None;previous=None;changed=False;stage='incoming'
    lock=open('/opt/sai42/state/deploy.lock','a')
    fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
    try:
        with tempfile.TemporaryDirectory(prefix='.incoming-',dir=RELEASES) as temporary:
            folder=pathlib.Path(temporary)
            meta=incoming(sys.stdin.buffer,folder)
            release=RELEASES/('ci-'+meta['commit'][:12]+'-'+meta['pipeline']+'-'+meta['job'])
            if release.exists():raise ValueError('Immutable release already exists')
            count=migrations(folder/'app.jar',folder/'migrations')
            release.mkdir(mode=0o750)
            shutil.move(folder/'app.jar',release/'app.jar')
            shutil.move(folder/'migrations',release/'migrations')
        result.update(commit=meta['commit'],pipeline=meta['pipeline'],job=meta['job'],migration_files=count,release=str(release))
        (release/'metadata.json').write_text(json.dumps(meta,indent=2))
        ops=release/'ops';shutil.copytree(OPS,ops)
        image='sai42/backend:ci-'+meta['commit'][:12]+'-'+meta['pipeline']
        build='sai42/backend-build:ci-'+meta['commit'][:12]+'-'+meta['pipeline']
        (ops/'.env').write_text('BACKEND_IMAGE='+image+'\nBUILD_IMAGE='+build+'\n')
        (release/'.dockerignore').write_text('*\n!app.jar\n!migrations/\n!migrations/**\n')
        log=release/'deploy.log';log.touch(mode=0o600)
        current=STATE if STATE.exists() else LEGACY_STATE
        previous=pathlib.Path(json.loads(current.read_text())['release']) if current.exists() else None
        if previous:compose(previous)
        def step(name,args,timeout=300):
            nonlocal stage
            stage=name
            print('DEPLOY_STEP '+name,flush=True)
            with log.open('a') as out:
                status=subprocess.run(args,stdout=out,stderr=subprocess.STDOUT,timeout=timeout).returncode
            if status:raise RuntimeError('Deployment step failed')
        command=compose(release)
        step('validate',command+['config','--quiet'])
        step('runtime_image',['docker','build','--label','org.opencontainers.image.revision='+meta['commit'],'-f',str(ops/'Dockerfile.runtime'),'-t',image,str(release)])
        step('ops_image',['docker','build','-f',str(ops/'Dockerfile.ops'),'-t',build,str(release)])
        step('migration_and_grants',command+['run','--rm','--no-deps','migrate'])
        activation=ops/'be3-activation.enabled'
        if activation.exists():
            if activation.read_text().strip()!='stage3-only-v1':
                raise RuntimeError('Invalid BE3 activation policy')
            # 역할을 미리 생성하고 워커·복구 실행을 OFF로 둔 뒤 진행 중인 작업을 모두 비워야 한다.
            step('be3_configure_and_check',command+['run','--rm','--no-deps','be3-configure'])
        step('s3_smoke',command+['run','--rm','--no-deps','s3-smoke'])
        changed=True
        step('switch_backend',command+['up','-d','--no-deps','backend'])
        stage='readiness'
        if not wait_ready():raise RuntimeError('Readiness failed')
        newstate={'release':str(release),'commit':meta['commit'],'pipeline':meta['pipeline'],'readiness':'UP',
                  'previous_release':str(previous) if previous else None}
        temp=STATE.with_suffix('.new');temp.write_text(json.dumps(newstate));temp.chmod(0o640);temp.replace(STATE)
        result.update(success=True,readiness='UP')
    except Exception as error:
        result.update(failed_stage=stage,error_type=type(error).__name__)
        if changed and previous:
            try:
                with (release/'rollback.log').open('w') as log:
                    code=subprocess.run(compose(previous)+['up','-d','--no-deps','backend'],stdout=log,stderr=subprocess.STDOUT,timeout=120).returncode
                (release/'rollback.log').chmod(0o600)
                result['previous_app_restored']=code==0 and wait_ready()
            except Exception:result['previous_app_restored']=False
        result['schema_rollback_performed']=False
    finally:
        if release and release.exists():
            output=release/'result.json';output.write_text(json.dumps(result,indent=2));output.chmod(0o600)
        print('CD_RESULT '+json.dumps(result),flush=True)
        lock.close()
    return 0 if result['success'] else 1

if __name__=='__main__':sys.exit(main())
