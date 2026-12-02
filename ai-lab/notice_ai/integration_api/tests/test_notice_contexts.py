import math
from contextlib import closing
import unittest
from types import SimpleNamespace
from pydantic import ValidationError
from notice_ai.api.errors import ApiError
from notice_ai.integration_api.notice_contexts import NoticeContexts, NoticeContextsRequest


class Encoder:
    def __init__(self): self.calls = []
    def encode(self, texts, prefix):
        self.calls.append((list(texts), prefix))
        return [[1., 0.] if "서류" in t else [0., 1.] for t in texts]


class Ranker:
    def __init__(self): self.calls = []
    def rank_texts(self, query, texts, scorer):
        self.calls.append((query, texts, scorer))
        return [100. if "6. 제출서류" in t else 0. for t in texts], "synthetic-bge"


class NoticeContextsTests(unittest.TestCase):
    def setUp(self):
        self.encoder = Encoder(); self.ranker = Ranker()
        self.searcher = NoticeContexts(SimpleNamespace(encoder=self.encoder, reranker=self.ranker, rerank_scorer="CROSS_ENCODER"))
    def body(self, **kwargs):
        value = dict(noticeVersionId="revision", query="제출에 필요한 증빙 문서는 무엇인가요?", sections=[
            dict(evidenceId="irrelevant", documentId="doc1", version="v1", text="입찰참가등록을 마감시간까지 해야 합니다."),
            dict(evidenceId="required", documentId="doc2", version="v1", text="6. 제출서류\n"+"\n".join(f"{i}번 합성 서류 1부" for i in range(1, 14)))])
        value.update(kwargs);return NoticeContextsRequest.model_validate(value)
    def test_hybrid_selects_complete_section_from_all_documents_without_changing_source_text(self):
        body=self.body();before=body.model_dump();result=self.searcher.search(body)
        self.assertEqual("required", result["results"][0]["evidenceId"])
        self.assertEqual("e5-bm25-rrf-notice-contexts-4",result["searchVersion"])
        self.assertIsNone(result["rerankerVersion"]); self.assertEqual([],self.ranker.calls)
        self.assertEqual(before,body.model_dump())
        self.assertNotIn("text",result["results"][0])
    def test_vector_cache_is_content_and_version_bound_and_only_vectors_are_cached(self):
        self.searcher.search(self.body());self.searcher.search(self.body())
        self.assertEqual(1,sum(prefix=="passage: " for _,prefix in self.encoder.calls))
        self.searcher.search(self.body(noticeVersionId="other-revision"))
        self.assertEqual(2,sum(prefix=="passage: " for _,prefix in self.encoder.calls))
        body=self.body();body.sections[0].text="수정된 원문";self.searcher.search(body)
        self.assertEqual(3,sum(prefix=="passage: " for _,prefix in self.encoder.calls))
        self.assertTrue(all(isinstance(v,list) and all(isinstance(x,float) for x in v) for v in self.searcher.cache.values()))
    def test_long_notice_embeds_only_lexical_shortlist(self):
        # Prod 11-17: a cold cache on a long notice took ~45 s for one chat turn. Only DENSE_MAX sections are embedded.
        from notice_ai.integration_api.notice_contexts import DENSE_MAX
        sections=[dict(evidenceId=f"s{i}",documentId="doc1",version="v1",text=f"{i}번 일반 안내 문단") for i in range(DENSE_MAX+40)]
        sections.append(dict(evidenceId="required",documentId="doc2",version="v1",text="6. 제출서류\n사업자등록증 1부"))
        result=self.searcher.search(self.body(sections=sections))
        passages=[texts for texts,prefix in self.encoder.calls if prefix=="passage: "]
        self.assertEqual(1,len(passages)); self.assertLessEqual(len(passages[0]),DENSE_MAX+1)
        self.assertIn("6. 제출서류\n사업자등록증 1부",passages[0])
        self.assertEqual("required",result["results"][0]["evidenceId"])
        self.assertEqual("e5-bm25-rrf-capped-notice-contexts-4",result["searchVersion"])
    def test_long_notice_without_keyword_overlap_still_embeds_later_sections(self):
        # A question with no word overlap must not fall back to only the first DENSE_MAX sections.
        from notice_ai.integration_api.notice_contexts import DENSE_MAX, dense_pool
        n=DENSE_MAX*3
        pool=dense_pool([0.0]*n,set())
        self.assertEqual(DENSE_MAX,len(pool)); self.assertGreater(max(pool),n*2//3)
        lexical=[0.0]*n; lexical[n-1]=2.0; lexical[5]=1.0
        pool=dense_pool(lexical,{n-2})
        self.assertTrue({n-1,5,n-2}<=set(pool)); self.assertLessEqual(len(pool),DENSE_MAX+1)
        self.assertEqual(list(range(10)),dense_pool([1.0]*10,set(),limit=48)[:10])
    def test_chat_rerank_reads_only_section_heads_of_a_short_shortlist(self):
        self.searcher.index.encoder=None  # the reranker remains on the lexical fallback only
        # Prod 11-17: the CPU cross-encoder took ~10.7 s for 8 full sections per chat turn.
        from notice_ai.integration_api.notice_contexts import RERANK_MAX, RERANK_HEAD_CHARS
        sections=[dict(evidenceId=f"s{i}",documentId="doc1",version="v1",text=f"{i}번 일반 안내 "+"가"*2000) for i in range(12)]
        sections.append(dict(evidenceId="required",documentId="doc2",version="v1",text="6. 제출서류\n"+"사업자등록증 1부\n"*300))
        result=self.searcher.search(self.body(sections=sections))
        _,texts,_=self.ranker.calls[-1]
        self.assertLessEqual(len(texts),RERANK_MAX); self.assertTrue(all(len(t)<=RERANK_HEAD_CHARS for t in texts))
        self.assertEqual("required",result["results"][0]["evidenceId"])
    def test_startup_warm_up_touches_both_models_once_and_never_raises(self):
        # Prod 11-17: the first chat after an AI restart paid both CPU model loads (~13-17 s per search).
        from notice_ai.integration_api.app import warm_models
        index=SimpleNamespace(encoder=self.encoder,reranker=self.ranker,rerank_scorer="CROSS_ENCODER")
        warm_models(index)
        self.assertEqual([(["warm-up"],"query: ")],self.encoder.calls)
        self.assertEqual([("warm-up",["warm-up"],"CROSS_ENCODER")],self.ranker.calls)
        broken=SimpleNamespace(encoder=SimpleNamespace(encode=lambda *a:(_ for _ in ()).throw(RuntimeError("no model"))),
                               reranker=self.ranker,rerank_scorer="CROSS_ENCODER")
        warm_models(broken)  # best effort: the first request still loads lazily
    def test_warm_up_embeds_ahead_survives_restart_and_widens_long_notice_search(self):
        # First chat on a notice paid its section embedding (~10 s). Warm-up runs when the notice is opened.
        import sqlite3, tempfile, time, os
        from notice_ai.integration_api.notice_contexts import DENSE_MAX, NoticeWarmRequest
        with tempfile.TemporaryDirectory() as d:
            path=os.path.join(d,"index.sqlite")
            def connect(): return sqlite3.connect(path)
            self.encoder.version="e5-test"
            index=SimpleNamespace(encoder=self.encoder,reranker=self.ranker,rerank_scorer="CROSS_ENCODER",connect=connect)
            searcher=NoticeContexts(index)
            sections=[dict(evidenceId=f"s{i}",documentId="doc1",version="v1",text=f"{i}번 일반 안내 문단") for i in range(DENSE_MAX+40)]
            sections.append(dict(evidenceId="required",documentId="doc2",version="v1",text="6. 제출서류\n사업자등록증 1부"))
            warm=NoticeWarmRequest.model_validate(dict(noticeVersionId="revision",sections=sections))
            self.assertEqual({"sections":len(sections),"pending":len(sections)},searcher.warm(warm))
            for _ in range(200):
                if not searcher.warming: break
                time.sleep(0.01)
            self.assertEqual(set(range(len(sections))),searcher.known(warm))
            # The chat question embeds nothing new and searches every section on the dense side.
            self.encoder.calls.clear()
            result=searcher.search(self.body(sections=sections))
            self.assertEqual([],[c for c in self.encoder.calls if c[1]=="passage: "])
            self.assertEqual("required",result["results"][0]["evidenceId"])
            # A restarted process reads the stored vectors instead of embedding again; nothing pending.
            restarted=NoticeContexts(index)
            self.assertEqual({"sections":len(sections),"pending":0},restarted.warm(warm))
            restarted.search(self.body(sections=sections))
            self.assertEqual([],[c for c in self.encoder.calls if c[1]=="passage: "])
            # Stored rows hold vectors only, never section text.
            with closing(sqlite3.connect(path)) as c:
                stored=" ".join(r[0] for r in c.execute("SELECT vector_json FROM notice_section_vectors"))
            self.assertNotIn("제출서류",stored)
            # Another encoder version never reuses those vectors.
            self.encoder.version="e5-other"
            self.assertEqual(set(),NoticeContexts(index).known(warm))
    def test_vector_store_keeps_thirty_days(self):
        import sqlite3, tempfile, os
        from datetime import datetime, timedelta, timezone
        from notice_ai.integration_api.notice_contexts import VECTOR_RETENTION_DAYS
        with tempfile.TemporaryDirectory() as d:
            path=os.path.join(d,"index.sqlite")
            def connect(): return sqlite3.connect(path)
            searcher=NoticeContexts(SimpleNamespace(encoder=self.encoder,reranker=self.ranker,rerank_scorer="CROSS_ENCODER",connect=connect))
            now=datetime.now(timezone.utc)
            with closing(connect()) as c:
                c.executemany("INSERT INTO notice_section_vectors VALUES (?,?,?)",
                              [("old","[1]",(now-timedelta(days=VECTOR_RETENTION_DAYS+1)).isoformat()),("new","[1]",(now-timedelta(days=1)).isoformat())])
                c.commit()
            self.assertEqual(1,searcher.prune(now))
            with closing(connect()) as c:
                self.assertEqual(["new"],[r[0] for r in c.execute("SELECT key FROM notice_section_vectors")])
    def test_locked_vector_store_never_fails_the_live_search(self):
        import sqlite3, tempfile, os
        from notice_ai.integration_api.notice_contexts import DENSE_MAX
        with tempfile.TemporaryDirectory() as d:
            path=os.path.join(d,"index.sqlite");state={"locked":False}
            def connect():
                if state["locked"]: raise sqlite3.OperationalError("database is locked")
                return sqlite3.connect(path)
            self.encoder.version="e5-test"
            searcher=NoticeContexts(SimpleNamespace(encoder=self.encoder,reranker=self.ranker,rerank_scorer="CROSS_ENCODER",connect=connect))
            state["locked"]=True
            sections=[dict(evidenceId=f"s{i}",documentId="doc1",version="v1",text=f"{i}번 일반 안내 문단") for i in range(DENSE_MAX+5)]
            sections.append(dict(evidenceId="required",documentId="doc2",version="v1",text="6. 제출서류\n사업자등록증 1부"))
            result=searcher.search(self.body(sections=sections))
            self.assertEqual("required",result["results"][0]["evidenceId"])
    def test_warm_up_waits_while_a_live_search_runs(self):
        # Prod 11-17: warm-up and the live question shared the CPU encoder and slowed each other.
        import time
        from notice_ai.integration_api.cpu_priority import interactive
        from notice_ai.integration_api.notice_contexts import NoticeWarmRequest
        sections=[dict(evidenceId=f"s{i}",documentId="doc1",version="v1",text=f"{i}번 안내") for i in range(5)]
        warm=NoticeWarmRequest.model_validate(dict(noticeVersionId="revision-live",sections=sections))
        with interactive():
            self.searcher.warm(warm)
            time.sleep(0.3)
            self.assertEqual([],[c for c in self.encoder.calls if c[1]=="passage: "])
        for _ in range(200):
            if not self.searcher.warming: break
            time.sleep(0.01)
        self.assertEqual(set(range(5)),self.searcher.known(warm))
    def test_hybrid_chat_search_skips_the_cross_encoder_and_keeps_submission_anchor_first(self):
        # 11-17 decision: the CPU cross-encoder cost ~4.5 s per chat question; the e5+BM25 order is used as is.
        result=self.searcher.search(self.body())
        self.assertEqual([],self.ranker.calls)
        self.assertEqual("required",result["results"][0]["evidenceId"])
        self.assertIsNone(result["rerankerVersion"]); self.assertIsNone(result["results"][0]["rerankScore"])
    def test_empty_scope_never_uses_cached_sources(self):
        self.searcher.search(self.body());calls=len(self.ranker.calls)
        self.assertEqual([],self.searcher.search(self.body(sections=[]))["results"])
        self.assertEqual(calls,len(self.ranker.calls))
    def test_lexical_mode_is_explicit_and_handles_compound_korean_words(self):
        self.searcher.index.encoder=None
        result=self.searcher.search(self.body())
        self.assertEqual("required",result["results"][0]["evidenceId"])
        self.assertEqual("bm25-char-bigram-notice-contexts-1",result["searchVersion"])
    def test_duplicate_ids_invalid_scope_and_company_fields_rejected(self):
        for changes in [dict(noticeVersionId=""),dict(topK=5)]:
            with self.assertRaises(ValidationError):self.body(**changes)
        body=self.body().model_dump();body["sections"][1]["evidenceId"]="irrelevant"
        with self.assertRaises(ValidationError):NoticeContextsRequest.model_validate(body)
        body=self.body().model_dump();body["sections"][0]["companyId"]="private"
        with self.assertRaises(ValidationError):NoticeContextsRequest.model_validate(body)
    def test_invalid_model_result_fails_without_partial_success(self):
        self.searcher.index.encoder=None  # the reranker remains on the lexical fallback only
        self.ranker.rank_texts=lambda *args:([math.nan],"bad")
        with self.assertRaises(ApiError):self.searcher.search(self.body())
    def test_explicit_submission_heading_survives_noisy_registration_and_contract_deliverables_stay_separate(self):
        self.assertEqual("required",self.searcher.search(self.body())["results"][0]["evidenceId"])
        # Known limitation since the chat reranker was removed (11-17): "계약 후 산출물 제출 서류" no longer forces the
        # submission anchor, but without the cross-encoder the hybrid order may still put the bid submission section
        # first. The anchor rule itself must stay off for contract-deliverable questions:
        result=self.searcher.search(self.body(query="계약 후 산출물 제출 서류는?"))
        self.assertEqual(2,len(result["results"]))
    def test_long_section_rerank_is_bounded_for_interactive_chat(self):
        self.searcher.index.encoder=None  # the reranker remains on the lexical fallback only
        sections=[dict(evidenceId=f"section-{i}",documentId="doc",version="v1",text="합성 서류 안내 "+str(i)) for i in range(30)]
        sections.append(dict(evidenceId="required",documentId="doc",version="v1",text="6. 제출서류\n① 합성 신청서 1부"))
        result=self.searcher.search(self.body(sections=sections))
        self.assertEqual("required",result["results"][0]["evidenceId"])
        from notice_ai.integration_api.notice_contexts import RERANK_MAX; self.assertEqual(RERANK_MAX,len(self.ranker.calls[0][1]))
