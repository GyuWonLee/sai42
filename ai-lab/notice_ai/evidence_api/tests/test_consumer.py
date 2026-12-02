import copy
import tempfile
import unittest
from pathlib import Path

from notice_ai.evidence_api.consumer import accept_result, ResponseRejected
from notice_ai.evidence_api.fingerprint import input_sha256, seal
from notice_ai.evidence_api.rerank import RerankEngine, rerank
from notice_ai.evidence_api.rerank_models import RerankRequest
from notice_ai.evidence_api.tests.test_rerank import request, StubEncoder


class Consumer(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.engine = RerankEngine(lock_path=Path(self.tmp.name)/'lock')
        self.raw = request()

    def result(self):
        return rerank(RerankRequest.model_validate(self.raw), self.raw, self.engine)

    def accept(self, out=None, **kw):
        args = dict(current_company_id=self.raw['accessScope']['companyId'],
                    current_input_sha256=input_sha256(self.raw), current_request_id=self.raw['requestId'],
                    deadline=10, now=1)
        args.update(kw)
        return accept_result(self.raw, out if out is not None else self.result(), **args)

    def test_normal_and_empty_preserve_distinct_states(self):
        self.assertEqual(self.accept()['results'][0]['status'], 'RANKED')
        self.raw['candidates'] = []
        self.assertEqual(self.accept()['results'][0]['status'], 'NO_CANDIDATES')

    def test_query_failure_is_not_zero_candidates(self):
        self.raw=request('CROSS_ENCODER', queries={'long':'가'*300})
        self.engine.encoder=StubEncoder()
        self.assertEqual(self.accept()['results'][0]['status'], 'FAILED')

    def test_cancel_and_late_response_rejected(self):
        for kw, code in [({'cancelled':True},'CANCELLED'),({'now':10},'DEADLINE_EXCEEDED')]:
            with self.assertRaisesRegex(ResponseRejected, code):self.accept(**kw)

    def test_membership_version_and_generation_rechecked(self):
        for kw in [dict(current_company_id='other'),dict(current_input_sha256='0'*64),dict(current_request_id='new')]:
            with self.assertRaisesRegex(ResponseRejected,'STALE_CONTEXT'):self.accept(**kw)

    def test_response_binding_and_seal(self):
        out=self.result()
        out['requestId']='other'
        with self.assertRaisesRegex(ResponseRejected,'RESPONSE_CONTEXT_MISMATCH'):self.accept(out)
        out=self.result();out['results'][0]['ranked'][0]['rawScore']+=1
        with self.assertRaisesRegex(ResponseRejected,'RESULT_HASH_MISMATCH'):self.accept(out)

    def test_unknown_or_duplicate_evidence_rejected_even_when_sealed(self):
        for mutation in ('foreign','duplicate'):
            out=self.result();row=out['results'][0]
            if mutation=='foreign':row['ranked'][0]['candidateId']='foreign'
            else:row['ranked'].append(copy.deepcopy(row['ranked'][0]))
            seal(out)
            with self.assertRaisesRegex(ResponseRejected,'CANDIDATE_SET_MISMATCH'):self.accept(out)

    def test_malformed_failure_and_wrong_scorer_rejected(self):
        for out in [{}, dict(self.result(),scoreSemantics='PROBABILITY')]:
            with self.assertRaises(ResponseRejected):self.accept(out)

    def test_source_version_change_invalidates_old_response(self):
        out=self.result()
        self.raw['candidates'][0]['source']['contentVersion']=2
        with self.assertRaisesRegex(ResponseRejected,'RESPONSE_CONTEXT_MISMATCH'):self.accept(out)
