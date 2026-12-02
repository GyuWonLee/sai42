"""SDK-free contract and real supervisor tests. No private paths, SDK, license or source documents.

Stdlib children are process stand-ins, never counted as SDK conversion. Windows tests
also create/observe descendants; on other OS the supervisor is exercised with a leaf child.
The public HWP route remains unsupported there. All temporary paths belong to this test.
"""
import copy
import ctypes
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import time
import unittest
import uuid
from unittest.mock import patch
import zipfile

from fastapi.testclient import TestClient
from notice_ai.integration_api.app import create_app
from notice_ai.integration_api.hwp_sdk import HwpSdkStep, SdkFailure, sha256, inspect_hwpx
from notice_ai.integration_api.parsing.document import build, Coverage
from notice_ai.integration_api.projection import project_notice, ProjectionError
from notice_ai.integration_api.subprocess_parser import SubprocessParser, ParserProcessFailed
from notice_ai.integration_api.tests.fixtures import FileServer, parse_request
from notice_ai.parse_api.parser import Cancelled
from notice_ai.parse_api.service import parse_identity


CHILD = '''import json,sys,time,subprocess,os
from pathlib import Path
mode,out=sys.argv[1:3]
if mode in ("delay","tree"):
    if sys.platform=="win32":
        child=subprocess.Popen([sys.executable,"-B","-c","import time; time.sleep(30)"])
        Path(out+".pid").write_text(json.dumps({"grandchild":child.pid}))
    else:
        Path(out+".pid").write_text(json.dumps({"grandchild":None}))
    time.sleep(30)
if mode=="loading": print(json.dumps({"stage":"loading"})); sys.exit(20)
if mode=="environment": sys.exit(20)
if mode=="initraise": print(json.dumps({"stage":"initialize_start"})); sys.exit(20)
if mode=="protocol": print("{invalid"); sys.exit(0)
if mode=="damaged": print(json.dumps({"stage":"rejected","code":"HWP_DAMAGED_CONTAINER"})); sys.exit(30)
if mode=="output": Path(out).write_bytes(b"invalid zip"); sys.exit(0)
print(json.dumps({"stage":"initialized","result":1})); sys.exit(int(mode))
'''


def kw(src):
    return dict(parse_result_id="prs-"+uuid.uuid4().hex,document_id=str(uuid.uuid4()),content_version=1,
                document_domain="NOTICE",file_sha256=sha256(src),declared_format="HWP",requested_outputs=["BLOCKS","UNITS"])


def hwpx(path):
    with zipfile.ZipFile(path,"w") as z:
        z.writestr("mimetype","application/hwp+zip")
        z.writestr("Contents/content.hpf","<package/>")
        z.writestr("Contents/section0.xml",'<section><fieldBegin id="1"/></section>')


def parsed(arguments, partial=False):
    meta=dict(arguments,declared="HWPX",declared_normalized="HWPX",detected="HWPX",
              parser_version="synthetic-hwpx",parser_libraries={})
    cov=Coverage(); cov.ok("section:Contents/section0.xml")
    warnings=[]
    if partial:
        cov.part("LARGE_IMAGE_NOT_READ","section:Contents/section0.xml")
        warnings=[dict(code="LARGE_IMAGE_NOT_READ",units=["section:Contents/section0.xml"],message="synthetic unread image")]
    rows=[dict(blockId=arguments["document_id"]+"-p1",documentId=arguments["document_id"],kind="TEXT",
               locationKind="HWPX_PARAGRAPH",location=dict(section="Contents/section0.xml",paragraph=1,page=None,
                                                          table=None,row=None,column=None),text="합성 문단")]
    return build(meta,rows,cov,warnings,text_source="HWPX_XML")


class StubSdk(HwpSdkStep):
    mode="output"
    def readiness(self):
        return {"state":"READY","reason":None,"initialization":"NOT_PROBED","scope":"LOCAL_EVALUATION"}
    def _run_child(self,args,work,checkpoint,deadline):
        return super()._run_child([sys.executable,"-B",str(self.fixture),self.mode,str(work/"converted.hwpx")],
                                 work,checkpoint,deadline)


class SdkContract(unittest.TestCase):
    def setUp(self):
        self.tmp=tempfile.TemporaryDirectory(prefix="sdk-contract-")
        self.root=Path(self.tmp.name)
        self.fixture=self.root/"fake-sdk.py"; self.fixture.write_text(CHILD,encoding="utf-8")
        self.src=self.root/"input.hwp"
        self.src.write_bytes(bytes.fromhex("d0cf11e0a1b11ae1")+b"synthetic container")
        self.parser=SubprocessParser(python=sys.executable)
        self.config={"MODE":"LOCAL_OPT_IN","BIN":str(self.root),"WORK_ROOT":str(self.root),
                     "PYTHON":sys.executable,"LICENSE":str(self.root/"unused-license"),"TIMEOUT":"120"}
        self.step=StubSdk(self.parser,self.config); self.step.fixture=self.fixture
        self.env=patch.dict(os.environ,{"NOTICE_AI_HWP_SDK_MODE":"OFF","NOTICE_AI_OCR_MODE":"OFF"})
        self.env.start()
        self.auth=patch.dict(os.environ); self.auth.start(); os.environ.pop("NOTICE_AI_INTERNAL_TOKEN",None)
    def tearDown(self):
        self.step.close(); self.parser.close()
        self.auth.stop(); self.env.stop(); self.tmp.cleanup()
    def error(self,mode):
        self.step.mode=mode
        doc=self.step(self.src,**kw(self.src))
        self.assertEqual(doc["documentStatus"],"PARSE_FAILED")
        self.assertFalse(doc["blocks"]); self.assertEqual(self.step.active(),0)
        return doc["extensions"]["parseApi"]["error"]["code"]
    def test_initialization(self): self.assertEqual(self.error("10"),"SDK_INITIALIZATION_FAILED")
    def test_open(self): self.assertEqual(self.error("13"),"SDK_OPEN_FAILED")
    def test_save(self): self.assertEqual(self.error("14"),"SDK_SAVE_FAILED")
    def test_dll(self): self.assertEqual(self.error("loading"),"SDK_DLL_LOAD_FAILED")
    def test_runner(self): self.assertEqual(self.error("20"),"SDK_RUNNER_FAILED")
    def test_validator_environment(self): self.assertEqual(self.error("environment"),"SDK_RUNNER_FAILED")
    def test_initialize_exception(self): self.assertEqual(self.error("initraise"),"SDK_INITIALIZATION_FAILED")
    def test_runner_protocol(self): self.assertEqual(self.error("protocol"),"SDK_RUNNER_PROTOCOL_FAILED")
    def test_output_integrity(self): self.assertEqual(self.error("output"),"SDK_OUTPUT_INTEGRITY_FAILED")
    def test_damaged_container(self): self.assertEqual(self.error("damaged"),"HWP_DAMAGED_CONTAINER")
    def test_total_deadline(self):
        self.parser.timeout=0.6; start=time.monotonic()
        self.assertEqual(self.error("delay"),"SDK_TIMEOUT")
        self.assertLess(time.monotonic()-start,8)
        self.assert_descendants_exited()
    def converted(self,args,work,checkpoint,deadline):
        hwpx(work/"converted.hwpx"); (work/"sdk-events.jsonl").write_text("",encoding="utf-8")
        return 0
    def test_downstream_process(self):
        self.step._run_child=self.converted
        with patch.object(SubprocessParser,"__call__",side_effect=ParserProcessFailed("EXIT_2")):
            d=self.step(self.src,**kw(self.src))
        self.assertEqual(d["extensions"]["parseApi"]["error"]["code"],"SDK_DOWNSTREAM_PARSER_PROCESS_FAILED")
    def test_missing_dll_no_import(self):
        c=dict(self.config,LICENSE=str(self.src))
        with patch("sys.platform","win32"):
            self.assertEqual(HwpSdkStep(self.parser,c).readiness()["reason"],"SDK_DLL_MISSING")
        self.assertNotIn("hwpsdk",sys.modules)
    def test_other_os(self):
        with patch("sys.platform","linux"):
            self.assertEqual(HwpSdkStep(self.parser,self.config).readiness()["reason"],"SDK_OS_UNSUPPORTED")
    def test_parser_remaining_deadline(self):
        self.parser._probe={"formats":{"HWPX":{"state":"READY"}},"libraries":{}}
        with patch.object(self.parser,"_spawn",side_effect=AssertionError("must not spawn")):
            d=self.parser(self.src,deadline=time.monotonic()-1,**kw(self.src))
        self.assertEqual(d["extensions"]["parseApi"]["error"]["code"],"PARSER_TIMEOUT")
    def assert_pid_exited(self,pid):
        if pid is None: return
        handle=ctypes.windll.kernel32.OpenProcess(0x100000,False,pid)
        if handle:
            try: self.assertNotEqual(ctypes.windll.kernel32.WaitForSingleObject(handle,2000),258)
            finally: ctypes.windll.kernel32.CloseHandle(handle)
    def assert_descendants_exited(self):
        for p in self.root.rglob("*.pid"):
            self.assert_pid_exited(json.loads(p.read_text())["grandchild"])
    def test_parser_kill_tree(self):
        dest=self.root/"tree"
        p=subprocess.Popen([sys.executable,"-B",str(self.fixture),"tree",str(dest)],stdout=subprocess.PIPE,
                           creationflags=subprocess.CREATE_NO_WINDOW if sys.platform=="win32" else 0)
        with self.parser._lock: self.parser._procs.add(p)
        try:
            end=time.monotonic()+5
            while not Path(str(dest)+".pid").exists() and time.monotonic()<end: time.sleep(0.05)
            self.assertTrue(Path(str(dest)+".pid").exists())
            self.parser._kill(p); self.assertIsNotNone(p.poll()); self.assert_descendants_exited()
        finally: self.parser._kill(p)
    def test_api_cancel_and_timeout(self):
        fs=FileServer(self.root)
        app=create_app(self.root/"data",parser=self.parser,sdk_config={"MODE":"OFF"},probe_on_start=False)
        app.state.service.parse_fn=self.step
        try:
            with TestClient(app) as client:
                for mode in ("cancel","timeout"):
                    self.step.mode="delay"
                    self.step.config=dict(self.config,TIMEOUT="0.6" if mode=="timeout" else "120")
                    req=parse_request(fs,"input.hwp","HWP",sha256(self.src),self.src.stat().st_size,
                                      notice_version_id="00000000-0000-4000-8000-000000000001")
                    response=client.post("/internal/v1/document-processes",json=req)
                    self.assertEqual(response.status_code,202)
                    jid=response.json()["aiJobId"]; base="/internal/v1/document-processes/"+jid
                    end=time.monotonic()+12
                    if mode=="cancel":
                        while not list(self.root.glob("req-*/*.pid")) and time.monotonic()<end: time.sleep(0.02)
                        self.assertEqual(self.step.active(),1)
                        self.assertEqual(client.post(base+"/cancel",json=dict(serviceJobId=req["serviceJobId"],attemptNo=1,
                                                                              reasonCode="TEST_CANCEL")).status_code,200)
                    while time.monotonic()<end:
                        status=client.get(base).json()
                        if status["status"] not in ("QUEUED","PROCESSING"): break
                        time.sleep(0.05)
                    self.assertEqual(self.step.active(),0)
                    if mode=="cancel":
                        self.assertEqual(status["status"],"CANCELLED"); self.assertEqual(client.get(base+"/result").status_code,409)
                    else:
                        doc=client.get(base+"/result").json()["parsedDocument"]
                        self.assertEqual(doc["documentStatus"],"PARSE_FAILED")
                        self.assertEqual(doc["extensions"]["parseApi"]["error"]["code"],"SDK_TIMEOUT")
                    self.assert_descendants_exited()
            self.assertFalse(app.state.service.threads[0].is_alive())
        finally: fs.close()
    def test_off_and_request_cannot_configure_sdk(self):
        sdk=HwpSdkStep(self.parser,{"MODE":"OFF"})
        with patch.object(SubprocessParser,"__call__",return_value={"delegated":True}) as call:
            self.assertEqual(sdk(self.src,**kw(self.src)),{"delegated":True}); call.assert_called_once()
        app=create_app(self.root/"off-data",parser=self.parser,sdk_config={"MODE":"OFF"},probe_on_start=False)
        with TestClient(app) as client:
            r=client.post("/internal/v1/document-processes",json={"sdkPython":"untrusted.exe"})
            self.assertEqual(r.status_code,422)
        self.assertNotIn("hwpsdk",sys.modules)
    def test_partial_provenance_identity_and_projection(self):
        self.step._run_child=self.converted
        arguments=kw(self.src)
        def parse(path,**args): return parsed(args,partial=True)
        with patch.object(SubprocessParser,"__call__",side_effect=parse):
            doc=self.step(self.src,**arguments)
        self.assertEqual(doc["documentStatus"],"PARTIAL")
        codes=[w["code"] for w in doc["warnings"]]
        self.assertIn("LARGE_IMAGE_NOT_READ",codes); self.assertIn("HWPX_FIELD_REFERENCE_IMBALANCE",codes)
        self.assertEqual(doc["fileSha256"],arguments["file_sha256"])
        conversion=doc["extensions"]["parseApi"]["conversion"]
        self.assertEqual(conversion["locationBasis"],"DERIVED_HWPX")
        p=project_notice("合成",[doc])
        self.assertEqual(p["documents"][0]["conversion"],conversion)
        old=parse_identity(doc); tampered=copy.deepcopy(doc)
        tampered["extensions"]["parseApi"]["conversion"]["derivedSha256"]="0"*64
        self.assertNotEqual(old,parse_identity(tampered))


if __name__=="__main__": unittest.main()
