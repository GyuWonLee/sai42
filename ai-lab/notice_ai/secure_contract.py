"""Wire-v2 contract notes shared by specs. Legacy builders are replay-only at HTTP boundary."""
from .transmission_security import POLICY_VERSION
from .evidence_api.errors import reject
from .evidence_api.fingerprint import jcs_sha256
from .util import sha256_text
import uuid

def description():
    return dict(policyVersion=POLICY_VERSION, structuring=dict(major=3,profile='v5.6',response='postprocess/v3',supported=[dict(major=2,profile='v4.2'),dict(major=2,profile='v4.3'),dict(major=3,profile='v5'),dict(major=3,profile='v5.1'),dict(major=3,profile='v5.2'),dict(major=3,profile='v5.3'),dict(major=3,profile='v5.4'),dict(major=3,profile='v5.5'),dict(major=3,profile='v5.6'),dict(major=3,profile='v5.7')]),
        company=dict(major=1,promptVersion='company-extract-ko-0.2-secure1',response='company-extraction/v1'),
        taskMatch=dict(schemaVersion='task-match-1.1',promptVersion='task-match-prompt-1.1-secure1'),
        evidence=dict(quoteSha256='original block UTF-8 SHA for BE 009 validation',
            displayQuote='protected display text, not raw quote',displayQuoteSha256='display UTF-8 SHA',
            removedFields=['quote','modelOutput','match']),
        requestSha256='existing canonical algorithm unchanged; separate wireRequestSha256',
        legacyHttpGeneration='BLOCKED; pure old functions retained for local stored-response replay',
        beConsumerConfirmed=False)

def guard_legacy(secure):
    if not secure:raise reject('SECURE_CONTRACT_REQUIRED','새 보안 요청 계약이 필요합니다. 기존 버전은 로컬 보관응답 재생 전용입니다.','VALIDATION')

def validate_final(body,requested_inputs,original_spans,existing_fingerprint=None):
    """Offline consumer reference. original_spans MUST be BE-authorized 009 snapshot, not model data.
    No DB lock, adoption, sealing or permission decision is performed here.
    """
    from .evidence_api.contract_v1 import validate_outcomes
    if body.get('postprocessSchemaVersion') not in ('postprocess/v2','postprocess/v3') or body.get('responsePhase')!='FINAL' or body.get('nextModelRequest') is not None:raise ValueError('FINAL_RESULT_REQUIRED')
    uuid.UUID(body['resultId'])
    fingerprint=jcs_sha256({k:v for k,v in body.items() if k not in ('requestId','timing','resultContentSha256')})
    if fingerprint!=body.get('resultContentSha256'):raise ValueError('RESULT_FINGERPRINT_MISMATCH')
    if existing_fingerprint is not None and existing_fingerprint!=fingerprint:raise ValueError('RESULT_ID_CONFLICT')
    outcomes=validate_outcomes([r['inputKey'] for r in requested_inputs],body['inputOutcomes'])
    for expected,outcome in zip(requested_inputs,outcomes):
        for field in ('documentId','contentVersion','parseResultId','contentFingerprint','requiredAreas','scopeVersion'):
            if outcome['processedScope'].get(field)!=expected.get(field):raise ValueError('INPUT_SCOPE_MISMATCH')
    allowed={(r.get('documentId'),r.get('parseResultId')) for r in requested_inputs if r['inputKind']=='DOCUMENT'}
    for e in body['evidence'].values():
        if (e['documentId'],e['parseResultId']) not in allowed:raise ValueError('EVIDENCE_SOURCE_MISMATCH')
        source=original_spans.get((e['parseResultId'],e['blockId']))
        if not source or source['documentId']!=e['documentId'] or source['quoteSha256']!=e['quoteSha256']:raise ValueError('QUOTE_MISMATCH')
        if 'quote' in e or sha256_text(e['displayQuote'])!=e['displayQuoteSha256']:raise ValueError('DISPLAY_QUOTE_MISMATCH')
    for i in body['items']:
        if i['area'] in ('TASK','DELIVERABLE') and not i['evidenceKeys']:raise ValueError('EVIDENCE_MISSING')
        if any(k not in body['evidence'] for k in i['evidenceKeys']):raise ValueError('EVIDENCE_UNRESOLVED')
    for table in body.get('evaluationPoints') or []:
        for candidate in table['candidates']:
            if candidate.get('evaluationStage') not in ('TECHNICAL','PRICE',None):raise ValueError('EVALUATION_STAGE_INVALID')
            if any(k not in body['evidence'] for k in candidate['spanKeys']):raise ValueError('EVIDENCE_UNRESOLVED')
    return dict(duplicate=existing_fingerprint==fingerprint,adoptionAllowed=False)
