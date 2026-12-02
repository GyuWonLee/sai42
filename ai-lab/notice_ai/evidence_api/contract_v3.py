"""Opt-in major3 comparisons. Invalid metadata cannot weaken a logical eligibility tree."""
import copy
import json
import re
from decimal import Decimal, InvalidOperation
from pathlib import Path

from datetime import date
from typing import Literal
from pydantic import BaseModel, ConfigDict, Field, StrictInt, ValidationError, model_validator
from .contract_v1 import _value_ok, _number, _review

CONDITION_SCHEMA = json.loads(Path(__file__).with_name('condition_v3.schema.json').read_text(encoding='utf-8'))
class Lookback(BaseModel):
    model_config = ConfigDict(extra='forbid', strict=True)
    amount: StrictInt = Field(gt=0)
    unit: Literal['YEAR','MONTH']


class JointCondition(BaseModel):
    model_config = ConfigDict(extra='forbid', strict=True)
    text: str = Field(min_length=1)
    evidenceKeys: list[str] = Field(min_length=1)


class Comparison(BaseModel):
    model_config = ConfigDict(extra='forbid', strict=True)
    subject: Literal['PERFORMANCE','CERTIFICATION','INDUSTRY_LICENSE','REGION','SANCTION','OTHER','COMPANY_SIZE']
    operator: Literal['GTE','LTE','EQ','IN','EXISTS','NOT_EXISTS','BETWEEN','GT','LT']
    unit: Literal['KRW','COUNT','YEAR','PERSON'] | None
    target: str = Field(min_length=1)
    sourceQuote: str = Field(min_length=1)
    referenceTime: str | None
    targetCode: str | None
    dictionaryVersion: Literal['2026-11-05.v6'] | None
    referenceBasis: Literal['NOTICE_DATE','REGISTRATION_DEADLINE','BID_DEADLINE','EXPLICIT_DATE','NOT_SPECIFIED','OTHER'] | None
    referenceDate: str | None
    lookback: Lookback | None
    performanceDateBasis: Literal['COMPLETION','CONTRACT','NOT_SPECIFIED','OTHER'] | None
    vatBasis: Literal['INCLUDED','EXCLUDED','NOT_SPECIFIED','OTHER'] | None
    jointPerformance: Literal['ALLOWED','NOT_ALLOWED','CONDITIONAL','NOT_SPECIFIED','OTHER'] | None
    performanceAggregation: Literal['SINGLE_RECORD','SUM','NOT_SPECIFIED','OTHER'] | None
    jointPerformanceCondition: JointCondition | None

    @model_validator(mode='after')
    def cross_fields(self):
        if self.referenceBasis == 'EXPLICIT_DATE':
            if not isinstance(self.referenceDate,str) or not re.fullmatch(r'\d{4}-\d{2}-\d{2}',self.referenceDate):
                raise ValueError('referenceDate required')
            date.fromisoformat(self.referenceDate)
        elif self.referenceDate is not None:
            raise ValueError('referenceDate not applicable')
        if (self.jointPerformance == 'CONDITIONAL') != (self.jointPerformanceCondition is not None):
            raise ValueError('joint condition mismatch')
        if self.subject == 'CERTIFICATION':
            dictionary=json.loads(Path(__file__).with_name('certification_v6.json').read_text(encoding='utf-8'))
            allowed={c for group in dictionary['certificationGroups'].values() for c in group}
            if self.dictionaryVersion != dictionary['dictionaryVersion'] or self.targetCode not in allowed:
                raise ValueError('certification dictionary mismatch')
        elif self.dictionaryVersion is not None:
            raise ValueError('dictionary not applicable')
        if self.subject == 'COMPANY_SIZE':
            if self.targetCode not in ('SMALL_MEDIUM','SMALL','MICRO') or self.operator != 'EXISTS' or self.unit is not None:
                raise ValueError('company size mismatch')
        elif self.subject != 'CERTIFICATION' and self.targetCode is not None:
            raise ValueError('target code not applicable')
        if self.subject == 'PERFORMANCE':
            if any(v is None for v in (self.referenceBasis,self.performanceDateBasis,self.jointPerformance)):
                raise ValueError('performance keys required')
            if self.unit == 'KRW' and any(v is None for v in (self.vatBasis,self.performanceAggregation)):
                raise ValueError('money keys required')
            if self.unit == 'COUNT' and any(v is not None for v in (self.vatBasis,self.performanceAggregation)):
                raise ValueError('count keys not applicable')
        return self


def structure_valid(c,value):
    try:
        Comparison.model_validate(c)
        if c['subject']=='COMPANY_SIZE' and value is not None:
            return False
        if c['subject']=='PERFORMANCE' and c['unit']=='KRW' and (type(value) is not int or value<0):
            return False
        return True
    except (ValidationError,ValueError,TypeError):
        return False


def money_values(quote):
    """Only explicit Korean currency amounts; no inferred VAT, aggregation or numeric substring match."""
    values = set()
    for match in re.finditer(r'(?<![\d.])((?:\d[\d,]*(?:\.\d+)?\s*[억만천]\s*)*\d[\d,]*(?:\.\d+)?\s*[억만천]?|\d[\d,]*)\s*원', quote):
        parts = re.findall(r'(\d[\d,]*(?:\.\d+)?)\s*([억만천]?)', match.group(1))
        try:
            value = sum(Decimal(n.replace(',', '')) * {'억':100000000,'만':10000,'천':1000,'':1}[u] for n,u in parts)
            if value == value.to_integral_value() and 0 <= value <= 2**53-1:
                values.add(int(value))
        except InvalidOperation:
            pass
    return values


def _joint_condition(c, node, body):
    condition = c.get('jointPerformanceCondition')
    if not isinstance(condition, dict) or not isinstance(condition.get('text'), str) or not condition['text'].strip():
        return 'JOINT_PERFORMANCE_CONDITION_MISSING'
    keys = condition.get('evidenceKeys')
    if not isinstance(keys, list) or not keys or any(not isinstance(k, str) for k in keys) or len(set(keys)) != len(keys):
        return 'JOINT_PERFORMANCE_EVIDENCE_INVALID'
    mapped = []
    for key in keys:
        candidates = [k for k in node['evidenceKeys'] if k == key or body['evidence'][k]['blockId'] == key]
        if len(candidates) != 1:
            return 'JOINT_PERFORMANCE_EVIDENCE_INVALID'
        mapped.append(candidates[0])
    if len(set(mapped)) != len(mapped):
        return 'JOINT_PERFORMANCE_EVIDENCE_INVALID'
    condition['evidenceKeys'] = mapped
    if not any(condition['text'] in body['evidence'][k]['quote'] for k in mapped):
        return 'JOINT_PERFORMANCE_SOURCE_UNVERIFIED'
    return None


def comparison(raw, node, body, *, joint_failure_to_other=False, require_reference_basis=False,
               local_draft=False):
    c = copy.deepcopy(raw.get('comparison'))
    value = raw.get('requiredValue')
    if c is None:
        return None, None, 'COMPARISON_MISSING'
    if not isinstance(c, dict):
        return c, value, 'COMPARISON_V3_INVALID'
    # Model receives source block IDs. Output is bound only to already validated node evidence.
    if c.get('jointPerformance') == 'CONDITIONAL':
        reason = _joint_condition(c, node, body)
        if reason is None and joint_failure_to_other:
            try:
                JointCondition.model_validate(c['jointPerformanceCondition'])
            except ValidationError:
                reason = 'JOINT_PERFORMANCE_CONDITION_INVALID'
        if reason:
            if not joint_failure_to_other:
                return c, value, reason
            c['jointPerformance'] = 'OTHER'
            c['jointPerformanceCondition'] = None
            _review(node, 'JOINT_PERFORMANCE_CONDITION_DOWNGRADED_' + reason)
    # A single explicit scale is normalised only when the model value is that exact source coefficient.
    if c.get('unit') == 'KRW' and type(value) in (int,float) and isinstance(c.get('sourceQuote'),str):
        amounts=money_values(c.get('sourceQuote',''))
        scaled=re.findall(r'(?<![\d.])(\d[\d,]*(?:\.\d+)?)\s*([억만천])\s*원',c.get('sourceQuote',''))
        if len(amounts)==1 and len(scaled)==1 and Decimal(scaled[0][0].replace(',',''))==Decimal(str(value)):
            value=next(iter(amounts))
    if not structure_valid(c,value) or not _value_ok(c.get('operator'), value):
        return c, value, 'COMPARISON_V3_INVALID'
    sources = [body['evidence'][k]['quote'] for k in node['evidenceKeys'] if k in body['evidence']]
    quote, target, ref = c['sourceQuote'], c['target'], c['referenceTime']
    # Local drafts only (local_comparison): a structured limit, judged by BE3 from structured G2B/sanction data
    # rather than from this text, may take the node reference time from another evidence block of the same node.
    structured_draft = local_draft and c.get('subject') in ('INDUSTRY_LICENSE', 'SANCTION')
    ref_sources = sources if structured_draft else [quote]
    if (not quote.strip() or not any(quote in s for s in sources) or not target.strip() or target not in quote
            or ref is not None and (not ref.strip() or not any(ref in s for s in ref_sources))):
        return c, value, 'COMPARISON_SOURCE_UNVERIFIED'
    if ref != node.get('referenceTime'):
        return c, value, 'COMPARISON_REFERENCE_TIME_CONFLICT'
    markers = {'GTE':('이상',),'LTE':('이하','이내'),'GT':('초과',),'LT':('미만',),
               'EXISTS':('보유','등록','갖추','인증','기업','소상공인','확인서'),'NOT_EXISTS':('없','미보유','미등록','아니')}
    if structured_draft and c['subject'] == 'SANCTION':
        markers = dict(markers, NOT_EXISTS=markers['NOT_EXISTS'] + ('불가', '제한'))
    if c['operator'] in markers and not any(m in quote for m in markers[c['operator']]):
        return c, value, 'COMPARISON_OPERATOR_UNVERIFIED'
    if c['subject'] == 'COMPANY_SIZE':
        names={'SMALL_MEDIUM':'중소기업','SMALL':'소기업','MICRO':'소상공인'}
        # Local drafts read "중·소기업" as 중소기업; model output keeps the exact-name rule.
        named = re.sub(r'중\s*[·ㆍ․・]\s*소', '중소', target) if local_draft else target
        if names[c['targetCode']] not in named:
            return c,value,'COMPARISON_CODE_SOURCE_UNVERIFIED'
    markers_by_field = {
        'referenceBasis': {'NOTICE_DATE':('공고일',),'REGISTRATION_DEADLINE':('등록마감','등록 마감'),
                          'BID_DEADLINE':('입찰마감','입찰 마감')},
        'performanceDateBasis': {'COMPLETION':('완료','준공'),'CONTRACT':('계약',)},
        'vatBasis': {'INCLUDED':('부가세 포함','부가가치세 포함'),'EXCLUDED':('부가세 제외','부가가치세 제외','부가세 별도')},
        'jointPerformance': {'ALLOWED':('공동실적 인정','공동 실적 인정','공동실적 허용'),
                             'NOT_ALLOWED':('공동실적 불인정','공동실적 미인정','공동실적 인정하지')},
        'performanceAggregation': {'SINGLE_RECORD':('단일','단건'),'SUM':('합산','합계')}}
    for field, choices in markers_by_field.items():
        if c[field] in choices and not any(m in quote for m in choices[c[field]]):
            return c,value,'COMPARISON_METADATA_SOURCE_UNVERIFIED'
    if c['referenceDate'] is not None:
        numbers=re.findall(r'\d+',c['referenceDate'])
        if not all(str(int(n)) in re.findall(r'\d+',quote) for n in numbers):
            return c,value,'COMPARISON_METADATA_SOURCE_UNVERIFIED'
    if c['lookback'] is not None:
        look=c['lookback'];unit='년' if look['unit']=='YEAR' else '개월'
        if not re.search(r'(?<!\d)'+str(look['amount'])+r'\s*'+unit,quote):
            return c,value,'COMPARISON_METADATA_SOURCE_UNVERIFIED'
    vals = list(value.values()) if isinstance(value, dict) else value if isinstance(value, list) else [value]
    if c['unit'] == 'KRW':
        if type(value) is not int or value not in money_values(quote):
            return c, value, 'COMPARISON_VALUE_NOT_IN_SOURCE'
    else:
        for v in vals:
            if v is None:
                continue
            if isinstance(v, str) and v not in quote:
                return c, value, 'COMPARISON_VALUE_NOT_IN_SOURCE'
            numeric_text = str(int(v)) if _number(v) and int(v) == v else str(v)
            if _number(v) and numeric_text not in re.findall(r'\d+(?:\.\d+)?', quote.replace(',', '')):
                return c, value, 'COMPARISON_VALUE_NOT_IN_SOURCE'
    # Preserve old profiles and all source facts. New generation must not silently
    # present nullable time metadata as a server-judgeable certification/size rule.
    if (require_reference_basis and c['subject'] in ('CERTIFICATION', 'COMPANY_SIZE')
            and c['referenceBasis'] is None):
        _review(node, 'REFERENCE_BASIS_REQUIRED')
    # A source-bound enum remains a model draft; a code is never an eligibility decision.
    if (c['subject'] == 'OTHER' or c['targetCode'] == 'OTHER'
            or any(c[k] == 'OTHER' for k in ('referenceBasis','performanceDateBasis','vatBasis','jointPerformance','performanceAggregation'))):
        return c, value, 'COMPARISON_OTHER'
    return c, value, 'STRUCTURED_SOURCE_ONLY'


def invalidate_tree(body):
    doc = body.get('eligibilityTree') or {}
    tree = doc.get('tree')
    if not tree:
        return
    errors = []
    informational = {'COMPARISON_OTHER', 'STRUCTURED_SOURCE_ONLY', 'COMPARISON_MISSING'}
    for index, node in enumerate(tree['nodes']):
        for reason in node.get('reviewReasons', []):
            if (reason.startswith(('COMPARISON_', 'JOINT_PERFORMANCE_', 'DUPLICATE_COMPARISON_'))
                    and reason not in informational and not reason.startswith('JOINT_PERFORMANCE_CONDITION_DOWNGRADED_')):
                field = 'jointPerformanceCondition' if reason.startswith('JOINT_PERFORMANCE_') else ''
                errors.append(dict(code=reason,nodeId=node['id'],path=f'/eligibilityTree/tree/nodes/{index}/comparison'+('/'+field if field else '')))
    if not errors:
        return
    doc.update(status='INVALID',tree=None,rejectedTree=tree,validationErrors=errors)
    body['derivedStatuses']['ELIGIBILITY_TREE'] = dict(status='INVALID',validationErrors=copy.deepcopy(errors))
    from .postprocess import _validity
    body['validity'] = _validity(body['derivedStatuses'])
