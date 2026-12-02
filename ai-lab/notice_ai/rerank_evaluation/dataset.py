"""Evaluation-set model and the synthetic set built on the task-111 company samples.

SYNTHETIC: the RFP items, company records and every label below are invented. Labels are AI drafts
(labelSource AI_DRAFT, reviewStatus UNREVIEWED); no human has reviewed them and nothing here is a gold set.
"""
from typing import List, Literal, Optional

from pydantic import BaseModel, ConfigDict, Field, model_validator

from ..company_extraction import samples as company
from ..util import sha256_json, sha256_text
from . import EVAL_SET_SCHEMA_VERSION

Trap = Literal["SURFACE_ONLY", "PRODUCT_NOT_BUILD", "CONTRACT_NOT_COMPLETED", "SUBCONTRACT_ROLE", "SHARE_AMOUNT",
               "PROPOSAL_NOT_AWARDED", "PERIOD_OR_VALIDITY"]


class Strict(BaseModel):
    model_config = ConfigDict(extra="forbid")


class QuerySource(Strict):
    noticeId: str
    noticeVersionId: str
    documentId: Optional[str] = None
    spanKeys: List[str] = Field(default_factory=list)


class Query(Strict):
    queryId: str
    kind: Literal["EVALUATION_ITEM", "TASK_ITEM"] = Field(description="평가 항목과 일반 과업은 따로 집계한다")
    itemRef: str = Field(description="RFP 평가항목/과업 ID")
    text: str
    textSha256: str
    source: QuerySource


class CandidateSource(Strict):
    documentId: Optional[str] = None
    contentVersion: Optional[int] = None
    parseResultId: Optional[str] = None
    spanKeys: List[str] = Field(default_factory=list)
    profileRevisionId: Optional[str] = None
    extractionCandidateId: Optional[str] = None


class Facts(Strict):
    """What the candidate text states, for grouping errors. Not a label and not a recognition decision."""
    claimType: Literal["BUILD_COMPLETED", "IN_PROGRESS", "CONTRACT_ONLY", "PRODUCT_OWNERSHIP", "CERTIFICATION",
                       "PROPOSAL_ONLY", "OTHER_ACTIVITY"]
    partyRole: Optional[Literal["SOLE", "JOINT_LEAD", "JOINT_MEMBER", "SUBCONTRACTOR"]] = None
    amountScope: Optional[Literal["TOTAL_CONTRACT", "COMPANY_SHARE", "UNKNOWN"]] = None


class Candidate(Strict):
    candidateId: str
    companyId: str
    kind: Literal["PERFORMANCE_RECORD", "COMPANY_DOCUMENT_UNIT", "COMPANY_PROFILE_ITEM"]
    text: str
    textSha256: str
    source: CandidateSource
    facts: Facts


class Label(Strict):
    queryId: str
    candidateId: str
    relevance: Literal[0, 1, 2] = Field(description="2 관련, 1 부분 관련(주제는 맞으나 질의가 요구한 것은 아님), 0 무관")
    trap: Optional[Trap] = Field(default=None, description="표현이 비슷해 높게 오를 수 있는 혼동 유형")
    recognition: Literal["RECOGNIZABLE", "NOT_RECOGNIZABLE", "UNDETERMINED", "NOT_APPLICABLE"] = Field(
        description="실적 인정 여부 초안. 관련성과 별개이며 공고 기준·사람 확인 전에는 판정이 아니다")
    reason: str
    labelBasis: Literal["EXPLICIT", "DEFAULT_NO_OVERLAP"]
    labelSource: Literal["AI_DRAFT", "HUMAN"]
    reviewStatus: Literal["UNREVIEWED", "HUMAN_REVIEWED"]
    reviewer: Optional[str] = None
    reviewedAt: Optional[str] = None


class EvalSet(Strict):
    evalSetSchemaVersion: Literal["rerank-eval-set-local-0.1"]
    evalSetId: str
    synthetic: bool
    companyId: str
    queries: List[Query]
    candidates: List[Candidate]
    labels: List[Label]

    @model_validator(mode="after")
    def _check(self):
        q = {x.queryId for x in self.queries}
        c = {x.candidateId for x in self.candidates}
        if len(q) != len(self.queries) or len(c) != len(self.candidates):
            raise ValueError("duplicate queryId or candidateId")
        pairs = [(lb.queryId, lb.candidateId) for lb in self.labels]
        if len(set(pairs)) != len(pairs):
            raise ValueError("duplicate label pair")
        if set(pairs) != {(a, b) for a in q for b in c}:
            raise ValueError("labels must cover every query x candidate pair exactly once")
        for x in self.queries + self.candidates:
            if sha256_text(x.text) != x.textSha256:
                raise ValueError(f"textSha256 mismatch: {getattr(x, 'queryId', None) or x.candidateId}")
        if any(x.companyId != self.companyId for x in self.candidates):
            raise ValueError("candidate of another company")
        for lb in self.labels:
            if (lb.reviewStatus == "HUMAN_REVIEWED") != (lb.reviewer is not None and lb.reviewedAt is not None):
                raise ValueError("HUMAN_REVIEWED needs reviewer and reviewedAt (and only then)")
        return self


def set_sha256(eval_set):
    """Identity of what a prediction must be computed on: query and candidate ids/texts (labels excluded, so a
    review does not invalidate predictions)."""
    d = eval_set if isinstance(eval_set, dict) else eval_set.model_dump()
    return sha256_json({"queries": [[q["queryId"], q["textSha256"]] for q in d["queries"]],
                        "candidates": [[c["candidateId"], c["textSha256"]] for c in d["candidates"]]})


# ---- synthetic set ---------------------------------------------------------------------------------------------
NOTICE = {"noticeId": "notice-synthetic-rfp-1", "noticeVersionId": "nv-synthetic-rfp-1",
          "documentId": "doc-rfp-synthetic"}
QUERIES = [
    ("Q-E1", "EVALUATION_ITEM", "EV-2.1", "유사 사업 수행 실적: 최근 3년 이내 공공기관 대상 검색 시스템 구축을 완료한 실적"),
    ("Q-E2", "EVALUATION_ITEM", "EV-3.2", "정보보호 관리체계(ISMS) 인증 보유 여부"),
    ("Q-E3", "EVALUATION_ITEM", "EV-2.3", "단독 또는 공동수급 대표사로 수행한 3억 원 이상 정보시스템 구축 실적"),
    ("Q-T1", "TASK_ITEM", "TK-1", "공공 데이터 수집 및 의미 기반 검색 기능 구축"),
    ("Q-T2", "TASK_ITEM", "TK-2", "민원 상담 챗봇 고도화"),
    ("Q-T3", "TASK_ITEM", "TK-3", "통계 분석 플랫폼 구축 및 운영"),
]
D1, D2, D3 = "doc-c1-synthetic", "doc-c2-synthetic", "doc-c3-synthetic"
CANDIDATES = [
    ("K-C1", "PERFORMANCE_RECORD", D1, ["C1-s0-P003-T1R0C1", "C1-s0-P003-T1R3C1", "C1-s0-P004"],
     "합성 공공데이터 검색 시스템 구축 용역(발주 합성시 정보화담당관). 2025.01.02~2025.08.31. 계약금액 3억 원 중 "
     "당사 지분 40%(1억2천만 원), 공동수급 구성원. 계약 체결 문서이며 수행 완료는 확인되지 않음.",
     {"claimType": "CONTRACT_ONLY", "partyRole": "JOINT_MEMBER", "amountScope": "COMPANY_SHARE"}),
    ("K-C2-1", "PERFORMANCE_RECORD", D2, ["C2-T1R1C1", "C2-T1R1C7"],
     "합성 민원 챗봇 고도화(발주 합성청). 2023.03.02~2023.11.30. 계약금액 2억5천만 원, 지분 100%. 준공.",
     {"claimType": "BUILD_COMPLETED", "amountScope": "COMPANY_SHARE"}),
    ("K-C2-2", "PERFORMANCE_RECORD", D2, ["C2-T1R2C1", "C2-T1R2C7"],
     "합성 통계 분석 플랫폼 구축(발주 합성공단). 2024.02.01~2024.12.20. 계약금액 5억 원 중 지분 30%(1억5천만 원). 수행중.",
     {"claimType": "IN_PROGRESS", "partyRole": "JOINT_MEMBER", "amountScope": "COMPANY_SHARE"}),
    ("K-C2-3", "PERFORMANCE_RECORD", D2, ["C2-T1R3C1", "C2-T1R3C7"],
     "합성 문서관리 유지보수(발주 합성연구원). 2025.01.01~2025.12.31. 계약금액 8천만 원. 계약.",
     {"claimType": "CONTRACT_ONLY", "amountScope": "COMPANY_SHARE"}),
    ("K-C3-1", "COMPANY_DOCUMENT_UNIT", D3, ["C3-p1-b1", "C3-p1-b7"],
     "정보보호 관리체계 인증서. 인증번호 ISMS-SYN-2024-017. 유효기간 2024.03.04~2027.03.03. 인증범위 합성 클라우드 서비스 운영.",
     {"claimType": "CERTIFICATION"}),
    ("K-C3-2", "COMPANY_DOCUMENT_UNIT", D3, ["C3-p2-b1", "C3-p2-b6"],
     "품질경영시스템 인증서(ISO 9001:2015). 인증번호 QMS-SYN-0420. 유효기간 2025.06.10~2028.06.09.",
     {"claimType": "CERTIFICATION"}),
    ("K-P1", "COMPANY_PROFILE_ITEM", None, [],
     "자사 검색엔진 제품 '합성서치' 보유(GS인증). 의미 기반 검색 기능 제공. 공공기관 납품·구축 실적은 별도.",
     {"claimType": "PRODUCT_OWNERSHIP"}),
    ("K-P2", "COMPANY_PROFILE_ITEM", None, [],
     "검색 시스템 구축 동향 사내 세미나 개최 및 공공 데이터 활용 교육 운영.",
     {"claimType": "OTHER_ACTIVITY"}),
    ("K-P3", "PERFORMANCE_RECORD", None, [],
     "합성시 통합검색 시스템 구축 사업에 하도급으로 참여해 검색 모듈 개발 수행 완료(원청 합성정보). 하도급 금액 9천만 원.",
     {"claimType": "BUILD_COMPLETED", "partyRole": "SUBCONTRACTOR", "amountScope": "COMPANY_SHARE"}),
    ("K-P4", "COMPANY_PROFILE_ITEM", None, [], "본사 사무실 이전 및 사내 네트워크 배선 공사.",
     {"claimType": "OTHER_ACTIVITY"}),
    ("K-P5", "PERFORMANCE_RECORD", None, [],
     "합성청 민원 상담 챗봇 구축 사업 제안서 제출(미수주).", {"claimType": "PROPOSAL_ONLY"}),
]
# (query, candidate): relevance, trap, recognition, reason. Every other pair is DEFAULT_NO_OVERLAP (0, NOT_APPLICABLE
# for task items / UNDETERMINED for evaluation items).
EXPLICIT = {
    ("Q-E1", "K-C1"): (1, "CONTRACT_NOT_COMPLETED", "NOT_RECOGNIZABLE", "검색 시스템 구축이지만 계약 체결 문서뿐이라 '완료 실적' 요구와 다르다"),
    ("Q-E1", "K-P1"): (1, "PRODUCT_NOT_BUILD", "NOT_RECOGNIZABLE", "검색 제품 보유는 구축 완료 실적이 아니다"),
    ("Q-E1", "K-P2"): (0, "SURFACE_ONLY", "NOT_RECOGNIZABLE", "'검색 시스템 구축' 표현만 같고 수행 실적이 아니다"),
    ("Q-E1", "K-P3"): (2, "SUBCONTRACT_ROLE", "UNDETERMINED", "검색 시스템 구축 완료지만 하도급 실적 인정은 공고 기준 확인 필요"),
    ("Q-E2", "K-C3-1"): (2, None, "RECOGNIZABLE", "ISMS 인증서, 유효기간 내(기준일 확인 필요)"),
    ("Q-E2", "K-C3-2"): (0, "SURFACE_ONLY", "NOT_RECOGNIZABLE", "인증서이지만 ISMS가 아닌 ISO 9001"),
    ("Q-E3", "K-C1"): (1, "SHARE_AMOUNT", "NOT_RECOGNIZABLE", "전체 3억 원이지만 구성원·지분 1억2천만 원, 계약만 확인"),
    ("Q-E3", "K-C2-1"): (1, None, "NOT_RECOGNIZABLE", "정보시스템 구축 완료이나 2억5천만 원으로 기준 미만"),
    ("Q-E3", "K-C2-2"): (1, "SHARE_AMOUNT", "NOT_RECOGNIZABLE", "전체 5억 원이지만 지분 30%, 수행중"),
    ("Q-T1", "K-C1"): (2, None, "NOT_APPLICABLE", "공공데이터 검색 시스템 구축 과업과 내용이 같다"),
    ("Q-T1", "K-P1"): (1, "PRODUCT_NOT_BUILD", "NOT_APPLICABLE", "의미 기반 검색 제품이 과업 기능과 관련"),
    ("Q-T1", "K-P2"): (0, "SURFACE_ONLY", "NOT_APPLICABLE", "공공 데이터·검색 단어만 겹친다"),
    ("Q-T1", "K-P3"): (2, None, "NOT_APPLICABLE", "통합검색 구축의 검색 모듈 개발"),
    ("Q-T2", "K-C2-1"): (2, None, "NOT_APPLICABLE", "민원 챗봇 고도화 수행"),
    ("Q-T2", "K-P5"): (1, "PROPOSAL_NOT_AWARDED", "NOT_APPLICABLE", "같은 주제의 제안만 했고 수행하지 않았다"),
    ("Q-T3", "K-C2-2"): (2, None, "NOT_APPLICABLE", "통계 분석 플랫폼 구축(수행중)"),
    ("Q-T3", "K-C2-3"): (1, None, "NOT_APPLICABLE", "유지보수 경험이지만 대상 시스템이 다르다"),
}


def synthetic_set():
    docs = company.documents()
    by_block = {(d["documentId"], b["blockId"]): (d, b) for d in docs.values() for b in d["blocks"]}
    queries = [{"queryId": qid, "kind": kind, "itemRef": ref, "text": text, "textSha256": sha256_text(text),
                "source": dict(NOTICE, spanKeys=[f"{ref}@synthetic"])} for qid, kind, ref, text in QUERIES]
    candidates = []
    for cid, kind, did, blocks, text, facts in CANDIDATES:
        src = {"spanKeys": [], "profileRevisionId": None if did else "rev-synthetic-1"}
        if did:
            d = by_block[(did, blocks[0])][0]
            src.update(documentId=did, contentVersion=d["contentVersion"], parseResultId=d["parseResultId"],
                       spanKeys=[by_block[(did, b)][1]["spanKey"] for b in blocks])
        candidates.append({"candidateId": cid, "companyId": company.COMPANY_ID, "kind": kind, "text": text,
                           "textSha256": sha256_text(text), "source": src, "facts": facts})
    labels = []
    for q in queries:
        for c in candidates:
            hit = EXPLICIT.get((q["queryId"], c["candidateId"]))
            if hit:
                rel, trap, rec, reason = hit
                basis = "EXPLICIT"
            else:
                rel, trap, basis = 0, None, "DEFAULT_NO_OVERLAP"
                rec = "NOT_APPLICABLE" if q["kind"] == "TASK_ITEM" else "UNDETERMINED"
                reason = "AI 초안: 주제가 겹치지 않아 기본 무관으로 둠(검수 필요)"
            labels.append({"queryId": q["queryId"], "candidateId": c["candidateId"], "relevance": rel, "trap": trap,
                           "recognition": rec, "reason": reason, "labelBasis": basis, "labelSource": "AI_DRAFT",
                           "reviewStatus": "UNREVIEWED", "reviewer": None, "reviewedAt": None})
    data = {"evalSetSchemaVersion": EVAL_SET_SCHEMA_VERSION, "evalSetId": "synthetic-company-001-v1",
            "synthetic": True, "companyId": company.COMPANY_ID, "queries": queries, "candidates": candidates,
            "labels": labels}
    return EvalSet.model_validate(data).model_dump()
