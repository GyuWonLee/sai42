import base64
import copy
import hashlib
import json
import unittest
from unittest.mock import patch

from fastapi.testclient import TestClient
from notice_ai.company_extraction.app import create_app
from notice_ai.company_extraction.models import CompanyPrepareRequest, CompanyPostprocessRequest
from notice_ai.company_extraction.service import prepare, postprocess
from notice_ai.company_extraction.security import POLICY, project, restore
from notice_ai.company_extraction.source import numbered_blocks
from notice_ai.company_extraction import samples as S
from notice_ai.evidence_api.errors import ApiError
from notice_ai.transmission_security import SecurityError
from .secure_samples import request


def prep(body):
    return prepare(CompanyPrepareRequest.model_validate(body),body)


class SecurityContract(unittest.TestCase):
    def test_final_wire_masks_entities_but_preserves_business_values(self):
        result=prep(request());nxt=result['modelRequest']
        wire=base64.b64decode(nxt['wireRequestBase64']);text=wire.decode()
        for secret in ['홍가상','김가상','가상기업','가상로','010-1234','synthetic@example.test','123-456789']:
            self.assertNotIn(secret,text)
        for business in ['300,000,000원','2025. 1. 2. ~ 2025. 8. 31.','ISMS-SYN-2024-017']:
            self.assertIn(business,text)
        self.assertEqual(hashlib.sha256(wire).hexdigest(),nxt['wireRequestSha256'])
        self.assertEqual(nxt['wireRequestSha256'],nxt['requestSha256'])
        self.assertEqual(json.loads(wire),nxt['request'])
        self.assertIs(nxt['request']['store'],False)
        self.assertEqual(result['versions']['transmissionPolicyVersion'],POLICY)
        self.assertEqual(text.count('[PII:ORG_1]'),2)

    def test_unclassified_prose_or_fake_business_label_refuses(self):
        for line in ['홍가상은 서울 가상로에 산다','계약금액: 300원 담당자 홍가상',
                     '인증번호: 010-0000-0000','인증번호: 900101-1234567',
                     '계약일: 2025.1.1 김가상','회사: 알수없는기업']:
            with self.subTest(line=line):
                result=prep(request([line]))
                self.assertEqual((result['status'],result['reason']),('NOT_EXECUTED','MASKING_UNSUPPORTED'))
                self.assertIsNone(result['modelRequest'])
        for line in ['사업명: [PII:TEXT_1]', '담당자: api_key=super-secret-synthetic']:
            with self.subTest(line=line), self.assertRaises(ApiError) as cm:
                prep(request([line]))
            self.assertEqual(cm.exception.code,'TRANSMISSION_SECURITY_REJECTED')

    def test_raw_original_does_not_change_after_projection(self):
        body=request();before=copy.deepcopy(body)
        prep(body)
        self.assertEqual(body,before)

    def test_local_restoration_is_source_bound_and_rejects_person_or_partial_token(self):
        blocks=project(numbered_blocks(request()['parsedDocument']))
        org=blocks[2]
        self.assertEqual(restore(org,'[PII:ORG_1]')[2],'가상기업 주식회사')
        for block,quote in [(blocks[4],'[PII:PERSON_1]'),(org,'PII:ORG'),(org,'가상기업')]:
            with self.subTest(quote=quote),self.assertRaises(SecurityError):restore(block,quote)

    def test_two_column_table_projects_values_and_refuses_unlabelled_cell(self):
        body=request();doc=body['parsedDocument']
        for i,b in enumerate(doc['blocks'][:2]):
            b['text']=['기업명','가상법인'][i]
            b['location'].update(table=1,row=0,column=i)
        blocks=numbered_blocks(dict(doc,blocks=doc['blocks'][:2]))
        self.assertEqual(project(blocks)[1]['text'],'[PII:ORG_1]')
        blocks[0]['text']='알수없는라벨'
        with self.assertRaises(SecurityError):project(blocks)

    def test_masking_exception_never_returns_a_model_request(self):
        with patch('notice_ai.company_extraction.security.mask_text',side_effect=SecurityError('SECURITY_FAILURE')):
            with self.assertRaises(ApiError):prep(request())

    def test_http_rejects_legacy_and_supports_secure_contract(self):
        with TestClient(create_app()) as client:
            legacy=client.post('/internal/v1/company-extractions/prepare',json=S.request('C1'))
            self.assertEqual(legacy.status_code,422)
            self.assertEqual(legacy.json()['error']['code'],'SECURE_CONTRACT_REQUIRED')
            self.assertEqual(client.post('/internal/v1/company-extractions/prepare',json=request()).status_code,200)
            blocked=client.post('/internal/v1/company-extractions/prepare',json=request(['홍가상 메모']))
            self.assertEqual(blocked.status_code,200)
            self.assertEqual(blocked.json()['reason'],'MASKING_UNSUPPORTED')
            self.assertIsNone(blocked.json()['modelRequest'])
            self.assertNotIn('홍가상',blocked.text)

    def test_postprocess_rebuilds_mapping_without_model_call(self):
        body=request();prepared=prep(body)
        output={'documentKind':None,'candidates':[{'type':'PROJECT','fields':{
            'projectName':{'src':1,'text':'[PII:TEXT_1]'},
            'totalAmount':{'src':10,'text':'300,000,000원'}}}], 'notFound':[], 'review':[]}
        # Model shape is checked by the existing source-backed candidate interpreter.
        body['stage']=S.responded(output,prepared['modelRequest']['requestSha256'])
        result=postprocess(CompanyPostprocessRequest.model_validate(body),body)
        self.assertEqual(result['stage']['requestIdentity'],'VERIFIED')
        self.assertEqual(result['extractionSchemaVersion'],'company-extraction/v1')
        body['stage']['requestSha256']='0'*64
        with self.assertRaises(ApiError):postprocess(CompanyPostprocessRequest.model_validate(body),body)

    def test_model_contract_version_is_pinned_and_pair_cannot_change_in_place(self):
        from notice_ai.company_extraction.security import MODEL_CONTRACT, envelope
        result=prep(request())
        self.assertEqual(result['versions']['modelContractVersion'],MODEL_CONTRACT)
        self.assertEqual(result['modelRequest']['modelContractVersion'],MODEL_CONTRACT)
        for field,value in [('model','other-model'),('max_output_tokens',3999)]:
            changed=copy.deepcopy(result['modelRequest']['request']);changed[field]=value
            with self.subTest(field=field),self.assertRaises(SecurityError):envelope(changed)

    def test_masking_unsupported_and_no_text_are_distinct(self):
        unsupported=prep(request(['분류되지 않은 문장']))
        empty=prep(request([]))
        self.assertEqual(unsupported['reason'],'MASKING_UNSUPPORTED')
        self.assertEqual(empty['reason'],'NO_USABLE_TEXT')
        self.assertEqual(unsupported['input']['documentStatus'],'PARSED')

    def test_empty_document_returns_no_model_request(self):
        body=request([])
        self.assertEqual(prep(body)['status'],'NOT_EXECUTED')
        self.assertIsNone(prep(body)['modelRequest'])


if __name__=='__main__':unittest.main()
