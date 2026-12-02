"""Local Java/Python contract fixture. Its transport cannot contact GMS."""
import json
from . import provider
from .app import create_app
from .engine import MODEL


class FixtureResponse:
    def __init__(self, body): self.body=json.dumps(body,ensure_ascii=False).encode()
    def __enter__(self): return self
    def __exit__(self,*args): return False
    def read(self,limit): return self.body[:limit]


def synthetic_transport(request,timeout):
    wire=json.loads(request.data)
    payload=json.loads(wire['input'].split('\n',1)[1])
    question=payload['question']
    result={'text':'맞춤 공고는 맞춤 공고 화면, 자료는 자료함에서 확인할 수 있습니다.',
        'evidenceIds':[s['id'] for s in payload['sources'][:1]],'screens':['RECOMMENDATIONS','DOCUMENTS']}
    # Simulate a completed text-mode response, and an explicitly malformed provider response.
    text=json.dumps(result,ensure_ascii=False) if wire.get('text')=={'format':{'type':'json_object'}} else '자연어만 반환하는 합성 응답'
    if question=='합성 형식 오류':text='synthetic-private-marker@example.invalid'
    if question=='합성 근거 오류':text=json.dumps(dict(result,evidenceIds=['private-invalid-id']),ensure_ascii=False)
    return FixtureResponse({'status':'completed','model':MODEL,'usage':{'input_tokens':90,'output_tokens':10},
        'output':[{'type':'message','content':[{'type':'output_text','text':text}]}]})


provider.send_once=synthetic_transport
app=create_app(provider.GmsProvider('https://gms.ssafy.io/gmsapi/api.openai.com/v1/responses','synthetic-never-sent',True),
    'synthetic-chat-response-contract-only')
