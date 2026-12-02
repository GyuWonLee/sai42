import base64
import hashlib
import json
from pathlib import Path
import tempfile
import threading
import time
import unittest
import uuid
from notice_ai.integration_api.sdk_queue_store import dispatch,atomic
from notice_ai.integration_api.hwp_sdk_queue import QueuedHwpSdkStep
from notice_ai.integration_api.hwp_sdk import SdkFailure


class Queue(unittest.TestCase):
    def setUp(self):
        self.temp=tempfile.TemporaryDirectory();self.root=Path(self.temp.name);self.worker=str(uuid.uuid4())
        self.work=self.root/('req-'+uuid.uuid4().hex);self.work.mkdir();(self.work/'input.hwp').write_bytes(b'controlled input')
        atomic(self.work/'request.json',dict(inputSha256=hashlib.sha256(b'controlled input').hexdigest(),deadline=time.time()+100))
    def tearDown(self):self.temp.cleanup()
    def poll(self):return dispatch(self.root,dict(op='poll',workerId=self.worker))
    def completion(self,job):
        data=b'controlled HWPX output'
        return dict(op='complete',workerId=self.worker,jobId=job['jobId'],claimToken=job['claimToken'],returncode=0,
                    events=[{'stage':'initialized','result':1},{'stage':'opened'},{'stage':'saved'},{'stage':'finalized'}],
                    outputBase64=base64.b64encode(data).decode(),outputSha256=hashlib.sha256(data).hexdigest())
    def test_claim_once_complete_and_duplicate(self):
        job=self.poll();self.assertEqual(job['status'],'JOB');self.assertEqual(self.poll()['status'],'IDLE')
        req=self.completion(job);self.assertEqual(dispatch(self.root,req)['status'],'COMPLETED')
        self.assertEqual((self.work/'converted.hwpx').read_bytes(),b'controlled HWPX output')
        self.assertEqual(dispatch(self.root,req)['status'],'ALREADY_COMPLETED')
    def test_cancelled_or_expired_completion_never_publishes(self):
        job=self.poll();atomic(self.work/'cancelled.json',{})
        self.assertEqual(dispatch(self.root,self.completion(job))['status'],'EXPIRED');self.assertFalse((self.work/'converted.hwpx').exists())
    def test_bad_hash_and_wrong_claim_rejected(self):
        job=self.poll();req=self.completion(job);req['outputSha256']='0'*64
        with self.assertRaises(ValueError):dispatch(self.root,req)
        self.assertFalse((self.work/'done.json').exists());req=self.completion(job);req['claimToken']='other'
        with self.assertRaises(ValueError):dispatch(self.root,req)
    def test_traversal_and_lifecycle_rejected(self):
        job=self.poll();req=self.completion(job);req['jobId']='../outside'
        with self.assertRaises(ValueError):dispatch(self.root,req)
        req=self.completion(job);req['events']=[{'stage':'saved'}]
        with self.assertRaises(ValueError):dispatch(self.root,req)
    def test_worker_collision_and_stale_readiness(self):
        self.poll();other=str(uuid.uuid4());self.assertEqual(dispatch(self.root,dict(op='poll',workerId=other))['status'],'BUSY')
        parser=type('Parser',(),{'timeout':120})();step=QueuedHwpSdkStep(parser,self.root)
        self.assertEqual(step.readiness()['state'],'READY')
        atomic(self.root/'worker.json',dict(workerId=self.worker,state='READY',sdkVersion='203.0.113.10',at=time.time()-31))
        self.assertEqual(step.readiness()['state'],'UNAVAILABLE')
    def test_supervisor_waits_for_atomic_completion(self):
        (self.work/'request.json').unlink()
        step=QueuedHwpSdkStep(type('Parser',(),{'timeout':120})(),self.root)
        def worker():
            for _ in range(100):
                job=self.poll()
                if job['status']=='JOB':dispatch(self.root,self.completion(job));return
                time.sleep(.01)
        thread=threading.Thread(target=worker);thread.start()
        rc=step._run_child([],self.work,lambda *a:None,time.monotonic()+3);thread.join()
        self.assertEqual(rc,0);self.assertFalse((self.work/'cancelled.json').exists())
    def test_timeout_cancels_and_does_not_leave_claimable_work(self):
        (self.work/'request.json').unlink()
        step=QueuedHwpSdkStep(type('Parser',(),{'timeout':120})(),self.root)
        with self.assertRaises(SdkFailure):step._run_child([],self.work,lambda *a:None,time.monotonic()+.02)
        self.assertTrue((self.work/'cancelled.json').exists());self.assertEqual(self.poll()['status'],'IDLE')
    def test_heartbeat_does_not_claim(self):
        self.assertEqual(dispatch(self.root,dict(op='heartbeat',workerId=self.worker))['status'],'READY')
        self.assertTrue((self.work/'request.json').exists())
