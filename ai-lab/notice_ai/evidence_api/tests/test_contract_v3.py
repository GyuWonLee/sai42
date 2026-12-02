"""Version coexistence, source-bound comparisons and exact FINAL hashes; synthetic only."""
import copy
import json
import unittest
from fastapi.testclient import TestClient
from notice_ai.evidence_api.app import create_app
from notice_ai.evidence_api.prepare import prompt_spec
from notice_ai.evidence_api.postprocess import postprocess
from notice_ai.evidence_api.postprocess_models import PostprocessRequest
from notice_ai.evidence_api.contract_v3 import CONDITION_SCHEMA, Comparison, money_values
from notice_ai.evidence_api.fingerprint import jcs_sha256
from notice_ai.evidence_api.errors import ApiError
from . import fixtures as F

QUOTE = '공고일 기준 최근 3년 이내 완료한 유사 사업 실적 5억 원 이상(부가세 포함, 단일 실적). 공동실적은 해당 업체 지분만 인정한다.'
BID = 'SYNA-p2-b3'


def condition(**updates):
    c = dict(subject='PERFORMANCE',operator='GTE',unit='KRW',target='유사 사업 실적',sourceQuote=QUOTE,
        referenceTime='공고일 기준 최근 3년',targetCode=None,dictionaryVersion=None,referenceBasis='NOTICE_DATE',
        referenceDate=None,lookback=dict(amount=3,unit='YEAR'),performanceDateBasis='COMPLETION',vatBasis='INCLUDED',
        jointPerformance='CONDITIONAL',performanceAggregation='SINGLE_RECORD',
        jointPerformanceCondition=dict(text='공동실적은 해당 업체 지분만 인정한다.',evidenceKeys=[BID]))
    c.update(updates)
    return c


def request(text=QUOTE, profile='v5'):
    docs=F.parsed_documents();docs[0]['blocks'][6]['text']=text;F._finish(docs[0])
    raw=F.as_secure(F.request(profile=profile,docs=docs));raw['postprocessSchemaMajor']=3
    raw['extraction']['schemaVersion']='notice-structure-0.2'
    return raw


def run(raw):
    return postprocess(PostprocessRequest.model_validate(raw),raw)


def payload(c=None,value=500000000,summary='합성 데이터 플랫폼\n구축 사업 공고'):
    c=condition() if c is None else c
    return dict(nodes=[dict(id='n1',kind='CONDITION',op=None,children=[],appliesWhen=None,subjectRole='ANY',
        ruleType='PARTICIPATION_ELIGIBILITY',condition=c['target'],referenceTime=c['referenceTime'],
        sourceBlockIds=[BID],reviewRequired=False,comparison=c,requiredValue=value)],rootId='n1',
        summary=dict(text=summary,sourceUnitIds=[0]),issues=[])


def complete(c=None,value=500000000,text=QUOTE,summary='합성 데이터 플랫폼\n구축 사업 공고',http=None,profile='v5'):
    raw=request(text,profile)
    call=(lambda r:http.post('/internal/v1/structuring/postprocess',json=r).json()) if http else run
    prep=call(raw);raw['stages']['stage1']=F.responded(F.STAGE1,prep['nextModelRequest']['requestSha256'])
    mid=call(raw);raw['stages']['stage2']=F.responded(payload(c,value,summary),mid['nextModelRequest']['requestSha256'])
    return raw,call(raw),prep,mid


class V3(unittest.TestCase):
    def test_new_policy_does_not_change_historical_prompt_identity(self):
        from notice_ai.prompts import profile
        self.assertEqual(profile('v5.5')['stage2PromptVersion'],'v5.5-s2-7d739d06f834')
        self.assertNotEqual(profile('v5.6')['stage2PromptVersion'],profile('v5.5')['stage2PromptVersion'])

    def test_new_reference_policy_marks_certification_without_guessing_a_basis(self):
        text='정보보호 관리체계 인증 보유'
        c=condition(subject='CERTIFICATION',operator='EXISTS',unit=None,target='정보보호 관리체계 인증',sourceQuote=text,
            referenceTime=None,targetCode='ISMS',dictionaryVersion='2026-11-05.v6',referenceBasis=None,lookback=None,
            performanceDateBasis=None,vatBasis=None,jointPerformance=None,performanceAggregation=None,jointPerformanceCondition=None)
        _,out,_,_=complete(c,value=None,text=text,profile='v5.6')
        node=out['eligibilityTree']['tree']['nodes'][0]
        self.assertIn('REFERENCE_BASIS_REQUIRED',node['reviewReasons'])
        self.assertIsNone(node['comparison']['referenceBasis'])
        self.assertIsNone(node['comparison']['referenceDate'])

    def test_new_reference_policy_preserves_legacy_and_marks_only_missing_comparison_metadata(self):
        text='소기업이어야 한다.'
        c=condition(subject='COMPANY_SIZE',operator='EXISTS',unit=None,target='소기업',sourceQuote=text,
            referenceTime=None,targetCode='SMALL',referenceBasis=None,lookback=None,performanceDateBasis=None,
            vatBasis=None,jointPerformance=None,performanceAggregation=None,jointPerformanceCondition=None)
        _,old,_,_=complete(c,value=None,text=text,profile='v5.5')
        _,new,_,_=complete(c,value=None,text=text,profile='v5.6')
        a=old['eligibilityTree']['tree']['nodes'][0];b=new['eligibilityTree']['tree']['nodes'][0]
        self.assertNotIn('REFERENCE_BASIS_REQUIRED',a['reviewReasons'])
        self.assertIn('REFERENCE_BASIS_REQUIRED',b['reviewReasons'])
        self.assertEqual(a['condition'],b['condition']);self.assertEqual(a['evidenceKeys'],b['evidenceKeys'])
        self.assertEqual(b['comparison'],a['comparison']);self.assertIsNone(b['comparison']['referenceBasis'])
        self.assertTrue(b['reviewRequired'])

    def test_new_reference_policy_accepts_source_confirmed_unspecified_without_inventing_date(self):
        text='소기업이어야 한다.'
        c=condition(subject='COMPANY_SIZE',operator='EXISTS',unit=None,target='소기업',sourceQuote=text,
            referenceTime=None,targetCode='SMALL',referenceBasis='NOT_SPECIFIED',lookback=None,performanceDateBasis=None,
            vatBasis=None,jointPerformance=None,performanceAggregation=None,jointPerformanceCondition=None)
        _,out,_,mid=complete(c,value=None,text=text,profile='v5.6')
        node=out['eligibilityTree']['tree']['nodes'][0]
        self.assertNotIn('REFERENCE_BASIS_REQUIRED',node['reviewReasons'])
        self.assertEqual(node['comparison']['referenceBasis'],'NOT_SPECIFIED')
        self.assertIsNone(node['comparison']['referenceDate'])
        self.assertIn('CERTIFICATION/COMPANY_SIZE',mid['nextModelRequest']['request']['instructions'])

    def test_v2_minor_profile_fixes_new_requests_and_preserves_old(self):
        old=F.as_secure(F.request(profile='v4.2'));new=F.as_secure(F.request(profile='v4.3'))
        a,b=run(old),run(new)
        self.assertEqual(b['postprocessSchemaVersion'],'postprocess/v2')
        self.assertFalse(a['nextModelRequest']['request']['input'].startswith('출력 형식: JSON\n'))
        self.assertTrue(b['nextModelRequest']['request']['input'].startswith('출력 형식: JSON\n'))
        new['stages']['stage1']=F.responded(F.STAGE1,b['nextModelRequest']['requestSha256'])
        self.assertTrue(run(new)['nextModelRequest']['request']['input'].startswith('출력 형식: JSON\n'))

    def test_json_mode_marker_is_in_both_actual_model_inputs(self):
        _,_,first,second=complete()
        for response in [first,second]:
            self.assertTrue(response['nextModelRequest']['request']['input'].startswith('출력 형식: JSON\n'))

    def test_normal_joint_money_and_seal(self):
        raw,out,prep,mid=complete();n=out['eligibilityTree']['tree']['nodes'][0]
        self.assertEqual(out['postprocessSchemaVersion'],'postprocess/v3')
        self.assertEqual(prep['postprocessSchemaVersion'],'postprocess/v3')
        self.assertEqual(n['requiredValue'],500000000)
        self.assertEqual(n['comparison']['jointPerformanceCondition']['evidenceKeys'],n['evidenceKeys'])
        self.assertEqual(out['summary']['text'],'합성 데이터 플랫폼\n구축 사업 공고')
        self.assertEqual(out['versions']['schemaVersion'],'notice-structure-0.2')
        self.assertEqual(out['versions']['transmissionPolicyVersion'],'transmission-ko-1.0')
        self.assertEqual(out['resultContentSha256'],jcs_sha256({k:v for k,v in out.items() if k not in ('timing','requestId','resultContentSha256')}))
        again=run(raw);self.assertEqual(out['resultId'],again['resultId']);self.assertEqual(out['resultContentSha256'],again['resultContentSha256'])
        self.assertFalse(out['automaticEligibilityDecisionAllowed']);self.assertEqual(out['humanReview'],'PENDING')

    def assert_invalid(self,c,code,**kw):
        _,o,_,_=complete(c,**kw)
        self.assertEqual(o['eligibilityTree']['status'],'INVALID')
        self.assertIsNone(o['eligibilityTree']['tree']);self.assertIsNotNone(o['eligibilityTree']['rejectedTree'])
        self.assertEqual(o['derivedStatuses']['ELIGIBILITY_TREE']['validationErrors'][0]['code'],code)
        self.assertEqual(o['validity']['status'],'HAS_INVALID_PARTS')
        self.assertFalse(o['inputOutcomes'][0]['outcomeComplete'])
        self.assertEqual(o['areas']['ELIGIBILITY']['inputReadiness']['status'],'NOT_READY')

    def test_missing_joint_condition(self):
        self.assert_invalid(condition(jointPerformanceCondition=None),'JOINT_PERFORMANCE_CONDITION_MISSING')

    def test_joint_evidence_not_in_node(self):
        self.assert_invalid(condition(jointPerformanceCondition=dict(text='원문',evidenceKeys=['SYNB-section0-P0002'])),'JOINT_PERFORMANCE_EVIDENCE_INVALID')

    def test_joint_text_not_in_source(self):
        self.assert_invalid(condition(jointPerformanceCondition=dict(text='공동실적 전액 인정',evidenceKeys=[BID])),'JOINT_PERFORMANCE_SOURCE_UNVERIFIED')

    def test_missing_key_and_invalid_date(self):
        c=condition();del c['vatBasis'];self.assert_invalid(c,'COMPARISON_V3_INVALID')
        self.assert_invalid(condition(referenceBasis='EXPLICIT_DATE',referenceDate='2026-02-30'),'COMPARISON_V3_INVALID')

    def test_wrong_money_cannot_pass(self):
        self.assert_invalid(condition(),'COMPARISON_VALUE_NOT_IN_SOURCE',value=50000)

    def test_other_preserves_tree_and_review(self):
        c=condition(referenceBasis='OTHER',lookback=None)
        _,o,_,_=complete(c);n=o['eligibilityTree']['tree']['nodes'][0]
        self.assertIn('COMPARISON_OTHER',n['reviewReasons']);self.assertEqual(n['comparison']['referenceBasis'],'OTHER')

    def test_company_size_and_out_of_range(self):
        for code,target in [('SMALL_MEDIUM','중소기업'),('SMALL','소기업'),('MICRO','소상공인')]:
            text=target+'이어야 한다.'
            c=condition(subject='COMPANY_SIZE',operator='EXISTS',unit=None,target=target,sourceQuote=text,referenceTime=None,
                targetCode=code,referenceBasis='NOT_SPECIFIED',lookback=None,performanceDateBasis=None,vatBasis=None,
                jointPerformance=None,performanceAggregation=None,jointPerformanceCondition=None)
            _,o,_,_=complete(c,value=None,text=text)
            self.assertEqual(o['eligibilityTree']['tree']['nodes'][0]['comparison']['targetCode'],code)
        c.update(subject='OTHER',target='중견기업 이하',sourceQuote='중견기업 이하 기업이어야 한다.',targetCode=None)
        _,o,_,_=complete(c,value=None,text=c['sourceQuote'])
        self.assertEqual(o['eligibilityTree']['tree']['nodes'][0]['comparison']['subject'],'OTHER')

    def test_certification_dictionary_and_other(self):
        for code,target in [('ISMS','정보보호 관리체계 인증'),('OTHER','합성특수 인증')]:
            text=target+' 보유'
            c=condition(subject='CERTIFICATION',operator='EXISTS',unit=None,target=target,sourceQuote=text,referenceTime=None,
                targetCode=code,dictionaryVersion='2026-11-05.v6',referenceBasis=None,lookback=None,performanceDateBasis=None,
                vatBasis=None,jointPerformance=None,performanceAggregation=None,jointPerformanceCondition=None)
            _,o,_,_=complete(c,value=None,text=text)
            self.assertEqual(o['eligibilityTree']['tree']['nodes'][0]['comparison']['targetCode'],code)
            c['dictionaryVersion']=None;self.assert_invalid(c,'COMPARISON_V3_INVALID',value=None,text=text)

    def test_summary_boundaries(self):
        for text,status in [('', 'INVALID'),('   ','INVALID'),('가'*100,'AI_DRAFT'),('가'*101,'INVALID')]:
            _,o,_,_=complete(summary=text);self.assertEqual(o['summary']['status'],status)

    def test_explicit_money_scale_normalized(self):
        _,o,_,_=complete(value=5)
        self.assertEqual(o['eligibilityTree']['tree']['nodes'][0]['requiredValue'],500000000)
    def test_comparison_without_source_quote_is_dropped_not_invalid_with_comparison_quote_1(self):
        # Paid structuring 2026-11-17: three comparison quotes were not restored to exactly one source block (null) and
        # invalidated the whole tree.
        _,old,_,_=complete(condition(sourceQuote=None),profile='v5.6')
        self.assertEqual(old['eligibilityTree']['status'],'INVALID')
        _,new,_,_=complete(condition(sourceQuote=None),profile='v5.7')
        tree=new['eligibilityTree']
        self.assertNotEqual(tree['status'],'INVALID')
        node=tree['tree']['nodes'][0]
        self.assertIsNone(node['comparison']); self.assertIsNone(node['requiredValue'])
        self.assertIn('SOURCE_QUOTE_MISSING_COMPARISON_DROPPED',node['reviewReasons'])
        self.assertEqual(new['versions']['comparisonQuoteVersion'],'comparison-quote-1')
        # An unverifiable quote is restored to null too: the comparison is never used, only the condition text stays.
        _,wrong,_,_=complete(condition(sourceQuote='원문에 없는 실적 금액'),profile='v5.7')
        self.assertIsNone(wrong['eligibilityTree']['tree']['nodes'][0]['comparison'])
        _,other,_,_=complete(condition(operator='GT'),value='2026-11-01',profile='v5.7')
        self.assertEqual(other['eligibilityTree']['status'],'INVALID')  # a verified but malformed comparison still fails

    def test_unverified_comparison_quote_is_invalid_not_exception(self):
        self.assert_invalid(condition(sourceQuote='원문에 없는 실적 금액'),'COMPARISON_V3_INVALID')
        self.assert_invalid(condition(sourceQuote=None),'COMPARISON_V3_INVALID')

    def test_source_metadata_is_not_inferred(self):
        self.assert_invalid(condition(vatBasis='EXCLUDED'),'COMPARISON_METADATA_SOURCE_UNVERIFIED')
        self.assert_invalid(condition(lookback=dict(amount=4,unit='YEAR')),'COMPARISON_METADATA_SOURCE_UNVERIFIED')

    def test_money_units_exact(self):
        self.assertEqual(money_values('5억 원 이상'),{500000000})
        self.assertEqual(money_values('1억 5천만 원'),set()) # unsupported ambiguous compound is not guessed
        self.assertEqual(money_values('1억 5000만 원'),{150000000})
        self.assertEqual(money_values('1.5억 원'),{150000000})

    def test_schema_examples(self):
        self.assertEqual(set(CONDITION_SCHEMA['properties']['comparison']['required']),set(Comparison.model_fields))

    def test_parser_projection_v5_has_matching_major_and_schema(self):
        from notice_ai.integration_api.projection import postprocess_request
        r=request();docs={d['documentId']:d for d in r['sourceManifest']['documents']}
        projection=dict(sourceManifest=r['sourceManifest'],blocks=[dict(b,contentVersion=docs[b['documentId']]['contentVersion'],
            parseResultId=docs[b['documentId']]['parseResultId']) for b in r['blocks']])
        built=postprocess_request(projection,request_id=r['requestId'],profile='v5',
            notice_version_id=r['noticeVersionId'],attempt_id=r['structuringAttemptId'])
        self.assertEqual(built['postprocessSchemaMajor'],3)
        self.assertEqual(run(built)['postprocessSchemaVersion'],'postprocess/v3')

    def test_profile_major_mismatch(self):
        for field,value in [('postprocessSchemaMajor',2),('extraction',dict(request()['extraction'],profile='v4.2'))]:
            raw=request();raw[field]=value
            with self.assertRaises(ApiError):run(raw)

    def test_http_spec_and_v2_coexistence(self):
        with TestClient(create_app()) as client:
            default=client.get('/internal/v1/structuring/spec').json();v5=client.get('/internal/v1/structuring/spec?profile=v5').json()
            self.assertEqual(default['extraction']['requiredSchemaMajor'],3);self.assertEqual(default['extraction']['profile'],'v5.7')
            self.assertEqual(v5['extraction']['requiredSchemaMajor'],3)
            self.assertIn(dict(major=3,version='postprocess/v3'),default['supportedSchemas'])
            _,o,_,_=complete(http=client);self.assertEqual(o['postprocessSchemaVersion'],'postprocess/v3')
            old=F.as_secure(F.request(profile='v4.2'));r=client.post('/internal/v1/structuring/postprocess',json=old)
            self.assertEqual(r.status_code,200);self.assertEqual(r.json()['postprocessSchemaVersion'],'postprocess/v2')
