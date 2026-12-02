"""Deploy packaging checks: reject unsafe/mismatched starts, no actual SDK/license needed."""
import copy,json,os,sys,tempfile,unittest
from pathlib import Path
from unittest.mock import patch,Mock
from fastapi.testclient import TestClient
from notice_ai.integration_api import deployment as D

TOKEN_ENV={'NOTICE_AI_INTERNAL_TOKEN':'synthetic-test-token-01234567890123456789'}

class Deployment(unittest.TestCase):
    def setUp(self):
        self.tmp=tempfile.TemporaryDirectory(prefix='deploy-test-');self.root=Path(self.tmp.name)
        self.c={'profile':'linux-base','host':'127.0.0.1','port':8768,'dataDir':str(self.root/'jobs'),
                'parserPython':sys.executable,'parserTempDir':str(self.root/'temp'),'sdk':None}
    def tearDown(self):self.tmp.cleanup()
    def valid(self,config=None):return D.validate(config or self.c,env=TOKEN_ENV,platform='linux')
    def reject(self,c,code,env=TOKEN_ENV):
        with self.assertRaises(D.DeploymentError) as ctx:D.validate(c,env=env,platform='linux')
        self.assertEqual(str(ctx.exception),code)
    def test_token_required_even_loopback(self):self.reject(self.c,'AUTH_TOKEN_REQUIRED_32_NONSPACE_CHARS',{})
    def test_profile_os_mismatch(self):
        with self.assertRaisesRegex(D.DeploymentError,'PROFILE_OS_MISMATCH'):D.validate(self.c,env=TOKEN_ENV,platform='win32')
    def test_linux_rejects_windows_sdk(self):
        c=dict(self.c,sdk={'bin':'unused'});self.reject(c,'LINUX_PROFILE_HAS_NO_WINDOWS_SDK')
    def test_parser_venv_launcher_is_preserved(self):
        launcher=self.root/'venv'/'bin'/'python';launcher.parent.mkdir(parents=True)
        base=self.root/'base-python';base.write_text('synthetic interpreter')
        if os.name!='nt':
            launcher.symlink_to(base)
            self.assertEqual(self.valid(dict(self.c,parserPython=str(launcher)))['parserPython'],str(launcher))
        else:
            # Windows hosts need not have symlink privileges to reproduce Linux resolve semantics.
            launcher.write_text('synthetic launcher');original=Path.resolve
            def resolve(path,*args,**kwargs):
                return base if path==launcher else original(path,*args,**kwargs)
            with patch.object(Path,'resolve',resolve):
                self.assertEqual(self.valid(dict(self.c,parserPython=str(launcher)))['parserPython'],str(launcher))
    def test_fixed_port_validated(self):self.reject(dict(self.c,port=0),'PORT_INVALID')
    def test_unknown_field_no_secret_echo(self):self.reject(dict(self.c,token='not-for-json'),'CONFIG_FIELDS_INVALID')
    def test_relative_data_rejected(self):self.reject(dict(self.c,dataDir='relative'),'DATA_DIR_ABSOLUTE_REQUIRED')
    def test_code_data_overlap_rejected(self):
        self.reject(dict(self.c,dataDir=str(Path(D.__file__).resolve().parents[2])),'DATA_DIR_MUST_BE_OUTSIDE_CODE')
    def test_check_config_has_no_filesystem_writes(self):
        c=self.valid();self.assertFalse(Path(c['dataDir']).exists());self.assertFalse(Path(c['parserTempDir']).exists())
    def test_prepare_only_named_directories(self):
        c=self.valid();D.prepare_dirs(c);self.assertTrue(Path(c['dataDir']).is_dir());self.assertTrue(Path(c['parserTempDir']).is_dir())
    def test_stale_sdk_and_ocr_env_not_inherited(self):
        c=self.valid()
        with patch.dict(os.environ,{'NOTICE_AI_HWP_SDK_MODE':'LOCAL_OPT_IN','NOTICE_AI_HWP_SDK_LICENSE':'stale','NOTICE_AI_OCR_MODE':'LOCAL_OPT_IN'}):
            D.configure(c);self.assertNotIn('NOTICE_AI_HWP_SDK_LICENSE',os.environ);self.assertNotIn('NOTICE_AI_HWP_SDK_MODE',os.environ)
            self.assertEqual(os.environ['NOTICE_AI_OCR_MODE'],'OFF')
    def test_checks_never_report_secret(self):
        c=self.valid()
        with patch.dict(os.environ,TOKEN_ENV):report=D.check(c)
        self.assertNotIn(TOKEN_ENV['NOTICE_AI_INTERNAL_TOKEN'],json.dumps(report));self.assertEqual(report['sdk'],'OFF')
    def test_model_requirement_explicit(self):self.reject(dict(self.c,requireModel=True),'MODEL_DIR_REQUIRED')
    def test_unicast_literal_required(self):self.reject(dict(self.c,host='example.com'),'HOST_MUST_BE_IP_LITERAL')
    def test_explicit_ocr_config_and_stale_cleanup(self):
        models=self.root/'ocr-models';models.mkdir()
        c=D.validate(dict(self.c,ocr=dict(python=sys.executable,modelDir=str(models))),env=TOKEN_ENV,platform='linux')
        with patch.dict(os.environ,{},clear=False):
            D.configure(c)
            self.assertEqual(os.environ['NOTICE_AI_OCR_MODE'],'LOCAL_OPT_IN')
            self.assertEqual(os.environ['NOTICE_AI_OCR_MODEL_DIR'],str(models.resolve()))
            D.configure(self.valid())
            self.assertEqual(os.environ['NOTICE_AI_OCR_MODE'],'OFF')
            self.assertNotIn('NOTICE_AI_OCR_PYTHON',os.environ)
    def test_ocr_config_requires_complete_existing_paths(self):
        self.reject(dict(self.c,ocr=dict(python=sys.executable)),'OCR_CONFIG_FIELDS_INVALID')
        self.reject(dict(self.c,ocr=dict(python=sys.executable,modelDir=str(self.root/'missing'))),'OCR_RUNTIME_NOT_FOUND')
    def test_model_lock_is_in_runtime_cache_not_readonly_code(self):
        c=self.valid()
        with patch('notice_ai.integration_api.app.create_app') as create:
            D.make_app(c)
        self.assertEqual(create.call_args.kwargs['lock_path'],Path(c['parserTempDir']).parent/'rerank-resource.lock')
    def windows(self):
        b=self.root/'sdk'/'Bin64';b.mkdir(parents=True)
        for n in ('SHDKFunctionExport.dll','hwpsdk.py'):(b/n).write_bytes(b'fixture')
        license=self.root/'fixture-license';license.write_bytes(b'not-a-license')
        return dict(self.c,profile='windows-hwp',sdk={'bin':str(b),'python':sys.executable,'license':str(license),
                    'workRoot':str(self.root/'sdk-work'),'timeout':120})
    def test_windows_config_no_dll_import(self):
        c=D.validate(self.windows(),env=TOKEN_ENV,platform='win32')
        self.assertIsNotNone(c['sdk']);self.assertNotIn('hwpsdk',sys.modules)
    def test_sdk_work_cannot_be_sdk_resources(self):
        c=self.windows();c['sdk']['workRoot']=c['sdk']['bin']
        with self.assertRaisesRegex(D.DeploymentError,'SDK_WORK_MUST_BE_SEPARATE'):D.validate(c,env=TOKEN_ENV,platform='win32')
    def test_sdk_ascii_resources_required(self):
        c=self.windows();c['sdk']['workRoot']=str(self.root/'한글')
        with self.assertRaisesRegex(D.DeploymentError,'SDK_PATH_ASCII_REQUIRED'):D.validate(c,env=TOKEN_ENV,platform='win32')
    def test_sdk_timeout_bounded(self):
        c=self.windows();c['sdk']['timeout']=121
        with self.assertRaisesRegex(D.DeploymentError,'SDK_TIMEOUT_INVALID'):D.validate(c,env=TOKEN_ENV,platform='win32')
    def test_authenticated_app_no_sdk_needed(self):
        c=self.valid();D.prepare_dirs(c)
        fake=Mock();fake.closed=False
        fake.probe.return_value={'state':'READY','reason':None,'formats':{f:{'state':'READY'} for f in ('PDF','HWPX','DOCX')}}
        with patch.dict(os.environ,TOKEN_ENV):
            D.configure(c)
            from notice_ai.integration_api.app import create_app
            app=create_app(Path(c['dataDir']),parser=fake,start_worker=False,probe_on_start=False)
            with TestClient(app) as client:
                self.assertEqual(client.post('/internal/v1/rerank',json={}).status_code,401)
                response=client.post('/internal/v1/rerank',json={},headers={'Authorization':'Bearer '+TOKEN_ENV['NOTICE_AI_INTERNAL_TOKEN']})
                self.assertEqual(response.status_code,422)
            fake.close.assert_called()
