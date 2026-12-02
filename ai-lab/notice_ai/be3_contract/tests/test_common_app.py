import copy
import hashlib
import json
import os
import tempfile
import unittest
from unittest.mock import patch

from fastapi.testclient import TestClient

from notice_ai.be3_contract import security
from notice_ai.be3_contract.tests.test_evidence_source import request, completed
from notice_ai.integration_api.app import create_app
from notice_ai.transmission_security import SecurityError, wire_bytes

HEADERS = {'Authorization': 'Bearer synthetic-task-match-357'}


class CommonTaskMatch(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.env = patch.dict(os.environ, {'NOTICE_AI_INTERNAL_TOKEN': 'synthetic-task-match-357',
                                          'NOTICE_AI_OCR_MODE': 'OFF', 'NOTICE_AI_CHAT_PAID_ENABLED': 'false'})
        self.env.start()
        self.app = create_app(data_dir=self.tmp.name, start_worker=False, probe_on_start=False)
        self.client = TestClient(self.app)
        self.client.__enter__()

    def tearDown(self):
        self.client.__exit__(None, None, None)
        self.tmp.cleanup()
        self.env.stop()

    def post(self, path, raw):
        return self.client.post('/internal/v1/task-matches' + path, json=raw, headers=HEADERS)

    def test_common_auth_and_version_spec_without_private_echo(self):
        self.assertEqual(self.client.get('/internal/v1/task-matches/spec').status_code, 401)
        raw = request()
        self.assertEqual(self.client.post('/internal/v1/task-matches/prepare', json=raw).status_code, 401)
        spec = self.client.get('/internal/v1/task-matches/spec', headers=HEADERS)
        self.assertEqual(spec.status_code, 200)
        self.assertEqual(spec.json()['schemaVersion'], 'task-match-1.2')
        self.assertEqual(spec.json()['areaTaskEvidenceState']['ADOPTION_HAS_NO_013']['evidenceSource'], 'EXTRACTION_CITATION')
        raw['fixedInput']['companyProfileVersion'] = 'sensitive-invalid-value'
        invalid = self.post('/prepare', raw)
        self.assertEqual(invalid.status_code, 422)
        self.assertNotIn('sensitive-invalid-value', invalid.text)

    def test_both_sources_common_prepare_finish_exact_bytes_and_stable_replay(self):
        for source in ('ADOPTED_013', 'EXTRACTION_CITATION'):
            with self.subTest(source=source):
                prep = self.post('/prepare', request(source))
                self.assertEqual(prep.status_code, 200, prep.text)
                value = prep.json()
                wire = wire_bytes(value['modelRequest'])
                self.assertEqual(hashlib.sha256(wire).hexdigest(), value['wireRequestSha256'])
                self.assertFalse(value['modelRequest']['store'])
                self.assertNotIn('temperature', value['modelRequest'])
                self.assertEqual(value['modelCalls'], 0)
                # Request/response must match the already-shared BE3 1.2 contract exactly.
                out = self.post('', completed(source))
                self.assertEqual(out.status_code, 200, out.text)
                self.assertEqual(out.json()['wireRequestSha256'], value['wireRequestSha256'])
                self.assertEqual(out.json()['aggregateOwner'], 'BE3')
                self.assertFalse(out.json()['weightsUsed'])
                again = self.post('', completed(source))
                self.assertEqual(out.json(), again.json())

    def test_normal_noncomparable_has_null_grade_and_failure_is_rejected(self):
        for reason in ('NOTICE_TEXT_AMBIGUOUS', 'COMPANY_INFORMATION_INSUFFICIENT', 'EXTRACTION_FAILED'):
            raw = completed()
            rows = json.loads(raw['modelResponse']['choices'][0]['message']['content'])['matches']
            rows[0].update(comparable=False, relevance=None, nonComparableReason=reason)
            raw['modelResponse']['choices'][0]['message']['content'] = json.dumps({'matches': rows})
            out = self.post('', raw)
            self.assertEqual(out.status_code, 422 if reason == 'EXTRACTION_FAILED' else 200, out.text)
            if out.status_code == 200:
                self.assertIsNone(out.json()['matches'][0]['relevance'])

    def test_incomplete_evidence_and_mixed_sources_reject_before_model_request(self):
        for variant in ('empty', 'mixed', 'missing-reason'):
            raw = request()
            if variant == 'empty': raw['fixedInput']['tasks'][0]['noticeEvidenceIds'] = []
            if variant == 'mixed': raw['fixedInput']['tasks'][0]['evidenceSource'] = 'EXTRACTION_CITATION'
            if variant == 'missing-reason': del raw['fixedInput']['evidenceFallbackReason']
            self.assertEqual(self.post('/prepare', raw).status_code, 422)

    def test_shared_common_routes_remain_present_and_legacy_generation_is_blocked(self):
        paths = self.app.openapi()['paths']
        for path in ('/internal/v1/document-processes', '/internal/v1/structuring/postprocess',
                     '/internal/v1/company-extractions/prepare', '/internal/v1/rerank'):
            self.assertIn(path, paths)
        self.assertNotIn('/internal/v1/structuring/postprocess-be3', paths)
        raw = request()
        raw['schemaVersion'] = 'task-match-1.0'
        raw['fixedInput'].pop('evidenceFallbackReason')
        for task in raw['fixedInput']['tasks']: task.pop('evidenceSource')
        out = self.post('/prepare', raw)
        self.assertEqual(out.status_code, 422)
        self.assertEqual(out.json()['error']['code'], 'SECURE_CONTRACT_REQUIRED')

    def test_security_failure_is_explicit_422_and_does_not_echo_source(self):
        raw = request()
        raw['model'] = 'synthetic@example.invalid'
        out = self.post('/prepare', raw)
        self.assertEqual(out.status_code, 422)
        self.assertEqual(out.json()['error']['code'], 'TASK_MATCH_SECURITY_REJECTED')
        self.assertNotIn('synthetic@example.invalid', out.text)

    def test_all_nested_model_request_numbers_are_integers(self):
        for value in ({'temperature': 0.0}, {'options': [0, {'nested': 1e2}]}):
            with self.assertRaises(SecurityError): security.model_request(copy.deepcopy(value))
        value = {'options': [0, {'nested': 8000}], 'flag': False}
        self.assertIs(security.model_request(value), value)
        self.assertFalse(value['store'])
