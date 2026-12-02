"""Export executable synthetic v3 request/PREPARING/FINAL fixtures and exact content hashes.
No GMS, model, database, network or existing run is used.
"""
import argparse
import hashlib
import json
from pathlib import Path
from fastapi.testclient import TestClient
from .app import create_app
from .response_schema import schema_v3
from .fingerprint import jcs_sha256
from .tests.test_contract_v3 import complete, condition, BID


def export(destination):
    out=Path(destination);out.mkdir(parents=True,exist_ok=False)
    def write(name,value):
        (out/name).write_text(json.dumps(value,ensure_ascii=False,indent=2)+'\n',encoding='utf-8')
    cases={
        'joint-normal':{},
        'joint-missing':dict(c=condition(jointPerformanceCondition=None)),
        'joint-wrong-evidence':dict(c=condition(jointPerformanceCondition=dict(text='원문',evidenceKeys=['outside']))),
        'joint-unverified':dict(c=condition(jointPerformanceCondition=dict(text='공동실적 전액 인정',evidenceKeys=[BID]))),
        'other-period':dict(c=condition(referenceBasis='OTHER',lookback=None)),
        'money-coefficient':dict(value=5),
        'summary-newline':dict(summary='합성 데이터 플랫폼\n구축 사업 공고'),
        'summary-100':dict(summary='가'*100),
        'summary-too-long':dict(summary='가'*101),
        'summary-blank':dict(summary='  ')}
    for code,target in [('SMALL_MEDIUM','중소기업'),('SMALL','소기업'),('MICRO','소상공인'),(None,'중견기업 이하')]:
        text=target+' 기업이어야 한다.'
        c=condition(subject='COMPANY_SIZE' if code else 'OTHER',operator='EXISTS',unit=None,target=target,sourceQuote=text,referenceTime=None,
            targetCode=code,referenceBasis='NOT_SPECIFIED',lookback=None,performanceDateBasis=None,vatBasis=None,
            jointPerformance=None,performanceAggregation=None,jointPerformanceCondition=None)
        cases['size-'+(code or 'unsupported')]=dict(c=c,value=None,text=text)
    for code,target in [('ISMS','정보보호 관리체계 인증'),('OTHER','합성특수 인증')]:
        text=target+' 보유'
        c=condition(subject='CERTIFICATION',operator='EXISTS',unit=None,target=target,sourceQuote=text,referenceTime=None,
            targetCode=code,dictionaryVersion='2026-11-05.v6',referenceBasis=None,lookback=None,performanceDateBasis=None,
            vatBasis=None,jointPerformance=None,performanceAggregation=None,jointPerformanceCondition=None)
        cases['cert-'+code]=dict(c=c,value=None,text=text)
    results=[]
    with TestClient(create_app()) as client:
        write('spec-default-v2.json',client.get('/internal/v1/structuring/spec').json())
        write('spec-v5.json',client.get('/internal/v1/structuring/spec?profile=v5').json())
        write('openapi.json',client.get('/openapi.json').json())
        write('response-v3.schema.json',schema_v3())
        for name,kwargs in cases.items():
            raw,final,prep,mid=complete(http=client,**kwargs)
            assert final['responsePhase']=='FINAL'
            assert final['resultContentSha256']==jcs_sha256({k:v for k,v in final.items() if k not in ('timing','requestId','resultContentSha256')})
            for label,data in [('request',raw),('preparing-stage1',prep),('preparing-stage2',mid),('final',final)]:write(name+'.'+label+'.json',data)
            results.append(dict(case=name,treeStatus=final['eligibilityTree']['status'],summaryStatus=final['summary']['status'],
                resultId=final['resultId'],resultContentSha256=final['resultContentSha256'],synthetic=True,beSealingTested=False))
        from .tests import fixtures as F
        from .tests.test_contract_v1 import final as old_final
        # Secure v2 remains on its original profile and hashes.
        raw=F.as_secure(F.request(profile='v4.2'));raw,final=old_final(raw=raw)
        write('v2.request.json',raw);write('v2.final.json',final)
    write('validation.json',dict(cases=results,paidCalls=0,synthetic=True,beStored=False))
    write('manifest.json',[dict(file=p.name,sha256=hashlib.sha256(p.read_bytes()).hexdigest()) for p in sorted(out.glob('*.json'))])
    return len(results)


if __name__=='__main__':
    ap=argparse.ArgumentParser();ap.add_argument('--out',required=True);args=ap.parse_args()
    print('Exported synthetic v3 cases:',export(args.out))
