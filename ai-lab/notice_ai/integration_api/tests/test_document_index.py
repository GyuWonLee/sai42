import copy
import json
import sqlite3
import tempfile
import unittest
import uuid
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
from pathlib import Path

from fastapi.testclient import TestClient

from notice_ai.api.errors import ApiError
from notice_ai.envelope import content_sha256
from notice_ai.integration_api.app import create_app
from notice_ai.integration_api.document_index import DocumentIndex, IndexRequest, SearchRequest
from notice_ai.parse_api.service import ParseService
from notice_ai.integration_api.tests.fixtures import parse_request


class FakeEncoder:
    version = 'synthetic-vector-v1'
    def encode(self, texts, prefix):
        return [[1.,0.] if '검색' in t else [0.,1.] for t in texts]


class Index(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(prefix='document-index-365-')
        self.root = Path(self.tmp.name)
        self.service = ParseService(self.root, start_worker=False)
        self.index = DocumentIndex(self.service)
        self.company = str(uuid.uuid4())
        self.notice = str(uuid.uuid4())
        self.document = str(uuid.uuid4())

    def tearDown(self):
        self.service.close()
        self.tmp.cleanup()

    def publish(self, *, document=None, company=None, version=1, domain='COMPANY', text='검색 시스템 구축 실적', status='PARSED', file_sha='1'*64):
        document = document or self.document
        company = company or self.company
        server = type('Server', (), {'url':lambda self,n:'http://127.0.0.1/synthetic.pdf'})()
        request = parse_request(server, 'synthetic.pdf', 'PDF', file_sha, 100, domain=domain,
                                notice_version_id=self.notice, company_id=company, document_id=document)
        request['contentVersion'] = version
        request['attemptNo'] = self.service.store.latest_attempt(document,version) + 1
        row,_ = self.service.accept(request)
        block = {'blockId':'b1', 'text':text, 'location':{'page':1,'bbox':[0,0,50,20]}, 'kind':'TEXT'}
        envelope = {'aiJobId':row['ai_job_id'], 'documentId':document, 'contentVersion':version,
                    'parseIdentitySha256':content_sha256({'text':text,'version':version}),
                    'parsedDocument':{'documentId':document,'contentVersion':version,'documentDomain':domain,
                                      'documentStatus':status,'blocks':[block]}}
        envelope['resultContentSha256'] = content_sha256(envelope)
        self.service.store.publish(row['ai_job_id'], json.dumps(envelope).encode(), 'prs-'+uuid.uuid4().hex,
                                   envelope['resultContentSha256'], status, 3600)
        body = IndexRequest(aiJobId=row['ai_job_id'],documentDomain=domain,contentVersion=version,
                            accessScope={'companyId':company} if domain=='COMPANY' else {'noticeVersionId':self.notice})
        return document,body,envelope

    def search(self, ids=None, **changes):
        body = dict(query='검색',companyId=self.company,dataBasis='COMPANY_SHARED',
                    allowedResources={'companyDocumentIds':ids or []})
        body.update(changes)
        return self.index.search(SearchRequest(**body))

    def error(self, code, call):
        with self.assertRaises(ApiError) as caught:call()
        self.assertEqual(code,caught.exception.code)

    def test_register_returns_be_wire_and_replay_is_immutable(self):
        document,body,_ = self.publish()
        first=self.index.register(document,body)
        self.assertTrue(first['indexVersion']);self.assertIn('indexedAt',first)
        self.assertEqual(first,self.index.register(document,body))

    def test_search_preserves_original_quote_location_and_offsets(self):
        document,body,env=self.publish(text='검색 '+ '원문 '*300)
        self.index.register(document,body)
        for hit in self.search([document])['results']:
            self.assertEqual(env['parsedDocument']['blocks'][0]['text'][hit['startOffset']:hit['endOffset']],hit['text'])
            self.assertEqual([0,0,50,20],hit['location']['bbox']);self.assertEqual(1,hit['page'])

    def test_empty_allowlist_never_searches_global_corpus(self):
        document,body,_=self.publish();self.index.register(document,body)
        result=self.search()
        self.assertEqual([],result['results']);self.assertEqual('NO_GROUNDED_EVIDENCE',result['reason'])

    def test_cross_company_registration_is_rejected(self):
        document,body,_=self.publish()
        other=body.model_copy(update={'accessScope':body.accessScope.model_copy(update={'companyId':str(uuid.uuid4())})})
        self.error('AI_INDEX_SCOPE_MISMATCH',lambda:self.index.register(document,other))

    def test_cross_company_search_is_rejected(self):
        document,body,_=self.publish();self.index.register(document,body)
        self.error('RESOURCE_NOT_FOUND',lambda:self.search([document],companyId=str(uuid.uuid4())))

    def test_unknown_allowed_resource_is_not_ready_not_empty_success(self):
        self.error('AI_INDEX_NOT_READY',lambda:self.search([str(uuid.uuid4())]))

    def test_new_version_replaces_old_and_old_request_cannot_restore_it(self):
        document,old,_=self.publish();self.index.register(document,old)
        _,new,_=self.publish(version=2,text='검색 신규 결과');self.index.register(document,new)
        self.assertEqual(2,self.search([document])['results'][0]['contentVersion'])
        self.error('AI_INDEX_STALE_VERSION',lambda:self.index.register(document,old))

    def test_same_version_different_content_is_conflict(self):
        document,first,_=self.publish();self.index.register(document,first)
        _,changed,_=self.publish(text='다른 내용',file_sha='2'*64)
        self.error('AI_INDEX_VERSION_CONFLICT',lambda:self.index.register(document,changed))

    def test_delete_removes_vectors_quotes_and_prevents_revival(self):
        self.index=DocumentIndex(self.service,FakeEncoder())
        document,body,_=self.publish();self.index.register(document,body)
        first=self.index.delete(document);again=self.index.delete(document)
        self.assertEqual(first['indexVersion'],again['indexVersion'])
        self.error('AI_INDEX_NOT_READY',lambda:self.search([document]))
        self.error('AI_INDEX_SCOPE_MISMATCH',lambda:self.index.register(document,body))
        with closing(self.index.connect()) as c:
            row=c.execute('SELECT chunks_json,vectors_json FROM document_index').fetchone()
            self.assertEqual('[]',row[0]);self.assertIsNone(row[1])

    def test_delete_unknown_is_idempotent(self):
        self.assertEqual(self.index.delete(self.document)['indexVersion'],self.index.delete(self.document)['indexVersion'])

    def test_parse_result_expiry_trigger_removes_index(self):
        document,body,_=self.publish();self.index.register(document,body)
        with closing(self.index.connect()) as c, c:
            c.execute("UPDATE parse_jobs SET result_expires_at='2000-01-01T00:00:00+00:00'")
        self.service.store.expire_results()
        with closing(self.index.connect()) as c:self.assertEqual(0,c.execute('SELECT count(*) FROM document_index').fetchone()[0])

    def test_offline_retention_job_deletion_removes_index(self):
        document,body,_=self.publish();self.index.register(document,body)
        # Separate connection models the independent retention timer, without this service running.
        with closing(sqlite3.connect(self.service.store.path)) as c, c:c.execute('DELETE FROM parse_jobs')
        with closing(self.index.connect()) as c:self.assertEqual(0,c.execute('SELECT count(*) FROM document_index').fetchone()[0])

    def test_persistence_survives_app_restart(self):
        document,body,_=self.publish();registered=self.index.register(document,body)
        self.index=DocumentIndex(self.service)
        self.assertEqual(registered,self.index.register(document,body))
        self.assertEqual(document,self.search([document])['results'][0]['resourceId'])

    def test_concurrent_duplicate_registration_has_one_version(self):
        document,body,_=self.publish()
        with ThreadPoolExecutor(max_workers=4) as pool:
            results=list(pool.map(lambda _:self.index.register(document,body),range(8)))
        self.assertTrue(all(r==results[0] for r in results))

    def test_notice_version_intersection_is_required(self):
        document,body,_=self.publish(domain='NOTICE');self.index.register(document,body)
        options={'noticeVersionId':self.notice,'allowedResources':{'noticeDocumentIds':[document]}}
        self.assertEqual('NOTICE_DOCUMENT',self.search(**options)['results'][0]['sourceType'])
        options['noticeVersionId']=str(uuid.uuid4())
        self.error('RESOURCE_NOT_FOUND',lambda:self.search(**options))

    def test_partial_ocr_provenance_stays_in_result(self):
        document,body,env=self.publish(status='PARTIAL')
        row=self.service.store.get(body.aiJobId);path=self.service.store.result_path(row)
        env['parsedDocument']['blocks'][0]['location'].update(source='OCR',bboxUnit='px')
        env['resultContentSha256']=content_sha256({k:v for k,v in env.items() if k!='resultContentSha256'})
        path.write_text(json.dumps(env),encoding='utf-8')
        with closing(self.index.connect()) as c, c:
            c.execute('UPDATE parse_jobs SET result_sha256=? WHERE ai_job_id=?',(env['resultContentSha256'],body.aiJobId))
        self.index.register(document,body)
        self.assertEqual('OCR',self.search([document])['results'][0]['location']['source'])

    def test_bad_result_seal_is_rejected(self):
        document,body,env=self.publish();row=self.service.store.get(body.aiJobId)
        env['parsedDocument']['blocks'][0]['text']='changed'
        self.service.store.result_path(row).write_text(json.dumps(env),encoding='utf-8')
        self.error('RESULT_HASH_MISMATCH',lambda:self.index.register(document,body))

    def test_valid_seal_from_another_result_does_not_match_stored_receipt(self):
        document,body,env=self.publish();row=self.service.store.get(body.aiJobId)
        env['parsedDocument']['blocks'][0]['text']='changed and resealed'
        env['resultContentSha256']=content_sha256({k:v for k,v in env.items() if k!='resultContentSha256'})
        self.service.store.result_path(row).write_text(json.dumps(env),encoding='utf-8')
        self.error('RESULT_HASH_MISMATCH',lambda:self.index.register(document,body))

    def test_no_lexical_match_is_not_a_positive_result(self):
        document,body,_=self.publish(text='다른 주제');self.index.register(document,body)
        self.assertEqual([],self.search([document])['results'])

    def test_unbounded_path_is_rejected(self):
        self.error('INVALID_INDEX_REQUEST',lambda:self.index.delete('x'*129))

    def test_unsupported_no_text_document_is_not_indexed(self):
        document,body,_=self.publish(status='NO_TEXT')
        self.error('AI_INDEX_NO_TEXT',lambda:self.index.register(document,body))

    def test_embedding_hybrid_mode_is_explicit_and_model_change_rejected(self):
        self.index=DocumentIndex(self.service,FakeEncoder())
        document,body,_=self.publish();self.index.register(document,body)
        self.assertEqual('e5-bm25-rrf-index-1',self.search([document])['searchVersion'])
        self.index.encoder.version='different'
        self.error('AI_INDEX_MODEL_CHANGED',lambda:self.search([document]))

    def test_public_scope_cannot_include_company_material(self):
        with self.assertRaises(ValueError):
            SearchRequest(query='공개',companyId=self.company,dataBasis='PUBLIC_ONLY',
                          allowedResources={'companyDocumentIds':[self.document]})

    def test_profile_snapshot_is_request_only(self):
        profile={'profileVersion':1,'items':[{'itemId':'item-1','category':'PROJECT_HISTORY','text':'검색 실적','sourceType':'USER_INPUT'}]}
        self.assertEqual('COMPANY_PROFILE_ITEM',self.search(companyProfileSnapshot=profile)['results'][0]['sourceType'])
        self.assertEqual([],self.search()['results'])

    def test_http_auth_validation_and_absent_legacy_patch(self):
        self.service.close()
        app=create_app(self.root,probe_on_start=False,start_worker=False)
        with TestClient(app) as client:
            from unittest.mock import patch
            with patch.dict('os.environ',{'NOTICE_AI_INTERNAL_TOKEN':'synthetic-index-365'}):
                path='/internal/v1/index/documents/'+self.document
                self.assertEqual(401,client.put(path,json={}).status_code)
                headers={'Authorization':'Bearer synthetic-index-365'}
                self.assertEqual(422,client.put(path,json={},headers=headers).status_code)
                self.assertEqual(405,client.patch(path,json={},headers=headers).status_code)
                self.assertEqual(200,client.delete(path,headers=headers).status_code)

    def test_http_register_search_delete_matches_be_request(self):
        document,body,_=self.publish()
        app=create_app(self.root,probe_on_start=False,start_worker=False)
        from unittest.mock import patch
        with patch.dict('os.environ',{'NOTICE_AI_INTERNAL_TOKEN':'synthetic-index-365'}),TestClient(app) as client:
            headers={'Authorization':'Bearer synthetic-index-365'}
            path='/internal/v1/index/documents/'+document
            response=client.put(path,json=body.model_dump(exclude_none=True),headers=headers)
            self.assertEqual(200,response.status_code,response.text)
            self.assertTrue(response.json()['indexVersion'])
            query={'query':'검색','companyId':self.company,'dataBasis':'COMPANY_SHARED',
                   'allowedResources':{'companyDocumentIds':[document]}}
            response=client.post('/internal/v1/retrieval/search',json=query,headers=headers)
            self.assertEqual(200,response.status_code,response.text)
            self.assertEqual(document,response.json()['results'][0]['resourceId'])
            self.assertEqual(200,client.delete(path,headers=headers).status_code)
            response=client.post('/internal/v1/retrieval/search',json=query,headers=headers)
            self.assertEqual(409,response.status_code)
            self.assertEqual('AI_INDEX_NOT_READY',response.json()['error']['code'])

    def test_delete_during_scoring_does_not_return_removed_quote(self):
        document,body,_=self.publish()
        index=self.index
        class DeleteDuringQuery(FakeEncoder):
            def encode(self,texts,prefix):
                if prefix=='query: ':index.delete(document)
                return super().encode(texts,prefix)
        self.index.encoder=DeleteDuringQuery()
        self.index.register(document,body)
        self.error('AI_INDEX_NOT_READY',lambda:self.search([document]))

    def test_delete_during_first_embedding_prevents_late_first_registration(self):
        document,body,_=self.publish()
        index=self.index
        class DeleteDuringRegistration(FakeEncoder):
            def encode(self,texts,prefix):
                if prefix=='passage: ':index.delete(document)
                return super().encode(texts,prefix)
        self.index.encoder=DeleteDuringRegistration()
        self.error('AI_INDEX_SCOPE_MISMATCH',lambda:self.index.register(document,body))
        self.error('AI_INDEX_NOT_READY',lambda:self.search([document]))

    def stored_entry(self):
        with closing(self.index.connect()) as c:
            return dict(c.execute('SELECT * FROM document_index WHERE document_id=?',(self.document,)).fetchone())

    def set_expiry(self, body, expiry):
        with closing(self.index.connect()) as c,c:
            c.execute('UPDATE parse_jobs SET result_expires_at=? WHERE ai_job_id=?',(expiry,body.aiJobId))

    def test_refresh_same_identity_updates_job_expiry_and_remains_idempotent(self):
        document,old,_=self.publish();before=self.index.register(document,old)
        _,new,_=self.publish();self.set_expiry(new,'2099-01-01T00:00:00+00:00')
        after=self.index.register(document,new)
        self.assertEqual(before['indexVersion'],after['indexVersion'])
        self.assertEqual('2099-01-01T00:00:00+00:00',after['expiresAt'])
        self.assertEqual(new.aiJobId,self.stored_entry()['job_id'])
        self.assertEqual(after,self.index.register(document,new))
        self.assertEqual(document,self.search([document])['results'][0]['resourceId'])

    def test_refresh_same_file_changed_parser_identity_rebuilds_chunks(self):
        document,old,_=self.publish();before=self.index.register(document,old)
        _,new,_=self.publish(text='검색 새 파서의 본문')
        after=self.index.register(document,new)
        self.assertNotEqual(before['indexVersion'],after['indexVersion'])
        self.assertEqual('검색 새 파서의 본문',self.search([document])['results'][0]['text'])

    def test_refresh_old_attempt_cannot_restore_reference_or_expiry(self):
        document,old,_=self.publish();self.index.register(document,old)
        _,new,_=self.publish();after=self.index.register(document,new)
        self.error('AI_INDEX_STALE_ATTEMPT',lambda:self.index.register(document,old))
        self.assertEqual(new.aiJobId,self.stored_entry()['job_id'])
        self.assertEqual(after,self.index.register(document,new))

    def test_refresh_old_result_retention_does_not_remove_new_index(self):
        document,old,_=self.publish();self.index.register(document,old)
        _,new,_=self.publish();self.index.register(document,new)
        self.set_expiry(old,'2000-01-01T00:00:00+00:00');self.service.store.expire_results()
        self.assertEqual(new.aiJobId,self.stored_entry()['job_id'])
        self.assertTrue(self.search([document])['results'])
        with closing(self.index.connect()) as c,c:
            c.execute('DELETE FROM parse_jobs WHERE ai_job_id=?',(old.aiJobId,))
        self.assertTrue(self.search([document])['results'])

    def test_refresh_new_result_retention_removes_index_and_old_live_job_cannot_restore(self):
        document,old,_=self.publish();self.index.register(document,old)
        _,new,_=self.publish();self.index.register(document,new)
        self.set_expiry(new,'2000-01-01T00:00:00+00:00');self.service.store.expire_results()
        self.error('AI_INDEX_NOT_READY',lambda:self.search([document]))
        self.error('AI_INDEX_STALE_ATTEMPT',lambda:self.index.register(document,old))

    def test_refresh_expired_new_result_leaves_existing_index_untouched(self):
        document,old,_=self.publish();self.index.register(document,old);before=self.stored_entry()
        _,new,_=self.publish();self.set_expiry(new,'2000-01-01T00:00:00+00:00')
        self.error('RESULT_EXPIRED',lambda:self.index.register(document,new))
        self.assertEqual(before,self.stored_entry())

    def test_refresh_expiry_during_embedding_is_checked_before_write(self):
        document,old,_=self.publish();self.index.register(document,old);before=self.stored_entry()
        _,new,_=self.publish();fixture=self
        class ExpireDuringEmbedding(FakeEncoder):
            def encode(self,texts,prefix):
                fixture.set_expiry(new,'2000-01-01T00:00:00+00:00')
                return super().encode(texts,prefix)
        self.index.encoder=ExpireDuringEmbedding()
        self.error('RESULT_EXPIRED',lambda:self.index.register(document,new))
        self.assertEqual(before,self.stored_entry())

    def test_refresh_delete_during_embedding_prevents_revival(self):
        document,old,_=self.publish();self.index.register(document,old)
        _,new,_=self.publish();index=self.index
        class DeleteDuringRefresh(FakeEncoder):
            def encode(self,texts,prefix):
                index.delete(document)
                return super().encode(texts,prefix)
        self.index.encoder=DeleteDuringRefresh()
        self.error('AI_INDEX_SCOPE_MISMATCH',lambda:self.index.register(document,new))
        self.assertEqual(1,self.stored_entry()['deleted'])

    def test_refresh_during_scoring_rejects_old_quote_even_with_same_version_and_identity(self):
        self.index.encoder=FakeEncoder()
        document,old,_=self.publish();self.index.register(document,old)
        _,new,_=self.publish();index=self.index
        class RefreshDuringQuery(FakeEncoder):
            def encode(self,texts,prefix):
                if prefix=='query: ':index.register(document,new)
                return super().encode(texts,prefix)
        self.index.encoder=RefreshDuringQuery()
        self.error('AI_INDEX_CHANGED',lambda:self.search([document]))
        self.assertEqual(new.aiJobId,self.stored_entry()['job_id'])

    def test_refresh_concurrent_duplicate_requests_have_one_result(self):
        document,old,_=self.publish();self.index.register(document,old)
        _,new,_=self.publish()
        with ThreadPoolExecutor(max_workers=4) as pool:
            results=list(pool.map(lambda _:self.index.register(document,new),range(8)))
        self.assertTrue(all(r==results[0] for r in results))
        self.assertEqual(new.aiJobId,self.stored_entry()['job_id'])

    def test_refresh_older_unindexed_attempt_cannot_win_over_newest_parse(self):
        document,old,_=self.publish();self.index.register(document,old)
        _,middle,_=self.publish();_,new,_=self.publish()
        self.error('AI_INDEX_STALE_ATTEMPT',lambda:self.index.register(document,middle))
        self.index.register(document,new)
        self.assertEqual(new.aiJobId,self.stored_entry()['job_id'])
