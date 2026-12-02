"""Windows SDK worker: outbound existing SSH only, sequential child isolation, no HTTP listener."""
import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import shlex
import subprocess
import sys
import threading
import time
import uuid


def ssh_command(a):
    command = ['ssh', '-T']
    if a.ssh_config:
        config = Path(a.ssh_config)
        if not config.is_absolute() or not config.is_file():
            raise ValueError('SSH_CONFIG_FILE_REQUIRED')
        command += ['-F', str(config)]
    return command + ['-i',a.ssh_key,'-o','BatchMode=yes','-o','IdentitiesOnly=yes','-o','ConnectTimeout=10',
             '-o','StrictHostKeyChecking=yes','-o','UserKnownHostsFile='+a.known_hosts,a.host,
             'sudo -n -u sai42-ai /usr/bin/python3 '+shlex.quote(a.helper)+' --root '+shlex.quote(a.queue_root)]


def main():
    ap=argparse.ArgumentParser()
    for key in ('host','ssh-key','known-hosts','sdk-bin','sdk-license','sdk-python','work-root','helper','queue-root'):
        ap.add_argument('--'+key,required=True)
    ap.add_argument('--stop-file',required=True)
    ap.add_argument('--ssh-config',help='Operator-owned SSH config, for an existing ProxyJump route')
    a=ap.parse_args()
    if sys.platform!='win32':raise SystemExit('WINDOWS_REQUIRED')
    work_root=Path(a.work_root).resolve()
    if not str(work_root).isascii():raise SystemExit('ASCII_WORK_ROOT_REQUIRED')
    work_root.mkdir(parents=True,exist_ok=True)
    from .hwp_sdk import SDK_PINS,sha256
    if any(sha256(Path(a.sdk_bin)/name)!=pin for name,pin in SDK_PINS.items()):raise SystemExit('SDK_PIN_MISMATCH')
    worker=str(uuid.uuid4());stop=threading.Event()
    command=ssh_command(a)
    def request(payload):
        q=subprocess.run(command,input=json.dumps(dict(payload,workerId=worker)).encode(),capture_output=True,timeout=35,creationflags=subprocess.CREATE_NO_WINDOW)
        if q.returncode:raise RuntimeError('SSH_QUEUE_UNAVAILABLE')
        return json.loads(q.stdout)
    def heartbeat():
        while not stop.wait(8):
            try:request({'op':'heartbeat'})
            except Exception:pass
    threading.Thread(target=heartbeat,daemon=True).start()
    print(json.dumps({'event':'STARTED','workerId':worker}),flush=True)
    try:
        while not Path(a.stop_file).exists():
            try:
                job=request({'op':'poll'})
                if job['status']!='JOB':
                    time.sleep(1);continue
                folder=work_root/job['jobId'];folder.mkdir(exist_ok=False)
                source=base64.b64decode(job['inputBase64'],validate=True)
                if hashlib.sha256(source).hexdigest()!=job['inputSha256']:raise ValueError('INPUT_HASH_MISMATCH')
                inp=folder/'input.hwp';inp.write_bytes(source);out=folder/'converted.hwpx'
                script=folder/'sdk_worker.py';script.write_bytes(Path(__file__).with_name('sdk_worker.py').read_bytes())
                (folder/'sdk_equations.py').write_bytes(Path(__file__).with_name('sdk_equations.py').read_bytes())
                env=dict(os.environ,TEMP=str(folder),TMP=str(folder),PYTHONDONTWRITEBYTECODE='1',PYTHONIOENCODING='utf-8')
                env.pop('NOTICE_AI_INTERNAL_TOKEN',None)
                preview=folder/'native-preview.pdf'
                proc=subprocess.Popen([a.sdk_python,'-I','-B','-X','utf8',str(script),'--bin',a.sdk_bin,'--license',a.sdk_license,'--input',str(inp),'--output',str(out),'--preview-output',str(preview)],env=env,cwd=a.sdk_bin,stdin=subprocess.DEVNULL,stdout=subprocess.PIPE,stderr=subprocess.PIPE,creationflags=subprocess.CREATE_NO_WINDOW)
                try:
                    stdout,_=proc.communicate(timeout=max(1,min(120,job['deadline']-time.time())))
                    rc=proc.returncode
                except subprocess.TimeoutExpired:
                    subprocess.run(['taskkill','/PID',str(proc.pid),'/T','/F'],capture_output=True,creationflags=subprocess.CREATE_NO_WINDOW)
                    stdout,_=proc.communicate(timeout=10);rc=124
                events=[]
                for line in stdout.decode('utf-8',errors='replace').splitlines():
                    try:
                        value=json.loads(line)
                        if isinstance(value,dict) and 'stage' in value:events.append(value)
                    except ValueError:pass
                payload=dict(op='complete',jobId=job['jobId'],claimToken=job['claimToken'],returncode=rc if rc in (0,10,11,12,13,14,20,30,124) else 20,events=events)
                if rc==0:
                    data=out.read_bytes();payload.update(outputBase64=base64.b64encode(data).decode(),outputSha256=hashlib.sha256(data).hexdigest())
                    if preview.is_file() and any(e.get('stage')=='preview_saved' for e in events):
                        data=preview.read_bytes();payload.update(previewBase64=base64.b64encode(data).decode(),previewSha256=hashlib.sha256(data).hexdigest())
                response=request(payload)
                print(json.dumps(dict(event='JOB_FINISHED',jobId=job['jobId'],returncode=rc,accepted=response['status'])),flush=True)
            except Exception as error:
                print(json.dumps(dict(event='WORKER_ERROR',type=type(error).__name__)),flush=True)
                time.sleep(2)
    finally:
        stop.set()


if __name__=='__main__':main()
