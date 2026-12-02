"""Source-bound local comparisons for model-null CONDITION nodes (v5.6 only); synthetic only."""
import unittest
from . import fixtures as F
from .test_contract_v3 import request, run, BID


def node(text, condition=None, reference=None, comparison=None, **extra):
    return dict(dict(id='n1', kind='CONDITION', op=None, children=[], appliesWhen=None, subjectRole='ANY',
                     ruleType='PARTICIPATION_ELIGIBILITY', condition=condition or text, referenceTime=reference,
                     sourceBlockIds=[BID], reviewRequired=True, comparison=comparison, requiredValue=None), **extra)


def final(text, profile='v5.6', **kw):
    raw = request(text, profile)
    prep = run(raw); raw['stages']['stage1'] = F.responded(F.STAGE1, prep['nextModelRequest']['requestSha256'])
    mid = run(raw)
    payload = dict(nodes=[node(text, **kw)], rootId='n1', summary=dict(text='합성 공고', sourceUnitIds=[0]), issues=[])
    raw['stages']['stage2'] = F.responded(payload, mid['nextModelRequest']['requestSha256'])
    out = run(raw)
    return out, out['eligibilityTree']['tree']['nodes'][0]


class LocalComparison(unittest.TestCase):
    def test_license_code_with_registration_is_derived_for_structured_judgment(self):
        out, n = final('나라장터에 소프트웨어사업자(컴퓨터관련서비스사업)(1468) 업종을 등록한 자')
        c = n['comparison']
        self.assertEqual((c['subject'], c['operator'], c['targetCode']), ('INDUSTRY_LICENSE', 'EXISTS', None))
        self.assertEqual(c['target'], '소프트웨어사업자(컴퓨터관련서비스사업)(1468)')
        self.assertIn('LOCAL_COMPARISON_DERIVED', n['reviewReasons'])
        self.assertIn('STRUCTURED_SOURCE_ONLY', n['reviewReasons'])
        self.assertNotIn('COMPARISON_MISSING', n['reviewReasons'])
        self.assertEqual(out['versions']['localComparisonVersion'], 'local-comparison-2')
        self.assertNotEqual(out['eligibilityTree']['status'], 'INVALID')

    def test_size_noun_and_certification_holding_are_derived_with_basis(self):
        _, n = final('「소상공인기본법」 제2조에 따른 소상공인')
        self.assertEqual((n['comparison']['subject'], n['comparison']['targetCode'], n['comparison']['referenceBasis']),
                         ('COMPANY_SIZE', 'MICRO', 'NOT_SPECIFIED'))
        _, n = final('직접생산확인증명서를 소지한 자', condition='직접생산확인증명서 소지')
        self.assertEqual((n['comparison']['subject'], n['comparison']['targetCode'], n['comparison']['target']),
                         ('CERTIFICATION', 'DIRECT_PRODUCTION', '직접생산확인증명서'))
        # BE certifications have no product; a product-specific certificate must not match any product.
        _, n = final('직접생산확인증명서(정보시스템유지관리서비스, 8111189901)를 소지한 자',
                     condition='직접생산확인증명서(정보시스템유지관리서비스, 8111189901) 소지')
        self.assertIsNone(n['comparison'])
        _, n = final('중소기업ㆍ소상공인확인서를 보유한 자', condition='중소기업ㆍ소상공인확인서 보유')
        self.assertEqual((n['comparison']['subject'], n['comparison']['targetCode'], n['comparison']['dictionaryVersion']),
                         ('CERTIFICATION', 'SME_CONFIRMATION', '2026-11-05.v6'))

    def test_sanction_exclusion_is_not_exists(self):
        _, n = final('부정당업자의 입찰참가자격 제한을 받지 않는 자')
        self.assertEqual((n['comparison']['subject'], n['comparison']['operator'], n['comparison']['target']),
                         ('SANCTION', 'NOT_EXISTS', '부정당업자'))

    def test_law_names_negations_and_procedures_are_not_derived(self):
        for text in ('「중소기업제품 구매촉진 및 판로지원에 관한 법률」 제8조의2에 해당하는 자',
                     '「중소기업기본법」제2조에 따른 중․소기업자 및 소기업',
                     # review B-1: other classes around the split form
                     '대·중·소기업자', '대·중·소기업', '여성기업·중·소기업자', '벤처·중·소기업', '시중·소기업자',
                     '중중·소기업자', '대 · 중 · 소기업', '대기업, 중·소기업자',
                     '대기업 및 중견기업인 소프트웨어사업자(1468)는 참가 불가',
                     '중소기업ㆍ소상공인확인서를 신청한 업체',
                     '발급된 중소기업ㆍ소상공인확인서가 입찰참가자격의 기업 구분과 달라서는 안 됨',
                     '소프트웨어사업자(1468) 또는 정보통신공사업(0036) 등록',
                     '하도급 불허',
                     # negation variants (review F1)
                     '직접생산확인증명서 미보유 업체', '중소기업확인서 미소지', '소프트웨어사업자(1468) 미등록 업체',
                     '소프트웨어사업자(1468) 등록 업체가 아닌 자', '소프트웨어사업자(1468) 등록 불필요',
                     '직접생산확인증명서를 갖추지 못한 자', '소상공인이 아닌 중소기업',
                     # size enumerations (review F3)
                     '소기업·소상공인', '중소기업 및 소상공인', '중소기업, 소기업, 소상공인',
                     # sanctioned side, not its exclusion (review F6)
                     '부정당업자 입찰참가자격 제한 기간 중인 업체'):
            _, n = final(text)
            self.assertIsNone(n['comparison'], text)
            self.assertIn('COMPARISON_MISSING', n['reviewReasons'], text)
            self.assertNotIn('LOCAL_COMPARISON_DERIVED', n['reviewReasons'], text)

    def test_source_sentence_negation_blocks_a_mild_condition(self):
        # review F2: the model may soften the condition; the quoted sentence decides.
        _, n = final('직접생산확인증명서를 소지하지 않은 자는 제외한다', condition='직접생산확인증명서 소지')
        self.assertIsNone(n['comparison'])
        _, n = final('소프트웨어사업자(1468) 등록 업체는 참여할 수 없음', condition='소프트웨어사업자(1468) 등록')
        self.assertIsNone(n['comparison'])

    def test_sme_certificate_must_be_named_by_the_condition(self):
        # review F5: another certificate elsewhere in the block is not this requirement.
        _, n = final('소기업·소상공인 확인서를 소지한 자. 중소기업확인서는 참고용이다.', condition='소기업·소상공인 확인서 소지')
        self.assertIsNone(n['comparison'])

    def test_source_quote_is_the_sentence_carrying_the_target(self):
        text = '- 인력은 AWS 자격 보유자를 투입한다.\n- 부정당업자의 입찰참가자격 제한을 받지 않는 자'
        _, n = final(text, condition='부정당업자의 입찰참가자격 제한을 받지 않는 자')
        self.assertEqual(n['comparison']['sourceQuote'], '- 부정당업자의 입찰참가자격 제한을 받지 않는 자')
        _, n = final('제27조(부정당업자의 입찰 참가자격 제한 등)', condition='부정당업자는 참가 불가')
        self.assertIsNone(n['comparison'])  # an article title is not an exclusion sentence

    def test_license_may_take_node_reference_time_from_another_block_only_locally(self):
        from notice_ai.evidence_api.contract_v3 import comparison
        body = {'evidence': {'k1': {'quote': '입찰마감일 전일까지 아래 업종을 등록한 자', 'blockId': 'b1'},
                             'k2': {'quote': '- 소프트웨어사업자(1468) 업종을 등록한 업체', 'blockId': 'b2'}}}
        n = node('x', condition='입찰마감일 전일까지 소프트웨어사업자(1468) 업종 등록', reference='입찰마감일 전일까지',
                 evidenceKeys=['k1', 'k2'])
        from notice_ai.evidence_api import local_comparison
        draft = local_comparison.derive(n, body)
        self.assertEqual(comparison(draft, n, body, local_draft=True)[2], 'STRUCTURED_SOURCE_ONLY')
        # The same comparison produced by the model keeps the single-quote rule.
        self.assertEqual(comparison(draft, n, body)[2], 'COMPARISON_SOURCE_UNVERIFIED')
        model_sanction = dict(draft, comparison=dict(draft['comparison'], subject='SANCTION', operator='NOT_EXISTS',
                                                     target='부정당업자', referenceTime=None,
                                                     sourceQuote='부정당업자는 참가 불가'))
        sbody = {'evidence': {'k1': {'quote': '부정당업자는 참가 불가', 'blockId': 'b1'}}}
        sn = node('x', condition='부정당업자는 참가 불가', evidenceKeys=['k1'])
        self.assertEqual(comparison(model_sanction, sn, sbody)[2], 'COMPARISON_OPERATOR_UNVERIFIED')
        self.assertEqual(comparison(model_sanction, sn, sbody, local_draft=True)[2], 'STRUCTURED_SOURCE_ONLY')

    def test_restriction_scoring_and_product_qualified_wording_is_not_derived(self):
        # re-review: restriction or scoring sentences, product-qualified direct production, neighbour time wording.
        for text, cond in (('소프트웨어사업자(1468) 등록한 업체는 입찰 참가를 제한함', '소프트웨어사업자(1468) 등록'),
                           ('중소기업확인서를 보유한 업체에 가점 부여', '중소기업확인서 보유'),
                           ('정보시스템유지관리서비스 직접생산확인증명서를 소지한 자',
                            '정보시스템유지관리서비스 직접생산확인증명서 소지')):
            _, n = final(text, condition=cond)
            self.assertIsNone(n['comparison'], text)
        _, n = final('중소기업ㆍ소상공인확인서를 보유한 자. 자격은 입찰공고일 현재 기준으로 한다.',
                     condition='중소기업ㆍ소상공인확인서 보유')
        self.assertIsNone(n['comparison'])  # a time basis exists, so NOT_SPECIFIED would be wrong

    def test_separator_split_sme_is_the_sme_class_only_for_local_drafts(self):
        for text in ('「중소기업기본법」제2조에 따른 중․소기업자', '「중소기업기본법」제2조에 따른 중·소기업자'):
            _, n = final(text)
            self.assertEqual((n['comparison']['subject'], n['comparison']['targetCode']), ('COMPANY_SIZE', 'SMALL_MEDIUM'), text)
            self.assertIn(n['comparison']['target'], text)
        from notice_ai.evidence_api.contract_v3 import comparison
        from notice_ai.evidence_api import local_comparison
        text = '「중소기업기본법」제2조에 따른 중·소기업자'
        body = {'evidence': {'k1': {'quote': text, 'blockId': 'b1'}}}
        n = node(text, evidenceKeys=['k1'])
        draft = local_comparison.derive(n, body)
        self.assertEqual(comparison(draft, n, body, local_draft=True)[2], 'STRUCTURED_SOURCE_ONLY')
        self.assertEqual(comparison(draft, n, body)[2], 'COMPARISON_CODE_SOURCE_UNVERIFIED')  # model rule unchanged

    def test_conditional_or_other_actor_nodes_are_not_derived(self):
        _, n = final('「소상공인기본법」 제2조에 따른 소상공인', subjectRole='JOINT_MEMBER')
        self.assertIsNone(n['comparison'])

    def test_reference_time_must_be_single_point_for_certification(self):
        text = '전자입찰서 제출 마감일 전일까지 중소기업ㆍ소상공인확인서를 보유한 자'
        _, n = final(text, condition='중소기업ㆍ소상공인확인서 보유', reference='전자입찰서 제출 마감일 전일까지')
        self.assertIsNone(n['comparison'])
        text = '입찰공고일 기준 중소기업ㆍ소상공인확인서를 보유한 자'
        _, n = final(text, condition='중소기업ㆍ소상공인확인서 보유', reference='입찰공고일 기준')
        self.assertEqual(n['comparison']['referenceBasis'], 'NOTICE_DATE')

    def test_older_profile_and_model_comparisons_are_unchanged(self):
        out, n = final('나라장터에 소프트웨어사업자(컴퓨터관련서비스사업)(1468) 업종을 등록한 자', profile='v5.5')
        self.assertIsNone(n['comparison'])
        self.assertNotIn('localComparisonVersion', out['versions'])
        text = '나라장터에 소프트웨어사업자(컴퓨터관련서비스사업)(1468) 업종을 등록한 자'
        model = dict(subject='INDUSTRY_LICENSE', operator='EXISTS', unit=None, target='소프트웨어사업자', sourceQuote=text,
                     referenceTime=None, targetCode=None, dictionaryVersion=None, referenceBasis=None, referenceDate=None,
                     lookback=None, performanceDateBasis=None, vatBasis=None, jointPerformance=None,
                     performanceAggregation=None, jointPerformanceCondition=None)
        _, n = final(text, comparison=model)
        self.assertEqual(n['comparison']['target'], '소프트웨어사업자')
        self.assertNotIn('LOCAL_COMPARISON_DERIVED', n['reviewReasons'])


if __name__ == '__main__':
    unittest.main()
