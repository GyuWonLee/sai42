import copy
import json
import unittest
import os
import tempfile
from unittest.mock import patch
from typing import Annotated
from pydantic import TypeAdapter, ValidationError
from notice_ai import evaluation
from notice_ai.prompts import profile
from notice_ai.evidence_api import postprocess_models as M
from notice_ai.evidence_api.contract_v1 import validate_outcomes
from notice_ai.evidence_api.errors import ApiError
from .test_contract_v1 import request, run, final, through_stage1
from . import fixtures as F
from notice_ai.util import sha256_text

class A312(unittest.TestCase):
    def test_integer_fields_reject_float_bool_and_string(self):
        # This deployment changes postprocess contracts; parse/company models remain on the current backend.
        count=0
        for module in (M,):
            for cls in vars(module).values():
                if not isinstance(cls,type) or cls.__module__!=module.__name__ or not hasattr(cls,'model_fields'): continue
                for name,f in cls.model_fields.items():
                    if f.annotation is not int: continue
                    adapter=TypeAdapter(Annotated[f.annotation,*f.metadata])
                    self.assertIs(type(adapter.validate_json('1')),int)
                    for bad in ('1.0','true','"1"','1.5'):
                        with self.subTest(model=cls.__name__,field=name,bad=bad),self.assertRaises(ValidationError): adapter.validate_json(bad)
                    count+=1
        self.assertGreater(count,0)

    def test_new_profile_names_and_points_survive_with_original_quotes(self):
        raw=request(); prof=profile('v4.1')
        raw['extraction'].update(profile='v4.1',stage1PromptVersion=prof['stage1PromptVersion'],stage2PromptVersion=prof['stage2PromptVersion'])
        raw,out=final(raw=raw)
        self.assertEqual(out['versions']['evaluationEvidenceVersion'],'evaluation-evidence-labels-1')
        for c in out['evaluationPoints'][0]['candidates']:
            self.assertGreaterEqual(len(c['spanKeys']),2)
            self.assertEqual(len(c['spanKeys']),len(set(c['spanKeys'])))
        # spanKeys must come from parsed source, not fabricated model prose.
        spans={b['spanKey']:b for b in raw['blocks']}
        for c in out['evaluationPoints'][0]['candidates']:
            for key in c['spanKeys']: self.assertIn(key,spans)
            self.assertTrue(any(c['label'] in spans[k]['text'] for k in c['spanKeys']))
            for key in c['spanKeys']:
                ev=out['evidence'][key]; source=spans[key]
                doc=next(d for d in raw['sourceManifest']['documents'] if d['documentId']==ev['documentId'])
                self.assertEqual(ev['parseResultId'],doc['parseResultId'])
                self.assertEqual(ev['contentVersion'],doc['contentVersion'])
                self.assertEqual(ev['quote'],source['text'])
                self.assertEqual(ev['quoteSha256'],sha256_text(source['text']))
        self.assertEqual(run(raw)['resultContentSha256'],out['resultContentSha256'])
        _,old=final()
        self.assertNotIn('evaluationEvidenceVersion',old['versions'])
        self.assertTrue(all(len(c['spanKeys'])==1 for c in old['evaluationPoints'][0]['candidates']))

    def test_request_drift_rejected_instead_of_resending(self):
        raw,_=through_stage1()
        p=profile('v4.1');raw['extraction'].update(profile='v4.1',stage1PromptVersion=p['stage1PromptVersion'],stage2PromptVersion=p['stage2PromptVersion'])
        with self.assertRaises(ApiError) as cm: run(raw)
        self.assertEqual(cm.exception.code,'MODEL_REQUEST_MISMATCH')

    def test_ri_outcome_status_completion_cross_product(self):
        for status in ('PROCESSED','PARTIAL','NOT_PROCESSED','FAILED','SKIPPED'):
            for complete in (True,False,1,None):
                row=dict(inputKey='x',outcomeStatus=status,outcomeComplete=complete,processedScope={})
                good=status in ('PROCESSED','PARTIAL','NOT_PROCESSED') and type(complete) is bool and complete==(status=='PROCESSED')
                if good: validate_outcomes(['x'],[row])
                else:
                    with self.assertRaises(ValueError):validate_outcomes(['x'],[row])

    def test_stage2_skip_and_zero_are_distinct_from_failure(self):
        raw=request();prep=run(raw)
        raw['stages']['stage1']=F.responded({'items':[],'review':[]},prep['nextModelRequest']['requestSha256'])
        out=run(raw)
        self.assertEqual(out['responsePhase'],'FINAL');self.assertIsNone(out['nextModelRequest'])
        self.assertEqual(out['stages']['stage2']['reason'],'NO_ELIGIBILITY_OR_OVERVIEW_SELECTED')
        self.assertTrue(all(o['outcomeStatus']=='PARTIAL' for o in out['inputOutcomes'])) # required E needs tree
        raw['requestedInputs'][0]['requiredAreas']=['T']
        out=run(raw)
        self.assertEqual(out['inputOutcomes'][0]['outcomeStatus'],'PROCESSED')
        self.assertEqual(out['areas']['TASK']['itemCount'],0)

    def test_name_evidence_never_imports_unselected_blocks(self):
        item={'itemKey':'x','evidence':{'spans':[{'spanKey':'point-only','quote':'배점\n30'}]}}
        c=evaluation.parse_item(item,True)['candidates'][0]
        self.assertEqual(c['spanKeys'],['point-only']);self.assertEqual(c['label'],'')

    def test_task_and_deliverable_have_resolvable_009_source(self):
        raw,out=final()
        selected=[i for i in out['items'] if i['area'] in ('TASK','DELIVERABLE')]
        self.assertTrue(selected)
        for item in selected:
            self.assertTrue(item['evidenceKeys'])
            for key in item['evidenceKeys']:
                ev=out['evidence'][key]
                self.assertIn(ev['documentId'],[i['documentId'] for i in raw['requestedInputs']])
                self.assertEqual(ev['quoteSha256'],sha256_text(ev['quote']))

    def test_model_source_integer_is_strict_for_company_fields(self):
        from notice_ai.company_extraction import samples as S
        from notice_ai.company_extraction.tests.test_company_extraction import respond,run as company_run
        for value in (True,1.0,1.5):
            payload=S.model_output('C1')
            field=next(f for f in payload['candidates'][0]['fields'].values() if isinstance(f,dict))
            field['src']=value
            out=company_run(respond('C1',output=payload))
            self.assertTrue(any(f.get('rejectedReason')=='FIELD_SHAPE_INVALID' for c in out['candidates'] for f in c['fields'].values()))

class A312Http(unittest.TestCase):
    def test_wire_structuring_new_profile(self):
        from fastapi.testclient import TestClient
        from notice_ai.integration_api.app import create_app
        with tempfile.TemporaryDirectory() as td,patch.dict(os.environ,{'NOTICE_AI_INTERNAL_TOKEN':'synthetic-a312'}):
            app=create_app(data_dir=td,start_worker=False,probe_on_start=False)
            try:
                with TestClient(app) as c:
                    headers={'Authorization':'Bearer synthetic-a312'}
                    r=c.get('/internal/v1/structuring/spec?profile=v4.1',headers=headers)
                    self.assertEqual(r.status_code,200)
                    self.assertEqual(r.json()['extraction']['evaluationEvidenceVersion'],'evaluation-evidence-labels-1')
            finally:app.state.parser.close();app.state.service.close()
