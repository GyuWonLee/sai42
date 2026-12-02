"""Task 188: v5 mechanical compatibility, synthetic responses only; no BE or GMS calls."""
import copy
import unittest

from notice_ai.company_extraction import BE1_PROFILE_FIELDS_VERSIONS
from notice_ai.company_extraction.tests.test_company_extraction import (
    S, prep, run, respond, rejected, with_version, version_free,
)
from notice_ai.evidence_api.fingerprint import jcs_sha256


class ProfileFieldsV5(unittest.TestCase):
    def test_v5_and_legacy_equivalence_and_seals(self):
        for key in ('C1', 'C2', 'C3', 'C2K'):
            baseline = None
            seals, inputs = set(), set()
            for version in BE1_PROFILE_FIELDS_VERSIONS:
                with self.subTest(key=key, version=version):
                    body = with_version(respond(key), version)
                    p, r = prep(body), run(body)
                    self.assertEqual(p['versions']['profileFieldsVersion'], version)
                    self.assertEqual(r['versions']['profileFieldsVersion'], version)
                    self.assertEqual(r['target']['documentId'], body['target']['documentId'])
                    self.assertEqual(r['requestId'], body['requestId'])
                    self.assertEqual(r['stage']['requestIdentity'], 'VERIFIED')
                    self.assertEqual(r['stage']['requestSha256'], p['modelRequest']['requestSha256'])
                    for result in (p, r):
                        self.assertEqual(result['resultContentSha256'], jcs_sha256({
                            k: v for k, v in result.items() if k not in ('requestId','timing','resultContentSha256')}))
                    same = (p['modelRequest'], version_free(r))
                    if baseline is None:
                        baseline = same
                    self.assertEqual(same, baseline)
                    seals.add(r['resultContentSha256']); inputs.add(r['inputSha256'])
                    blocks = {b['blockId']: b for b in body['parsedDocument']['blocks']}
                    for candidate in r['candidates']:
                        self.assertEqual(candidate['status'], 'AI_DRAFT')
                        self.assertEqual(candidate['userConfirmation'], 'PENDING')
                        for f in candidate['fields'].values():
                            if f['evidence']:
                                ev = f['evidence']; block = blocks[ev['blockId']]
                                self.assertEqual((ev['quote'], ev['quoteSha256'], ev['spanKey']),
                                                 (block['text'], block['textSha256'], block['spanKey']))
                    self.assertFalse(r['automaticProfileAdoptionAllowed'])
            self.assertEqual(len(seals), len(BE1_PROFILE_FIELDS_VERSIONS))
            self.assertEqual(len(inputs), len(BE1_PROFILE_FIELDS_VERSIONS))

    def test_unsupported_versions_rejected_on_prepare_and_postprocess(self):
        from notice_ai.evidence_api.errors import ApiError
        for version in ('2026-11-04.v6', '2026-11-04.V5', '*', '2026-10-30.v2'):
            body = with_version(respond('C1'), version)
            for fn in (prep, run):
                with self.subTest(version=version, route=fn.__name__):
                    with self.assertRaises(ApiError) as cm:
                        fn(body)
                    self.assertEqual(cm.exception.code, 'EXTRACTION_VERSION_UNSUPPORTED')
                    self.assertEqual(cm.exception.details['fields']['profileFieldsVersion']['supported'],
                                     list(BE1_PROFILE_FIELDS_VERSIONS))

    def test_new_be_keys_are_never_promoted_from_model_output(self):
        for key in ('C1', 'C3'):
            out = S.model_output(key)
            forbidden = ('certType', 'otherKey', 'completionStatus', 'projectType', 'amountScope',
                         'linkStatus', 'periodStatus', 'amountComposition', 'patents', 'patentCandidates')
            for name in forbidden:
                out['candidates'][0]['fields'][name] = {'text':'ISO_27001', 'src':0, 'value':'COMPLETED'}
            out['candidates'].append({'type':'PATENT', 'fields':{'patents':{'text':'등록', 'src':0}}})
            result = run(respond(key, out))
            self.assertTrue(any(x['reason'] == 'ROW_INVALID' for x in result['rejectedOutputs']))
            self.assertFalse(result['automaticProfileAdoptionAllowed'])
            for candidate in result['candidates']:
                self.assertFalse(set(forbidden) & set(candidate['fields']))
                self.assertEqual(candidate['userConfirmation'], 'PENDING')

    def test_v5_scope_and_source_boundaries(self):
        cases = [('documentId', 'other-doc', 'DOCUMENT_ID_MISMATCH'),
                 ('contentVersion', 99, 'SOURCE_VERSION_MISMATCH'),
                 ('parseResultId', 'other-parse', 'SOURCE_VERSION_MISMATCH')]
        for name, value, code in cases:
            body = respond('C1'); body['target'][name] = value
            rejected(self, body, code)
        body = respond('C1'); body['parsedDocument']['documentDomain'] = 'NOTICE'
        rejected(self, body, 'DOCUMENT_DOMAIN_MISMATCH')
        body = respond('C1'); body['requestedCandidateTypes'] = ['CERTIFICATION']
        rejected(self, body, 'CANDIDATE_TYPE_NOT_FOR_DOCUMENT')
        body = respond('C1'); body['versions']['fieldSetVersion'] = 'company-fields-local-9'
        rejected(self, body, 'EXTRACTION_VERSION_UNSUPPORTED')
        # No profile scope input exists in this API: the BE must decide it on confirmation.
        from pydantic import ValidationError
        from notice_ai.company_extraction.models import CompanyPostprocessRequest
        body = respond('C3'); body['target']['scope'] = {'certType':'ISO_27001'}
        with self.assertRaises(ValidationError):
            CompanyPostprocessRequest.model_validate(body)


if __name__ == '__main__':
    unittest.main()
