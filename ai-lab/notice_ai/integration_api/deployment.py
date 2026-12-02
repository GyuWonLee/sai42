"""Explicit deployment entry point. No install, daemon registration, port fallback or secret printing.

Profiles describe runtime prerequisites, not a grant of SDK operating rights. The ordinary
localhost development CLI is unchanged. A single process owns each job store and SDK queue.
"""
import argparse
import importlib.metadata
import ipaddress
import json
import os
from pathlib import Path
import struct
import sys


class DeploymentError(ValueError):
    pass


FIELDS = {'profile','host','port','dataDir','parserPython','parserTempDir','modelDir','requireModel','threads','sdk','ocr','sdkQueue'}
SDK_FIELDS = {'bin','python','license','workRoot','timeout'}
REQUIRED_API = {'fastapi':'0.162.0','pydantic':'2.14.2','uvicorn':'0.54.0','httpx':'0.28.1','psutil':'7.2.2'}


def _path(value, code, *, resolve_leaf=True):
    if not isinstance(value, str) or not value or not Path(value).is_absolute():
        raise DeploymentError(code)
    path = Path(value)
    # A venv's bin/python is commonly a symlink. Resolving that last component changes
    # the launch path to the base interpreter and loses pyvenv.cfg/site-packages.
    return path.resolve() if resolve_leaf else path.parent.resolve() / path.name


def validate(config, env=None, platform=None):
    env = os.environ if env is None else env
    platform = sys.platform if platform is None else platform
    if not isinstance(config, dict) or set(config)-FIELDS:
        raise DeploymentError('CONFIG_FIELDS_INVALID')
    c = dict(config)
    profile = c.get('profile')
    if profile not in ('windows-hwp','linux-base'):
        raise DeploymentError('PROFILE_INVALID')
    if (profile == 'windows-hwp' and platform != 'win32') or (profile == 'linux-base' and platform != 'linux'):
        raise DeploymentError('PROFILE_OS_MISMATCH')
    token = env.get('NOTICE_AI_INTERNAL_TOKEN','')
    if len(token) < 32 or any(ch.isspace() for ch in token):
        raise DeploymentError('AUTH_TOKEN_REQUIRED_32_NONSPACE_CHARS')
    try:
        address = ipaddress.ip_address(c.get('host','127.0.0.1'))
    except ValueError:
        raise DeploymentError('HOST_MUST_BE_IP_LITERAL') from None
    if address.is_multicast:
        raise DeploymentError('HOST_INVALID')
    c['host'] = str(address)
    c.setdefault('port',8768)
    if type(c['port']) is not int or not 1 <= c['port'] <= 65535:
        raise DeploymentError('PORT_INVALID')
    c.setdefault('threads',4)
    if type(c['threads']) is not int or not 1 <= c['threads'] <= 8:
        raise DeploymentError('THREADS_INVALID')
    c.setdefault('requireModel',False)
    if type(c['requireModel']) is not bool:
        raise DeploymentError('REQUIRE_MODEL_INVALID')
    ocr=c.get('ocr')
    if ocr is not None:
        if not isinstance(ocr,dict) or set(ocr) != {'python','modelDir'}:
            raise DeploymentError('OCR_CONFIG_FIELDS_INVALID')
        ocr=dict(ocr)
        ocr['python']=str(_path(ocr['python'],'OCR_PYTHON_ABSOLUTE_REQUIRED',resolve_leaf=False))
        ocr['modelDir']=str(_path(ocr['modelDir'],'OCR_MODEL_DIR_ABSOLUTE_REQUIRED'))
        if not Path(ocr['python']).is_file() or not Path(ocr['modelDir']).is_dir():
            raise DeploymentError('OCR_RUNTIME_NOT_FOUND')
        c['ocr']=ocr
    code_root = Path(__file__).resolve().parents[2]
    data = _path(c.get('dataDir'),'DATA_DIR_ABSOLUTE_REQUIRED')
    if data == code_root or code_root in data.parents or data in code_root.parents:
        raise DeploymentError('DATA_DIR_MUST_BE_OUTSIDE_CODE')
    c['dataDir'] = str(data)
    parser = _path(c.get('parserPython'),'PARSER_PYTHON_ABSOLUTE_REQUIRED',resolve_leaf=False)
    if not parser.is_file():
        raise DeploymentError('PARSER_PYTHON_NOT_FOUND')
    c['parserPython'] = str(parser)
    temp = _path(c.get('parserTempDir'),'PARSER_TEMP_ABSOLUTE_REQUIRED')
    if temp == code_root or code_root in temp.parents or temp in code_root.parents:
        raise DeploymentError('PARSER_TEMP_MUST_BE_OUTSIDE_CODE')
    c['parserTempDir'] = str(temp)
    if c.get('modelDir'):
        c['modelDir'] = str(_path(c['modelDir'],'MODEL_DIR_ABSOLUTE_REQUIRED'))
    elif c['requireModel']:
        raise DeploymentError('MODEL_DIR_REQUIRED')
    if c.get('sdkQueue') is not None:
        if profile != 'linux-base' or c.get('sdk'):
            raise DeploymentError('SDK_QUEUE_PROFILE_INVALID')
        queue=_path(c['sdkQueue'],'SDK_QUEUE_ABSOLUTE_REQUIRED')
        if queue==code_root or code_root in queue.parents or queue in code_root.parents:
            raise DeploymentError('SDK_QUEUE_MUST_BE_OUTSIDE_CODE')
        c['sdkQueue']=str(queue)
    if profile == 'linux-base':
        if c.get('sdk'):
            raise DeploymentError('LINUX_PROFILE_HAS_NO_WINDOWS_SDK')
        c['sdk'] = None
    else:
        sdk = c.get('sdk')
        if not isinstance(sdk,dict) or set(sdk) != SDK_FIELDS:
            raise DeploymentError('SDK_CONFIG_FIELDS_INVALID')
        sdk = dict(sdk)
        for key in ('bin','python','license','workRoot'):
            sdk[key] = str(_path(sdk[key],'SDK_PATH_ABSOLUTE_REQUIRED'))
            if key != 'python' and not sdk[key].isascii():
                raise DeploymentError('SDK_PATH_ASCII_REQUIRED')
        bindir,work = Path(sdk['bin']),Path(sdk['workRoot'])
        if not bindir.is_dir() or not (bindir/'SHDKFunctionExport.dll').is_file() or not (bindir/'hwpsdk.py').is_file():
            raise DeploymentError('SDK_FILES_MISSING')
        if not Path(sdk['python']).is_file() or not Path(sdk['license']).is_file():
            raise DeploymentError('SDK_RUNTIME_OR_LICENSE_MISSING')
        if work == bindir or bindir in work.parents or work in bindir.parents:
            raise DeploymentError('SDK_WORK_MUST_BE_SEPARATE')
        if any(path == bindir or bindir in path.parents or path in bindir.parents for path in (data,temp)):
            raise DeploymentError('SDK_DATA_MUST_BE_SEPARATE')
        if type(sdk['timeout']) not in (int,float) or not 0 < sdk['timeout'] <= 120:
            raise DeploymentError('SDK_TIMEOUT_INVALID')
        c['sdk'] = sdk
    return c


def configure(c):
    """The dedicated process owns these settings; never inherits a stale SDK/OCR choice."""
    os.environ.update(NOTICE_AI_PARSER_PYTHON=c['parserPython'],NOTICE_AI_PARSER_TEMP_DIR=c['parserTempDir'],
                      NOTICE_AI_OCR_MODE='OFF',HF_HUB_OFFLINE='1',TRANSFORMERS_OFFLINE='1',PYTHONDONTWRITEBYTECODE='1')
    for key in ('NOTICE_AI_OCR_PYTHON','NOTICE_AI_OCR_MODEL_DIR'):
        os.environ.pop(key,None)
    if c.get('ocr'):
        os.environ.update(NOTICE_AI_OCR_MODE='LOCAL_OPT_IN',NOTICE_AI_OCR_PYTHON=c['ocr']['python'],
                          NOTICE_AI_OCR_MODEL_DIR=c['ocr']['modelDir'])
    for key in ('MODE','BIN','PYTHON','LICENSE','WORK_ROOT','TIMEOUT'):
        os.environ.pop('NOTICE_AI_HWP_SDK_'+key,None)
    if c['sdk']:
        sdk=c['sdk']
        os.environ.update(NOTICE_AI_HWP_SDK_MODE='LOCAL_OPT_IN',NOTICE_AI_HWP_SDK_BIN=sdk['bin'],
                          NOTICE_AI_HWP_SDK_PYTHON=sdk['python'],NOTICE_AI_HWP_SDK_LICENSE=sdk['license'],
                          NOTICE_AI_HWP_SDK_WORK_ROOT=sdk['workRoot'],NOTICE_AI_HWP_SDK_TIMEOUT=str(sdk['timeout']))
    elif c.get('sdkQueue'):
        os.environ.update(NOTICE_AI_HWP_SDK_MODE='SSH_QUEUE',NOTICE_AI_HWP_SDK_WORK_ROOT=c['sdkQueue'])


def prepare_dirs(c):
    targets=[Path(c['dataDir']),Path(c['parserTempDir'])]
    if c['sdk']:targets.append(Path(c['sdk']['workRoot']))
    if c.get('sdkQueue'):targets.append(Path(c['sdkQueue']))
    for path in targets:path.mkdir(parents=True,exist_ok=True)


def check(c, probe=False):
    packages={};errors=[]
    for package,pin in REQUIRED_API.items():
        try:actual=importlib.metadata.version(package)
        except importlib.metadata.PackageNotFoundError:actual=None
        packages[package]=actual
        if actual!=pin:errors.append('API_DEPENDENCY_VERSION_MISMATCH:'+package)
    if sys.version_info[:2]!=(3,12):errors.append('API_PYTHON_3_12_REQUIRED')
    result={'profile':c['profile'],'apiPython':sys.version.split()[0],'apiBits':struct.calcsize('P')*8,
            'packages':packages,'host':c['host'],'port':c['port'],'auth':'REQUIRED',
            'processes':1,'sdk':'CONFIGURED_NOT_INITIALIZED' if c['sdk'] else 'OFF',
            'requiredExternal':[],'errors':errors}
    if c['sdk']:
        from .hwp_sdk import SDK_PINS,sha256
        if any(sha256(Path(c['sdk']['bin'])/name)!=pin for name,pin in SDK_PINS.items()):errors.append('SDK_VERSION_PIN_MISMATCH')
        if struct.calcsize('P')*8!=64:errors.append('API_X64_REQUIRED')
        if not (Path(os.environ.get('SystemRoot','C:/Windows'))/'System32/MSVCR120.dll').is_file():
            errors.append('VC2013_X64_RUNTIME_MISSING')
        result['requiredExternal']=['Windows execution device','SDK 203.0.113.10 x64 resources','device-valid License','VC++ 2013 x64 runtime']
    if probe:
        from .subprocess_parser import SubprocessParser
        parser=SubprocessParser(python=c['parserPython'],temp_dir=c['parserTempDir'])
        try:
            report=parser.probe()
            result['parser']={'state':report.get('state'),'formats':report.get('formats',{}),'libraries':report.get('libraries',{})}
            for fmt in ('PDF','HWPX','DOCX'):
                if report.get('formats',{}).get(fmt,{}).get('state')!='READY':errors.append('PARSER_NOT_READY:'+fmt)
        finally:parser.close()
    if probe and c.get('ocr'):
        from .ocr.runner import OcrRunner
        runner=OcrRunner()
        report=runner.probe()
        result['ocr']=report
        if report.get('state') != 'READY':errors.append('OCR_NOT_READY')
    result['ready']=not errors
    return result


def make_app(c):
    configure(c)
    from .app import create_app
    return create_app(Path(c['dataDir']),parser_python=c['parserPython'],model_dir=c.get('modelDir'),
                      require_model=c['requireModel'],threads=c['threads'],
                      lock_path=Path(c['parserTempDir']).parent/'rerank-resource.lock',
                      warm_on_start=True)


def main(argv=None):
    ap=argparse.ArgumentParser(description=__doc__)
    ap.add_argument('--config',required=True)
    ap.add_argument('--check',action='store_true',help='configuration/package checks only; no server')
    ap.add_argument('--probe',action='store_true',help='check parser child readiness, no documents/SDK initialization')
    ap.add_argument('--prepare-dirs',action='store_true',help='create configured external data/temp/request directories')
    args=ap.parse_args(argv)
    try:
        c=validate(json.loads(Path(args.config).read_text(encoding='utf-8-sig')))
        configure(c)
        if args.prepare_dirs or not args.check:prepare_dirs(c)
        report=check(c,probe=args.probe)
        print(json.dumps(report,ensure_ascii=False),flush=True)
        if not report['ready']:return 2
        if args.check:return 0
        import uvicorn
        # Exactly one process; a busy port is an error instead of silently moving endpoints.
        uvicorn.run(make_app(c),host=c['host'],port=c['port'],workers=1,access_log=False,log_level='info')
        return 0
    except (DeploymentError,OSError,ValueError,ImportError) as ex:
        code=str(ex) if isinstance(ex,DeploymentError) else type(ex).__name__
        print(json.dumps({'ready':False,'error':code}),flush=True)
        return 2


if __name__=='__main__':sys.exit(main())
