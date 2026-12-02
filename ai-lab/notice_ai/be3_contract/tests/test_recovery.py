"""Stored completion recovery at the authenticated common HTTP boundary; no provider calls."""
import copy
import os
import tempfile
import unittest
from contextlib import ExitStack
from unittest.mock import patch

from fastapi.testclient import TestClient

from notice_ai.be3_contract.taskmatch import Request, prepare
from notice_ai.be3_contract.tests.test_evidence_source import completed
from notice_ai.evidence_api.errors import ApiError
from notice_ai.integration_api.app import create_app

PATH = '/internal/v1/task-matches'
HEADERS = {'Authorization': 'Bearer synthetic-recovery-374', 'X-Request-Id': 'synthetic-recovery-374'}


class StoredResponseRecovery(unittest.TestCase):
    def setUp(self):
        self.scope = ExitStack()
        self.addCleanup(self.scope.close)
        self.scope.enter_context(patch.dict(os.environ, {
            'NOTICE_AI_INTERNAL_TOKEN': 'synthetic-recovery-374',
            'NOTICE_AI_OCR_MODE': 'OFF', 'NOTICE_AI_CHAT_PAID_ENABLED': 'false',
        }))
        self.data = self.scope.enter_context(tempfile.TemporaryDirectory())
        self.app = self.make_app()
        self.client = self.scope.enter_context(TestClient(self.app, raise_server_exceptions=False))
        # TestClient uses its in-memory transport. Any outbound HTTP/TCP fails
        # the test instead of silently contacting a paid provider.
        for target in ('httpx.HTTPTransport.handle_request', 'httpx.AsyncHTTPTransport.handle_async_request',
                       'socket.create_connection'):
            self.scope.enter_context(patch(target, side_effect=AssertionError('Unexpected outbound call')))

    def make_app(self):
        return create_app(data_dir=self.data, start_worker=False, probe_on_start=False)

    def post(self, raw, client=None):
        return (client or self.client).post(PATH, json=raw, headers=HEADERS)

    def test_same_stored_response_is_identical_without_outbound_calls_or_input_mutation(self):
        for source in ('ADOPTED_013', 'EXTRACTION_CITATION'):
            with self.subTest(source=source):
                raw = completed(source)
                before = copy.deepcopy(raw)
                first = self.post(raw)
                self.assertEqual(first.status_code, 200, first.text)
                for _ in range(3):
                    again = self.post(raw)
                    self.assertEqual(again.status_code, 200, again.text)
                    self.assertEqual(again.content, first.content)
                self.assertEqual(first.json()['modelCalls'], 0)
                self.assertEqual(raw, before)

    def test_recreated_app_needs_no_validation_cache_to_recover(self):
        raw = completed()
        first = self.post(raw)
        with TestClient(self.make_app(), raise_server_exceptions=False) as restarted:
            again = self.post(raw, restarted)
        self.assertEqual(first.status_code, 200, first.text)
        self.assertEqual(again.status_code, 200, again.text)
        self.assertEqual(first.content, again.content)

    def test_internal_500_is_retryable_and_same_stored_response_recovers(self):
        raw = completed()
        with patch('notice_ai.be3_contract.app.finish', side_effect=RuntimeError('synthetic-private-provider-body')):
            failed = self.post(raw)
        self.assertEqual(failed.status_code, 500, failed.text)
        self.assertEqual(failed.json()['error']['code'], 'AI_INTERNAL_ERROR')
        self.assertTrue(failed.json()['error']['retryable'])
        self.assertNotIn('synthetic-private-provider-body', failed.text)
        recovered = self.post(raw)
        self.assertEqual(recovered.status_code, 200, recovered.text)
        self.assertEqual(recovered.json()['modelCalls'], 0)
        self.assertEqual(recovered.content, self.post(raw).content)

    def test_explicit_transient_error_preserves_retryable_envelope_and_input(self):
        raw = completed()
        before = copy.deepcopy(raw)
        for status in (429, 503):
            with self.subTest(status=status):
                error = ApiError(status, 'SYNTHETIC_TEMPORARY_UNAVAILABLE', '합성 일시 장애', 'TASK_MATCH', True)
                with patch('notice_ai.be3_contract.app.finish', side_effect=error):
                    failed = self.post(raw)
                self.assertEqual(failed.status_code, status, failed.text)
                self.assertTrue(failed.json()['error']['retryable'])
                self.assertEqual(self.post(raw).status_code, 200)
        self.assertEqual(raw, before)

    def test_changed_fixed_input_or_model_cannot_reuse_prepared_hash(self):
        original = completed()
        variants = []
        changed = copy.deepcopy(original)
        changed['fixedInput']['tasks'][0]['text'] += ' 다른 고정 과업'
        variants.append(changed)
        changed = copy.deepcopy(original)
        changed['fixedInput']['companyProfileVersion'] += 1
        variants.append(changed)
        changed = copy.deepcopy(original)
        changed['model'] = 'different-synthetic-model'
        variants.append(changed)
        for raw in variants:
            with self.subTest(raw=variants.index(raw)):
                rejected = self.post(raw)
                self.assertEqual(rejected.status_code, 422, rejected.text)
                self.assertEqual(rejected.json()['error']['code'], 'MODEL_REQUEST_MISMATCH')
                self.assertFalse(rejected.json()['error']['retryable'])

    def test_rejected_stored_completion_stays_nonretryable_on_replay(self):
        raw = completed()
        raw['modelResponse']['choices'][0]['finish_reason'] = 'length'
        for _ in range(2):
            rejected = self.post(raw)
            self.assertEqual(rejected.status_code, 422, rejected.text)
            self.assertEqual(rejected.json()['error']['code'], 'MODEL_RESPONSE_INCOMPLETE')
            self.assertFalse(rejected.json()['error']['retryable'])

    def test_request_id_echo_changes_but_result_identity_and_hash_do_not(self):
        raw = completed()
        first = self.post(raw).json()
        raw['requestId'] = 'synthetic-recovery-another-correlation'
        again = self.post(raw).json()
        self.assertNotEqual(first['requestId'], again['requestId'])
        first.pop('requestId')
        again.pop('requestId')
        self.assertEqual(first, again)

    def test_observed_gms_model_name_is_accepted_on_stored_response_replay(self):
        # Existing 322 GMS classification/scoring samples both returned the
        # requested gpt-6.1-sol. Only that public metadata is reused here;
        # content remains synthetic and no provider call is performed.
        for source in ('ADOPTED_013', 'EXTRACTION_CITATION'):
            with self.subTest(source=source):
                raw = completed(source)
                raw['model'] = 'gpt-6.1-sol'
                raw['modelResponse']['model'] = 'gpt-6.1-sol'
                raw['modelRequestSha256'] = prepare(Request.model_validate(raw))['modelRequestSha256']
                first = self.post(raw)
                again = self.post(raw)
                self.assertEqual(first.status_code, 200, first.text)
                self.assertEqual(again.status_code, 200, again.text)
                self.assertEqual(first.content, again.content)
                self.assertEqual(first.json()['modelVersion'], 'gpt-6.1-sol')
                self.assertEqual(first.json()['modelCalls'], 0)

    def test_unverified_response_model_never_becomes_valid_by_replaying_it(self):
        for response_model in ('gpt-6.1-sol-unverified-snapshot', 'different-synthetic-model', None):
            with self.subTest(response_model=response_model):
                raw = completed()
                raw['model'] = 'gpt-6.1-sol'
                raw['modelResponse']['model'] = response_model
                raw['modelRequestSha256'] = prepare(Request.model_validate(raw))['modelRequestSha256']
                before = copy.deepcopy(raw)
                for _ in range(2):
                    rejected = self.post(raw)
                    self.assertEqual(rejected.status_code, 422, rejected.text)
                    self.assertEqual(rejected.json()['error']['code'], 'MODEL_IDENTITY_MISMATCH')
                    self.assertFalse(rejected.json()['error']['retryable'])
                self.assertEqual(raw, before)


if __name__ == '__main__':
    unittest.main()
