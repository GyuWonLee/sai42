"""Company-document candidates: DRAFT schema and evidence boundary only. Extraction is NOT implemented.

There is no company-document extraction prompt (only the notice prompts exist), no stored response and no
reviewed sample, so nothing here extracts, scores or confirms a company fact. What is fixed now:
  - the shape a future extraction result would take (one candidate = a value plus spanKeys into one parsed
    company document), always a draft for user confirmation (BE1 6.13), never written to the profile;
  - the evidence boundary: quotes are restored from the ParsedDocument by spanKey, a spanKey of another
    parse result is rejected, and digits in a value must appear in the cited source text.
The notice validators (stage1/stage2/tree_checks) are not reused: their rules are about notice areas and
eligibility trees, not company facts. Sending private company text to GMS is not approved (096, 04 §3).
"""
import re
from typing import Literal, Optional

from pydantic import BaseModel, ConfigDict, Field

COMPANY_DRAFT_VERSION = "company-candidate-draft-0.1"
EXTRACTION_STATUS = "NOT_IMPLEMENTED_NO_PROMPT"


class CandidateValue(BaseModel):
    model_config = ConfigDict(extra="forbid")
    projectName: Optional[str] = None
    client: Optional[str] = None
    periodStart: Optional[str] = Field(default=None, description="as written in the source; no date inference")
    periodEnd: Optional[str] = None
    amountText: Optional[str] = Field(default=None, description="source wording; numeric parsing is BE1's later step")
    certificationName: Optional[str] = None
    contractState: Optional[Literal["CONTRACTED", "IN_PROGRESS", "COMPLETED", "UNKNOWN"]] = None


class CompanyCandidate(BaseModel):
    model_config = ConfigDict(extra="forbid")
    candidateId: str
    type: Literal["PROJECT", "CERTIFICATION", "OTHER"]
    value: CandidateValue
    spanKeys: list[str] = Field(min_length=1)
    modelNote: Optional[str] = None


def _digits(text):
    return re.findall(r"\d+", (text or "").replace(",", ""))


def check_candidates(candidates, parsed_document):
    """Restore quotes for draft candidates from one ParsedDocument (parse-local-0.1 dict) and flag what the
    source does not support. Returns one record per candidate; nothing is accepted automatically."""
    blocks = {b["spanKey"]: b for b in parsed_document["blocks"]}
    out = []
    for raw in candidates:
        c = CompanyCandidate.model_validate(raw)
        problems = [f"SPAN_NOT_IN_DOCUMENT:{k}" for k in c.spanKeys if k not in blocks]
        cited = [blocks[k] for k in c.spanKeys if k in blocks]
        source = re.sub(r"[\s,]", "", "\n".join(b["text"] for b in cited))
        for field, value in c.value.model_dump().items():
            missing = [d for d in _digits(value) if d not in source]
            if missing:
                problems.append(f"NUMBER_NOT_IN_SOURCE:{field}")
        out.append({
            "candidateId": c.candidateId, "type": c.type, "value": c.value.model_dump(),
            "documentId": parsed_document["documentId"], "contentVersion": parsed_document["contentVersion"],
            "parseResultId": parsed_document["parseResultId"],
            "evidence": [{"spanKey": b["spanKey"], "blockId": b["blockId"], "location": b["location"],
                          "quote": b["text"], "quoteSha256": b["textSha256"]} for b in cited],
            "status": "REJECTED_EVIDENCE" if any(p.startswith("SPAN_") for p in problems) else "AI_DRAFT",
            "problems": problems, "reviewRequired": True, "userConfirmation": "PENDING",
            "draftVersion": COMPANY_DRAFT_VERSION, "extractionStatus": EXTRACTION_STATUS,
        })
    return out
