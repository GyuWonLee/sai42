"""Versioned adapters around B's frozen module. No network, persistent mapping or raw fallback."""
import copy
import hashlib
import math
import re
from contextlib import contextmanager
from contextvars import ContextVar
from functools import wraps
from .transmission_security import build_view, mask_text, restore_quote, wire_bytes, SecurityError, POLICY_VERSION

_views = ContextVar('transmission_views', default=None)
from .transmission_security.identifiers import OPAQUE
TRUSTED_LITERALS={'task-match-1.0','task-match-1.1','task-match-prompt-1.0.1','task-match-prompt-1.1-secure1'}

def scoped(fn):
    @wraps(fn)
    def call(*a,**kw):
        token=_views.set([])
        try:return fn(*a,**kw)
        finally:
            for v in _views.get():v.close()
            _views.reset(token)
    return call

def view_for(blocks):
    v=build_view(blocks)
    if _views.get() is None:
        v.close();raise SecurityError('SECURITY_SCOPE')
    _views.get().append(v)
    return v

def text(value):return mask_text(value).text

def identifiers(*values):
    for value in values:
        if value is None:continue
        if not isinstance(value,str) or (not OPAQUE.fullmatch(value) and text(value)!=value):raise SecurityError('SECURITY_METADATA')

def tree(value):
    """Text projection; exact typed UUID/64hex and JSON numeric metadata are not rewritten.
    Keys must remain unambiguous. No unknown Python objects can cross the boundary.
    """
    if isinstance(value,str):return value if OPAQUE.fullmatch(value) or value in TRUSTED_LITERALS else text(value)
    if value is None or type(value) is bool:return value
    if type(value) in (int,float):
        if mask_text(str(value)).spans:raise SecurityError('SECURITY_NUMERIC')
        return value
    if isinstance(value,list):return [tree(v) for v in value]
    if isinstance(value,dict):
        result={}
        for k,v in value.items():
            if not isinstance(k,str) or (not OPAQUE.fullmatch(k) and text(k)!=k):raise SecurityError('SECURITY_KEY')
            if re.search(r'(?i)계좌|account|카드|card|주민|외국인|전화|phone|mobile',k) and type(v) in (str,int,float):
                masked=text(k+': '+str(v))[len(k)+2:]
                if type(v) is not str and masked!=str(v):raise SecurityError('SECURITY_NUMERIC')
                v=masked if type(v) is str else v
            result[k]=tree(v)
        return result
    raise SecurityError('SECURITY_TYPE')

def model_request(request):
    request['store']=False
    wire_bytes(request)  # bounded UTF-8, no NaN, but does not replace existing request hash
    return request

def unique_restore(view,bid,quote,purpose='value'):
    if not isinstance(quote,str) or not quote:raise SecurityError('SECURITY_QUOTE_MISMATCH')
    sent=next((b['text'] for b in view.blocks if b['blockId']==bid),None)
    if sent is None or quote not in sent:raise SecurityError('SECURITY_QUOTE_MISMATCH')
    if sent.count(quote)!=1:raise SecurityError('SECURITY_AMBIGUOUS_RANGE')
    start=sent.index(quote)
    return restore_quote(view,bid,start,start+len(quote),quote,purpose=purpose,
                         expected_binding=view.binding_sha256,authorized=True)

def display(body, source_locations=None):
    """New wire: never pair masked quote with raw quote hash under the old quote field.
    Raw source hash remains quoteSha256 for BE 009 binding. Body result hash is resealed by caller.
    """
    def bound_location(value, expected):
        if not isinstance(value, dict) or value != expected:
            raise SecurityError('SECURITY_SOURCE_LOCATION_MISMATCH')
        result = {}
        for key, item in value.items():
            if key == 'bbox':
                if (not isinstance(item, list) or len(item) != 4
                        or any(type(number) not in (int, float) or abs(number) > 1_000_000
                               or not math.isfinite(number) for number in item)):
                    raise SecurityError('SECURITY_SOURCE_LOCATION_INVALID')
                result[key] = copy.deepcopy(item)
            else:
                result.update(visit({key: item}))
        return result

    def visit(v):
        if isinstance(v,dict):
            r={}
            for k,x in v.items():
                if not isinstance(k,str) or (not OPAQUE.fullmatch(k) and text(k)!=k):raise SecurityError('SECURITY_KEY')
                if re.search(r'(?i)계좌|account|카드|card|주민|외국인|전화|phone|mobile',k) and type(x) in (str,int,float):
                    x=tree({k:x})[k]
                if k in ('modelOutput','match'):continue # source offsets/model echo are not public evidence
                if k=='request' and 'requestSha256' in v:
                    r[k]=copy.deepcopy(x);continue # already protected before its identity was calculated
                if k=='location' and source_locations is not None:
                    identity = (v.get('documentId'), v.get('blockId'))
                    if identity in source_locations:
                        r[k] = bound_location(x, source_locations[identity])
                        continue
                if k=='quote' and 'quoteSha256' in v:
                    q=text(x);r['displayQuote']=q;r['displayQuoteSha256']=hashlib.sha256(q.encode()).hexdigest()
                    r['quoteSource']='SOURCE_BLOCK_HASH_ONLY'
                elif k=='quoteSource' and 'quote' in v and 'quoteSha256' in v:continue
                else:r[k]=visit(x)
            return r
        if isinstance(v,list):return [visit(x) for x in v]
        return tree(v)
    return visit(body)

def wire_sha(request):return hashlib.sha256(wire_bytes(request)).hexdigest()

def usage(response):
    raw=(response or {}).get('usage')
    if not isinstance(raw,dict):return None
    keys=('input_tokens','output_tokens','total_tokens','prompt_tokens','completion_tokens')
    return {k:v for k,v in raw.items() if k in keys and type(v) is int and v>=0} or None

def safe_error(body):
    try:return tree(body)
    except (SecurityError,ValueError,TypeError):
        return {'success':False,'error':{'code':'SECURITY_ERROR_REDACTED','message':'보안 오류 정보를 표시할 수 없습니다.','retryable':False},
                'meta':{'requestId':'redacted'}}
