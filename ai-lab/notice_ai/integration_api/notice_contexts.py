"""Search complete authorized BE notice sections, independent of expiring parser artifacts.

The request fixes the current notice version. Only vectors keyed by scope+content hashes are cached;
no source text, authority, membership or search result is cached. BE rechecks source snapshots afterwards.
"""
import hashlib
import json
import logging
import math
import re
import sqlite3
import threading
import time
from collections import OrderedDict
from contextlib import closing
from datetime import datetime, timedelta, timezone

from fastapi import APIRouter
from pydantic import BaseModel, ConfigDict, Field, model_validator
from starlette.concurrency import run_in_threadpool

from ..api.errors import ApiError
from ..evidence_api.bm25 import scores as bm25_scores
from ..evidence_api.errors import ApiError as RerankError
from ..evidence_api.rerank import POLICY
from .cpu_priority import interactive, yield_to_interactive


DENSE_MAX = 48
RERANK_MAX = 6
RERANK_HEAD_CHARS = 400
WARM_BATCH = 8
VECTOR_RETENTION_DAYS = 30


def dense_pool(lexical, anchors, limit=None):
    """Sections to embed for a long notice: keyword matches first, then evenly spaced sections over the whole
    document, so a question with almost no word overlap still reaches the later parts. Anchors are always kept."""
    limit = DENSE_MAX if limit is None else limit
    chosen = [i for i in sorted(range(len(lexical)), key=lambda i: (-lexical[i], i)) if lexical[i] > 0][:limit]
    rest = [i for i in range(len(lexical)) if i not in set(chosen)]
    free = limit - len(chosen)
    if free > 0 and rest:
        step = len(rest) / free
        chosen += sorted({rest[min(len(rest) - 1, int(k * step))] for k in range(free)})
    return sorted(set(chosen) | anchors)


class Strict(BaseModel):
    model_config = ConfigDict(extra="forbid")


class Section(Strict):
    evidenceId: str = Field(min_length=1, max_length=128, pattern=r"^[A-Za-z0-9:_-]+$")
    documentId: str = Field(min_length=1, max_length=128, pattern=r"^[A-Za-z0-9_-]+$")
    version: str = Field(min_length=1, max_length=128)
    text: str = Field(min_length=1, max_length=6000)


class NoticeContextsRequest(Strict):
    noticeVersionId: str = Field(min_length=1, max_length=128, pattern=r"^[A-Za-z0-9_-]+$")
    query: str = Field(min_length=1, max_length=2000)
    sections: list[Section] = Field(default_factory=list, max_length=2048)
    topK: int = Field(default=4, ge=1, le=4, strict=True)

    @model_validator(mode="after")
    def unique(self):
        if len({s.evidenceId for s in self.sections}) != len(self.sections):
            raise ValueError("duplicate section IDs")
        return self


def timing(event, **values):
    """One JSON line per request on stdout (systemd journal): counts and milliseconds only, never text or IDs."""
    print(json.dumps({"event": event, **values}, separators=(",", ":")), flush=True)


class NoticeWarmRequest(Strict):
    """Sections the BE would send for this notice version; embedded ahead of the first chat question."""
    noticeVersionId: str = Field(min_length=1, max_length=128, pattern=r"^[A-Za-z0-9_-]+$")
    sections: list[Section] = Field(default_factory=list, max_length=2048)

    @model_validator(mode="after")
    def unique(self):
        if len({s.evidenceId for s in self.sections}) != len(self.sections):
            raise ValueError("duplicate section IDs")
        return self


class NoticeContexts:
    def __init__(self, index):
        self.index = index
        self.cache = OrderedDict()
        self.lock = threading.Lock()
        self.warming = set()
        connect = getattr(index, "connect", None)
        self.connect = connect if callable(connect) else None
        if self.connect:
            # Vectors only (no source text): keyed by a hash of notice version, document, version, text hash and
            # encoder version, so a restart does not repeat the first embedding of a notice.
            try:
                with closing(self.connect()) as c:
                    c.execute("CREATE TABLE IF NOT EXISTS notice_section_vectors (key TEXT PRIMARY KEY, "
                              "vector_json TEXT NOT NULL, created_at TEXT NOT NULL)")
                    c.commit()
                self.prune()
            except sqlite3.Error as exc:
                # Start without the disk store rather than failing the AI server.
                logging.getLogger(__name__).warning("notice vector store disabled: %s", type(exc).__name__)
                self.connect = None

    @staticmethod
    def key(body, section):
        return (body.noticeVersionId, section.documentId, section.version, hashlib.sha256(section.text.encode()).hexdigest())

    def _disk_name(self, key):
        version = getattr(self.index.encoder, "version", None)
        return hashlib.sha256(json.dumps([*key, version]).encode()).hexdigest() if version else None

    def _remember(self, pairs):
        with self.lock:
            for key, value in pairs:
                self.cache[key] = value
                self.cache.move_to_end(key)
            while len(self.cache) > 4096:
                self.cache.popitem(last=False)

    def _load_disk(self, keys):
        """Vectors stored by an earlier process for these keys (moved into memory)."""
        if not self.connect or not keys:
            return {}
        names = {self._disk_name(key): key for key in keys}
        names.pop(None, None)
        found = {}
        if names:
            try:
                with closing(self.connect()) as c:
                    items = list(names)
                    for start in range(0, len(items), 400):
                        chunk = items[start:start + 400]
                        rows = c.execute("SELECT key, vector_json FROM notice_section_vectors WHERE key IN (%s)"
                                         % ",".join("?" * len(chunk)), chunk).fetchall()
                        for name, value in rows:
                            found[names[name]] = json.loads(value)
            except (sqlite3.Error, ValueError) as exc:
                # The disk store is an optimisation: a locked or damaged store means embedding again, never a failed search.
                logging.getLogger(__name__).warning("notice vector store read skipped: %s", type(exc).__name__)
                found = {}
        self._remember(found.items())
        return found

    def prune(self, now=None):
        """Drop vectors stored more than VECTOR_RETENTION_DAYS ago (a later question embeds them again)."""
        now = now or datetime.now(timezone.utc)
        self.pruned_at = now
        if not self.connect:
            return 0
        cutoff = (now - timedelta(days=VECTOR_RETENTION_DAYS)).isoformat()
        try:
            with closing(self.connect()) as c:
                removed = c.execute("DELETE FROM notice_section_vectors WHERE created_at < ?", (cutoff,)).rowcount
                c.commit()
            return removed
        except sqlite3.Error as exc:
            logging.getLogger(__name__).warning("notice vector store prune skipped: %s", type(exc).__name__)
            return 0

    def _save_disk(self, pairs):
        if not self.connect:
            return
        if datetime.now(timezone.utc) - getattr(self, "pruned_at", datetime.min.replace(tzinfo=timezone.utc)) > timedelta(days=1):
            self.prune()
        rows = [(self._disk_name(key), json.dumps(value)) for key, value in pairs]
        rows = [r for r in rows if r[0]]
        if rows:
            now = datetime.now(timezone.utc).isoformat()
            try:
                with closing(self.connect()) as c:
                    c.executemany("INSERT OR IGNORE INTO notice_section_vectors (key, vector_json, created_at) VALUES (?, ?, ?)",
                                  [(name, value, now) for name, value in rows])
                    c.commit()
            except sqlite3.Error as exc:
                logging.getLogger(__name__).warning("notice vector store write skipped: %s", type(exc).__name__)

    def known(self, body):
        """Indices whose vectors are already available (memory or disk) without new embedding work."""
        keys = [self.key(body, s) for s in body.sections]
        with self.lock:
            hit = {k for k in keys if k in self.cache}
        hit |= set(self._load_disk([k for k in dict.fromkeys(keys) if k not in hit]))
        return {i for i, k in enumerate(keys) if k in hit}

    def warm(self, body):
        """Embed the sections of a notice version in the background (small batches, shared encoder lock)."""
        if self.index.encoder is None or not body.sections:
            return {"sections": len(body.sections), "pending": 0}
        pending = [i for i in range(len(body.sections)) if i not in self.known(body)]
        with self.lock:
            if not pending or body.noticeVersionId in self.warming:
                return {"sections": len(body.sections), "pending": len(pending)}
            self.warming.add(body.noticeVersionId)

        def run():
            try:
                for start in range(0, len(pending), WARM_BATCH):
                    yield_to_interactive()
                    self.vectors(body, pending[start:start + WARM_BATCH])
            except Exception as exc:  # best effort: the chat request embeds what is still missing
                logging.getLogger(__name__).warning("notice section warm-up stopped: %s", type(exc).__name__)
            finally:
                with self.lock:
                    self.warming.discard(body.noticeVersionId)

        threading.Thread(target=run, daemon=True, name="notice-section-warm").start()
        return {"sections": len(body.sections), "pending": len(pending)}

    def vectors(self, body, indices=None):
        sections = body.sections if indices is None else [body.sections[i] for i in indices]
        keys = [self.key(body, s) for s in sections]
        with self.lock:
            present = {key: self.cache[key] for key in keys if key in self.cache}
        missing = list(dict.fromkeys(key for key in keys if key not in present))
        if missing:
            present.update(self._load_disk(missing))
            missing = [key for key in missing if key not in present]
        if missing:
            texts = {key: s.text for key, s in zip(keys, sections)}
            values = self.index.encoder.encode([texts[key] for key in missing], "passage: ")
            if len(values) != len(missing):
                raise ApiError(503, "AI_EMBEDDING_NOT_READY", "문서 검색 모델을 확인해야 합니다.")
            present.update(zip(missing, values))
            self._remember(zip(missing, values))
            self._save_disk(list(zip(missing, values)))
        return [present[key] for key in keys]

    def search(self, body):
        started = time.perf_counter()
        marks = {}
        with interactive():
            result = self._search(body, marks)
        timing("notice_contexts_timing", sections=len(body.sections), totalMs=round((time.perf_counter() - started) * 1000), **marks)
        return result

    def _search(self, body, marks):
        if not body.sections:
            return {"results": [], "searchVersion": "notice-contexts-1", "rerankerVersion": None}
        query = body.query
        submission = any(word in query for word in ("증빙", "서류", "구비", "필요한 문서", "필요 문서")) and not any(
            word in query for word in ("계약 후", "완료 후", "착수", "산출물", "보고서", "검수"))
        anchors = {i for i, section in enumerate(body.sections) if submission and re.search(
            r"(?:제출|구비)\s*서류", section.text.splitlines()[0][:100])}
        if submission:
            query += " 제출서류 구비서류 제출 서류 증빙 문서 목록"
        texts = [s.text for s in body.sections]
        lexical = bm25_scores(query, texts)
        combined = lexical[:]
        mode = "bm25-char-bigram-notice-contexts-1"
        if self.index.encoder is not None:
            # Interactive chat: CPU embedding of every section of a long notice took ~45 s on a cold cache (prod 11-17).
            # Above DENSE_MAX sections only the lexical top DENSE_MAX (plus submission anchors) are embedded; the rest
            # rank after them on the dense side. Small notices are unchanged.
            capped = len(texts) > DENSE_MAX
            # Sections already embedded (warm-up or earlier questions) join the dense side at no cost.
            known = self.known(body) if capped else None
            pool = sorted(set(dense_pool(lexical, anchors)) | known) if capped else list(range(len(texts)))
            t = time.perf_counter()
            vectors = self.vectors(body, pool if capped else None)
            marks.update(densePool=len(pool), alreadyEmbedded=None if known is None else len(known),
                         sectionEmbedMs=round((time.perf_counter() - t) * 1000))
            t = time.perf_counter()
            query_vector = self.index.encoder.encode([query], "query: ")[0]
            marks["queryEmbedMs"] = round((time.perf_counter() - t) * 1000)
            if any(not math.isfinite(x) for x in query_vector) or any(len(v) != len(query_vector) or any(not math.isfinite(x) for x in v) for v in vectors):
                raise ApiError(503, "AI_EMBEDDING_NOT_READY", "문서 검색 모델을 확인해야 합니다.")
            dense = [-math.inf] * len(texts)
            for i, v in zip(pool, vectors):
                dense[i] = sum(a*b for a, b in zip(query_vector, v))
            ranks = [{i: r+1 for r, i in enumerate(sorted(range(len(texts)), key=lambda i: (-values[i], i)))}
                     for values in (lexical, dense)]
            combined = [1/(60+ranks[0][i]) + 1/(60+ranks[1][i]) for i in range(len(texts))]
            mode = "e5-bm25-rrf-capped-notice-contexts-4" if capped else "e5-bm25-rrf-notice-contexts-4"
        shortlist = sorted(range(len(texts)), key=lambda i: (i not in anchors, -combined[i], body.sections[i].evidenceId))
        if self.index.encoder is not None:
            # Interactive chat (11-17 decision): the CPU cross-encoder cost ~4.5 s per question even on 6 section heads.
            # The e5+BM25 hybrid order is used as is (submission anchors first). Known trade-off: a contract-deliverable
            # question can rank the bid submission section first; the lexical fallback below keeps the reranker.
            marks.update(rerankPairs=0, rerankMs=0)
            return {"results": [{"evidenceId": body.sections[i].evidenceId, "retrievalScore": combined[i], "rerankScore": None}
                                for i in shortlist[:body.topK]], "searchVersion": mode, "rerankerVersion": None}
        shortlist = [i for i in shortlist if lexical[i] > 0 or i in anchors]
        # Complete sections are longer than individual index spans. Bound CPU work for interactive chat:
        # the CPU cross-encoder took ~10.7 s for 8 full sections and ~3.8 s for 6 section heads (prod AI server,
        # 2026-11-17). Only the ranking uses the head; callers still receive the full section by evidenceId.
        shortlist = shortlist[:min(RERANK_MAX, POLICY["directRerankMax"])]
        try:
            t = time.perf_counter()
            scores, version = self.index.reranker.rank_texts(query, [texts[i][:RERANK_HEAD_CHARS] for i in shortlist], self.index.rerank_scorer)
            marks.update(rerankPairs=len(shortlist), rerankMs=round((time.perf_counter() - t) * 1000))
        except RerankError as exc:
            raise ApiError(exc.status, exc.code, exc.message, exc.stage, exc.retryable, exc.details) from None
        if len(scores) != len(shortlist) or any(not math.isfinite(v) for v in scores):
            raise ApiError(502, "AI_RERANK_INVALID", "문서 검색 결과를 확인해야 합니다.")
        ranked = sorted(zip(shortlist, scores), key=lambda pair: (pair[0] not in anchors, -pair[1], -combined[pair[0]], body.sections[pair[0]].evidenceId))[:body.topK]
        return {"results": [{"evidenceId": body.sections[i].evidenceId, "retrievalScore": combined[i], "rerankScore": score}
                            for i, score in ranked], "searchVersion": mode, "rerankerVersion": version}


def build_router(index):
    searcher = NoticeContexts(index)
    router = APIRouter(prefix="/internal/v1")

    @router.post("/retrieval/notice-contexts")
    async def notice_contexts(body: NoticeContextsRequest):
        return await run_in_threadpool(searcher.search, body)

    @router.post("/retrieval/notice-contexts/warm", status_code=202)
    async def notice_contexts_warm(body: NoticeWarmRequest):
        return await run_in_threadpool(searcher.warm, body)

    return router
