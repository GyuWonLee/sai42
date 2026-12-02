import unittest
from unittest.mock import Mock
from .engine import generate, Evidence, Unsafe
from .app import create_app
from fastapi.testclient import TestClient

class PublicTrialTest(unittest.TestCase):
    def test_real_public_search_row_status_and_masked_input(self):
        p=self.provider()
        generate(p,'공고 연락처 010-0000-0000',[],[],tools=[{'tool':'NOTICE_SEARCH','status':'OK','items':[{'id':'public-notice','title':'공개 공고','status':'OPEN'}]}],token_budget=4000)
        self.assertNotIn('010-0000-0000',p.complete.call_args.kwargs['input'])

    def test_provider_wire_disables_storage_and_masks_direct_call(self):
        import json
        from unittest.mock import patch, MagicMock
        from .provider import GmsProvider
        from .engine import MODEL
        response=MagicMock()
        response.__enter__.return_value.read.return_value=json.dumps({'status':'completed','model':MODEL,'usage':{'input_tokens':20,'output_tokens':10},'output':[{'type':'message','content':[{'type':'output_text','text':'{"text":"확인 필요"}'}]}]}).encode()
        with patch('notice_ai.chat.provider.send_once',return_value=response) as send:
            GmsProvider('https://gms.ssafy.io/gmsapi/api.openai.com/v1/responses','synthetic',True).complete(model=MODEL,instructions='질문에 답한다',input='{"question":"010-0000-0000"}',max_output_tokens=100)
        sent=json.loads(send.call_args.args[0].data)
        self.assertIs(sent['store'],False)
        self.assertNotIn('010-0000-0000',sent['input'])

    def provider(self):
        p=Mock();p.last_usage={'inputTokens':100,'outputTokens':10}
        p.complete.return_value={'text':'공개 공고를 확인하세요.','evidenceIds':[],'screens':['NOTICE_LIST']}
        return p
    def test_budget_is_applied_before_send(self):
        p=self.provider();generate(p,'공고',[],[],token_budget=4000)
        sent=p.complete.call_args.kwargs
        self.assertLessEqual(len(sent['instructions'].encode())+len(sent['input'].encode())+1024+sent['max_output_tokens'],4000)
    def test_large_input_does_not_call_provider(self):
        p=self.provider()
        with self.assertRaises(Unsafe):generate(p,'가'*2000,[],[],token_budget=4000)
        p.complete.assert_not_called()
    def test_company_sources_and_tools_are_rejected_before_send(self):
        for source,tools in [([Evidence('a','b','c','비공개',{},'COMPANY_PROFILE')],[]),([],[{'tool':'DOCUMENT_STATUS','items':[],'status':'EMPTY'}])]:
            p=self.provider()
            with self.assertRaises(Unsafe):generate(p,'공고',source,[],tools=tools,token_budget=4000)
            p.complete.assert_not_called()
    def test_usage_must_be_trusted_and_within_remaining_budget(self):
        for usage in (None,{}, {'inputTokens':True,'outputTokens':0},{'inputTokens':0.5,'outputTokens':0},{'inputTokens':-1,'outputTokens':0},{'inputTokens':4000,'outputTokens':1}):
            p=self.provider();p.last_usage=usage
            with self.subTest(usage=usage),self.assertRaises(Unsafe):generate(p,'공고',[],[],token_budget=4000)
    def test_company_screen_reference_is_rejected(self):
        p=self.provider();p.complete.return_value['screens']=['COMPANY_PROFILE']
        with self.assertRaises(Unsafe):generate(p,'공고',[],[],token_budget=4000)
    def test_internal_http_requires_mode_and_budget_together(self):
        p=self.provider();client=TestClient(create_app(p,'trial317-test-key-longer-than-24'))
        headers={'Authorization':'Bearer trial317-test-key-longer-than-24'}
        for extra in ({'accessMode':'PUBLIC_TRIAL'},{'tokenBudget':4000},{'accessMode':'PUBLIC_TRIAL','tokenBudget':True}):
            self.assertEqual(422,client.post('/internal/chat/answer',headers=headers,json={'content':'공고','conversationType':'GENERAL',**extra}).status_code)
        self.assertEqual(200,client.post('/internal/chat/answer',headers=headers,json={'content':'공고','conversationType':'GENERAL','accessMode':'PUBLIC_TRIAL','tokenBudget':4000}).status_code)
        self.assertEqual(1,p.complete.call_count)
    def test_public_notice_evidence_survives_projection(self):
        p=self.provider();p.complete.return_value['evidenceIds']=['a']
        r=generate(p,'공고',[Evidence('a','b','c','공개 원문',{})],[],token_budget=4000)
        self.assertEqual('a',r['evidence'][0]['evidence_id'])

if __name__=='__main__':unittest.main()
