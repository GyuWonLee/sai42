import json
import unittest
from unittest.mock import patch
from fastapi.testclient import TestClient
from .app import create_app, DevFake
from .engine import generate, Unsafe, MODEL
from .provider import GmsProvider, ProviderFailure

KEY="test-only-chat-key-185-abcdef"


class InternalApiTests(unittest.TestCase):
    def setUp(self):
        self.client=TestClient(create_app(DevFake(),KEY))
        self.headers={"Authorization":"Bearer "+KEY}

    def tearDown(self): self.client.close()

    def post(self,body,**kwargs):
        return self.client.post("/internal/chat/answer",headers=self.headers,json=body,**kwargs)

    def test_authentication(self):
        self.assertEqual(self.client.post("/internal/chat/answer",json={}).status_code,401)

    def test_valid_and_camelcase_contract(self):
        r=self.post({"content":"확인","conversationType":"GENERAL"})
        self.assertEqual(r.status_code,200);self.assertEqual(r.json()["model"],MODEL)
        self.assertEqual(r.json()["usage"],{"inputTokens":0,"outputTokens":0})

    def test_validation_error_does_not_echo_input(self):
        r=self.post({"content":"private-test-marker","conversationType":"GENERAL","companyId":"not-allowed"})
        self.assertEqual(r.status_code,422);self.assertNotIn("private-test-marker",r.text)

    def test_body_limit(self):
        r=self.post({"content":"x"*49000,"conversationType":"GENERAL"})
        self.assertEqual(r.status_code,413)

    def test_tool_allowlist(self):
        r=self.post({"content":"질문","conversationType":"GENERAL","tools":[{"tool":"EXECUTE_SQL","status":"OK","items":[]}]})
        self.assertEqual(r.status_code,422)

    def test_disabled_is_not_paid_call(self):
        with patch.dict("os.environ",{"CHAT_DEV_FAKE":"false","CHAT_PAID_ENABLED":"false"}):
            with TestClient(create_app(key=KEY)) as client:
                r=client.post("/internal/chat/answer",headers=self.headers,json={"content":"hello","conversationType":"GENERAL"})
                self.assertEqual(r.status_code,503)


class ProviderTests(unittest.TestCase):
    def test_document_list_engine_reaches_single_real_provider_request_at_2400_tokens(self):
        text="제출서류는 다음과 같습니다.\n"+"\n".join(f"{i}번 합성 서류 1부" for i in range(1,14))
        envelope={'status':'completed','model':MODEL,'usage':{'input_tokens':20,'output_tokens':30},
                  'output':[{'type':'message','content':[{'type':'output_text','text':json.dumps({'text':text,'evidenceIds':['notice-section:r']},ensure_ascii=False)}]}]}
        response=unittest.mock.MagicMock();response.__enter__.return_value.read.return_value=json.dumps(envelope).encode()
        provider=GmsProvider('https://gms.ssafy.io/gmsapi/api.openai.com/v1/responses','synthetic-only',True)
        source={'evidenceId':'notice-section:r','documentId':'doc','version':'v1','text':'6. 제출서류\n'+text,
                'sourceType':'NOTICE_DOCUMENT','title':'합성 입찰공고문.pdf','location':{'sectionTitle':'6. 제출서류'},'noticeEvidenceIds':['original-span']}
        with TestClient(create_app(provider,KEY)) as client:
            with patch('notice_ai.chat.provider.send_once',return_value=response) as send:
                result=client.post('/internal/chat/answer',headers={'Authorization':'Bearer '+KEY},json={'content':'제출에 필요한 증빙 문서는 무엇인가요?','conversationType':'NOTICE','evidence':[source]})
        self.assertEqual(200,result.status_code);self.assertEqual(1,send.call_count)
        wire=json.loads(send.call_args.args[0].data)
        self.assertEqual(2400,wire['max_output_tokens']);self.assertFalse(wire['store'])
        model_input=json.loads(wire['input'].split('\n',1)[1])
        self.assertEqual(source['title'],model_input['sources'][0]['title'])
        self.assertEqual('notice-section:r',model_input['sources'][0]['id'])
        self.assertEqual('json_object',wire['text']['format']['type']);self.assertEqual([source],result.json()['evidence'])
        self.assertIn('13번 합성 서류',result.json()['text'])

    def test_document_output_limit_rejects_invalid_values_before_send(self):
        provider=GmsProvider('https://gms.ssafy.io/gmsapi/api.openai.com/v1/responses','synthetic-only',True)
        for limit in [0,2401,True,1.5]:
            with self.subTest(limit=limit),patch('notice_ai.chat.provider.send_once') as send:
                with self.assertRaises(ValueError):provider.complete(model=MODEL,instructions='JSON',input='{}',max_output_tokens=limit)
                send.assert_not_called()
    def test_provider_disabled_by_default(self):
        with self.assertRaisesRegex(RuntimeError,"DISABLED"): GmsProvider("https://example.invalid", "fake")

    def test_incomplete_has_one_attempt_no_fallback(self):
        response=unittest.mock.MagicMock()
        response.__enter__.return_value.read.return_value=json.dumps({"status":"incomplete","model":MODEL}).encode()
        with patch("notice_ai.chat.provider.send_once",return_value=response) as http:
            with self.assertRaisesRegex(ValueError,"INCOMPLETE"):
                GmsProvider("https://gms.ssafy.io/gmsapi/api.openai.com/v1/responses","fake",True).complete(model=MODEL,instructions="x",input="x",max_output_tokens=1000)
            self.assertEqual(http.call_count,1)

    def test_completed_usage_and_model(self):
        response=unittest.mock.MagicMock()
        response.__enter__.return_value.read.return_value=json.dumps({"status":"completed","model":MODEL,
            "usage":{"input_tokens":20,"output_tokens":5},"output":[{"type":"message","content":[{"type":"output_text","text":"{\"text\":\"ok\"}"}]}]}).encode()
        provider=GmsProvider("https://gms.ssafy.io/gmsapi/api.openai.com/v1/responses","fake",True)
        with patch("notice_ai.chat.provider.send_once",return_value=response):
            self.assertEqual(provider.complete(model=MODEL,instructions="x",input="x",max_output_tokens=1000)["text"],"ok")
        self.assertEqual(provider.last_usage,{"inputTokens":20,"outputTokens":5})
    def test_json_mode_marker_in_protected_wire_input(self):
        response=unittest.mock.MagicMock()
        response.__enter__.return_value.read.return_value=json.dumps({'status':'completed','model':MODEL,
            'output':[{'type':'message','content':[{'type':'output_text','text':'{"text":"ok"}'}]}]}).encode()
        provider=GmsProvider('https://gms.ssafy.io/gmsapi/api.openai.com/v1/responses','fake',True)
        with patch('notice_ai.chat.provider.send_once',return_value=response) as http:
            provider.complete(model=MODEL,instructions='JSON',input='{"question":"확인"}',max_output_tokens=1000)
            body=json.loads(http.call_args.args[0].data)
        self.assertTrue(body['input'].startswith('출력 형식: JSON\n'))
        self.assertEqual(json.loads(body['input'].split('\n',1)[1]),{'question':'확인'})
        self.assertEqual(body.get('text'),{'format':{'type':'json_object'}})

    def test_external_endpoint_and_redirect_are_blocked(self):
        with self.assertRaises(ValueError):GmsProvider("https://example.invalid","fake",True)
        from .provider import NoRedirect
        import urllib.request,urllib.error
        with self.assertRaises(urllib.error.HTTPError):
            NoRedirect().redirect_request(urllib.request.Request("https://gms.ssafy.io/"),None,302,"redirect",{},"https://example.invalid")

    def test_response_failure_categories_do_not_keep_model_output_or_exception_chain(self):
        private="synthetic-private-marker@example.invalid"
        envelope=lambda text:json.dumps({'status':'completed','model':MODEL,'usage':{'input_tokens':20,'output_tokens':5},
            'output':[{'type':'message','content':[{'type':'output_text','text':text}]}]}).encode()
        for raw,category,usage in [(private.encode(),'PROVIDER_RESPONSE_JSON_INVALID',None),
            (envelope(private),'PROVIDER_OUTPUT_JSON_INVALID',{'inputTokens':20,'outputTokens':5}),
            (envelope('[1,2]'),'PROVIDER_OUTPUT_SHAPE_INVALID',{'inputTokens':20,'outputTokens':5})]:
            with self.subTest(category=category):
                response=unittest.mock.MagicMock();response.__enter__.return_value.read.return_value=raw
                provider=GmsProvider('https://gms.ssafy.io/gmsapi/api.openai.com/v1/responses','fake',True)
                with patch('notice_ai.chat.provider.send_once',return_value=response) as http:
                    with self.assertRaises(ProviderFailure) as raised:
                        provider.complete(model=MODEL,instructions='JSON',input='{}',max_output_tokens=1000)
                self.assertEqual(raised.exception.category,category);self.assertEqual(http.call_count,1)
                self.assertEqual(str(raised.exception),'PROVIDER_OUTCOME_UNKNOWN')
                self.assertIsNone(raised.exception.__context__);self.assertNotIn(private,repr(raised.exception))
                self.assertEqual(provider.last_usage,usage)
        import urllib.error
        for status in [401,408,429,500,502,503,504,302]:
            category='PROVIDER_HTTP_4XX' if 400<=status<500 else 'PROVIDER_HTTP_5XX' if 500<=status<600 else 'PROVIDER_OUTCOME_UNKNOWN'
            with self.subTest(http_status=status):
                provider=GmsProvider('https://gms.ssafy.io/gmsapi/api.openai.com/v1/responses','fake',True)
                error=urllib.error.HTTPError('https://gms.ssafy.io/private?secret='+private,status,private,None,None)
                with patch('notice_ai.chat.provider.send_once',side_effect=error) as http:
                    with self.assertRaises(ProviderFailure) as raised:
                        provider.complete(model=MODEL,instructions='JSON',input='{}',max_output_tokens=1000)
                self.assertEqual(raised.exception.category,category);self.assertEqual(str(raised.exception),'PROVIDER_OUTCOME_UNKNOWN')
                self.assertEqual(http.call_count,1);self.assertIsNone(raised.exception.__context__)
                self.assertNotIn(private,repr(raised.exception));self.assertIsNone(provider.last_usage)
                with TestClient(create_app(provider,KEY)) as client:
                    with patch('notice_ai.chat.provider.send_once',side_effect=error) as http:
                        with self.assertLogs('notice_ai.chat.app',level='WARNING') as logs:
                            response=client.post('/internal/chat/answer',headers={'Authorization':'Bearer '+KEY},json={'content':'질문','conversationType':'GENERAL'})
                self.assertEqual(http.call_count,1);self.assertEqual(response.status_code,502)
                self.assertEqual(response.json(),{'code':'PROVIDER_OUTCOME_UNKNOWN'})
                self.assertTrue(logs.output[0].endswith('category='+category));self.assertNotIn(private,str(logs.output)+response.text)

    def test_internal_failure_log_is_allowlisted_and_public_error_contract_is_unchanged(self):
        for failure,category in [(ProviderFailure('PROVIDER_OUTPUT_JSON_INVALID'),'PROVIDER_OUTPUT_JSON_INVALID'),
            (ValueError('synthetic-private-marker@example.invalid'),'PROVIDER_OUTCOME_UNKNOWN'),
            (Unsafe('synthetic-private-marker@example.invalid'),'CONTENT_RESTRICTED')]:
            fake=unittest.mock.MagicMock();fake.complete.side_effect=failure
            with TestClient(create_app(fake,KEY)) as client:
                with self.assertLogs('notice_ai.chat.app',level='WARNING') as logs:
                    response=client.post('/internal/chat/answer',headers={'Authorization':'Bearer '+KEY},json={'content':'질문','conversationType':'GENERAL'})
            self.assertEqual(len(logs.output),1);self.assertTrue(logs.output[0].endswith('category='+category))
            self.assertNotIn('synthetic-private-marker',str(logs.output)+response.text)
            self.assertEqual(response.status_code,422 if isinstance(failure,Unsafe) else 502)
            self.assertEqual(response.json(),{'code':'CONTENT_RESTRICTED' if isinstance(failure,Unsafe) else 'PROVIDER_OUTCOME_UNKNOWN'})

    def test_unknown_evidence_id_is_dropped_and_answer_is_kept_without_echoing_id(self):
        fake=unittest.mock.MagicMock();fake.complete.return_value={'text':'답변 notice:private-invalid-id','evidenceIds':['private-invalid-id'],'screens':[]}
        with TestClient(create_app(fake,KEY)) as client:
            response=client.post('/internal/chat/answer',headers={'Authorization':'Bearer '+KEY},json={'content':'질문','conversationType':'GENERAL'})
        self.assertEqual(response.status_code,200)
        self.assertEqual(response.json()['evidence'],[]);self.assertFalse(response.json()['grounded'])
        self.assertNotIn('private-invalid-id',response.text)

    def test_malformed_evidence_ids_are_still_rejected(self):
        fake=unittest.mock.MagicMock();fake.complete.return_value={'text':'답변','evidenceIds':'private-invalid-id','screens':[]}
        with TestClient(create_app(fake,KEY)) as client:
            with self.assertLogs('notice_ai.chat.app',level='WARNING') as logs:
                response=client.post('/internal/chat/answer',headers={'Authorization':'Bearer '+KEY},json={'content':'질문','conversationType':'GENERAL'})
        self.assertEqual(response.status_code,422);self.assertTrue(logs.output[0].endswith('category=INVALID_EVIDENCE'))
        self.assertNotIn('private-invalid-id',str(logs.output)+response.text)

    def test_forbidden_tool_result_fields(self):
        with self.assertRaises(Unsafe):
            generate(DevFake(),"q",[],[],"GENERAL",[{"tool":"NOTICE_SEARCH","status":"OK","items":[{"sql":"secret"}]}])

if __name__=="__main__":unittest.main()
