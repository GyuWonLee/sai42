"""Bounded 9.7 index and 9.5 retrieval. Source text stays in the existing expiring parse result.

Only block offsets and optional local CPU embeddings are persisted, in the existing jobs.sqlite.
SQL triggers remove index entries when parsing retention deletes/expires a job, even while this app is stopped.
BE supplies current authorization on every search; this module never widens an empty allowlist.
"""
import hashlib
import json
import math
import os
import re
import sqlite3
import threading
from contextlib import closing
from datetime import datetime, timezone
from pathlib import Path
from typing import Literal

from fastapi import APIRouter
from pydantic import BaseModel, ConfigDict, Field, model_validator

from .cpu_priority import interactive
from ..api.errors import ApiError
from ..envelope import content_sha256
from ..evidence_api.bm25 import scores as bm25_scores
from ..evidence_api.rerank import RerankEngine, POLICY as RERANK_POLICY
from ..evidence_api.errors import ApiError as RerankError
from ..parse_api.store import now_iso
from ..util import sha256_json

ID = r"^[A-Za-z0-9_-]{1,128}$"
MAX_CHUNKS = 512


def fail(status, code):
    raise ApiError(status, code, "문서 색인 또는 검색 요청을 처리할 수 없습니다.")


class Strict(BaseModel):
    model_config = ConfigDict(extra="forbid")


class IndexScope(Strict):
    companyId: str | None = Field(default=None, pattern=ID)
    noticeVersionId: str | None = Field(default=None, pattern=ID)


class IndexRequest(Strict):
    aiJobId: str = Field(pattern=ID)
    documentDomain: Literal["COMPANY", "NOTICE"]
    contentVersion: int = Field(ge=1, strict=True)
    accessScope: IndexScope

    @model_validator(mode="after")
    def scope(self):
        s = self.accessScope
        if self.documentDomain == "COMPANY":
            valid = bool(s.companyId) and s.noticeVersionId is None
        else:
            valid = bool(s.noticeVersionId) and s.companyId is None
        if not valid:
            raise ValueError("scope must match documentDomain")
        return self


class AllowedResources(Strict):
    noticeDocumentIds: list[str] = Field(default_factory=list, max_length=64)
    companyDocumentIds: list[str] = Field(default_factory=list, max_length=64)


class ProfileItem(Strict):
    itemId: str = Field(pattern=ID)
    category: str = Field(max_length=100)
    text: str = Field(min_length=1, max_length=2000)
    sourceType: str = Field(max_length=100)


class ProfileSnapshot(Strict):
    profileVersion: int = Field(ge=1, strict=True)
    items: list[ProfileItem] = Field(default_factory=list, max_length=100)


class SearchRequest(Strict):
    query: str = Field(min_length=1, max_length=2000)
    companyId: str = Field(pattern=ID)
    dataBasis: Literal["COMPANY_SHARED", "PUBLIC_ONLY"]
    noticeId: str | None = Field(default=None, pattern=ID)
    noticeVersionId: str | None = Field(default=None, pattern=ID)
    allowedResources: AllowedResources
    companyProfileSnapshot: ProfileSnapshot | None = None
    topK: int = Field(default=8, ge=1, le=20, strict=True)

    @model_validator(mode="after")
    def public_scope(self):
        if self.dataBasis == "PUBLIC_ONLY" and (self.allowedResources.companyDocumentIds or self.companyProfileSnapshot):
            raise ValueError("public scope cannot contain company inputs")
        if self.allowedResources.noticeDocumentIds and not self.noticeVersionId:
            raise ValueError("notice allowlist needs fixed noticeVersionId")
        return self


class LocalEmbedding:
    """Operator-configured existing E5 model only; never downloads or uses a GPU."""
    def __init__(self, directory):
        self.directory = Path(directory).resolve()
        self.lock = threading.Lock()
        self.model = self.tokenizer = None
        self.version = None

    def encode(self, texts, prefix):
        with self.lock:
            try:
                import torch
                from transformers import AutoModel, AutoTokenizer
                if self.model is None:
                    if not self.directory.is_dir():
                        fail(503, "AI_EMBEDDING_NOT_READY")
                    self.tokenizer = AutoTokenizer.from_pretrained(self.directory, local_files_only=True)
                    self.model = AutoModel.from_pretrained(self.directory, local_files_only=True,
                                                           attn_implementation="eager").cpu().eval()
                    torch.set_num_threads(2)
                    pins = {}
                    for path in sorted(self.directory.glob('*')):
                        if path.is_file() and path.suffix in ('.json', '.safetensors', '.bin', '.model'):
                            with path.open('rb') as stream:
                                pins[path.name] = hashlib.file_digest(stream, 'sha256').hexdigest()
                    self.version = 'e5-local-' + sha256_json(pins)
                vectors = []
                with torch.inference_mode():
                    for start in range(0, len(texts), 8):
                        inputs = self.tokenizer([prefix + t for t in texts[start:start+8]], padding=True,
                                                truncation=True, max_length=512, return_tensors='pt')
                        hidden = self.model(**inputs).last_hidden_state
                        mask = inputs['attention_mask'][..., None]
                        pooled = (hidden * mask).sum(1) / mask.sum(1)
                        vectors.extend(torch.nn.functional.normalize(pooled, p=2, dim=1).tolist())
                return vectors
            except ApiError:
                raise
            except Exception:
                fail(503, "AI_EMBEDDING_NOT_READY")


class DocumentIndex:
    def __init__(self, service, encoder=None, *, reranker=None, rerank_scorer=None):
        self.service = service
        directory = os.getenv('NOTICE_AI_INDEX_EMBEDDING_DIR')
        self.encoder = encoder if encoder is not None else (LocalEmbedding(directory) if directory else None)
        self.reranker = reranker if reranker is not None else RerankEngine()
        self.rerank_scorer = rerank_scorer or os.getenv('NOTICE_AI_RETRIEVAL_RERANK_SCORER') or (
            'CROSS_ENCODER' if self.reranker.require_model else 'BM25_ONLY')
        if self.rerank_scorer not in ('BM25_ONLY', 'CROSS_ENCODER'):
            raise ValueError('invalid NOTICE_AI_RETRIEVAL_RERANK_SCORER')
        with closing(self.connect()) as c:
            c.executescript('''
                CREATE TABLE IF NOT EXISTS document_index (
                  document_id TEXT PRIMARY KEY, job_id TEXT NOT NULL, content_version INTEGER NOT NULL,
                  domain TEXT NOT NULL, scope_json TEXT NOT NULL, identity TEXT NOT NULL,
                  chunks_json TEXT NOT NULL, vectors_json TEXT, encoder_version TEXT,
                  index_version TEXT NOT NULL, indexed_at TEXT NOT NULL, expires_at TEXT NOT NULL,
                  deleted INTEGER NOT NULL DEFAULT 0);
                CREATE TRIGGER IF NOT EXISTS document_index_job_delete AFTER DELETE ON parse_jobs
                  BEGIN DELETE FROM document_index WHERE job_id=OLD.ai_job_id; END;
                CREATE TRIGGER IF NOT EXISTS document_index_result_expire AFTER UPDATE OF result_deleted_at ON parse_jobs
                  WHEN NEW.result_deleted_at IS NOT NULL
                  BEGIN DELETE FROM document_index WHERE job_id=NEW.ai_job_id; END;
            ''')

    def connect(self):
        c = sqlite3.connect(self.service.store.path, timeout=5)
        c.row_factory = sqlite3.Row
        return c

    def source(self, job_id):
        row = self.service.store.get(job_id)
        if row is None:
            fail(404, 'AI_INDEX_NOT_READY')
        if row['job_status'] != 'SUCCEEDED':
            fail(409, 'AI_INDEX_NOT_READY')
        if row['result_deleted_at'] or not row['result_expires_at'] or row['result_expires_at'] <= now_iso():
            fail(410, 'RESULT_EXPIRED')
        path = self.service.store.result_path(row)
        if not path.is_file():
            fail(410, 'RESULT_EXPIRED')
        data = json.loads(path.read_bytes())
        if (data.get('resultContentSha256') != row['result_sha256'] or
                content_sha256({k:v for k,v in data.items() if k != 'resultContentSha256'}) != data.get('resultContentSha256')):
            fail(409, 'RESULT_HASH_MISMATCH')
        if data['parsedDocument']['documentStatus'] not in ('PARSED', 'PARTIAL'):
            fail(409, 'AI_INDEX_NO_TEXT')
        doc = data['parsedDocument']
        if (doc['documentId'],doc['contentVersion'],doc['documentDomain']) != (row['document_id'],row['content_version'],row['document_domain']):
            fail(409, 'RESULT_HASH_MISMATCH')
        return row, data

    def register(self, document_id, body):
        if not re.fullmatch(ID, document_id):
            fail(422, 'INVALID_INDEX_REQUEST')
        row, envelope = self.source(body.aiJobId)
        scope = body.accessScope.model_dump(exclude_none=True)
        request = json.loads(row['request_json'])
        if (row['document_id'], row['content_version'], row['document_domain'], request['accessScope']) != (
                document_id, body.contentVersion, body.documentDomain, scope):
            fail(409, 'AI_INDEX_SCOPE_MISMATCH')
        doc = envelope['parsedDocument']
        chunks, texts = [], []
        for block in doc['blocks']:
            text = block['text']
            for start in range(0, len(text), 520):
                end = min(start + 600, len(text))
                if text[start:end].strip():
                    chunks.append({'blockId':block['blockId'], 'start':start, 'end':end})
                    texts.append(text[start:end])
                if len(chunks) > MAX_CHUNKS:
                    fail(413, 'AI_INDEX_LIMIT')
        if not chunks:
            fail(409, 'AI_INDEX_NO_TEXT')
        identity = envelope['parseIdentitySha256']
        # Model computation is outside the SQLite write transaction.
        vectors = self.encoder.encode(texts, 'passage: ') if self.encoder else None
        model = self.encoder.version if self.encoder else None
        version = 'idx-' + sha256_json({'identity':identity, 'scope':scope, 'chunks':chunks, 'encoder':model})
        with closing(self.connect()) as c, c:
            c.execute('BEGIN IMMEDIATE')
            # Recheck the source even on the idempotent path: model work may outlive its TTL.
            fresh = c.execute('SELECT * FROM parse_jobs WHERE ai_job_id=?', (body.aiJobId,)).fetchone()
            if fresh is None or fresh['result_deleted_at'] or fresh['result_expires_at'] <= now_iso():
                fail(410, 'RESULT_EXPIRED')
            latest = c.execute('SELECT max_attempt_no FROM document_attempts WHERE document_id=? AND content_version=?',
                               (document_id, body.contentVersion)).fetchone()
            if latest and fresh['attempt_no'] < latest[0]:
                fail(409, 'AI_INDEX_STALE_ATTEMPT')
            previous = c.execute('SELECT * FROM document_index WHERE document_id=?', (document_id,)).fetchone()
            if previous:
                if previous['deleted'] or previous['domain'] != body.documentDomain or json.loads(previous['scope_json']) != scope:
                    fail(409, 'AI_INDEX_SCOPE_MISMATCH')
                if previous['content_version'] > body.contentVersion:
                    fail(409, 'AI_INDEX_STALE_VERSION')
                if previous['content_version'] == body.contentVersion:
                    if previous['job_id'] == body.aiJobId:
                        if previous['identity'] != identity:
                            fail(409, 'AI_INDEX_VERSION_CONFLICT')
                        return {'indexVersion':previous['index_version'], 'indexedAt':previous['indexed_at'],
                                'expiresAt':previous['expires_at']}
                    old = c.execute('SELECT file_sha256,attempt_no FROM parse_jobs WHERE ai_job_id=?',
                                    (previous['job_id'],)).fetchone()
                    if old is None or old['file_sha256'] != fresh['file_sha256']:
                        fail(409, 'AI_INDEX_VERSION_CONFLICT')
                    if fresh['attempt_no'] <= old['attempt_no']:
                        fail(409, 'AI_INDEX_STALE_ATTEMPT')
            stamp = now_iso()
            c.execute('INSERT OR REPLACE INTO document_index VALUES(?,?,?,?,?,?,?,?,?,?,?,?,0)',
                      (document_id, body.aiJobId, body.contentVersion, body.documentDomain, json.dumps(scope), identity,
                       json.dumps(chunks), json.dumps(vectors) if vectors is not None else None, model, version, stamp,
                       fresh['result_expires_at']))
        return {'indexVersion':version, 'indexedAt':stamp, 'expiresAt':fresh['result_expires_at']}

    def delete(self, document_id):
        if not re.fullmatch(ID, document_id):
            fail(422, 'INVALID_INDEX_REQUEST')
        stamp = now_iso()
        with closing(self.connect()) as c, c:
            c.execute('BEGIN IMMEDIATE')
            c.execute('UPDATE document_index SET deleted=1,chunks_json=\'[]\',vectors_json=NULL WHERE document_id=?', (document_id,))
            if not c.execute('SELECT 1 FROM document_index WHERE document_id=?',(document_id,)).fetchone():
                # A first registration may be computing embeddings outside the write lock.
                # Attach its tombstone to the existing parse job so late completion cannot resurrect it.
                job=c.execute('SELECT * FROM parse_jobs WHERE document_id=? ORDER BY content_version DESC,attempt_no DESC LIMIT 1',
                              (document_id,)).fetchone()
                if job:
                    scope=json.loads(job['request_json'])['accessScope']
                    c.execute('INSERT INTO document_index VALUES(?,?,?,?,?,?,?,?,?,?,?,?,1)',
                              (document_id,job['ai_job_id'],job['content_version'],job['document_domain'],json.dumps(scope),
                               '', '[]',None,None,'deleted-'+sha256_json(document_id),stamp,job['result_expires_at'] or stamp))
        return {'indexVersion':'deleted-' + sha256_json(document_id), 'deletedAt':stamp}

    def search(self, body):
        candidates, vectors, model_versions = [], [], set()
        observed = {}
        allowed = [('NOTICE', body.allowedResources.noticeDocumentIds, {'noticeVersionId':body.noticeVersionId}),
                   ('COMPANY', body.allowedResources.companyDocumentIds, {'companyId':body.companyId})]
        with closing(self.connect()) as c:
            for domain, ids, scope in allowed:
                for document_id in sorted(set(ids)):
                    entry = c.execute('SELECT * FROM document_index WHERE document_id=? AND deleted=0', (document_id,)).fetchone()
                    if entry is None:
                        fail(409, 'AI_INDEX_NOT_READY')
                    if entry['domain'] != domain or json.loads(entry['scope_json']) != scope:
                        fail(404, 'RESOURCE_NOT_FOUND')
                    observed[document_id] = (entry['job_id'], entry['index_version'])
                    _, envelope = self.source(entry['job_id'])
                    blocks = {b['blockId']:b for b in envelope['parsedDocument']['blocks']}
                    chunks = json.loads(entry['chunks_json'])
                    stored = json.loads(entry['vectors_json']) if entry['vectors_json'] else [None] * len(chunks)
                    if entry['encoder_version']:
                        model_versions.add(entry['encoder_version'])
                    for chunk, vector in zip(chunks, stored):
                        block = blocks[chunk['blockId']]
                        candidates.append({'evidenceId':'idx-' + sha256_json([document_id,entry['content_version'],chunk]),
                                           'sourceType':domain + '_DOCUMENT', 'resourceId':document_id,
                                           'contentVersion':entry['content_version'], 'blockId':chunk['blockId'],
                                           'startOffset':chunk['start'], 'endOffset':chunk['end'],
                                           'page':block.get('location',{}).get('page'), 'location':block.get('location',{}),
                                           'text':block['text'][chunk['start']:chunk['end']]})
                        vectors.append(vector)
                        if len(candidates) > MAX_CHUNKS:
                            fail(413, 'AI_SEARCH_LIMIT')
        if body.companyProfileSnapshot:
            for item in body.companyProfileSnapshot.items:
                candidates.append({'evidenceId':'profile-' + item.itemId, 'sourceType':'COMPANY_PROFILE_ITEM',
                                   'resourceId':item.itemId, 'text':item.text})
                vectors.append(None)
        texts = [c['text'] for c in candidates]
        lexical = bm25_scores(body.query, texts)
        combined = list(lexical)
        mode = 'bm25-char-bigram-index-1'
        if model_versions:
            if not self.encoder or len(model_versions) != 1:
                fail(503, 'AI_EMBEDDING_NOT_READY')
            query = self.encoder.encode([body.query], 'query: ')[0]
            if model_versions != {self.encoder.version}:
                fail(409, 'AI_INDEX_MODEL_CHANGED')
            dense = [sum(a*b for a,b in zip(query,v)) if v is not None else -2 for v in vectors]
            if any(v is not None and (len(v)!=len(query) or any(not math.isfinite(x) for x in v)) for v in vectors):
                fail(409, 'AI_INDEX_CORRUPT')
            # Reciprocal rank fusion preserves incomparable BM25/cosine score scales.
            ranks = [{i:r+1 for r,i in enumerate(sorted(range(len(texts)), key=lambda i:(-values[i],i)))}
                     for values in (lexical,dense)]
            combined = [1/(60+ranks[0][i]) + 1/(60+ranks[1][i]) for i in range(len(texts))]
            mode = 'e5-bm25-rrf-index-1'
        shortlist = sorted(range(len(candidates)), key=lambda i:(-combined[i],candidates[i]['evidenceId']))
        if not model_versions:
            shortlist = [i for i in shortlist if lexical[i] > 0]
        shortlist = shortlist[:RERANK_POLICY['directRerankMax']]
        try:
            values, reranker_version = self.reranker.rank_texts(body.query, [texts[i] for i in shortlist], self.rerank_scorer)
        except RerankError as error:
            raise ApiError(error.status, error.code, error.message, error.stage, error.retryable, error.details)
        rerank_scores = dict(zip(shortlist, values))
        chosen = sorted(shortlist, key=lambda i:(-rerank_scores[i], -combined[i], candidates[i]['evidenceId']))[:body.topK]
        # Do not return an entry replaced/deleted/expired during CPU scoring.
        with closing(self.connect()) as c:
            for domain, ids, scope in allowed:
                for document_id in sorted(set(ids)):
                    entry = c.execute('SELECT * FROM document_index WHERE document_id=? AND deleted=0', (document_id,)).fetchone()
                    if entry is None or entry['expires_at'] <= now_iso():
                        fail(409, 'AI_INDEX_NOT_READY')
                    versions = {v['contentVersion'] for v in candidates if v.get('resourceId')==document_id}
                    if versions != {entry['content_version']}:
                        fail(409, 'AI_INDEX_CHANGED')
                    if observed[document_id] != (entry['job_id'], entry['index_version']):
                        fail(409, 'AI_INDEX_CHANGED')
        results = [{**candidates[i], 'retrievalScore':combined[i], 'rerankScore':rerank_scores[i]} for i in chosen]
        return {'results':results, 'searchVersion':mode, 'rerankerVersion':reranker_version,
                **({'reason':'NO_GROUNDED_EVIDENCE'} if not results else {})}


def build_router(index):
    router = APIRouter(prefix='/internal/v1', tags=['document-index'])

    @router.put('/index/documents/{document_id}')
    def register(document_id: str, body: IndexRequest):
        return index.register(document_id, body)

    @router.delete('/index/documents/{document_id}')
    def delete(document_id: str):
        return index.delete(document_id)

    @router.post('/retrieval/search')
    def search(body: SearchRequest):
        with interactive():
            return index.search(body)

    return router
