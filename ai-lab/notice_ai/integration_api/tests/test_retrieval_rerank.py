import json
import math
import os
import sqlite3
import unittest
import uuid
from contextlib import closing
from unittest.mock import patch

from fastapi.testclient import TestClient
from notice_ai.api.errors import ApiError
from notice_ai.evidence_api.cross_encoder import LOADED, ScoringTimeout
from notice_ai.evidence_api.rerank import RerankEngine
from notice_ai.integration_api.app import create_app
from notice_ai.integration_api.document_index import DocumentIndex
from notice_ai.integration_api.tests import test_document_index as fixtures


class SyntheticCrossEncoder:
    model = tok = None
    def __init__(self):
        self.calls = []
        self.on_score = lambda: None
    def check(self):return {'state':LOADED,'reasons':[]}
    def load(self):return 0
    def query_tokens(self, query):return len(query)
    def info(self):return {'revision':'synthetic-389'}
    def score(self, query, texts, deadline):
        self.calls.append((query,list(texts)))
        self.on_score()
        return [10.0 if '우선' in text else -5.0 for text in texts]


class RetrievalRerank(unittest.TestCase):
    def setUp(self):
        self.f = fixtures.Index()
        self.f.setUp()
        self.f.index = DocumentIndex(self.f.service, rerank_scorer='BM25_ONLY')
        self.engine = RerankEngine(lock_path=self.f.root/'rerank.lock')
        self.cross = SyntheticCrossEncoder()
        self.engine.encoder = self.cross

    def tearDown(self):self.f.tearDown()

    def publish(self, **kwargs):
        doc,body,_=self.f.publish(**kwargs)
        self.f.index.register(doc,body)
        return doc

    def cross_mode(self):
        self.f.index.reranker=self.engine
        self.f.index.rerank_scorer='CROSS_ENCODER'

    def error(self, code, operation, status):
        with self.assertRaises(ApiError) as caught:operation()
        self.assertEqual((status,code),(caught.exception.status,caught.exception.code))

    def test_bm25_scores_and_version_are_explicit(self):
        doc=self.publish()
        hit=self.f.search([doc])
        self.assertEqual('bm25-char-bigram-0.1',hit['rerankerVersion'])
        self.assertIsInstance(hit['results'][0]['rerankScore'],float)
        self.assertTrue(math.isfinite(hit['results'][0]['retrievalScore']))
        self.assertEqual([0,0,50,20],hit['results'][0]['location']['bbox'])

    def test_cross_encoder_ranks_before_topk_and_keeps_retrieval_score(self):
        a=self.publish(text='검색 '*12)
        b=self.publish(document=str(uuid.uuid4()),text='검색 우선')
        before=self.f.search([a,b])
        retrieval={r['resourceId']:r['retrievalScore'] for r in before['results']}
        self.cross_mode()
        after=self.f.search([a,b],topK=1)
        self.assertEqual(b,after['results'][0]['resourceId'])
        self.assertEqual(10,after['results'][0]['rerankScore'])
        self.assertEqual(retrieval[b],after['results'][0]['retrievalScore'])
        self.assertEqual('bge-reranker-v2-m3@synthetic-389',after['rerankerVersion'])
        self.assertEqual(2,len(self.cross.calls[0][1]))

    def test_only_authorized_allowlist_reaches_model(self):
        a=self.publish()
        b=self.publish(document=str(uuid.uuid4()),company=str(uuid.uuid4()),text='검색 비공개 우선')
        self.cross_mode()
        self.f.search([a])
        self.assertNotIn('검색 비공개 우선',self.cross.calls[0][1])
        count=len(self.cross.calls)
        self.error('RESOURCE_NOT_FOUND',lambda:self.f.search([b]),404)
        self.assertEqual(count,len(self.cross.calls))

    def test_empty_allowlist_does_not_load_model(self):
        self.publish();self.cross_mode()
        self.cross.check=lambda:(_ for _ in ()).throw(AssertionError('unexpected model call'))
        result=self.f.search()
        self.assertEqual([],result['results'])
        self.assertIsNone(result['rerankerVersion'])
        self.assertEqual('NO_GROUNDED_EVIDENCE',result['reason'])

    def test_profile_snapshot_uses_same_reranker_without_persistence(self):
        self.cross_mode()
        profile={'profileVersion':1,'items':[{'itemId':'profile-1','category':'PROJECT_HISTORY','text':'검색 우선','sourceType':'USER_INPUT'}]}
        result=self.f.search(companyProfileSnapshot=profile)
        self.assertEqual('COMPANY_PROFILE_ITEM',result['results'][0]['sourceType'])
        self.assertEqual(10,result['results'][0]['rerankScore'])
        self.assertEqual([],self.f.search()['results'])

    def test_shortlist_is_bounded_before_cross_encoder(self):
        docs=[self.publish(document=str(uuid.uuid4()),text='검색 '+str(i)) for i in range(25)]
        self.cross_mode();result=self.f.search(docs,topK=6)
        self.assertEqual(20,len(self.cross.calls[0][1]))
        self.assertEqual(6,len(result['results']))

    def test_missing_model_does_not_fallback(self):
        doc=self.publish();self.cross_mode()
        self.cross.check=lambda:{'state':'UNAVAILABLE','reasons':['MODEL_DIR_NOT_FOUND']}
        self.error('AI_MODEL_NOT_READY',lambda:self.f.search([doc]),503)
        self.assertEqual([],self.cross.calls)

    def test_timeout_is_error_and_releases_lock(self):
        doc=self.publish();self.cross_mode()
        self.cross.on_score=lambda:(_ for _ in ()).throw(ScoringTimeout())
        self.error('AI_RERANK_TIMEOUT',lambda:self.f.search([doc]),504)
        self.assertFalse(self.engine.lock_path.exists())

    def test_busy_preserves_other_owner_lock(self):
        doc=self.publish();self.cross_mode()
        self.engine.lock_path.write_text(json.dumps({'task':'other-owner'}),encoding='utf-8')
        self.error('AI_RESOURCE_BUSY',lambda:self.f.search([doc]),503)
        self.assertEqual({'task':'other-owner'},json.loads(self.engine.lock_path.read_text()))

    def test_long_query_is_rejected_without_scoring_or_cutting(self):
        doc=self.publish();self.cross_mode()
        self.error('QUERY_TOO_LONG_FOR_MODEL',lambda:self.f.search([doc],query='검색'*200),422)
        self.assertEqual([],self.cross.calls)
        self.assertFalse(self.engine.lock_path.exists())

    def test_invalid_model_scores_fail_without_partial_success(self):
        doc=self.publish();self.cross_mode()
        for invalid in ([float('nan')],[float('inf')],[True],[]):
            with self.subTest(invalid=str(invalid)):
                self.cross.score=lambda *args:invalid
                self.error('AI_RERANK_INVALID_RESPONSE',lambda:self.f.search([doc]),502)

    def test_model_runtime_failure_does_not_fallback(self):
        doc=self.publish();self.cross_mode()
        self.cross.on_score=lambda:(_ for _ in ()).throw(RuntimeError('synthetic failure'))
        self.error('AI_MODEL_NOT_READY',lambda:self.f.search([doc]),503)

    def test_delete_during_rerank_does_not_return_quote(self):
        doc=self.publish();self.cross_mode()
        self.cross.on_score=lambda:self.f.index.delete(doc)
        self.error('AI_INDEX_NOT_READY',lambda:self.f.search([doc]),409)

    def test_refresh_during_rerank_does_not_return_previous_quote(self):
        doc=self.publish();_,new,_=self.f.publish()
        self.cross_mode()
        self.cross.on_score=lambda:self.f.index.register(doc,new)
        self.error('AI_INDEX_CHANGED',lambda:self.f.search([doc]),409)

    def test_expire_during_rerank_does_not_return_quote(self):
        doc=self.publish();self.cross_mode()
        def expire():
            with closing(sqlite3.connect(self.f.service.store.path)) as c,c:
                c.execute("UPDATE parse_jobs SET result_expires_at='2000-01-01T00:00:00+00:00'")
            self.f.service.store.expire_results()
        self.cross.on_score=expire
        self.error('AI_INDEX_NOT_READY',lambda:self.f.search([doc]),409)

    def test_http_cross_encoder_success_and_timeout_envelope(self):
        doc=self.publish()
        with patch.dict(os.environ,{'NOTICE_AI_RETRIEVAL_RERANK_SCORER':'CROSS_ENCODER','NOTICE_AI_INTERNAL_TOKEN':'synthetic-389'}):
            app=create_app(self.f.root,probe_on_start=False,start_worker=False,lock_path=self.f.root/"http-rerank.lock")
            app.state.engine.encoder=self.cross
            with TestClient(app) as client:
                body={'query':'검색','companyId':self.f.company,'dataBasis':'COMPANY_SHARED','allowedResources':{'companyDocumentIds':[doc]}}
                headers={'Authorization':'Bearer synthetic-389'}
                self.assertEqual(401,client.post('/internal/v1/retrieval/search',json=body).status_code)
                response=client.post('/internal/v1/retrieval/search',json=body,headers=headers)
                self.assertEqual(200,response.status_code,response.text)
                self.assertEqual(-5,response.json()['results'][0]['rerankScore'])
                self.cross.on_score=lambda:(_ for _ in ()).throw(ScoringTimeout())
                response=client.post('/internal/v1/retrieval/search',json=body,headers=headers)
                self.assertEqual(504,response.status_code)
                self.assertEqual('AI_RERANK_TIMEOUT',response.json()['error']['code'])
                self.assertNotIn('results',response.json())

    def test_invalid_operator_mode_is_not_silently_accepted(self):
        with self.assertRaises(ValueError):DocumentIndex(self.f.service,rerank_scorer='unknown')
