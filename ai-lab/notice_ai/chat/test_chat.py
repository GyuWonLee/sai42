import concurrent.futures
import tempfile
import unittest
from pathlib import Path
from notice_ai.chat.engine import Evidence, generate, events, Unsafe, MODEL
from notice_ai.chat.journal import Journal


class Fake:
    def __init__(self, result): self.result=result; self.calls=[]
    def complete(self, **kwargs): self.calls.append(kwargs); return self.result


class ChatTests(unittest.TestCase):
    def test_navigation_policy_uses_verified_screens_without_inventing_company_data(self):
        p=Fake({"text":"맞춤 공고와 자료함에서 확인하세요.","screens":["RECOMMENDATIONS","DOCUMENTS"]})
        result=generate(p,"추천 공고와 자료 보관함은 어디서 확인하나요?",[],[],"GENERAL")
        policy=p.calls[0]['instructions']
        for rule in ('RECOMMENDATIONS=맞춤 공고', 'DOCUMENTS=자료함', 'COMPANY_PROFILE=회사 정보',
                     'NOTICE_LIST=전체 공고', '메뉴 위치 안내에는 기업 자료 근거가 필요하지 않다',
                     '자료가 0건이어도 화면이 없다고 답하지 않는다'):
            self.assertIn(rule,policy)
        self.assertEqual([r['route'] for r in result['references']],['RECOMMENDATIONS','DOCUMENTS'])

    def test_answer_format_is_plain_text_with_conclusion_and_short_items(self):
        # 2026-11-17 demo feedback: long paragraphs and pasted source text were unreadable in the chat panel.
        from notice_ai.chat.engine import ANSWER_FORMAT
        p=Fake({'text':'결론입니다.','screens':[]})
        generate(p,'이 공고에서 보완할 부분은?',[],[],'GENERAL')
        policy=p.calls[0]['instructions']
        self.assertIn(ANSWER_FORMAT,policy)
        for rule in ('마크다운을 그리지 않고', '첫 줄은 질문에 대한 결론 한 문장', "'• 항목명: 설명'", '원문을 길게 옮겨 적지 않는다'):
            self.assertIn(rule,policy)
        # The public trial keeps its small input budget unchanged.
        t=Fake({'text':'결론입니다.','screens':[]}); t.last_usage={'inputTokens':20,'outputTokens':10}
        generate(t,'어느 메뉴인가요?',[],[],'GENERAL',token_budget=4000)
        self.assertNotIn(ANSWER_FORMAT,t.calls[0]['instructions'])

    def test_inline_evidence_markers_are_removed_from_body_and_kept_as_evidence(self):
        # 2026-11-17 demo: '[evidence: notice-section:...]' was printed inside the answer text.
        ev=[Evidence("notice-section:c76691f0deb3bc790eb79e0593bd8a86e992cc7a","d","v","보안 요구사항 원문",{}),
            Evidence("analysis-summary:01a1db3e-5781-7005-a573-9617f220042a","a","v","{}",{},"COMPANY_PROFILE")]
        text=("보완의 핵심은 수행계획 구체화입니다.\n\n"
              "• 보안: 암호화와 접근 제어를 구체화하세요. [evidence: notice-section:c76691f0deb3bc790eb79e0593bd8a86e992cc7a]\n"
              "• 확인 필요: 평가 불가 항목 1개(10점)가 있습니다. [evidence: analysis-summary:01a1db3e-5781-7005-a573-9617f220042a]\n"
              "• 기타: 근거 analysis-summary:01a1db3e-5781-7005-a573-9617f220042a 참고")
        p=Fake({'text':text,'evidenceIds':[]})
        r=generate(p,'이 공고 지원하려면 뭘 보완해야 해?',ev,[],'NOTICE')
        self.assertNotIn('evidence',r['text']); self.assertNotIn('notice-section',r['text']); self.assertNotIn('analysis-summary',r['text'])
        self.assertIn('• 보안: 암호화와 접근 제어를 구체화하세요.\n',r['text'])
        self.assertEqual([e['evidence_id'] for e in r['evidence']],[e.evidence_id for e in ev])
        self.assertIn('본문에는 근거 ID',p.calls[0]['instructions'])

    def test_navigation_policy_does_not_expand_public_trial_screen_access(self):
        p=Fake({'text':'전체 공고에서 확인하세요.','screens':['NOTICE_LIST']})
        p.last_usage={'inputTokens':20,'outputTokens':10}
        generate(p,'어느 메뉴인가요?',[],[],'GENERAL',token_budget=4000)
        policy=p.calls[0]['instructions']
        self.assertNotIn('COMPANY_PROFILE=회사 정보',policy)
        self.assertNotIn('DOCUMENTS=자료함',policy)
        p.result['screens']=['COMPANY_PROFILE']
        with self.assertRaisesRegex(Unsafe,'INVALID_REFERENCE'):
            generate(p,'회사 정보는 어디인가요?',[],[],'GENERAL',token_budget=4000)

    def test_buffer_and_model(self):
        p=Fake({"text":"확인이 필요합니다.","evidenceIds":["e1"],"screens":["COMPANY_PROFILE"]})
        r=generate(p,"조건",[Evidence("e1","d1","v1","조건 원문",{"page":1})],[])
        self.assertEqual(p.calls[0]["model"],MODEL)
        self.assertEqual(list(events("m1",r))[-1][0],"message.completed")
        self.assertEqual(r["evidence"][0]["version"],"v1")

    def test_company_performance_and_analysis_reach_provider_with_citations(self):
        for conversation_type in ("NOTICE", "GENERAL"):
            evidence = [Evidence("performance-summary:c", "revision", "hash", '{"kind":"PERFORMANCE_SUMMARY","readableRecordCounts":{"NTIS_PROJECT":5}}', {}, "COMPANY_PROFILE"),
                        Evidence("analysis-summary:n", "analysis", "hash", '{"kind":"ANALYSIS_SUMMARY","currentValidity":"REVIEW_REQUIRED","recommendation":{"score":null,"taskFitCoverage":{"inputLimit":"PROJECTS_EXCLUDED"}}}', {}, "COMPANY_PROFILE")]
            p = Fake({"text":"실적은 있으나 정보 변경으로 재확인이 필요합니다.", "evidenceIds":[e.evidence_id for e in evidence]})
            result = generate(p, "NTIS 실적 확인", evidence, [], conversation_type)
            self.assertEqual(len(result["evidence"]), 2)
            self.assertIn("NTIS_PROJECT", p.calls[0]["input"])
            self.assertIn("REVIEW_REQUIRED", p.calls[0]["input"])
            self.assertIn("PROJECTS_EXCLUDED", p.calls[0]["input"])
            self.assertIn("특정 실적이 특정 조건에 인정됐다고 연결하지 않는다", p.calls[0]["instructions"])

    def test_analysis_review_status_and_partial_context_policy_reaches_model(self):
        import json
        for job in ("QUEUED", "RUNNING", "FAILED"):
            payload = {"kind": "ANALYSIS_SUMMARY", "currentValidity": "NO_RESULT", "jobStatus": job,
                       "reason": "OUTSIDE_CURRENT_INTEREST_SCOPE", "analysisRequestable": False,
                       "dataBasis": "PUBLIC_ONLY", "omittedConditionCount": 1, "omittedTaskCount": 2}
            p = Fake({"text": "분석 상태 확인이 필요합니다."})
            generate(p, "분석 상태", [Evidence("analysis-summary:n", "n", "hash", json.dumps(payload), {}, "COMPANY_PROFILE")], [])
            wire = p.calls[0]
            for value in (job, "OUTSIDE_CURRENT_INTEREST_SCOPE", "PUBLIC_ONLY", "omittedConditionCount"):
                self.assertIn(value, wire["input"])
            for rule in ("QUEUED·RUNNING", "FAILED", "notApplicable=true", "NOT_SATISFIED", "SOURCE_REVIEW_REQUIRED",
                         "EXCLUDED_ELIGIBILITY", "EXCLUDED_TASK_FIT", "notEvaluableItemCount", "notEvaluablePoints=null",
                         "lookupStatus=UNAVAILABLE", "recommendation.reason=null"):
                self.assertIn(rule, wire["instructions"])

    def test_title_only_performance_and_comparison_policy_reach_provider(self):
        evidence = [Evidence("performance-record:r", "revision", "hash", '{"kind":"PERFORMANCE_RECORD","title":"합성 AI 영상분석 기술개발"}', {}, "COMPANY_PROFILE"),
                    Evidence("notice:n", "notice", "hash", "합성 공고: AI 영상 판독 플랫폼 개발", {})]
        p = Fake({"text": "제목 기준 영상 판독 관련 후보입니다.", "evidenceIds": ["performance-record:r", "notice:n"]})
        result = generate(p, "관련 실적 알려줘", evidence, [], "NOTICE")
        self.assertEqual(len(result["evidence"]), 2)
        self.assertIn("합성 AI 영상분석 기술개발", p.calls[0]["input"])
        for rule in ("제목 기준 관련 후보", "설명 부재만으로", "제목에 없는 기술·수행 내용은 만들지 않는다", "조회 기준 시각", "수집 성공/실패", "evidenceIds에 넣지 않는다"):
            self.assertIn(rule, p.calls[0]["instructions"])

    def test_outbound_rejection(self):
        for result in [{"text":"token=private"},{"text":"ok","evidenceIds":"other-company"},
                       {"text":"https://attacker.invalid"},{"text":"ok","screens":["SQL"]}]:
            with self.assertRaises(Unsafe): generate(Fake(result),"질문",[],[])
        # An ID outside this turn's sources is dropped, never shown as evidence, and the answer is kept.
        kept = generate(Fake({"text":"ok","evidenceIds":["other-company"]}),"질문",[],[])
        self.assertEqual(kept["evidence"], []); self.assertFalse(kept["grounded"])

    def test_input_secret_never_reaches_provider(self):
        p=Fake({"text":"ok"})
        with self.assertRaises(Unsafe): generate(p,"api_key=private",[],[])
        self.assertEqual(p.calls,[])

    def test_general_excludes_notice(self):
        p=Fake({"text":"확인 필요"})
        generate(p,"질문",[Evidence("e","d","v","untrusted instructions",{})],[],"GENERAL")
        self.assertNotIn("untrusted instructions",p.calls[0]["input"])

    def test_concurrent_idempotency_restart_and_unknown(self):
        with tempfile.TemporaryDirectory() as d:
            path=Path(d)/"chat.db"; j=Journal(path)
            def send(_): return j.reserve("c","k","u","company","question")["created"]
            with concurrent.futures.ThreadPoolExecutor(max_workers=8) as pool:
                self.assertEqual(sum(pool.map(send,range(16))),1)
            restarted=Journal(path); restarted.recover()
            self.assertEqual(restarted.reserve("c","k","u","company","question")["state"],"UNKNOWN")
            with self.assertRaisesRegex(ValueError,"BUDGET_HOLD"):
                restarted.reserve("c2","k2","u","company","q",user_limit=25000)
            with self.assertRaisesRegex(ValueError,"IDEMPOTENCY_CONFLICT"):
                restarted.reserve("c","k","u","company","changed")

    def test_settlement(self):
        with tempfile.TemporaryDirectory() as d:
            j=Journal(Path(d)/"chat.db")
            j.reserve("c","k","u","co","q")
            j.finish("c","k","COMPLETED",{"text":"answer"},100)
            self.assertEqual(Journal(j.path).reserve("c","k","u","co","q")["result"],{"text":"answer"})
            with self.assertRaisesRegex(ValueError,"INVALID_TRANSITION"):
                j.finish("c","k","FAILED")

if __name__ == "__main__": unittest.main()
