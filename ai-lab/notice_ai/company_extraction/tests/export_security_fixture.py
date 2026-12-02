from pathlib import Path
import json
from notice_ai.company_extraction.tests.secure_samples import request
from notice_ai.company_extraction.models import CompanyPrepareRequest,CompanyPostprocessRequest
from notice_ai.company_extraction.service import prepare,postprocess
from notice_ai.company_extraction import samples as S
out=Path('../Backend_/sai42/src/test/resources/ai/company-security');out.mkdir(parents=True,exist_ok=True)
b=request();p=prepare(CompanyPrepareRequest.model_validate(b),b)
model={'documentKind':None,'candidates':[{'type':'PROJECT','fields':{'projectName':{'src':1,'text':'[PII:TEXT_1]'},'totalAmount':{'src':10,'text':'300,000,000원'}}}],'notFound':[],'review':[]}
stage=S.responded(model,p['modelRequest']['requestSha256']);b['stage']=stage
result=postprocess(CompanyPostprocessRequest.model_validate(b),b)
for name,obj in [('prepare',p),('response',stage['response']),('result',result),('input',request())]:
 if name in ('prepare','result'): obj['timing']={}
 (out/(name+'.json')).write_text(json.dumps(obj,ensure_ascii=False,indent=2)+'\n',encoding='utf-8')
print('generated synthetic contract fixtures',result['overallStatus'],len(result['candidates']))
