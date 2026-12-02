import copy
import unittest
from uuid import UUID
from notice_ai.evidence_api.task_match_contract import TaskMatchRequest, TaskMatchResponse, validate


def uid(n):
    return str(UUID(int=n))


def sample(relevance="DIRECT", reason=None):
    req = {"schemaVersion": "task-matches/v1", "companyId": uid(1), "dataBasis": "PUBLIC_ONLY",
           "profileRevisionId": uid(2), "companyProfileVersion": 1, "noticeVersionId": uid(3),
           "tasks": [{"id": uid(4), "text": "합성 검색 기능 구축", "noticeEvidenceIds": [uid(5)]}],
           "projects": [{"id": uid(6), "title": "합성 검색 구축 실적", "description": "계약/완료 인정 여부는 별도 판정",
                         "sourceType": "PUBLIC_SOURCE", "companyEvidenceIds": [uid(7)]}], "companyComparisonCompleted": True}
    match = {"taskId": uid(4), "comparable": reason is None, "relevance": relevance,
             "nonComparableReason": reason, "noticeEvidenceIds": [uid(5)],
             "companyEvidenceIds": [] if relevance in (None, "NO_EVIDENCE") else [uid(7)],
             "projectIds": [] if relevance in (None, "NO_EVIDENCE") else [uid(6)]}
    return req, {"schemaVersion": "task-matches/v1", "matches": [match],
                 "modelVersion": "synthetic-contract-only", "promptVersion": "synthetic-not-a-live-prompt"}


def check(req, res):
    return validate(TaskMatchRequest.model_validate(req), TaskMatchResponse.model_validate(res))


class TaskMatchContractTest(unittest.TestCase):
    def test_seven_cases(self):
        for relevance in ("DIRECT", "PARTIAL", "INDIRECT", "NO_EVIDENCE"):
            with self.subTest(relevance=relevance):
                check(*sample(relevance))
        for reason in ("NOTICE_TEXT_AMBIGUOUS", "COMPANY_INFORMATION_INSUFFICIENT"):
            check(*sample(None, reason))
        with self.assertRaisesRegex(ValueError, "EXTRACTION_FAILED"):
            check(*sample(None, "EXTRACTION_FAILED"))

    def test_missing_duplicate_and_unknown_task_rejected(self):
        req, res = sample()
        for change in ("duplicate", "unknown"):
            r = copy.deepcopy(res)
            if change == "duplicate":
                r["matches"].append(copy.deepcopy(r["matches"][0]))
            else:
                r["matches"][0]["taskId"] = uid(99)
            with self.assertRaisesRegex(ValueError, "TASK_SET_MISMATCH"):
                check(req, r)

    def test_unknown_evidence_rejected(self):
        req, res = sample()
        res["matches"][0]["companyEvidenceIds"] = [uid(99)]
        with self.assertRaisesRegex(ValueError, "EVIDENCE_NOT_ALLOWED"):
            check(req, res)

    def test_no_evidence_requires_completed_comparison(self):
        req, res = sample("NO_EVIDENCE")
        req["companyComparisonCompleted"] = False
        with self.assertRaisesRegex(ValueError, "MODEL_RESULT_INVALID"):
            check(req, res)
