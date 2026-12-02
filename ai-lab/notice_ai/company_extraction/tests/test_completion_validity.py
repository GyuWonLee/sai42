"""Offline opt-in contract tests. Hand-built responses, no model or company data."""
import copy
import unittest

from fastapi.testclient import TestClient

from notice_ai.company_extraction import samples as S
from notice_ai.company_extraction.app import create_app
from notice_ai.company_extraction.fields import EXTENDED_FIELD_SET, EXTENDED_PROMPT, EXTENDED_POLICY
from notice_ai.company_extraction.models import CompanyPostprocessRequest
from notice_ai.company_extraction.service import prepare, postprocess
from notice_ai.company_extraction.tests.secure_samples import request
from notice_ai.company_extraction.tests import test_refresh_policy
from notice_ai.util import sha256_json


def body(lines, certificate=False, extended=True):
    b = request(lines, certificate=certificate)
    if extended:
        b['versions'].update(fieldSetVersion=EXTENDED_FIELD_SET, promptVersion=EXTENDED_PROMPT)
    return b


def prep(b):
    return prepare(CompanyPostprocessRequest.model_validate(b), b)


def finish(b, fields, certificate=False):
    prepared = prep(b)
    if not prepared['modelRequest']:
        raise AssertionError(prepared)
    b = copy.deepcopy(b)
    output = {'documentKind': None, 'candidates': [
        {'type': 'CERTIFICATION' if certificate else 'PROJECT', 'fields': fields, 'review': []}],
        'notFound': [], 'review': []}
    b['stage'] = S.responded(output, prepared['modelRequest']['requestSha256'])
    result = postprocess(CompanyPostprocessRequest.model_validate(b), b)
    assert result['candidates'], result
    return result['candidates'][0]


class CompletionValidity(unittest.TestCase):
    def project(self, date_line='완료일: 2025. 8. 31.', status=True):
        lines = ['실적증명서', '사업명: 가상 구축', '수행상태: 준공', date_line]
        f = {'projectName': {'text': '[PII:TEXT_1]', 'src': 1},
             'completedDate': {'text': '2025. 8. 31.', 'src': 3}}
        if status:
            f['performanceStatus'] = {'value': 'COMPLETED', 'text': '준공', 'src': 2}
        return finish(body(lines), f)

    def certificate(self, expiry='무기한', until=False):
        lines = ['인증서', '인증번호: ISO-9001', '유효기간: ' + expiry]
        fields = {'certificationNo': {'text': 'ISO-9001', 'src': 1},
                  'noExpiry': {'text': expiry, 'src': 2}}
        if until:
            lines.append('유효기간: 2027. 12. 31.')
            fields['validUntil'] = {'text': '2027. 12. 31.', 'src': 3}
        return finish(body(lines, True), fields, True)

    def test_completed_date_is_restored_with_evidence_and_remains_draft(self):
        c = self.project()
        f = c['fields']['completedDate']
        self.assertEqual((f['status'], f['value']), ('EXTRACTED', '2025-08-31'))
        self.assertEqual(f['evidence']['blockId'], 'SYN-b3')
        self.assertEqual((c['status'], c['userConfirmation']), ('AI_DRAFT', 'PENDING'))

    def test_period_end_is_not_completed_date(self):
        self.assertNotEqual(self.project('계약기간: 2025. 8. 31.')['fields']['completedDate']['status'], 'EXTRACTED')

    def test_completion_status_missing_does_not_confirm_date(self):
        self.assertEqual(self.project(status=False)['fields']['completedDate']['rejectedReason'],
                         'COMPLETION_NOT_CONFIRMED_IN_SOURCE')

    def test_indefinite_is_true_without_inventing_start_date(self):
        c = self.certificate()
        self.assertIs(c['fields']['noExpiry']['value'], True)
        self.assertIsNone(c['fields']['validFrom']['value'])
        self.assertNotIn('VALID_UNTIL_NOT_STATED', c['reviewReasons'])

    def test_all_explicit_no_expiry_expressions(self):
        for cue in ('무기한', '유효기간 없음', '유효기간 제한 없음', '만료일 없음'):
            with self.subTest(cue=cue):
                self.assertIs(self.certificate(cue)['fields']['noExpiry']['value'], True)

    def test_missing_expiry_is_not_indefinite(self):
        b = body(['인증서', '인증번호: ISO-9001'], True)
        c = finish(b, {'certificationNo': {'text': 'ISO-9001', 'src': 1}}, True)
        self.assertEqual(c['fields']['noExpiry']['status'], 'NOT_IN_RESPONSE')
        self.assertIsNone(c['fields']['noExpiry']['value'])

    def test_date_cannot_be_claimed_as_indefinite(self):
        c = self.certificate('2027. 12. 31.')
        self.assertEqual(c['fields']['noExpiry']['rejectedReason'], 'NO_EXPIRY_NOT_EXPLICIT')

    def test_conflicting_expiry_is_rejected_on_both_fields(self):
        c = self.certificate(until=True)
        for key in ('noExpiry', 'validUntil'):
            self.assertEqual(c['fields'][key]['rejectedReason'], 'VALIDITY_CONFLICT')

    def test_version_pair_is_pinned(self):
        b = body(['인증서', '인증번호: ISO-9001'], True)
        b['versions']['promptVersion'] = 'company-extract-ko-0.3-secure-structured1'
        from notice_ai.evidence_api.errors import ApiError
        with self.assertRaises(ApiError):
            prep(b)

    def test_planned_completion_does_not_become_actual_completion(self):
        b = body(['실적증명서', '사업명: 가상 구축', '수행상태: 준공예정', '완료일: 2025. 8. 31.'])
        c = finish(b, {'projectName': {'text': '[PII:TEXT_1]', 'src': 1},
                       'performanceStatus': {'value': 'COMPLETED', 'text': '준공예정', 'src': 2},
                       'completedDate': {'text': '2025. 8. 31.', 'src': 3}})
        self.assertEqual(c['fields']['completedDate']['rejectedReason'], 'COMPLETION_NOT_CONFIRMED_IN_SOURCE')

    def test_old_profile_does_not_gain_new_fields(self):
        b = body(['실적증명서', '사업명: 가상 구축', '수행상태: 준공', '완료일: 2025. 8. 31.'], extended=False)
        c = finish(b, {'projectName': {'text': '[PII:TEXT_1]', 'src': 1},
                       'completedDate': {'text': '2025. 8. 31.', 'src': 3}})
        self.assertNotIn('completedDate', c['fields'])
        self.assertIn('completedDate', c['unknownFields'])

    def test_existing_secure_wire_hash_is_unchanged(self):
        self.assertEqual(prep(request())['modelRequest']['requestSha256'], test_refresh_policy.RefreshPolicy.SECURE_SHA)

    def test_secure_extension_has_new_policy_and_exact_request_hash(self):
        r = prep(body(['인증서', '인증번호: ISO-9001', '유효기간: 무기한'], True))
        m = r['modelRequest']
        self.assertFalse(m['request']['store'])
        self.assertEqual(m['requestSha256'], sha256_json(m['request']))
        self.assertEqual(m['transmissionPolicyVersion'], EXTENDED_POLICY)
        self.assertEqual(r['versions']['fieldSetVersion'], EXTENDED_FIELD_SET)

    def test_spec_opt_in_and_http_prepare(self):
        import os
        from unittest.mock import patch
        with patch.dict(os.environ, {'NOTICE_AI_INTERNAL_TOKEN': 'synthetic-only-352'}):
            client = TestClient(create_app())
            headers = {'Authorization': 'Bearer synthetic-only-352'}
            path = '/internal/v1/company-extractions'
            old = client.get(path + '/spec', headers=headers).json()
            new = client.get(path + '/spec?fieldSetVersion=' + EXTENDED_FIELD_SET, headers=headers).json()
            self.assertNotIn('completedDate', old['prompt']['instructions'])
            self.assertIn('completedDate', new['prompt']['instructions'])
            self.assertEqual(new['securePromptVersion'], EXTENDED_PROMPT)
            r = client.post(path + '/prepare', headers=headers,
                            json=body(['인증서', '인증번호: ISO-9001', '유효기간: 무기한'], True))
            self.assertEqual(r.status_code, 200, r.text)
            self.assertEqual(r.json()['status'], 'READY')


if __name__ == '__main__':
    unittest.main()
