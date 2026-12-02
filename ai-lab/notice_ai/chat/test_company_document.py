import json
import unittest
from unittest.mock import Mock
from fastapi.testclient import TestClient
from .app import create_app


class CompanyDocumentChatTest(unittest.TestCase):
    def test_notice_section_citation_keeps_original_span_ids(self):
        provider=Mock();provider.complete.return_value={"text":"① 합성 신청서 1부, ⑬ USB 1매", "evidenceIds":["notice-section:r"]}
        provider.last_usage={"inputTokens":10,"outputTokens":10}
        source={"evidenceId":"notice-section:r","documentId":"doc","version":"hash","text":"6. 제출서류\n① 합성 신청서 1부\n⑬ USB 1매",
                "sourceType":"NOTICE_DOCUMENT","title":"합성공고.pdf","location":{"sectionTitle":"6. 제출서류"},"noticeEvidenceIds":["span-heading","span-1","span-13"]}
        with TestClient(create_app(provider,key="synthetic-notice-context-key")) as client:
            response=client.post("/internal/chat/answer",headers={"Authorization":"Bearer synthetic-notice-context-key"},json={"content":"제출 서류는?","conversationType":"NOTICE","evidence":[source]})
        self.assertEqual(200,response.status_code);self.assertEqual([source],response.json()["evidence"])
        self.assertEqual(2400,provider.complete.call_args.kwargs["max_output_tokens"])
    def test_notice_accepts_company_document_and_returns_original_citation(self):
        provider = Mock()
        provider.complete.return_value = {'text': '자료 확인이 필요합니다.', 'evidenceIds': ['idx-a'], 'screens': ['DOCUMENTS']}
        provider.last_usage = {'inputTokens': 10, 'outputTokens': 5}
        source = {'evidenceId': 'idx-a', 'documentId': 'company-document', 'version': 'version-1',
                  'text': '합성 인증 자료', 'sourceType': 'COMPANY_DOCUMENT', 'title': '합성.pdf',
                  'location': {'page': 1, 'blockId': 'b1', 'startOffset': 0, 'endOffset': 8}}
        with TestClient(create_app(provider, key='synthetic-company-document-key')) as client:
            response = client.post('/internal/chat/answer', headers={'Authorization': 'Bearer synthetic-company-document-key'},
                                   json={'content': '인증 자료', 'conversationType': 'NOTICE', 'evidence': [source]})
        self.assertEqual(200, response.status_code)
        self.assertEqual([source], response.json()['evidence'])
        self.assertEqual('합성 인증 자료', json.loads(provider.complete.call_args.kwargs['input'])['sources'][0]['text'])

    def test_public_trial_rejects_company_document_before_provider(self):
        provider = Mock()
        with TestClient(create_app(provider, key='synthetic-company-document-key')) as client:
            response = client.post('/internal/chat/answer', headers={'Authorization': 'Bearer synthetic-company-document-key'},
                                   json={'content': '인증 자료', 'conversationType': 'NOTICE', 'accessMode': 'PUBLIC_TRIAL', 'tokenBudget': 4000,
                                         'evidence': [{'evidenceId': 'idx-a', 'documentId': 'd', 'version': 'v', 'text': '합성 자료',
                                                       'sourceType': 'COMPANY_DOCUMENT', 'title': '자료', 'location': {}}]})
        self.assertEqual(422, response.status_code)
        provider.complete.assert_not_called()
