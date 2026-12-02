import hashlib
from pathlib import Path
import tempfile
import unittest
import uuid
import pymupdf
from notice_ai.api.errors import ApiError
from notice_ai.integration_api.hwp_preview import native_preview
from notice_ai.integration_api.sdk_worker import render_preview


class NativePreview(unittest.TestCase):
    def test_capability_route_precedes_job_id_and_off_is_explicit(self):
        import os
        from unittest.mock import patch
        from fastapi.testclient import TestClient
        from notice_ai.integration_api.app import create_app
        with patch.dict(os.environ,{'NOTICE_AI_HWP_SDK_MODE':'OFF','NOTICE_AI_INTERNAL_TOKEN':''}):
            with TestClient(create_app(self.root/'api',start_worker=False,probe_on_start=False)) as client:
                response=client.get('/internal/v1/document-processes/preview-capability')
                self.assertEqual(response.status_code,200);self.assertFalse(response.json()['nativePreview'])
                # derived HWPX readiness follows the converter install (jar absent here), not the SDK worker.
                self.assertIn('derivedHwpx',response.json());self.assertIn('derivedHwpxReason',response.json())
                missing=client.get('/internal/v1/document-processes/'+str(uuid.uuid4())+'/derived-hwpx')
                self.assertEqual(missing.status_code,404)
    def test_expired_result_also_removes_derived_hwpx(self):
        from notice_ai.parse_api.store import ParseJobStore
        from contextlib import closing
        store=ParseJobStore(self.root/'store')
        prs='prs-'+uuid.uuid4().hex
        (store.results/(prs+'.json')).write_text('{}');(store.results/(prs+'.hwpx')).write_bytes(b'PK')
        values={'ai_job_id':'job-1','parse_result_id':prs,'job_status':'SUCCEEDED','result_expires_at':'2000-01-01T00:00:00+00:00'}
        with closing(store._conn()) as c:
            for _,name,kind,notnull,default,_pk in c.execute('PRAGMA table_info(parse_jobs)').fetchall():
                if notnull and default is None and name not in values:values[name]=0 if 'INT' in kind.upper() else 'x'
            c.execute('INSERT INTO parse_jobs(%s) VALUES(%s)'%(','.join(values),','.join('?'*len(values))),list(values.values()))
        self.assertEqual(store.expire_results(),[prs])
        self.assertFalse((store.results/(prs+'.hwpx')).exists())
    def setUp(self):
        self.temp=tempfile.TemporaryDirectory();self.root=Path(self.temp.name);self.work=self.root/('req-'+uuid.uuid4().hex);self.work.mkdir()
        pdf=pymupdf.open();pdf.new_page();pdf.save(self.work/'native-preview.pdf');pdf.close()
        data=(self.work/'native-preview.pdf').read_bytes()
        self.body={'parsedDocument':{'fileSha256':'a'*64,'extensions':{'parseApi':{'conversion':{'preview':dict(artifactId=self.work.name,renderBasis='SDK_NATIVE',bytes=len(data),sha256=hashlib.sha256(data).hexdigest())}}}}}
    def tearDown(self):self.temp.cleanup()
    def test_pdf_is_bound_to_original_hash_and_private_cache(self):
        response=native_preview(self.body,self.root)
        self.assertTrue(response.body.startswith(b'%PDF-'));self.assertEqual(response.headers['x-source-sha256'],'a'*64)
        self.assertEqual(response.headers['cache-control'],'private, no-store')
    def test_changed_pdf_rejected(self):
        (self.work/'native-preview.pdf').write_bytes(b'%PDF-wrong')
        with self.assertRaises(ApiError):native_preview(self.body,self.root)
    def test_traversal_rejected(self):
        self.body['parsedDocument']['extensions']['parseApi']['conversion']['preview']['artifactId']='../outside'
        with self.assertRaises(ApiError):native_preview(self.body,self.root)
    def test_missing_preview_is_not_a_success(self):
        self.body['parsedDocument']['extensions']['parseApi']['conversion'].clear()
        with self.assertRaises(ApiError):native_preview(self.body,self.root)
    def test_native_page_pixels_are_preserved_in_pdf(self):
        class Document:
            def GetPageCount(self):return 2
            def CreatePageImage(self,path,index,*args):
                doc=pymupdf.open();page=doc.new_page(width=110,height=160);page.draw_rect(page.rect,color=(0,1,0),fill=(index,1-index,0));page.get_pixmap().save(path.value);doc.close();return 1
        target=self.root/'generated.pdf';render_preview(Document(),target)
        with pymupdf.open(target) as pdf:
            self.assertEqual(len(pdf),2);self.assertNotEqual(pdf[0].get_pixmap().digest,pdf[1].get_pixmap().digest)
    def test_page_limit_is_checked_before_render(self):
        doc=type('Oversize',(),{'GetPageCount':lambda self:501})()
        with self.assertRaises(ValueError):render_preview(doc,self.root/'too-large.pdf')
